package com.exapps.mangaworld.core.data.download

import android.app.Application
import androidx.room.withTransaction
import com.exapps.mangaworld.core.data.cacheFallbackAgeDays
import com.exapps.mangaworld.core.data.readCappedBackupText
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.util.encodeForHeader
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.DownloadBatchDao
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.local.entity.DownloadBatchEntity
import com.exapps.mangaworld.core.data.local.entity.DownloadTaskEntity
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.repository.MangaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** A chapter whose pages were resolved before creating a durable download work item. */
data class PreparedChapterDownload(
    val chapterUrl: String,
    val chapterTitle: String?,
    val pages: List<ChapterPage>,
    val referer: String
)

/** A page-resolution failure that remains visible and manually retryable in Downloads. */
data class FailedChapterDownload(
    val chapterUrl: String,
    val chapterTitle: String?,
    val errorMessage: String
)

@Singleton
class DownloadQueueManager @Inject constructor(
    private val app: Application,
    private val database: MangaDatabase,
    private val downloadTaskDao: DownloadTaskDao,
    private val downloadBatchDao: DownloadBatchDao,
    private val downloadedMangaDao: DownloadedMangaDao,
    private val okHttpClient: OkHttpClient,
    private val analyticsManager: FirebaseAnalyticsManager,
    private val mangaRepository: MangaRepository,
    // U-33 seam: the WorkManager calls and the batch-summary notification are
    // behind interfaces so the queue's state machine is executable on the JVM
    // (WorkManager.getInstance / NotificationCompat are stubs-only there).
    private val workScheduler: DownloadWorkScheduler,
    private val notifier: DownloadNotifier,
    // Slice 4 known-online inputs (nullable-with-default: manual test
    // constructions keep compiling; Hilt always supplies both).
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry? = null,
    private val indexStore: com.exapps.mangaworld.core.source.plugins.PluginIndexStore? = null,
    // DB-07 (Slice A2): current-account seam for the metadata.json ownerUid
    // stamp — mirrors ReadingPositionSyncManager/Repositories, which inject
    // the same FirebaseSessionManager singleton in core.data. Nullable-with-
    // default like the inputs above (Hilt always supplies it; manual test
    // constructions keep compiling and simply never stamp).
    private val sessionManager: FirebaseSessionManager? = null
) {
    private val queueMutex = Mutex()

    // ─── Observe ──────────────────────────────────────────────────────────────

    fun observeTasks(): Flow<List<DownloadTaskEntity>> = downloadTaskDao.observeAll()
    fun observeTask(taskId: String): Flow<DownloadTaskEntity?> = downloadTaskDao.observeById(taskId)
    fun observeDownloadedMangas(): Flow<List<DownloadedMangaEntity>> = downloadedMangaDao.observeAll()

    suspend fun pendingTaskId(mangaId: String, chapterUrl: String): String? =
        downloadTaskDao.getPendingByChapter(chapterUrl, mangaId)?.id

    // ─── Chapter key (trim trailing slash so WordPress URLs work) ─────────────

    private val downloadsRoot: File
        get() = File(app.getExternalFilesDir(null), "downloads")

    /** Pending-delete store in internal storage (see DownloadStorage). */
    private fun pendingDeleteStoreFile(): File =
        DownloadStorage.pendingDeleteStoreFile(app.filesDir)

    private fun mangaDir(mangaId: String, title: String? = null): File =
        DownloadStorage.resolveExistingMangaDir(downloadsRoot, mangaId, title)

    private fun canonicalMangaDir(mangaId: String): File =
        DownloadStorage.canonicalMangaDir(downloadsRoot, mangaId)

    private fun chapterDir(mangaId: String, chapterUrl: String, title: String? = null): File =
        DownloadStorage.resolveExistingChapterDir(downloadsRoot, mangaId, chapterUrl, title)

    // ─── Read ─────────────────────────────────────────────────────────────────

    fun isChapterDownloaded(mangaId: String, chapterUrl: String, title: String? = null): Boolean {
        val dir = chapterDir(mangaId, chapterUrl, title)
        if (!dir.exists() || !File(dir, ".completed").exists()) return false
        // IMG-08: shares the read-path validation below — a zero-length or
        // non-image file must not mark a chapter downloaded (it would
        // suppress the remote fallback and render Coil's error state).
        return dir.listFiles()?.any {
            it.isFile && it.length() > 0L &&
                it.extension.lowercase() in setOf("jpg", "png", "webp") && it.hasImageMagic()
        } == true
    }

    fun getLocalChapterPages(mangaId: String, chapterUrl: String, title: String? = null): List<ChapterPage> {
        val dir = chapterDir(mangaId, chapterUrl, title)
        if (!dir.exists() || !File(dir, ".completed").exists()) return emptyList()
        return dir.listFiles()
            // IMG-08: length + magic validation, not extension alone. The
            // write path is strict (engine usability predicate), so an
            // invalid file here means post-download corruption/truncation;
            // serving it would suppress the remote fallback in the reader.
            ?.filter {
                it.isFile && it.length() > 0L &&
                    it.extension.lowercase() in setOf("jpg", "png", "webp") && it.hasImageMagic()
            }
            ?.sortedBy { it.nameWithoutExtension.toIntOrNull() ?: Int.MAX_VALUE }
            ?.mapIndexed { index, file -> ChapterPage(index = index, url = file.toURI().toString()) }
            ?: emptyList()
    }

    /** Count locally-downloaded chapters for a manga by scanning the directory. IO thread only (U-15). */
    suspend fun countDownloadedChapters(mangaId: String, title: String? = null): Int = withContext(Dispatchers.IO) {
        // Union canonical + legacy: refreshDownloadedCount (no title) must not
        // miss pre-migration legacy dirs.
        val dirs = listOfNotNull(
            mangaDir(mangaId, title).takeIf { it.exists() },
            title?.let { DownloadStorage.legacyMangaDir(downloadsRoot, it) }?.takeIf { it.exists() }
        ).distinctBy { it.canonicalPath }
        if (dirs.isEmpty()) return@withContext 0
        dirs.sumOf { dir ->
            dir.listFiles()?.count { it.isDirectory && File(it, ".completed").exists() } ?: 0
        }
    }

    // ─── Enqueue ──────────────────────────────────────────────────────────────

    suspend fun enqueueAndRun(
        taskId: String,
        mangaId: String,
        mangaTitle: String,
        chapterUrl: String,
        chapterTitle: String?,
        pages: List<ChapterPage>,
        wifiOnly: Boolean = true,
        referer: String = "",
        mangaMetadata: DownloadedMangaEntity? = null,
        sourceId: String = mangaId.substringBefore('_'),
        mangaSlug: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        // U-15: dedup disk scans (+ legacy migration) run on IO, never the caller.
        // Check-then-insert must be atomic or two concurrent enqueues for the same chapter can
        // both pass the dedup check and create duplicate rows/workers.
        val task: DownloadTaskEntity? = queueMutex.withLock {
            if (
                pages.isEmpty() ||
                isChapterDownloaded(mangaId, chapterUrl, mangaTitle) ||
                downloadTaskDao.getPendingByChapter(chapterUrl, mangaId) != null
            ) return@withLock null

            DownloadStorage.migrateLegacyDirectoryIfNeeded(downloadsRoot, mangaId, mangaTitle)
            // M-4: adopt a pre-hashing chapter dir before the worker targets
            // the canonical name, so resume keeps the existing pages.
            DownloadStorage.migrateLegacyChapterDirectoryIfNeeded(downloadsRoot, mangaId, chapterUrl, mangaTitle)
            val targetDir = DownloadStorage.canonicalChapterDir(downloadsRoot, mangaId, chapterUrl)
            DownloadTaskEntity(
                id = taskId,
                mangaId = mangaId,
                mangaTitle = mangaTitle,
                chapterUrl = chapterUrl,
                chapterTitle = chapterTitle,
                sourceId = sourceId,
                mangaSlug = mangaSlug,
                wifiOnly = wifiOnly,
                targetDir = targetDir.absolutePath,
                referer = referer,
                pagesJson = JSONArray(pages.map { it.url }).toString(),
                status = "queued"
            ).also { downloadTaskDao.upsert(it) }
        }
        if (task == null) return@withContext false
        analyticsManager.logDownloadStatus(
            mangaId = mangaId,
            sourceId = mangaId.substringBefore('_'),
            status = "queued",
            totalPages = pages.size
        )

        persistMangaMetadata(mangaId, mangaMetadata)
        enqueueWorker(task)
        true
    }

    /**
     * Persist all work before enqueueing it. A unique per-manga work chain then processes one
     * chapter at a time, which prevents a whole-manga request from overwhelming the source or
     * WorkManager and enables a single completion notification.
     */
    suspend fun enqueueBatch(
        mangaId: String,
        mangaTitle: String,
        mangaSlug: String,
        sourceId: String,
        ready: List<PreparedChapterDownload>,
        failed: List<FailedChapterDownload>,
        wifiOnly: Boolean,
        mangaMetadata: DownloadedMangaEntity? = null
    ): Int = withContext(Dispatchers.IO) {
        // U-15: batch dedup disk scans run on IO.
        // A whole-manga selection should never create two durable rows for the same chapter,
        // even when a scraper returns duplicate chapter URLs.
        // Eager List filters — Sequence lambdas defer suspension past the coroutine body.
        // The whole accept/filter/persist section holds queueMutex like enqueueAndRun:
        // without it the check-then-insert dedup races a concurrent enqueue.
        val accepted: List<PreparedChapterDownload>
        val failures: List<FailedChapterDownload>
        val queued: List<DownloadTaskEntity>
        val batchId: String
        var total = 0
        queueMutex.withLock {
            accepted = ready
                .filter { it.pages.isNotEmpty() }
                .distinctBy { it.chapterUrl }
                .filter { request ->
                    !isChapterDownloaded(mangaId, request.chapterUrl) &&
                        downloadTaskDao.getPendingByChapter(request.chapterUrl, mangaId) == null
                }
            val acceptedUrls = accepted.mapTo(mutableSetOf()) { it.chapterUrl }
            failures = failed
            .filterNot { it.chapterUrl in acceptedUrls }
            .distinctBy { it.chapterUrl }
            .filter { failure ->
                !isChapterDownloaded(mangaId, failure.chapterUrl) &&
                    downloadTaskDao.getPendingByChapter(failure.chapterUrl, mangaId) == null
            }
            total = accepted.size + failures.size
            if (total == 0) return@withContext 0

            DownloadStorage.migrateLegacyDirectoryIfNeeded(downloadsRoot, mangaId, mangaTitle)
            // M-4: adopt pre-hashing chapter dirs for every accepted chapter.
            accepted.forEach { request ->
                DownloadStorage.migrateLegacyChapterDirectoryIfNeeded(
                    downloadsRoot, mangaId, request.chapterUrl, mangaTitle
                )
            }
            // A-M3: stamp createdAt from one base time + request index so the
            // deterministic `ORDER BY createdAt, id` requeue order is chapter
            // order — never the random UUID tie-break on equal timestamps.
            val batchBaseTime = System.currentTimeMillis()
            batchId = "batch_${UUID.randomUUID()}"
            val batch = DownloadBatchEntity(
            id = batchId,
            mangaId = mangaId,
            mangaTitle = mangaTitle,
            totalChapters = total,
            failedChapters = failures.size
        )
            val failedTasks = failures.mapIndexed { index, failure ->
            val targetDir = DownloadStorage.canonicalChapterDir(downloadsRoot, mangaId, failure.chapterUrl)
            DownloadTaskEntity(
                id = "dl_${UUID.randomUUID()}",
                mangaId = mangaId,
                mangaTitle = mangaTitle,
                chapterUrl = failure.chapterUrl,
                chapterTitle = failure.chapterTitle,
                sourceId = sourceId,
                mangaSlug = mangaSlug,
                batchId = batchId,
                wifiOnly = wifiOnly,
                targetDir = targetDir.absolutePath,
                status = "failed",
                failureNotified = true,
                errorMessage = failure.errorMessage,
                createdAt = batchBaseTime + index
            )
        }
            queued = accepted.mapIndexed { index, request ->
            DownloadTaskEntity(
                id = "dl_${UUID.randomUUID()}",
                mangaId = mangaId,
                mangaTitle = mangaTitle,
                chapterUrl = request.chapterUrl,
                chapterTitle = request.chapterTitle,
                sourceId = sourceId,
                mangaSlug = mangaSlug,
                batchId = batchId,
                wifiOnly = wifiOnly,
                targetDir = DownloadStorage.canonicalChapterDir(downloadsRoot, mangaId, request.chapterUrl).absolutePath,
                referer = request.referer,
                pagesJson = JSONArray(request.pages.map { it.url }).toString(),
                status = "queued",
                createdAt = batchBaseTime + index
            )
        }
            database.withTransaction {
                downloadBatchDao.upsert(batch)
                downloadTaskDao.upsertAll(failedTasks + queued)
            }
        }
        persistMangaMetadata(mangaId, mangaMetadata)
        if (queued.isEmpty()) {
            notifyBatchIfTerminal(batchId)
        } else {
            enqueueBatchWorkers(queued)
        }
        total
    }

    private suspend fun persistMangaMetadata(mangaId: String, mangaMetadata: DownloadedMangaEntity?) {
        mangaMetadata ?: return
        val existing = downloadedMangaDao.get(mangaId)
        if (existing == null) {
            downloadedMangaDao.upsert(
                mangaMetadata.copy(
                    downloadedChapters = 0,
                    downloadedAt = System.currentTimeMillis()
                )
            )
        } else {
            // DB-08 wiring: targeted descriptive-column update only, so a
            // stale caller snapshot can never revert the counter lane
            // (downloadedChapters/downloadedAt) or the cover lane
            // (localCoverPath) written concurrently. 0 rows (row deleted
            // between read and update) falls back to the whole-entity upsert.
            val updated = downloadedMangaDao.updateMetadata(
                mangaId = mangaId,
                slug = mangaMetadata.slug,
                title = mangaMetadata.title,
                coverUrl = mangaMetadata.coverUrl,
                sourceId = mangaMetadata.sourceId,
                totalChapters = mangaMetadata.totalChapters,
                genresJson = mangaMetadata.genresJson,
                statusStr = mangaMetadata.statusStr,
                typeStr = mangaMetadata.typeStr,
                description = mangaMetadata.description,
                lastUpdatedAt = mangaMetadata.lastUpdatedAt
            )
            if (updated == 0) {
                // DB-08 residual (Slice A2): the fallback must also preserve
                // the cover lane's localCoverPath — a row recreated in the
                // read→update window must not lose a concurrently written
                // cover path to this stale caller snapshot.
                downloadedMangaDao.upsert(
                    mangaMetadata.copy(
                        downloadedChapters = existing.downloadedChapters,
                        downloadedAt = existing.downloadedAt,
                        localCoverPath = existing.localCoverPath
                    )
                )
            }
        }
        saveCoverAndMetadata(canonicalMangaDir(mangaId), mangaMetadata)
    }

    /**
     * U-33: the enqueue is a seam call now, not a WorkManager static. The
     * unique-name/ordering contract lives in [WorkManagerDownloadWorkScheduler];
     * the durable row is written BEFORE the work is scheduled, so a crash in
     * between is recovered by [recoverOrphanTasks].
     */
    private fun enqueueWorker(task: DownloadTaskEntity) {
        workScheduler.enqueueChapter(task)
    }

    /** Adds a fully prepared manga batch as one ordered WorkManager continuation. */
    private fun enqueueBatchWorkers(tasks: List<DownloadTaskEntity>) {
        if (tasks.isEmpty()) return
        workScheduler.enqueueBatch(tasks)
    }

    /**
     * Manual single-chapter retries bypass the per-manga batch chain entirely.
     * The batch chain (up to 75 chapters under manga_download_queue_<id>) stays
     * pending while the user taps retry — APPEND_OR_REPLACE would sequence the
     * retry BEHIND chapters 26–75, reading as "retry does nothing" for the whole
     * batch duration. A per-task unique name runs immediately, in parallel.
     */
    private fun enqueueSingleRetry(task: DownloadTaskEntity) {
        workScheduler.enqueueRetry(task)
    }

    /** Reconciles persisted task states and emits exactly one notification per batch. */
    suspend fun reconcileBatchCompletion(batchId: String) {
        downloadBatchDao.synchronizeOutcomeCounts(batchId)
        notifyBatchIfTerminal(batchId)
    }

    private suspend fun notifyBatchIfTerminal(batchId: String) {
        if (downloadBatchDao.claimTerminalNotification(batchId) == 0) return
        // Read after atomically claiming the notification so concurrent workers cannot publish
        // an earlier, non-terminal count in the final batch summary.
        val batch = downloadBatchDao.getById(batchId) ?: return
        // U-33: the notification itself is behind a seam (NotificationCompat is
        // stubs-only on the JVM) — the claim-once contract above stays here.
        notifier.notifyBatchComplete(batch)
    }

    // ─── Cancel / delete ─────────────────────────────────────────────────────

    suspend fun cancelTask(taskId: String) {
        // Stage 1 (under lock): Room state transitions only.
        data class CancelPlan(val task: DownloadTaskEntity, val wasIncomplete: Boolean)
        val plan = queueMutex.withLock {
            val task = downloadTaskDao.getById(taskId) ?: return@withLock null
            if (task.status == "completed") return@withLock null
            val now = System.currentTimeMillis()
            val incomplete = downloadTaskDao.getIncompleteByMangaId(task.mangaId)
            val targetIsIncomplete = incomplete.any { it.id == taskId }
            // M-8: the whole stage-1 transition set commits or none of it does
            // (a crash mid-loop must not leave a torn cancelled/queued mix).
            database.withTransaction {
                if (targetIsIncomplete) {
                    incomplete.forEach { queuedTask ->
                        val updatedTask = when {
                            queuedTask.id == taskId -> queuedTask.copy(
                                status = "cancelled",
                                updatedAt = now,
                                errorMessage = ChapterDownloadWorker.ERROR_CANCELLED
                            )
                            queuedTask.status == "running" -> queuedTask.copy(
                                status = "queued",
                                updatedAt = now
                            )
                            else -> queuedTask
                        }
                        if (updatedTask != queuedTask) downloadTaskDao.upsert(updatedTask)
                    }
                } else {
                    downloadTaskDao.upsert(
                        task.copy(
                            status = "cancelled",
                            updatedAt = now,
                            errorMessage = ChapterDownloadWorker.ERROR_CANCELLED
                        )
                    )
                }
            }
            CancelPlan(task, targetIsIncomplete)
        } ?: return
        // Stage 2 (no lock): WorkManager IPC + file IO must not block the queue.
        if (plan.wasIncomplete) {
            cancelMangaQueue(plan.task.mangaId)
            cancelRetryQueue(taskId)
            queueMutex.withLock { enqueueQueuedTasks(plan.task.mangaId) }
        }
        analyticsManager.logDownloadStatus(
            mangaId = plan.task.mangaId,
            sourceId = plan.task.mangaId.substringBefore('_'),
            status = "cancelled",
            totalPages = runCatching { JSONArray(plan.task.pagesJson).length() }.getOrDefault(0)
        )
        withContext(Dispatchers.IO) {
            deleteChapterDirectory(plan.task.mangaId, plan.task.chapterUrl, plan.task.mangaTitle)
            refreshDownloadedCount(plan.task.mangaId)
        }
        // Stage 3 (under lock): batch reconciliation reads queue state.
        val batchId = plan.task.batchId
        if (batchId != null) queueMutex.withLock { reconcileBatchCompletion(batchId) }
    }

    suspend fun pauseTask(taskId: String) {
        // M-10: snapshot under the lock, WorkManager IPC outside it (mirrors
        // the staged cancelTask) — pause must not freeze every other manga's
        // queue operations behind binder round-trips.
        val task = queueMutex.withLock {
            downloadTaskDao.getById(taskId)?.takeIf { it.status in setOf("running", "queued") }
        } ?: return
        pauseMangaTasks(task.mangaId, setOf(taskId))
    }

    suspend fun resumeTask(taskId: String) {
        val task = queueMutex.withLock {
            downloadTaskDao.getById(taskId)?.takeIf { it.status == "paused" }
        } ?: return
        // Network resolution happens outside queueMutex: one slow source must
        // not freeze every other queue operation holding the lock.
        val pages = resolvePagesForRetry(task)
        queueMutex.withLock {
            resubmitTasks(listOf(task), preResolved = mapOf(task.id to pages), isManualSingleRetry = true, resumeOnly = true)
        }
    }

    suspend fun pauseAll() {
        // Snapshot under the lock; the per-manga pause (IPC included) runs
        // unlocked below, one manga at a time.
        val byManga = queueMutex.withLock {
            downloadTaskDao.getAllIncomplete()
                .filter { it.status == "queued" || it.status == "running" }
                .groupBy(DownloadTaskEntity::mangaId)
        }
        byManga.forEach { (mangaId, tasks) ->
            pauseMangaTasks(mangaId, tasks.mapTo(mutableSetOf(), DownloadTaskEntity::id))
        }
    }

    suspend fun resumeAll() {
        val paused = queueMutex.withLock { downloadTaskDao.getAllPaused() }
        val preResolved = paused.associate { it.id to resolvePagesForRetry(it) }
        queueMutex.withLock {
            paused.groupBy(DownloadTaskEntity::mangaId)
                .forEach { (_, tasks) ->
                    resubmitTasks(tasks, preResolved = preResolved, resumeOnly = true)
                }
        }
    }

    suspend fun cancelAllDownloads() {
        val byManga = queueMutex.withLock {
            downloadTaskDao.getAllIncomplete().groupBy(DownloadTaskEntity::mangaId)
        }
        byManga.forEach { (mangaId, tasks) ->
            cancelMangaDownloadsLocked(mangaId, tasks)
        }
    }

    suspend fun cancelMangaDownloads(mangaId: String) {
        val tasks = queueMutex.withLock { downloadTaskDao.getIncompleteByMangaId(mangaId) }
        if (tasks.isNotEmpty()) {
            cancelMangaDownloadsLocked(mangaId, tasks)
        }
    }

    suspend fun retryTask(taskId: String) {
        val task = queueMutex.withLock { downloadTaskDao.getById(taskId) } ?: return
        // Snapshot-time guard (the re-read guard in resubmitTasks is the
        // authoritative one): never spend a resolution on a task that is
        // already in flight or finished — covers the double-tap case where
        // the first retry has already re-queued the row.
        if (task.status in setOf("queued", "running", "completed")) return
        // v8 (#10): a MANUAL retry must not keep re-downloading the same stale
        // cached page list — that is exactly the loop where failed chapters
        // failed forever. Force fresh resolution from the source (outside the
        // mutex: network I/O under lock froze the whole queue).
        val pages = resolvePagesForRetry(task, ignoreCache = true)
        queueMutex.withLock {
            resubmitTasks(
                listOf(task),
                forceFreshPages = true,
                isManualSingleRetry = true,
                preResolved = mapOf(task.id to pages)
            )
        }
    }

    /**
     * M-10 staged pause (mirrors [cancelTask]): stage 1 transitions rows
     * under the lock in one transaction, stage 2 performs the WorkManager
     * IPC with no lock held, stage 3 re-enqueues the still-queued remainder
     * under the lock.
     */
    private suspend fun pauseMangaTasks(mangaId: String, pausedTaskIds: Set<String>) {
        queueMutex.withLock {
            val now = System.currentTimeMillis()
            database.withTransaction {
                downloadTaskDao.getIncompleteByMangaId(mangaId).forEach { task ->
                    val updatedTask = when {
                        task.id in pausedTaskIds -> task.copy(status = "paused", updatedAt = now)
                        task.status == "running" -> task.copy(status = "queued", updatedAt = now)
                        else -> task
                    }
                    if (updatedTask != task) downloadTaskDao.upsert(updatedTask)
                }
            }
        }
        cancelMangaQueue(mangaId)
        // A retry chain runs outside the batch queue — pause must stop it too,
        // otherwise the "paused" chapter keeps downloading in the background.
        pausedTaskIds.forEach { cancelRetryQueue(it) }
        queueMutex.withLock { enqueueQueuedTasks(mangaId) }
    }

    private suspend fun cancelMangaDownloadsLocked(
        mangaId: String,
        tasks: List<DownloadTaskEntity>
    ) {
        // State transitions under lock; IPC + file IO outside so one manga's
        // teardown never freezes the rest of the queue.
        queueMutex.withLock {
            val now = System.currentTimeMillis()
            // M-8: one transaction for the whole cancel set.
            database.withTransaction {
                tasks.forEach { task ->
                    downloadTaskDao.upsert(
                        task.copy(
                            status = "cancelled",
                            updatedAt = now,
                            errorMessage = ChapterDownloadWorker.ERROR_CANCELLED
                        )
                    )
                }
            }
        }
        cancelMangaQueue(mangaId)
        tasks.forEach { cancelRetryQueue(it.id) }
        withContext(Dispatchers.IO) {
            tasks.forEach { task ->
                deleteChapterDirectory(task.mangaId, task.chapterUrl, task.mangaTitle)
            }
            // One recount per manga covers every deleted directory above.
            refreshDownloadedCount(mangaId)
        }
        queueMutex.withLock {
            tasks.mapNotNull(DownloadTaskEntity::batchId).distinct().forEach { reconcileBatchCompletion(it) }
        }
    }

    /**
     * H-3: callers resolve pages OUTSIDE [queueMutex] (network), then call
     * this under the lock with a snapshot that may be stale by minutes.
     * Every row is therefore re-read here, inside the lock, before anything
     * is wiped or written — a cancel-all / pause / delete that landed during
     * resolution wins over the stale snapshot instead of being resurrected
     * to `queued`. All copies below derive from the FRESH row.
     *
     * @param resumeOnly resume path: only a still-`paused` row may be
     *   re-queued. Retry path: `failed`/`cancelled`/`paused` only — a row
     *   another retry already queued (double-tap) is skipped, so a second
     *   resubmit can never wipe a directory under the first retry's worker.
     */
    private suspend fun resubmitTasks(
        tasks: List<DownloadTaskEntity>,
        forceFreshPages: Boolean = false,
        isManualSingleRetry: Boolean = false,
        preResolved: Map<String, List<ChapterPage>> = emptyMap(),
        resumeOnly: Boolean = false
    ) {
        val queuedTasks = mutableListOf<DownloadTaskEntity>()
        val failedBatchIds = mutableSetOf<String>()
        tasks.forEach { snapshot ->
            val task = downloadTaskDao.getById(snapshot.id) ?: return@forEach
            val resubmittable = if (resumeOnly) {
                task.status == "paused"
            } else {
                // F-H3-1: the fresh row must still carry the snapshot's
                // status. A snapshot of `failed` whose row was cancelled
                // during resolution (fresh `cancelled`) must not resurrect;
                // a legitimate retry of a cancelled card snapshots
                // `cancelled` and still passes. `failed -> queued` means
                // another retry already won — skipping is correct.
                task.status == snapshot.status &&
                    task.status in setOf("failed", "cancelled", "paused")
            }
            if (!resubmittable) return@forEach
            val pages = preResolved[task.id] ?: resolvePagesForRetry(task, ignoreCache = forceFreshPages)
            if (pages.isEmpty()) {
                downloadTaskDao.upsert(
                    task.copy(
                        status = "failed",
                        errorMessage = ChapterDownloadWorker.ERROR_RETRY_UNAVAILABLE,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                task.batchId?.let(failedBatchIds::add)
            } else {
                // Fresh resolution may return a different URL list than the files
                // already on disk (index-named). Wipe the partial dir so page-level
                // resume cannot pair new URLs with old images or overcount "done".
                // H-3: the wipe is gated on the re-read above — the row is
                // terminal/paused, never `running`, so no live worker can be
                // writing into the directory being deleted.
                if (forceFreshPages) {
                    withContext(Dispatchers.IO) { deleteChapterDirectory(task.mangaId, task.chapterUrl, task.mangaTitle) }
                }
                val referer = pages.firstOrNull()?.headers?.get("Referer")
                    ?.takeIf { it.isNotBlank() }
                    ?: task.referer.ifBlank { task.chapterUrl }
                val queuedTask = task.copy(
                    referer = referer,
                    pagesJson = JSONArray(pages.map { it.url }).toString(),
                    status = "queued",
                    progress = 0f,
                    retries = 0,
                    errorMessage = null,
                    failureNotified = false,
                    updatedAt = System.currentTimeMillis()
                )
                downloadTaskDao.upsert(queuedTask)
                queuedTasks += queuedTask
            }
        }
        failedBatchIds.forEach { reconcileBatchCompletion(it) }
        if (isManualSingleRetry && queuedTasks.size == 1) {
            enqueueSingleRetry(queuedTasks.first())
        } else {
            enqueueBatchWorkers(queuedTasks)
        }
    }

    private suspend fun cancelMangaQueue(mangaId: String) {
        workScheduler.cancelMangaQueue(mangaId)
    }

    /** Cancels a per-task retry chain started by [enqueueSingleRetry], if any. */
    private suspend fun cancelRetryQueue(taskId: String) {
        workScheduler.cancelRetryQueue(taskId)
    }

    private suspend fun enqueueQueuedTasks(mangaId: String) {
        enqueueBatchWorkers(downloadTaskDao.getQueuedByMangaId(mangaId))
    }

    private suspend fun resolvePagesForRetry(task: DownloadTaskEntity, ignoreCache: Boolean = false): List<ChapterPage> {
        // Tolerant parse (mirrors ChapterDownloadWorker.toPageUrls): a stale or
        // partially-written pagesJson must degrade to "skip bad entries", never
        // to an empty list that fails the retry instantly while old files sit
        // on disk looking like a phantom failure.
        val cachedPages = runCatching {
            val array = JSONArray(task.pagesJson)
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }?.let { ChapterPage(index, it) }
            }
        }.getOrDefault(emptyList())

        // v8 (#10, round 2): manual retries prefer FRESH resolution so expired or
        // rotated page URLs are not re-downloaded forever — but if the source is
        // unreachable (Cloudflare challenge, network blip, source layout change),
        // falling back to the cached list still beats an instant identical fail.
        suspend fun fetchFresh(): List<ChapterPage> {
            val rawId = task.sourceId.ifBlank { task.mangaId.substringBefore('_') }
            val knownIds = if (registry != null && indexStore != null) {
                com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.knownOnlineIds(registry, indexStore)
            } else {
                com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.ALL
            }
            if (!com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isKnownOnline(rawId, knownIds)) return emptyList()
            val source = com.exapps.mangaworld.core.source.plugins.SourceId(rawId)
            return mangaRepository.getChapterPages(task.chapterUrl, source).getOrDefault(emptyList())
        }

        return if (ignoreCache) {
            fetchFresh().ifEmpty { cachedPages }
        } else {
            cachedPages.ifEmpty { fetchFresh() }
        }
    }

    suspend fun clearCompleted() = downloadTaskDao.clearCompleted()

    /**
     * U-36: periodic GC of terminal download_batches rows (7-day retention).
     * Called from [ChapterCleanupWorker] piggyback — those workers already run
     * for read-download cleanup — so no new worker/schedule is introduced.
     * Best-effort: callers must not fail the cleanup because GC failed.
     */
    suspend fun gcTerminalBatches(retentionMs: Long = BATCH_GC_RETENTION_MS): Int {
        val cutoffMs = System.currentTimeMillis() - retentionMs
        // H-4: parent batch rows and their terminal child tasks move in ONE
        // transaction — the GC can no longer strand tasks whose batchId
        // points at a deleted row (and `clearCompleted` treats a missing
        // batch as clearable for rows stranded by the pre-fix GC).
        return database.withTransaction {
            downloadTaskDao.deleteTerminalForGc(cutoffMs)
            downloadBatchDao.deleteTerminalBefore(cutoffMs)
        }
    }

    /**
     * Re-enqueue durable task rows that were stranded `queued` by a crash between the Room
     * write and the WorkManager enqueue (or a lost work chain). `running` rows whose worker
     * is gone are reset to `queued` first, mirroring pauseMangaTasks.
     */
    suspend fun recoverOrphanTasks() = queueMutex.withLock {
        val orphans = downloadTaskDao.getAllIncomplete()
            .filter { it.status == "queued" || it.status == "running" }
            .groupBy(DownloadTaskEntity::mangaId)
        val now = System.currentTimeMillis()
        orphans.forEach { (mangaId, tasks) ->
            // A `running` row may belong to a worker killed with the process — reset it so the
            // fresh chain picks it up. If a worker was somehow still alive, APPEND_OR_REPLACE
            // supersedes its stale chain and page-level resume makes the redo cheap.
            // M-8: the running→queued resets for one manga commit together.
            database.withTransaction {
                tasks.filter { it.status == "running" }.forEach { runningTask ->
                    downloadTaskDao.upsert(runningTask.copy(status = "queued", updatedAt = now))
                }
            }
            enqueueBatchWorkers(downloadTaskDao.getQueuedByMangaId(mangaId))
        }
    }

    /** Removes finished task rows from the Downloads list without touching downloaded files. */
    suspend fun dismissTasks(taskIds: List<String>) {
        if (taskIds.isEmpty()) return
        downloadTaskDao.deleteByIds(taskIds)
    }

    suspend fun getDownloadedChapterDir(mangaId: String, chapterUrl: String): String? {
        // isChapterDownloaded/getLocalChapterPages accept legacy dirs — the dir
        // lookup must too, or legacy chapters report "downloaded" with no path.
        val title = downloadedMangaDao.get(mangaId)?.title
        return DownloadStorage.resolveExistingChapterDir(downloadsRoot, mangaId, chapterUrl, title)
            .takeIf { it.exists() && File(it, ".completed").exists() }
            ?.absolutePath
    }

    /**
     * Delete ALL downloaded content for a manga: files on disk, task records,
     * and the downloaded_manga metadata row.
     */
    suspend fun deleteDownloadedManga(mangaId: String) {
        val legacyTitle = queueMutex.withLock { downloadedMangaDao.get(mangaId)?.title }
        // Cancel any active work — batch chain plus any per-task retry chains,
        // which live under their own unique names outside the batch queue.
        workScheduler.cancelMangaQueue(mangaId)
        workScheduler.cancelAllForManga(mangaId)
        // U-15: recursive file delete on IO (was on caller's dispatcher, incl. Main).
        withContext(Dispatchers.IO) {
            deleteMangaDirectory(canonicalMangaDir(mangaId))
            legacyTitle?.let { title ->
                DownloadStorage.legacyMangaDir(downloadsRoot, title)?.let(::deleteMangaDirectory)
            }
        }
        // Remove DB records (M-8: the three deletes are one transaction —
        // files are already gone, so the rows must never be left half-deleted
        // pointing at a removed directory).
        queueMutex.withLock {
            database.withTransaction {
                downloadTaskDao.deleteByMangaId(mangaId)
                downloadBatchDao.deleteByMangaId(mangaId)
                downloadedMangaDao.delete(mangaId)
            }
        }
    }

    suspend fun deleteDownloadedChapterDir(mangaId: String, chapterUrl: String) {
        // F-M4-1: title lookup (as getDownloadedChapterDir does) so the
        // title-root legacy copy is enumerated and deleted too —
        // otherwise dual-read resurrects the deleted chapter.
        val title = downloadedMangaDao.get(mangaId)?.title
        deleteChapterDirectory(mangaId, chapterUrl, title)
        refreshDownloadedCount(mangaId)
    }

    private fun deleteChapterDirectory(mangaId: String, chapterUrl: String, title: String? = null) {
        // F-M4-1: delete EVERY existing copy across all naming roots
        // (canonical, plain-under-canonical, plain-under-legacy-plain,
        // plain-under-title), not just the resolved one plus a
        // same-parent sibling — a survivor under another root is
        // resurrected by dual-read on the next read/count. Fail-safe
        // per candidate, matching the existing best-effort deletion:
        // one bad candidate never blocks the others. Candidates are
        // constructed only under known manga roots by DownloadStorage,
        // so no separate descent guard is needed here.
        DownloadStorage.existingChapterDirectories(downloadsRoot, mangaId, chapterUrl, title)
            .forEach { candidate ->
                runCatching { candidate.deleteRecursively() }
                    .onFailure {
                        android.util.Log.w(
                            "DownloadQueueManager",
                            "Chapter directory delete failed (name hash ${candidate.name.hashCode()})"
                        )
                    }
            }
    }

    private fun deleteMangaDirectory(directory: File) {
        if (DownloadStorage.isMangaDirectory(downloadsRoot, directory)) {
            directory.deleteRecursively()
        }
    }

    /** Update the chapter count in the downloaded_manga table after a chapter completes. */
    suspend fun refreshDownloadedCount(mangaId: String) {
        // Title lookup covers legacy dirs so counts don't go stale pre-migration.
        val title = downloadedMangaDao.get(mangaId)?.title
        val count = countDownloadedChapters(mangaId, title)
        downloadedMangaDao.updateChapterCount(mangaId, count)
    }
    // ─── Offline metadata ─────────────────────────────────────────────────────

    /** Downloads the cover and writes metadata.json into the manga folder. */
    suspend fun saveCoverAndMetadata(
        dir: File, metadata: DownloadedMangaEntity
    ) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        // Cover (atomic .part + rename; a poisoned cover self-heals below)
        val coverFile = File(dir, "cover.jpg")
        if (metadata.coverUrl.isNotBlank() && (!coverFile.exists() || !coverFile.hasImageMagic())) {
            if (coverFile.exists()) coverFile.delete()
            suspendRunCatching {
                // NET-11 residual (Slice A2): cover copies honour the same
                // 500 MiB reserve floor as page downloads. Throwing the
                // typed InsufficientStorageException here aborts only the
                // (cosmetic) cover — suspendRunCatching's onFailure below
                // cleans the .part file and metadata.json is still written.
                assertStorageReserve(dir)
                val reqBuilder = Request.Builder().url(metadata.coverUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
                // NET-07: hot-link-protected CDNs check the site origin —
                // send the source's registry baseUrl, header-encoded
                // (non-ASCII Referers throw in OkHttp).
                registry?.descriptorFor(metadata.sourceId)?.baseUrl
                    ?.takeIf { it.isNotBlank() }
                    ?.let { reqBuilder.header("Referer", it.encodeForHeader()) }
                val req = reqBuilder.build()
                val partFile = File(dir, "cover.jpg.part")
                val call = okHttpClient.newCall(req)
                // NET-07: tie the blocking execute() to coroutine cancellation
                // (engine parity) so a cancelled caller stops streaming.
                kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    ?.invokeOnCompletion { cause ->
                        if (cause is kotlinx.coroutines.CancellationException) {
                            runCatching { call.cancel() }
                        }
                    }
                call.execute().use { resp ->
                    check(resp.isSuccessful) { "Cover HTTP ${resp.code}" }
                    val body = resp.body ?: error("Empty cover body")
                    var copied = 0L
                    body.byteStream().use { inp ->
                        partFile.outputStream().use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                copied += n
                                if (copied > MAX_COVER_BYTES) error("Cover exceeds size cap")
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                check(partFile.length() > 0L && partFile.hasImageMagic()) { "Cover is not an image" }
                check(partFile.renameTo(coverFile)) { "Cover rename failed" }
                // Targeted update: re-upserting a stale metadata copy here could revert
                // downloadedChapters if a chapter completed while the cover was downloading.
                downloadedMangaDao.updateCoverPath(metadata.mangaId, coverFile.absolutePath)
            }.onFailure { File(dir, "cover.jpg.part").delete() }
        }
        // metadata.json
        writeMetadataJson(dir, metadata)
    }

    private fun writeMetadataJson(dir: File, metadata: DownloadedMangaEntity) {
        runCatching {
            val genresArr = runCatching { org.json.JSONArray(metadata.genresJson) }.getOrDefault(JSONArray())
            val obj = JSONObject().apply {
                put("mangaId", metadata.mangaId)
                put("slug", metadata.slug)
                put("title", metadata.title)
                put("source", metadata.sourceId)
                put("coverUrl", metadata.coverUrl)
                put("localCoverPath", metadata.localCoverPath ?: "")
                put("status", metadata.statusStr)
                put("type", metadata.typeStr)
                put("genres", genresArr)
                put("description", metadata.description)
                put("totalChapters", metadata.totalChapters)
                put("downloadedAt", metadata.downloadedAt)
                // List downloaded chapter dirs
                val chapters = JSONArray()
                dir.listFiles()
                    ?.filter { it.isDirectory && File(it, ".completed").exists() }
                    ?.sortedBy { it.name }
                    ?.forEach { chDir -> chapters.put(chDir.name) }
                put("downloadedChapters", chapters)
            }
            File(dir, "metadata.json").writeText(obj.toString(2))
            // DB-07 (Slice A2): stamp the downloading account into the sidecar
            // just written (temp+rename enrichment in DownloadStorage; a
            // missing session (tests) or unparseable sidecar simply leaves
            // the directory unstamped, which readers treat as unknown).
            stampCurrentOwnerUid(dir)
        }
    }

    /**
     * DB-07: stamp [dir]'s existing metadata.json with the current account's
     * uid (any session, incl. anonymous — the stamp names WHO downloaded
     * into this directory, whoever they are). Returns false when no session
     * is wired or the sidecar cannot be enriched. Shared by the download
     * path ([writeMetadataJson]) and, via the import ViewModel facade, the
     * import metadata writer.
     */
    fun stampCurrentOwnerUid(dir: File): Boolean {
        val uid = sessionManager?.currentUserId()?.takeIf { it.isNotBlank() } ?: return false
        return DownloadStorage.stampOwnerUid(dir, uid)
    }

    fun getMangaDirPath(mangaId: String, title: String? = null): String =
        mangaDir(mangaId, title).absolutePath

    /**
     * DB-09 facade: EVERY existing manga root for [mangaId] (canonical hashed,
     * plain legacy, and title-based legacy when [title] is known), via
     * [DownloadStorage.existingMangaDirectories]. Presentation enumerates
     * chapter listings over this union instead of one resolved root, so a
     * generation that has not migrated yet stays visible. Keeps presentation
     * off DownloadStorage internals (import census).
     */
    fun getMangaDirPaths(mangaId: String, title: String? = null): List<String> =
        DownloadStorage.existingMangaDirectories(downloadsRoot, mangaId, title)
            .map { it.absolutePath }

    // ─── DB helpers ────────────────────────────────────────────────────────

    /**
     * DB-08 residual (Slice A2): the public upsert (sole caller: import)
     * routes through the targeted lanes instead of whole-entity REPLACE —
     * insert-if-absent for a new row, descriptive-only [updateMetadata] for
     * an existing one, so a stale snapshot can never revert the counter
     * lane (downloadedChapters/downloadedAt) or the cover lane
     * (localCoverPath). Fresh-row inserts keep the entity's own counters
     * (the import path's real .completed count).
     */
    suspend fun upsertDownloadedManga(entity: DownloadedMangaEntity) {
        val existing = downloadedMangaDao.get(entity.mangaId)
        if (existing == null) {
            downloadedMangaDao.insertIfAbsent(entity)
            return
        }
        val updated = downloadedMangaDao.updateMetadata(
            mangaId = entity.mangaId,
            slug = entity.slug,
            title = entity.title,
            coverUrl = entity.coverUrl,
            sourceId = entity.sourceId,
            totalChapters = entity.totalChapters,
            genresJson = entity.genresJson,
            statusStr = entity.statusStr,
            typeStr = entity.typeStr,
            description = entity.description,
            lastUpdatedAt = entity.lastUpdatedAt
        )
        if (updated == 0) {
            downloadedMangaDao.upsert(
                entity.copy(
                    downloadedChapters = existing.downloadedChapters,
                    downloadedAt = existing.downloadedAt,
                    localCoverPath = existing.localCoverPath
                )
            )
        }
    }

    /** Local/imported manga metadata for history + titles (null when unknown). */
    suspend fun getDownloadedManga(mangaId: String): DownloadedMangaEntity? =
        downloadedMangaDao.get(mangaId)

    /**
     * DB-11 (Slice A2) detail-cache seam: the `manga_cache.cachedAt` stamp
     * for [mangaId], or null when no detail was ever cached. The detail
     * ViewModel reads it BEFORE the network fetch and again through
     * [mangaCacheFallbackAgeDays] after: an unchanged stamp after a
     * successful load means the repository served its cache fallback (a
     * fresh fetch re-inserts with a new stamp), so staleness can surface in
     * the UI without touching the domain model or repository interface.
     * Presentation reaches this through this manager (already imported)
     * instead of the cache DAO directly — import census.
     */
    suspend fun mangaCacheCachedAt(mangaId: String): Long? =
        database.mangaCacheDao().get(mangaId)?.cachedAt

    /**
     * DB-11: whole-day age of the cached detail for [mangaId] IFF it is
     * still the same row the caller stamped with [cachedAtBefore] (i.e. the
     * network fetch failed and the cache fallback was served); null when a
     * fresh fetch replaced the row or no row exists. Age arithmetic is the
     * shared pure seam in Repositories.kt (`cacheFallbackAgeDays`).
     */
    suspend fun mangaCacheFallbackAgeDays(mangaId: String, cachedAtBefore: Long?): Long? {
        if (cachedAtBefore == null) return null
        val cachedAtAfter = database.mangaCacheDao().get(mangaId)?.cachedAt
        return cacheFallbackAgeDays(cachedAtBefore, cachedAtAfter, System.currentTimeMillis())
    }

    /**
     * Scan the downloads directory for manga folders that have a metadata.json
     * but no corresponding row in the downloaded_manga table, and insert them.
     * This is a safety net for: imported manga, crash recovery, and DB migrations.
     */
    suspend fun syncFileSystemWithDatabase() = withContext(Dispatchers.IO) {
        if (!downloadsRoot.exists()) return@withContext
        val existingIds = downloadedMangaDao.getAll().map { it.mangaId }.toMutableSet()
        // Pending-delete guard: directories the account-switch
        // coordinator captured pre-wipe and has not yet confirmed
        // deleted are previous-account leftovers awaiting the boot
        // sweeper — never resurrect rows for them this session.
        // Skip WITHOUT deleting: deletion stays with the boot lane
        // (DownloadOrphanSweeper), which re-reads task statuses fresh
        // immediately before deleting; this scan runs at arbitrary
        // times on the LocalStorage path, when workers may be active,
        // and doubling it as a deleter would duplicate that guard on
        // a weaker snapshot. Pending entries therefore remain for the
        // next process start, which consumes them even beside an
        // empty downloaded_manga table.
        val pendingEntries = DownloadStorage.readPendingDeletes(pendingDeleteStoreFile(), downloadsRoot)

        downloadsRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            if (DownloadStorage.isPendingDelete(dir.name, pendingEntries)) return@forEach
            val metadataFile = File(dir, "metadata.json")
            if (!metadataFile.exists()) return@forEach
            try {
                // F-L1: metadata.json is local/imported content — bound
                // the read (length pre-check + capped stream via the
                // shared E helper readCappedBackupText) so a planted
                // oversized file cannot OOM the scan; the catch below
                // skips it as malformed.
                if (metadataFile.length() > MAX_METADATA_BYTES) return@forEach
                val json = org.json.JSONObject(
                    metadataFile.inputStream().use { readCappedBackupText(it, MAX_METADATA_BYTES) }
                )
                // Support both imported format ("id") and downloaded format ("mangaId")
                val mangaId = json.optString("mangaId", "")
                    .ifBlank { json.optString("id", dir.name) }
                if (mangaId.isBlank() || mangaId in existingIds) return@forEach

                // Count completed chapter dirs
                val completedCount = dir.listFiles()
                    ?.count { it.isDirectory && File(it, ".completed").exists() } ?: 0

                val coverFile = File(dir, "cover.jpg")
                val entity = DownloadedMangaEntity(
                    mangaId = mangaId,
                    slug = json.optString("slug", mangaId),
                    title = json.optString("title", dir.name),
                    coverUrl = json.optString("coverUrl", ""),
                    localCoverPath = coverFile.absolutePath.takeIf { coverFile.exists() },
                    sourceId = json.optString("source",
                        json.optString("sourceId", "unknown")),
                    totalChapters = json.optInt("totalChapters", completedCount)
                        .coerceAtLeast(completedCount),
                    downloadedChapters = completedCount,
                    genresJson = json.optJSONArray("genres")?.toString() ?: "[]",
                    statusStr = json.optString("status", "UNKNOWN"),
                    typeStr = json.optString("type", "MANGA"),
                    description = json.optString("description", ""),
                    downloadedAt = json.optLong("downloadedAt",
                        json.optLong("importedAt", System.currentTimeMillis()))
                )
                // DB-08 scan path: insert-only-if-absent — a row that appeared
                // after the start-of-scan snapshot must never be REPLACE-clobbered
                // by stale scan data.
                downloadedMangaDao.insertIfAbsent(entity)
                existingIds.add(mangaId) // avoid duplicates in same scan
            } catch (_: Exception) { /* skip malformed metadata */ }
        } // forEach dir
    }

    companion object {
        /** Presentation facade for the import path's image-magic check (U-36 census: screens depend on this manager, not on DownloadStorage internals). */
        fun hasImageMagic(file: File): Boolean = file.hasImageMagic()

        /**
         * NET-11 (Slice A2) floor probe seam: available bytes on [File]'s
         * volume. Production default is [availableBytesOnVolume] (StatFs →
         * usableSpace); tests pin it to force the below-floor branch without
         * a device (mirrors ChapterDownloadEngine.availableBytesProvider).
         * Internal var, never set in production paths.
         */
        internal var availableBytesProbe: (File) -> Long = { file -> availableBytesOnVolume(file) }

        /**
         * NET-11 presentation facade for the import path (census: the screen
         * already depends on this manager, not on the download engine):
         * true when [file]'s volume is at/above the engine's 500 MiB reserve
         * floor ([ChapterDownloadEngine.MIN_FREE_BYTES]). [file] must exist.
         */
        fun hasFreeSpaceReserve(file: File): Boolean =
            availableBytesProbe(file) >= ChapterDownloadEngine.MIN_FREE_BYTES

        /**
         * NET-11: throws [InsufficientStorageException] (the existing stable
         * `insufficient_storage` token) when [file]'s volume is below the
         * reserve floor. Used by the cover copy here and by the import
         * copyBounded entry (presentation facade for census reasons).
         */
        fun assertStorageReserve(file: File) {
            if (!hasFreeSpaceReserve(file)) throw InsufficientStorageException()
        }

        /** Terminal download_batches rows are kept 7 days for debugging, then GC'd. */
        const val BATCH_GC_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        /** Covers are small — a larger body is a misbehaving endpoint, not art. */
        const val MAX_COVER_BYTES = 5L * 1024L * 1024L

        /** metadata.json is a few KB in practice — 1 MiB is generous headroom. */
        const val MAX_METADATA_BYTES = 1L * 1024L * 1024L
    }
}