package com.exapps.mangaworld.core.data

import android.content.ContentResolver
import android.provider.OpenableColumns
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.room.withTransaction
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReaderAnnotationDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.exapps.mangaworld.core.firebase.FirebaseSyncMerge
import com.exapps.mangaworld.core.source.plugins.CappedBytes
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingProgressEntity
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import com.exapps.mangaworld.domain.model.HomeShelf
import com.exapps.mangaworld.domain.model.ReaderImageFilter
import com.exapps.mangaworld.domain.model.ReaderFitMode
import com.exapps.mangaworld.domain.model.ReaderMode
import com.exapps.mangaworld.domain.model.ReaderSettings
import com.exapps.mangaworld.domain.model.MangaCollection
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local backup export/import (schema v4).
 *
 * Downloads are intentionally excluded, by value and by reference
 * (B-M5, chief-arbitrated product decision): neither download tasks,
 * batches nor downloaded-manga rows/files are exported, and import never
 * reads download sections — a backup cannot resurrect, delete or requeue
 * download state. Downloaded pages are re-downloadable from their
 * sources; only download-adjacent *settings* (wifi-only, auto-download,
 * auto-cleanup) ride along. Plugin payloads keep the separate
 * backup-by-reference rule (BK-4): `{id, version, origin}` refs only,
 * never payload bytes, unchanged by the downloads exclusion.
 */
@Singleton
class LocalBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MangaDatabase,
    private val favoriteDao: FavoriteDao,
    private val historyDao: ReadingHistoryDao,
    private val readChapterDao: ReadChapterDao,
    private val progressDao: ReadingProgressDao,
    private val annotationDao: ReaderAnnotationDao,
    private val readingStatsStore: ReadingStatsStore,
    private val collectionManager: CollectionManager,
    private val bookmarkManager: BookmarkManager,
    private val settingsRepository: SettingsRepository,
    private val pluginIndex: com.exapps.mangaworld.core.source.plugins.PluginIndexStore,
    private val pluginSyncScheduler: com.exapps.mangaworld.core.source.sync.PluginSyncScheduler,
    // M-1 (Round-2): download-row presence for hasLocalLibraryData, and the
    // locked PluginStore for restore-put (P handoff) — no direct index writes.
    private val downloadTaskDao: com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao,
    private val pluginStore: com.exapps.mangaworld.core.source.plugins.PluginStore,
    // U-11: current sync tombstones so a restore cannot resurrect deletions.
    // Nullable-defaulted to keep direct test construction (JVM) compiling.
    private val prefs: AppPreferences? = null
) {
    /** Outcome of a backup import — callers must surface non-success to the user. */
    sealed interface ImportResult {
        data class Success(
            val favorites: Int = 0,
            val history: Int = 0,
            val readChapters: Int = 0,
            val collections: Int = 0,
            val bookmarks: Int = 0,
            /** Plugin refs re-registered as AVAILABLE (payloads re-sync, never restored). */
            val plugins: Int = 0,
            /**
             * DB-12: rows dropped during import — malformed rows that failed
             * parsing (plus rows beyond the per-array caps), NOT rows
             * intentionally suppressed by sync tombstones. Partial success
             * must be visible to the caller ("restored N, skipped M"),
             * never reported as a clean success.
             */
            val skipped: Int = 0
        ) : ImportResult
        object Corrupt : ImportResult
        object TooLarge : ImportResult
        object NewerSchema : ImportResult
        object Empty : ImportResult
    }

    /**
     * U-09: true when any local library data exists (favorites/reading list,
     * history, read marks, progress, annotations, download rows, collections, bookmarks, or
     * non-zero reading stats). Read failures conservatively return true so a
     * caller snapshots/confirms rather than wiping blind; cancellation still
     * propagates (the helper rethrows CancellationException).
     */
    suspend fun hasLocalLibraryData(): Boolean =
        suspendRunCatching {
            if (favoriteDao.getAllLibraryEntries().isNotEmpty()) return@suspendRunCatching true
            if (historyDao.getAll().isNotEmpty()) return@suspendRunCatching true
            if (readChapterDao.getAll().isNotEmpty()) return@suspendRunCatching true
            if (progressDao.getAll().isNotEmpty()) return@suspendRunCatching true
            if (annotationDao.getAll().isNotEmpty()) return@suspendRunCatching true
            // M-1b (B-M4): downloads-only data still snapshots/confirms.
            if (downloadTaskDao.hasDownloadData()) return@suspendRunCatching true
            if (collectionManager.snapshot().isNotEmpty()) return@suspendRunCatching true
            if (bookmarkManager.snapshot().isNotEmpty()) return@suspendRunCatching true
            val stats = readingStatsStore.snapshot()
            if (stats.optLong("totalReadingTimeMs", 0L) != 0L) return@suspendRunCatching true
            if (stats.optInt("totalMangaRead", 0) != 0) return@suspendRunCatching true
            if (stats.optString("dailyPages", "{}") != "{}") return@suspendRunCatching true
            if (stats.optString("dailyTimeMs", "{}") != "{}") return@suspendRunCatching true
            false
        }.getOrElse { true }

    /** U-09: directory holding pre-wipe account-switch snapshots (metadata only). */
    fun snapshotDir(): File = File(context.filesDir, SNAPSHOT_DIR_NAME)

    /**
     * U-09: timestamped pre-wipe snapshot for a named→named account switch.
     * Reuses the same metadata JSON as [exportTo] (favorites/history/read
     * marks/progress/annotations/collections/bookmarks/settings/stats/plugin
     * refs — no images/media), so storage cost is bounded by library size,
     * not downloaded pages. Returns the written file, or null on failure
     * (caller must then abort the wipe without advancing the last-UID flag).
     *
     * Retention: prunes files older than 7 days by the epoch embedded in the
     * filename and caps the directory at [MAX_ACCOUNT_SWITCH_SNAPSHOTS].
     */
    suspend fun exportAccountSwitchSnapshot(now: Long = System.currentTimeMillis()): File? =
        exportSnapshotTo(snapshotDir(), "account_switch", SNAPSHOT_RETENTION_MS, MAX_ACCOUNT_SWITCH_SNAPSHOTS, now)

    /** Directory holding pre-restore safety snapshots (SYNC-15, U2). */
    fun restoreSnapshotDir(): File = File(context.filesDir, RESTORE_SNAPSHOT_DIR_NAME)

    /**
     * SYNC-15/U2: dedicated pre-restore snapshot with its own retention
     * budget (last [MAX_RESTORE_SNAPSHOTS] within 30 days, `restore_` prefix
     * in its own directory) so restore snapshots never evict account-switch
     * snapshots or vice versa. Same metadata JSON as [exportTo].
     */
    suspend fun exportRestoreSnapshot(now: Long = System.currentTimeMillis()): File? =
        exportSnapshotTo(restoreSnapshotDir(), "restore", RESTORE_SNAPSHOT_RETENTION_MS, MAX_RESTORE_SNAPSHOTS, now)

    private suspend fun exportSnapshotTo(
        dir: File, prefix: String, retentionMs: Long, cap: Int, now: Long
    ): File? {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            runCatching { Log.w(TAG, "Snapshot dir unavailable: ${dir.path}") }
            return null
        }
        val text = buildExportJson().toString(2)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(now))
        val target = File(dir, "${prefix}_${stamp}_$now.json")
        val tmp = File(dir, "${prefix}_$now.tmp")
        fun tryWrite(): File? {
            return try {
                tmp.writeText(text)
                if (!tmp.renameTo(target)) {
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.delete()
                        runCatching { Log.w(TAG, "Account-switch snapshot rename failed: ${target.name}") }
                        return null
                    }
                }
                pruneSnapshots(dir, prefix, retentionMs, cap, now)
                target
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "Account-switch snapshot failed: ${e.message}") }
                runCatching { tmp.delete() }
                null
            }
        }
        return tryWrite()
    }

    private fun pruneSnapshots(dir: File, prefix: String, retentionMs: Long, cap: Int, now: Long) {
        val cutoff = now - retentionMs
        val files = (dir.listFiles() ?: return)
            .filter { it.name.startsWith("${prefix}_") && it.name.endsWith(".json") }
            .mapNotNull { f -> f.name.removeSuffix(".json").substringAfterLast("_").toLongOrNull()?.let { it to f } }
            .sortedByDescending { it.first }
        val keep = mutableListOf<File>()
        for ((epoch, file) in files) {
            if (epoch < cutoff) {
                file.delete()
            } else if (keep.size < cap) {
                keep.add(file)
            } else {
                file.delete()
            }
        }
    }

    private suspend fun buildExportJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("exportedAt", System.currentTimeMillis())
        put("favorites", JSONArray(favoriteDao.getAllLibraryEntries().map { it.toJson() }))
        put("history", JSONArray(historyDao.getAll().map { it.toJson() }))
        put("readChapters", JSONArray(readChapterDao.getAll().map { it.toJson() }))
        put("progress", JSONArray(progressDao.getAll().map { it.toJson() }))
        put("annotations", JSONArray(annotationDao.getAll().map { it.toJson() }))
        // BK-1: user-curated collections + bookmarks used to be lost on
        // every device migration — they now ride along in the backup.
        put("collections", JSONArray(collectionManager.snapshot().map { it.toJson() }))
        put("bookmarks", JSONArray(bookmarkManager.snapshot().map { (mangaId, items) ->
            JSONObject().put("mangaId", mangaId)
                .put("items", JSONArray(items.map { it.toJson() }))
        }))
        // Persist the RAW stored source set. getAppSettings() is a pure
        // passthrough since the 10.0.0 cutover removed its former
        // Remote-Config filter, so this copy is belt-and-braces: a backup
        // round-trip must never rewrite the user's stored set.
        put(
            "appSettings",
            settingsRepository.getAppSettings().first()
                .copy(enabledSources = settingsRepository.getStoredEnabledSources())
                .toJson()
        )
        put("readerSettings", settingsRepository.getReaderSettings().first().toJson())
        // Additive (schema v4 unchanged): the one-time reading-direction
        // seen-set is device-local prompt state, never synced — the local
        // backup is its only ride to a new device.
        suspendRunCatching {
            put(
                "modeSuggestedSources",
                JSONArray(settingsRepository.getModeSuggestedSources().first().toList())
            )
        }.onFailure { Log.w(TAG, "Mode-suggested sources export skipped: ${it.message}") }
        suspendRunCatching { put("readingStats", readingStatsStore.snapshot()) }
            .onFailure { Log.w(TAG, "Stats export skipped: ${it.message}") }
        // BK-4 (plan §11A): backups store plugin REFERENCES ({id, version,
        // origin}), never payloads. Restore re-syncs verified payloads from
        // distribution instead of resurrecting stale or revoked bytes.
        suspendRunCatching {
            put(
                "pluginRefs",
                JSONArray(
                    pluginIndex.getAll()
                        .filter { it.activeVersion != null }
                        // Revoked/quarantined/invalid installs must not
                        // resurrect through restore (F-review): the sync
                        // engine re-derives those states from live policy.
                        .filter {
                            it.status != com.exapps.mangaworld.core.source.plugins.PluginStatus.REVOKED &&
                                it.status != com.exapps.mangaworld.core.source.plugins.PluginStatus.QUARANTINED &&
                                it.status != com.exapps.mangaworld.core.source.plugins.PluginStatus.INVALID
                        }
                        .map { pluginRefToJson(it) }
                )
            )
        }.onFailure { Log.w(TAG, "Plugin refs export skipped: ${it.message}") }
    }

    /**
     * Returns false when nothing was written (null output stream) — callers
     * must report failure instead of success.
     *
     * BK-3: the document is staged to a temp file first and only then streamed
     * to [uri] (whose open truncates it).
     *
     * DB-06: a NON-EMPTY existing target is refused BEFORE the output
     * stream is opened (opening would truncate the user's file), using the
     * same provider-SIZE pre-query as the import path. Slice A2 residual:
     * an UNKNOWN size (-1/absent — common for cloud SAF providers) is
     * treated as non-empty and refused too, UNLESS [createdByPicker] is
     * true (the Uri came from this call's own CreateDocument result, a
     * fresh placeholder whose partial the user can simply discard). On any
     * failure the target is left in place — never deleted.
     */
    suspend fun exportTo(uri: Uri, createdByPicker: Boolean = false): Boolean {
        val existingSize = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L
        }.getOrDefault(-1L)
        if (shouldRefuseBackupExport(existingSize, createdByPicker)) {
            runCatching { Log.w(TAG, "Backup export refused: existingSize=$existingSize createdByPicker=$createdByPicker") }
            return false
        }
        val root = buildExportJson()
        val text = root.toString(2)
        val tmp = runCatching {
            java.io.File.createTempFile("mangaworld-backup", ".json", context.cacheDir)
                .apply { writeText(text); deleteOnExit() }
        }.getOrNull() ?: return false
        try {
            // Stream the staged temp file (not the in-memory text): the
            // bytes on disk are exactly the bytes that were staged.
            val out = context.contentResolver.openOutputStream(uri) ?: return false
            tmp.inputStream().use { input ->
                out.use { output -> input.copyTo(output) }
            }
            return true
        } catch (e: Exception) {
            // DB-06: never delete the target — see the KDoc above.
            Log.w(TAG, "Backup export failed — target left in place: ${e.message}")
            return false
        } finally {
            tmp.delete()
        }
    }

    suspend fun importFrom(uri: Uri): ImportResult {
        // Size gate before any read: a user-picked multi-hundred-MB file must
        // not OOM the process. The provider-reported SIZE is only a fast
        // path — cloud SAF providers commonly report no SIZE (-1/absent),
        // which must not let an unbounded read through (M-2a/E-3).
        val size = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L
        }.getOrDefault(-1L)
        if (size > MAX_BACKUP_BYTES) {
            runCatching { Log.w(TAG, "Backup too large ($size bytes) — aborting import") }
            return ImportResult.TooLarge
        }
        // Streaming capped read (CappedBytes): throws the moment the bytes
        // actually read pass MAX_BACKUP_BYTES, whatever SIZE claimed.
        val input = context.contentResolver.openInputStream(uri) ?: return ImportResult.Empty
        val json = try {
            input.use { readCappedBackupText(it, MAX_BACKUP_BYTES) }
        } catch (e: CappedBytes.TooLarge) {
            runCatching { Log.w(TAG, "Backup exceeds $MAX_BACKUP_BYTES bytes — aborting import") }
            return ImportResult.TooLarge
        }
        if (json.isBlank()) return ImportResult.Empty
        val root = runCatching { JSONObject(json) }.getOrElse {
            runCatching { Log.w(TAG, "Backup is not valid JSON — aborting import") }
            return ImportResult.Corrupt
        }
        val backupVersion = root.optInt("schemaVersion", 1)
        if (backupVersion > SCHEMA_VERSION) {
            runCatching { Log.w(TAG, "Backup schema v$backupVersion is newer than supported v$SCHEMA_VERSION — aborting import") }
            return ImportResult.NewerSchema
        }

        // One atomic unit: a crash mid-import must never leave a half-restored library.
        // Rows merge newest-wins so an old backup cannot clobber fresher local state.
        // Array caps bound a hostile 500k-row array to one bounded transaction.
        // U-11: rows the sync tombstones say are deleted are skipped on the way
        // in (restore ≠ resurrect) and swept out afterwards (rows that were
        // already local but deleted elsewhere). Predicates mirror
        // FirebaseSyncManager.isTombstoned/isAnnotationTombstoned.
        val restoreTombstones = prefs?.getSyncTombstones()?.let { newestTombstoneMap(it) } ?: emptyMap()
        var favCount = 0
        var histCount = 0
        var readCount = 0
        // DB-12: malformed rows (parse failures) and rows beyond the
        // per-array caps are DROPPED but counted, so a partial restore is
        // reported as such instead of a clean success. Tombstone-suppressed
        // rows are intentional deletions, not drops — never counted here.
        var skippedCount = 0
        database.withTransaction {
            root.optJSONArray("favorites")?.let { arr ->
                if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
                arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                    val entity = runCatching { row.toFavoriteEntity() }.getOrNull()
                    if (entity == null) {
                        skippedCount++
                    } else if (!isTombstoned("favorites", entity.mangaId, entity.addedAt, restoreTombstones)) {
                        mergeFavorite(entity); favCount++
                    }
                }
            }
            root.optJSONArray("history")?.let { arr ->
                if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
                arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                    val entity = runCatching { row.toHistoryEntity() }.getOrNull()
                    if (entity == null) {
                        skippedCount++
                    } else if (!isTombstoned("readingHistory", entity.mangaId, entity.lastReadAt, restoreTombstones)) {
                        mergeHistory(entity); histCount++
                    }
                }
            }
            // markRead uses OnConflictStrategy.IGNORE — a natural union of read chapters.
            root.optJSONArray("readChapters")?.let { arr ->
                if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
                arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                    val entity = runCatching { row.toReadChapterEntity() }.getOrNull()
                    if (entity == null) {
                        skippedCount++
                    } else {
                        val docId = FirebaseSyncMerge.readMarkDocIdMilli(entity.mangaId, entity.chapterNumberMilli)
                        if (!isTombstoned("readMarks", docId, entity.readAt, restoreTombstones)) {
                            readChapterDao.markRead(entity); readCount++
                        }
                    }
                }
            }
            root.optJSONArray("progress")?.let { arr ->
                if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
                arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                    val entity = runCatching { row.toProgressEntity() }.getOrNull()
                    if (entity == null) skippedCount++ else mergeProgress(entity)
                }
            }
            root.optJSONArray("annotations")?.let { arr ->
                if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
                arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                    val entity = runCatching { row.toAnnotationEntity() }.getOrNull()
                    if (entity == null) {
                        skippedCount++
                    } else if (!isAnnotationTombstoned(entity, restoreTombstones)) {
                        mergeAnnotation(entity)
                    }
                }
            }
        }
        if (restoreTombstones.isNotEmpty()) {
            database.withTransaction { applyRestoreTombstones(restoreTombstones) }
        }

        // BK-1: collections + bookmarks merge newest-wins / id-union outside
        // the Room transaction (they live in DataStore/SharedPreferences).
        var collectionCount = 0
        root.optJSONArray("collections")?.let { arr ->
            if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
            val parsed = mutableListOf<MangaCollection>()
            arr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                val collection = runCatching { row.toMangaCollection() }.getOrNull()
                if (collection == null) skippedCount++ else parsed.add(collection)
            }
            if (parsed.isNotEmpty()) {
                suspendRunCatching { collectionManager.restoreCollections(parsed) }
                    .onSuccess { collectionCount = parsed.size }
                    .onFailure { runCatching { Log.w(TAG, "Collections restore skipped: ${it.message}") } }
            }
        }
        var bookmarkCount = 0
        root.optJSONArray("bookmarks")?.let { arr ->
            if (arr.length() > MAX_ROWS_PER_ARRAY) skippedCount += arr.length() - MAX_ROWS_PER_ARRAY
            val parsed = mutableMapOf<String, List<Bookmark>>()
            arr.forEachObjects(MAX_ROWS_PER_ARRAY) { entry ->
                val mangaId = entry.optString("mangaId").take(MAX_ID_LENGTH)
                if (mangaId.isBlank()) {
                    skippedCount++
                    return@forEachObjects
                }
                val items = mutableListOf<Bookmark>()
                entry.optJSONArray("items")?.let { itemsArr ->
                    if (itemsArr.length() > MAX_ROWS_PER_ARRAY) {
                        skippedCount += itemsArr.length() - MAX_ROWS_PER_ARRAY
                    }
                    itemsArr.forEachObjects(MAX_ROWS_PER_ARRAY) { row ->
                        val bookmark = runCatching { row.toBookmark(mangaId) }.getOrNull()
                        if (bookmark == null) skippedCount++ else items.add(bookmark)
                    }
                }
                if (items.isNotEmpty()) parsed[mangaId] = items
            }
            if (parsed.isNotEmpty()) {
                runCatching { bookmarkManager.restoreBookmarks(parsed) }
                    .onSuccess { bookmarkCount = parsed.values.sumOf { it.size } }
                    .onFailure { runCatching { Log.w(TAG, "Bookmarks restore skipped: ${it.message}") } }
            }
        }

        root.optJSONObject("appSettings")?.let { obj ->
            val parsed = obj.toAppSettings()
            // BK-2: a backup without enabledSources must not disable everything.
            // M-2b (Round-3 C L-1): the device-local security trio —
            // biometric lock, secure reader, library public — is NEVER
            // written by import at all (applyAppSettings holds no trio
            // assignments), so a crafted backup cannot weaken this
            // device, a concurrent toggle cannot be clobbered by a
            // snapshot write-back, and an unreadable store cannot have
            // its fail-open defaults cemented by the import.
            val withSources = parsed
                .copy(
                    enabledSources = obj.effectiveEnabledSources(settingsRepository.getStoredEnabledSources())
                )
            applyAppSettings(withSources)
        }
        root.optJSONObject("readerSettings")?.toReaderSettings()?.let { applyReaderSettings(it) }
        // Additive (schema v4 unchanged): restore the reading-direction
        // seen-set from the local backup (its only ride; never synced). Old
        // backups without the key parse empty — wholesale replace, mirroring
        // the appSettings defaults applied above.
        suspendRunCatching {
            val seen = root.optJSONArray("modeSuggestedSources")?.toStringSet() ?: emptySet()
            settingsRepository.setModeSuggestedSources(seen)
        }.onFailure { runCatching { Log.w(TAG, "Mode-suggested sources restore skipped: ${it.message}") } }
        root.optJSONObject("readingStats")?.let { stats ->
            suspendRunCatching { readingStatsStore.restore(stats) }
                .onFailure { runCatching { Log.w(TAG, "Stats restore skipped: ${it.message}") } }
        }
        // BK-4: plugin refs restore as AVAILABLE records with no bytes — the sync
        // engine reconciles them (downloads verified payloads) instead of the
        // backup resurrecting payloads. Existing local records always win; a ref
        // never clobbers or downgrades local state.
        var pluginCount = 0
        root.optJSONArray("pluginRefs")?.let { arr ->
            val total = minOf(arr.length(), MAX_PLUGIN_REFS)
            if (arr.length() > MAX_PLUGIN_REFS) skippedCount += arr.length() - MAX_PLUGIN_REFS
            for (i in 0 until total) {
                val ref = runCatching { arr.getJSONObject(i).toPluginRef() }.getOrNull()
                if (ref == null) {
                    skippedCount++
                    continue
                }
                suspendRunCatching {
                    // P handoff (H-1): create-if-absent inside
                    // PluginStore.mutateRecord's payloadLock, so the
                    // check and the put are atomic against concurrent
                    // sync writers — never a direct index put here.
                    // Existing local records always win (semantics
                    // unchanged).
                    var created = false
                    pluginStore.mutateRecord(ref.id) { current ->
                        if (current == null) {
                            created = true
                            com.exapps.mangaworld.core.source.plugins.PluginIndexRecord(
                                id = ref.id,
                                activeVersion = null,
                                previousVersion = null,
                                origin = ref.origin,
                                status = com.exapps.mangaworld.core.source.plugins.PluginStatus.AVAILABLE,
                                manifestJson = null
                            )
                        } else {
                            null
                        }
                    }
                    if (created) pluginCount++
                }.onFailure {
                    skippedCount++
                    runCatching { Log.w(TAG, "Plugin ref restore skipped: ${it.message}") }
                }
            }
        }
        // D12: restored refs are payload-less AVAILABLE markers — nudge the
        // sync lane so re-discovery does not wait for the next boot window.
        if (pluginCount > 0) {
            suspendRunCatching { pluginSyncScheduler.requestNow() }
        }
        return ImportResult.Success(
            favorites = favCount,
            history = histCount,
            readChapters = readCount,
            collections = collectionCount,
            bookmarks = bookmarkCount,
            plugins = pluginCount,
            skipped = skippedCount
        )
    }

    private suspend fun mergeFavorite(backup: FavoriteEntity) {
        val existing = favoriteDao.getById(backup.mangaId)
        if (existing == null || backup.addedAt >= existing.addedAt) favoriteDao.insert(backup)
    }

    private suspend fun mergeHistory(backup: ReadingHistoryEntity) {
        val existing = historyDao.getByMangaId(backup.mangaId)
        if (existing == null || backup.lastReadAt >= existing.lastReadAt) historyDao.insertOrUpdate(backup)
    }

    private suspend fun mergeProgress(backup: ReadingProgressEntity) {
        val existing = progressDao.get(backup.mangaId, backup.chapterNumberMilli)
        if (existing == null || backup.updatedAt >= existing.updatedAt) progressDao.save(backup)
    }

    private suspend fun mergeAnnotation(backup: ReaderAnnotationEntity) {
        val existing = annotationDao.get(backup.mangaId, backup.chapterUrl, backup.pageIndex)
        if (existing == null || backup.updatedAt >= existing.updatedAt) annotationDao.upsert(backup)
    }

    // ─── U-11 tombstone predicates (delegate to FirebaseSyncMerge) ─────────
    private fun newestTombstoneMap(tombstones: List<SyncTombstone>): Map<String, SyncTombstone> =
        FirebaseSyncMerge.newestTombstones(tombstones)

    private fun isTombstoned(
        collection: String,
        documentId: String,
        updatedAt: Long,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = FirebaseSyncMerge.isTombstoned(collection, documentId, updatedAt, tombstones)

    private fun isAnnotationTombstoned(
        entity: ReaderAnnotationEntity,
        tombstones: Map<String, SyncTombstone>
    ): Boolean = FirebaseSyncMerge.isAnnotationTombstoned(entity, tombstones)

    /** Post-import sweep: drop rows the tombstones say are deleted. */
    private suspend fun applyRestoreTombstones(tombstones: Map<String, SyncTombstone>) {
        tombstones.values.forEach { tombstone ->
            when (tombstone.collection) {
                "favorites" -> favoriteDao.deleteIfOlder(tombstone.documentId, tombstone.deletedAt)
                "readingHistory" -> historyDao.deleteIfOlder(tombstone.documentId, tombstone.deletedAt)
                "readerAnnotations" -> {
                    val all = annotationDao.getAll()
                    all.find {
                        (FirebaseSyncMerge.annotationDocId(it) == tombstone.documentId ||
                            FirebaseSyncMerge.legacyAnnotationDocId(it) == tombstone.documentId) &&
                            it.updatedAt <= tombstone.deletedAt
                    }?.let { annotationDao.deleteIfOlder(it.mangaId, it.chapterUrl, it.pageIndex, tombstone.deletedAt) }
                }
                "readMarks" -> {
                    val (mangaId, chapter) = FirebaseSyncMerge.parseReadMarkDocId(tombstone.documentId)
                        ?: return@forEach
                    val milli = ChapterNumberMilli.fromFloat(chapter) ?: return@forEach
                    readChapterDao.getAll().find {
                        it.mangaId == mangaId && it.chapterNumberMilli == milli && it.readAt <= tombstone.deletedAt
                    }?.let { readChapterDao.markUnread(mangaId, milli) }
                }
            }
        }
    }

    private suspend fun applyAppSettings(settings: AppSettings) {
        settingsRepository.updateTheme(settings.theme)
        settingsRepository.setDownloadOnWifiOnly(settings.downloadOnWifiOnly)
        settingsRepository.setAutoDownloadNewChapters(settings.autoDownloadNewChapters)
        settingsRepository.setNotificationsEnabled(settings.enableNotifications)
        settingsRepository.setEnabledSources(settings.enabledSources)
        settingsRepository.setDynamicColors(settings.useDynamicColors)
        // Theme customisation (backup-additive; also roams via sync): an old
        // backup parses these to their defaults, so importing one resets
        // the preset to dark_core — mirrors the shelf-order semantics.
        settingsRepository.setThemePreset(settings.themePresetId)
        settingsRepository.setCustomAccent(settings.customAccentArgb)
        settingsRepository.setThemeShape(settings.themeShape)
        settingsRepository.setThemeDensity(settings.themeDensity)
        // C L-1: intentionally NO setBiometricLock / setSecureReader /
        // setShowLibraryPublic here — import never writes the trio.
        settingsRepository.setNotificationDeliveryMode(settings.notificationDeliveryMode)
        settingsRepository.setAutoCleanupReadDownloads(settings.autoCleanupReadDownloads)
        settingsRepository.setCleanupAfterHours(settings.cleanupAfterHours)
        settingsRepository.setImageCacheLimitMb(settings.imageCacheLimitMb)
        settingsRepository.setContentBlacklist(settings.contentBlacklist)
        settingsRepository.setSpoilerCollapseDefault(settings.spoilerCollapseDefault)
        settingsRepository.setShowFeaturedShelf(settings.showFeaturedShelf)
        settingsRepository.setShowSuggestedShelf(settings.showSuggestedShelf)
        settingsRepository.setShowTrendingShelf(settings.showTrendingShelf)
        settingsRepository.setHomeShelfOrder(settings.homeShelfOrder)
        settingsRepository.setMutedUserIds(settings.mutedUserIds)
        settingsRepository.setOnboardingCompleted(settings.onboardingCompleted)
        settingsRepository.setReadingListStatus(settings.readingListStatus)
        settingsRepository.setFavoriteGenres(settings.favoriteGenres)
        settingsRepository.setNotifyCommentsEnabled(settings.notifyComments)
        settingsRepository.setNotifyLikesEnabled(settings.notifyLikes)
        settingsRepository.setNotifyFollowersEnabled(settings.notifyFollowers)
        settingsRepository.setLastSourceId(settings.lastSourceId)
    }

    private suspend fun applyReaderSettings(settings: ReaderSettings) {
        settingsRepository.updateReaderMode(settings.mode)
        settingsRepository.updateReaderFitMode(settings.fitMode)
        settingsRepository.updateBrightness(settings.brightness)
        settingsRepository.updateKeepScreenOn(settings.keepScreenOn)
        settingsRepository.updatePageSpacing(settings.pageSpacing)
        settingsRepository.updateShowPageNumber(settings.showPageNumber)
        settingsRepository.updateAutoWebtoon(settings.autoWebtoonDetection)
        settingsRepository.updateIncognitoMode(settings.incognitoMode)
        settingsRepository.updateSmartPrefetch(settings.smartPrefetchEnabled)
        settingsRepository.updateReaderHaptics(settings.hapticsEnabled)
        settingsRepository.updateImageFilter(settings.imageFilter)
        settingsRepository.updateAutoOpenNextChapter(settings.autoOpenNextChapter)
        settingsRepository.updateShowLiveReadersOverlay(settings.showLiveReadersOverlay)
        settingsRepository.updateShowReactionOverlay(settings.showReactionOverlay)
        settingsRepository.updateDualPageLandscape(settings.dualPageLandscape)
        settingsRepository.updateWebtoonAutoStitch(settings.webtoonAutoStitch)
        settingsRepository.updateVolumeButtonPageTurn(settings.volumeButtonPageTurn)
        settingsRepository.updateDoubleTapZoom(settings.doubleTapZoom)
        settingsRepository.updateTapActions(
            settings.tapLeftAction,
            settings.tapRightAction,
            settings.tapMiddleAction
        )
    }

    private fun FavoriteEntity.toJson() = JSONObject().apply {
        put("mangaId", mangaId); put("slug", slug); put("title", title); put("coverUrl", coverUrl)
        put("sourceId", sourceId); put("addedAt", addedAt); put("readChapters", readChapters); put("totalChapters", totalChapters)
        put("readingStatus", readingStatus); put("isFavorite", isFavorite)
    }
    // Internal (not private) so the JVM backup tests can pin the exact wire
    // fields — same pattern as effectiveEnabledSources below.
    internal fun ReadingHistoryEntity.toJson() = JSONObject().apply {
        put("mangaId", mangaId); put("slug", slug); put("title", title); put("coverUrl", coverUrl)
        put("sourceId", sourceId); put("lastChapterNumber", ChapterNumberMilli.toDouble(lastChapterNumberMilli)); put("lastChapterNumberMilli", lastChapterNumberMilli); put("lastChapterUrl", lastChapterUrl)
        put("lastReadAt", lastReadAt); put("readChapters", readChapters); put("totalChapters", totalChapters)
        put("durationMs", durationMs)
    }
    internal fun ReadChapterEntity.toJson() = JSONObject().apply { put("mangaId", mangaId); put("chapterNumber", ChapterNumberMilli.toDouble(chapterNumberMilli)); put("chapterNumberMilli", chapterNumberMilli); put("readAt", readAt) }
    internal fun ReadingProgressEntity.toJson() = JSONObject().apply { put("mangaId", mangaId); put("chapterNumber", ChapterNumberMilli.toDouble(chapterNumberMilli)); put("chapterNumberMilli", chapterNumberMilli); put("currentPage", currentPage); put("totalPages", totalPages); put("updatedAt", updatedAt) }
    private fun ReaderAnnotationEntity.toJson() = JSONObject().apply { put("mangaId", mangaId); put("chapterUrl", chapterUrl); put("pageIndex", pageIndex); put("note", note); put("isBookmarked", isBookmarked); put("updatedAt", updatedAt) }

    // Import bounds: crafted backups must not bloat Room rows or smuggle
    // NaN/Infinity/out-of-range chapter values into the milli PK columns
    // (NaN != NaN breaks upsert matching and accumulates ghost rows).
    // Violations throw -> per-row runCatching drops the row instead of
    // the import.
    private fun JSONObject.reqId(key: String): String =
        getString(key).take(MAX_ID_LENGTH).also { require(it.isNotBlank()) { "blank $key" } }

    private fun JSONObject.capped(key: String, max: Int): String = optString(key).take(max)

    private fun JSONObject.finiteChapter(key: String): Float {
        val d = getDouble(key)
        require(d.isFinite()) { "non-finite $key" }
        return d.toFloat()
    }

    /**
     * F7 backup precedence: an additive milli field wins when present AND
     * well-typed (range-checked against the codec bound); otherwise the
     * legacy numeric field is converted through the codec. A malformed-typed
     * milli (JSON string/boolean/object/array, or a non-integral JSON number
     * such as 10500.9) falls back to the legacy number instead of dropping
     * the row or silently truncating the milli value — with no usable legacy
     * field the fallback itself throws and the per-row runCatching drops
     * only that row. An integral milli outside the codec range stays a hard
     * drop (require below), matching the pre-F7 out-of-range contract.
     * Internal for unit tests.
     */
    internal fun JSONObject.milliChapter(numberKey: String, milliKey: String): Long {
        if (has(milliKey) && !isNull(milliKey)) {
            val milli = integralMilliOrNull(milliKey)
            if (milli != null) {
                require(milli in -MAX_CHAPTER_MILLI..MAX_CHAPTER_MILLI) { "chapter milli out of range" }
                return milli
            }
            // Malformed milli type/value: fall through to the legacy number.
        }
        val chapter = finiteChapter(numberKey)
        return ChapterNumberMilli.fromFloat(chapter)
            ?: throw IllegalArgumentException("chapter out of range")
    }

    /**
     * The milli field as a Long only when it is a JSON number with an
     * integral value. Strings (even numeric ones org.json would parse),
     * booleans, objects and arrays are malformed-typed here; fractional
     * numbers are malformed rather than truncated toward zero.
     */
    private fun JSONObject.integralMilliOrNull(milliKey: String): Long? = when (val raw = get(milliKey)) {
        is Long -> raw
        is Int -> raw.toLong()
        is Double -> if (raw.isFinite() && raw == kotlin.math.floor(raw)) raw.toLong() else null
        is Float -> {
            val d = raw.toDouble()
            if (d.isFinite() && d == kotlin.math.floor(d)) d.toLong() else null
        }
        else -> null
    }

    // DB-13: chapter/page counters are clamped at parse (mirrors the
    // settings parsers above) — negative or inverted values from a crafted
    // backup must not persist and ride the sync payload. No DB CHECK (that
    // would force a Room version bump for negligible gain over the clamp).
    private fun JSONObject.toFavoriteEntity(): FavoriteEntity {
        val total = optInt("totalChapters").coerceAtLeast(0)
        return FavoriteEntity(
            mangaId = reqId("mangaId"),
            slug = capped("slug", MAX_TEXT_SHORT).ifBlank { reqId("mangaId") },
            title = capped("title", MAX_TEXT_TITLE).ifBlank { reqId("mangaId") },
            coverUrl = capped("coverUrl", MAX_URL_LENGTH),
            sourceId = capped("sourceId", MAX_TEXT_SHORT),
            addedAt = getLong("addedAt"),
            readChapters = optInt("readChapters").coerceIn(0, total),
            totalChapters = total,
            readingStatus = optString("readingStatus").take(MAX_TEXT_SHORT).takeIf { it.isNotBlank() },
            isFavorite = optBoolean("isFavorite", true)
        )
    }
    internal fun JSONObject.toHistoryEntity(): ReadingHistoryEntity {
        val total = optInt("totalChapters").coerceAtLeast(0)
        return ReadingHistoryEntity(
            reqId("mangaId"), capped("slug", MAX_TEXT_SHORT), capped("title", MAX_TEXT_TITLE),
            capped("coverUrl", MAX_URL_LENGTH), capped("sourceId", MAX_TEXT_SHORT),
            milliChapter("lastChapterNumber", "lastChapterNumberMilli"),
            capped("lastChapterUrl", MAX_URL_LENGTH), getLong("lastReadAt"),
            optInt("readChapters").coerceIn(0, total), total, optLong("durationMs").coerceAtLeast(0L)
        )
    }
    internal fun JSONObject.toReadChapterEntity() = ReadChapterEntity(reqId("mangaId"), milliChapter("chapterNumber", "chapterNumberMilli"), getLong("readAt"))
    internal fun JSONObject.toProgressEntity(): ReadingProgressEntity {
        val total = optInt("totalPages").coerceAtLeast(0)
        return ReadingProgressEntity(
            reqId("mangaId"), milliChapter("chapterNumber", "chapterNumberMilli"),
            optInt("currentPage").coerceIn(0, total), total, getLong("updatedAt")
        )
    }
    private fun JSONObject.toAnnotationEntity() = ReaderAnnotationEntity(reqId("mangaId"), capped("chapterUrl", MAX_URL_LENGTH), getInt("pageIndex"), capped("note", MAX_NOTE_LENGTH), optBoolean("isBookmarked"), getLong("updatedAt"))

    /**
     * BK-2: absent key keeps the stored set (never blank the library);
     * present-but-empty honors the explicit "disable all".
     * Internal for unit tests.
     */
    internal fun JSONObject.effectiveEnabledSources(stored: Set<String>): Set<String> =
        if (has("enabledSources")) optJSONArray("enabledSources")?.toStringSet() ?: stored else stored

    private fun JSONObject.toMangaCollection(): MangaCollection {
        val id = reqId("id").take(MAX_TEXT_SHORT)
        val name = capped("name", MAX_TEXT_TITLE).also { require(it.isNotBlank()) { "blank name" } }
        val mangaIds = optJSONArray("mangaIds")?.let { arr ->
            (0 until minOf(arr.length(), MAX_COLLECTION_ITEMS)).mapNotNull { i ->
                arr.optString(i).take(MAX_ID_LENGTH).takeIf { it.isNotBlank() }
            }
        } ?: emptyList()
        return MangaCollection(
            id = id,
            name = name,
            description = capped("description", MAX_TEXT_DESC),
            mangaIds = mangaIds,
            isPublic = optBoolean("isPublic", false),
            createdAt = optLong("createdAt"),
            updatedAt = optLong("updatedAt")
        )
    }

    private fun JSONObject.toBookmark(fallbackMangaId: String): Bookmark {
        val mangaId = optString("mangaId").take(MAX_ID_LENGTH).takeIf { it.isNotBlank() } ?: fallbackMangaId
        return Bookmark(
            id = reqId("id").take(MAX_TEXT_SHORT),
            mangaId = mangaId,
            chapterUrl = capped("chapterUrl", MAX_URL_LENGTH),
            pageIndex = optInt("pageIndex"),
            note = capped("note", MAX_NOTE_LENGTH),
            createdAt = optLong("createdAt")
        )
    }

    private fun MangaCollection.toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("description", description)
        put("mangaIds", JSONArray(mangaIds)); put("isPublic", isPublic)
        put("createdAt", createdAt); put("updatedAt", updatedAt)
    }

    private fun Bookmark.toJson() = JSONObject().apply {
        put("id", id); put("mangaId", mangaId); put("chapterUrl", chapterUrl)
        put("pageIndex", pageIndex); put("note", note); put("createdAt", createdAt)
    }

    private fun AppSettings.toJson() = JSONObject().apply {
        put("theme", theme.name); put("downloadOnWifiOnly", downloadOnWifiOnly); put("autoDownloadNewChapters", autoDownloadNewChapters)
        put("enableNotifications", enableNotifications); put("enabledSources", JSONArray(enabledSources.toList())); put("onboardingCompleted", onboardingCompleted)
        put("useDynamicColors", useDynamicColors); put("biometricLockEnabled", biometricLockEnabled); put("secureReaderEnabled", secureReaderEnabled)
        put("themePresetId", themePresetId)
        customAccentArgb?.let { put("customAccentArgb", it) }
        put("themeShape", themeShape.name); put("themeDensity", themeDensity.name)
        put("notificationDeliveryMode", notificationDeliveryMode.name); put("autoCleanupReadDownloads", autoCleanupReadDownloads); put("cleanupAfterHours", cleanupAfterHours)
        put("imageCacheLimitMb", imageCacheLimitMb); put("contentBlacklist", JSONArray(contentBlacklist.toList())); put("spoilerCollapseDefault", spoilerCollapseDefault); put("mutedUserIds", JSONArray(mutedUserIds.toList()))
        put("readingListStatus", readingListStatus); put("favoriteGenres", JSONArray(favoriteGenres))
        put("showLibraryPublic", showLibraryPublic)
        put("showFeaturedShelf", showFeaturedShelf); put("showSuggestedShelf", showSuggestedShelf); put("showTrendingShelf", showTrendingShelf)
        put("homeShelfOrder", JSONArray(homeShelfOrder.map { it.name }))
        put("notifyComments", notifyComments); put("notifyLikes", notifyLikes); put("notifyFollowers", notifyFollowers)
        put("lastSourceId", lastSourceId)
    }
    private fun ReaderSettings.toJson() = JSONObject().apply {
        put("mode", mode.name); put("fitMode", fitMode.name); put("brightness", brightness.toDouble()); put("pageSpacing", pageSpacing); put("keepScreenOn", keepScreenOn)
        put("showPageNumber", showPageNumber); put("autoWebtoonDetection", autoWebtoonDetection); put("incognitoMode", incognitoMode)
        put("smartPrefetchEnabled", smartPrefetchEnabled); put("hapticsEnabled", hapticsEnabled); put("imageFilter", imageFilter.name)
        put("autoOpenNextChapter", autoOpenNextChapter); put("showLiveReadersOverlay", showLiveReadersOverlay); put("showReactionOverlay", showReactionOverlay)
        put("dualPageLandscape", dualPageLandscape); put("webtoonAutoStitch", webtoonAutoStitch)
        put("volumeButtonPageTurn", volumeButtonPageTurn); put("doubleTapZoom", doubleTapZoom)
        put("tapLeftAction", tapLeftAction.name); put("tapRightAction", tapRightAction.name); put("tapMiddleAction", tapMiddleAction.name)
    }

    private fun JSONObject.toAppSettings(): AppSettings = AppSettings(
        theme = enumValue(optString("theme"), com.exapps.mangaworld.domain.model.AppTheme.SYSTEM),
        downloadOnWifiOnly = optBoolean("downloadOnWifiOnly", true),
        autoDownloadNewChapters = optBoolean("autoDownloadNewChapters", false),
        enableNotifications = optBoolean("enableNotifications", true),
        enabledSources = optJSONArray("enabledSources")?.toStringSet() ?: emptySet(),
        onboardingCompleted = optBoolean("onboardingCompleted", false),
        useDynamicColors = optBoolean("useDynamicColors", true),
        // Old backups lack these keys -> defaults (dark_core / null /
        // DEFAULT / STANDARD), so importing one resets the preset.
        themePresetId = optString("themePresetId").take(64).takeIf { it.isNotBlank() } ?: "dark_core",
        customAccentArgb = if (has("customAccentArgb") && !isNull("customAccentArgb")) {
            optLong("customAccentArgb")
        } else {
            null
        },
        themeShape = enumValue(optString("themeShape"), ThemeShapePreference.DEFAULT),
        themeDensity = enumValue(optString("themeDensity"), ThemeDensityPreference.STANDARD),
        biometricLockEnabled = optBoolean("biometricLockEnabled", false),
        secureReaderEnabled = optBoolean("secureReaderEnabled", false),
        notificationDeliveryMode = enumValue(optString("notificationDeliveryMode"), com.exapps.mangaworld.domain.model.NotificationDeliveryMode.INSTANT),
        autoCleanupReadDownloads = optBoolean("autoCleanupReadDownloads", false),
        // M-2a/E-9: clamp numeric settings at parse (mirrors the documented
        // bounds at their use sites) instead of persisting backup nonsense.
        cleanupAfterHours = optInt("cleanupAfterHours", 24).coerceIn(1, MAX_CLEANUP_AFTER_HOURS),
        imageCacheLimitMb = optInt("imageCacheLimitMb", 250)
            .coerceIn(ImageCacheLimitStore.MIN_IMAGE_CACHE_MB, ImageCacheLimitStore.MAX_IMAGE_CACHE_MB),
        contentBlacklist = optJSONArray("contentBlacklist")?.toStringSet() ?: emptySet(),
        spoilerCollapseDefault = optBoolean("spoilerCollapseDefault", true),
        mutedUserIds = optJSONArray("mutedUserIds")?.toStringSet() ?: emptySet(),
        readingListStatus = optString("readingListStatus").take(MAX_TEXT_SHORT).takeIf { it.isNotBlank() },
        favoriteGenres = optJSONArray("favoriteGenres")?.toStringList() ?: emptyList(),
        // OVER-11: a backup predating the flag imports PRIVATE (absent ⇒ private).
        showLibraryPublic = optBoolean("showLibraryPublic", false),
        showFeaturedShelf = optBoolean("showFeaturedShelf", true),
        showSuggestedShelf = optBoolean("showSuggestedShelf", true),
        showTrendingShelf = optBoolean("showTrendingShelf", true),
        homeShelfOrder = optJSONArray("homeShelfOrder")?.toStringList()
            ?.mapNotNull { name -> HomeShelf.entries.firstOrNull { it.name == name } }
            ?.takeIf { parsed ->
                parsed.size == HomeShelf.entries.size && parsed.toSet().size == parsed.size
            }
            ?: HomeShelf.entries,
        notifyComments = optBoolean("notifyComments", true),
        notifyLikes = optBoolean("notifyLikes", true),
        notifyFollowers = optBoolean("notifyFollowers", true),
        // Mirror AppPreferences.setLastSourceId's 64-char storage bound.
        lastSourceId = optString("lastSourceId").take(64).takeIf { it.isNotBlank() } ?: "azora"
    )

    private fun JSONObject.toReaderSettings(): ReaderSettings = ReaderSettings(
        mode = enumValue(optString("mode"), ReaderMode.VERTICAL_SCROLL),
        fitMode = enumValue(optString("fitMode"), ReaderFitMode.FIT_WIDTH),
        // Clamp to the reader slider's range (ReaderScreen 0.05f..1f): an
        // out-of-range or non-finite stored value must not reach the slider.
        brightness = optDouble("brightness", 1.0)
            .takeIf { it.isFinite() }?.toFloat()?.coerceIn(0.05f, 1f) ?: 1.0f,
        pageSpacing = optInt("pageSpacing", 0).coerceIn(0, MAX_PAGE_SPACING_DP),
        keepScreenOn = optBoolean("keepScreenOn", true),
        showPageNumber = optBoolean("showPageNumber", true),
        autoWebtoonDetection = optBoolean("autoWebtoonDetection", true),
        incognitoMode = optBoolean("incognitoMode", false),
        smartPrefetchEnabled = optBoolean("smartPrefetchEnabled", true),
        hapticsEnabled = optBoolean("hapticsEnabled", true),
        imageFilter = enumValue(optString("imageFilter"), ReaderImageFilter.NONE),
        autoOpenNextChapter = optBoolean("autoOpenNextChapter", false),
        showLiveReadersOverlay = optBoolean("showLiveReadersOverlay", true),
        showReactionOverlay = optBoolean("showReactionOverlay", true),
        dualPageLandscape = optBoolean("dualPageLandscape", false),
        webtoonAutoStitch = optBoolean("webtoonAutoStitch", true),
        volumeButtonPageTurn = optBoolean("volumeButtonPageTurn", false),
        doubleTapZoom = optBoolean("doubleTapZoom", true),
        tapLeftAction = enumValue(optString("tapLeftAction"), com.exapps.mangaworld.domain.model.TapAction.PREV_PAGE),
        tapRightAction = enumValue(optString("tapRightAction"), com.exapps.mangaworld.domain.model.TapAction.NEXT_PAGE),
        tapMiddleAction = enumValue(optString("tapMiddleAction"), com.exapps.mangaworld.domain.model.TapAction.TOGGLE_CONTROLS)
    )

    private inline fun <reified T : Enum<T>> enumValue(name: String, default: T): T = enumValues<T>().firstOrNull { it.name == name } ?: default

    // M-2a/E-9: settings arrays are capped in count and per-item length —
    // a crafted backup must not plant a ~10^6-entry set in DataStore.
    private fun JSONArray.toStringSet(): Set<String> =
        (0 until minOf(length(), MAX_SETTINGS_ITEMS)).mapNotNull { idx ->
            optString(idx).take(MAX_SETTINGS_STRING_LENGTH).takeIf { it.isNotBlank() }
        }.toSet()

    private fun JSONArray.toStringList(): List<String> =
        (0 until minOf(length(), MAX_SETTINGS_ITEMS)).mapNotNull { idx ->
            optString(idx).take(MAX_SETTINGS_STRING_LENGTH).takeIf { it.isNotBlank() }
        }
    private inline fun JSONArray.forEachObjects(limit: Int = MAX_ROWS_PER_ARRAY, block: (JSONObject) -> Unit) {
        for (i in 0 until minOf(length(), limit)) optJSONObject(i)?.let(block)
    }

    private companion object {
        const val TAG = "LocalBackupManager"

        /** Reject picked files larger than this (provider SIZE fast path + streaming capped read). */
        const val MAX_BACKUP_BYTES = 32L * 1024L * 1024L

        /** Rows parsed per array per import (ANR/journal guard). */
        const val MAX_ROWS_PER_ARRAY = 50_000

        const val MAX_ID_LENGTH = 512
        const val MAX_TEXT_SHORT = 256
        const val MAX_TEXT_TITLE = 500
        const val MAX_TEXT_DESC = 500
        const val MAX_URL_LENGTH = 2048
        const val MAX_NOTE_LENGTH = 2000

        /** Items parsed per collection / bookmark list (hostile-size guard). */
        const val MAX_COLLECTION_ITEMS = 5000

        /** Plugin refs parsed per import (hundreds of sources fit; fail-closed cap). */
        const val MAX_PLUGIN_REFS = 500

        /** Settings-set entries / per-item length parsed per import (E-9). */
        const val MAX_SETTINGS_ITEMS = 1000
        const val MAX_SETTINGS_STRING_LENGTH = 512

        /** Reader slider bounds (ReaderScreen): page spacing 0..30dp. */
        const val MAX_PAGE_SPACING_DP = 30

        /** Cleanup-age bound for backup values (UI offers 24/48/72h). */
        const val MAX_CLEANUP_AFTER_HOURS = 720

        /**
         * v4: adds `pluginRefs` (references, never payloads); v1–v3 remain
         * accepted. F7 (Room v18) stays v4: chapter rows carry both the
         * legacy numeric field and an additive milli field, so pre-v18
         * readers keep working and this build prefers milli on import.
         */
        const val SCHEMA_VERSION = 4

        /** Codec bound in milli: |chapter| <= 9e12 (ChapterNumberMilli.MAX_ABS_CHAPTER x 1000). */
        const val MAX_CHAPTER_MILLI = 9_000_000_000_000_000L

        /** U-09: pre-wipe snapshot dir + retention (7 days, capped count). */
        const val SNAPSHOT_DIR_NAME = "account_switch_snapshots"
        const val SNAPSHOT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_ACCOUNT_SWITCH_SNAPSHOTS = 10

        /** SYNC-15/U2: restore-snapshot directory + retention (30 days, last 3). */
        const val RESTORE_SNAPSHOT_DIR_NAME = "restore_snapshots"
        const val RESTORE_SNAPSHOT_RETENTION_MS = 30L * 24L * 60L * 60L * 1000L
        const val MAX_RESTORE_SNAPSHOTS = 3
    }
}

/**
 * DB-06 (Slice A2) pure seam for [LocalBackupManager.exportTo]: refuse when
 * the target already has content ([existingSize] > 0), or when its size is
 * UNKNOWN (< 0 — cloud SAF providers commonly report no SIZE) and the Uri
 * did not come from this call's own CreateDocument picker result
 * ([createdByPicker]). A known-empty target (0) is always writable.
 */
internal fun shouldRefuseBackupExport(existingSize: Long, createdByPicker: Boolean): Boolean =
    existingSize > 0L || (existingSize < 0L && !createdByPicker)

// ─── Plugin references (§11A backup-by-reference) ────────────────────────────
// Top-level (no manager instance needed) so the codec is unit-testable without
// Room/Context. References only — payloads always re-sync from distribution.

internal data class PluginRef(
    val id: String,
    val version: Int,
    val origin: com.exapps.mangaworld.core.source.plugins.PluginOrigin
)

private val PLUGIN_REF_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

internal fun pluginRefToJson(
    record: com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
): org.json.JSONObject = org.json.JSONObject().apply {
    put("id", record.id)
    put("version", record.activeVersion ?: 0)
    put("origin", record.origin.name)
}

internal fun org.json.JSONObject.toPluginRef(): PluginRef {
    // Overlong ids are rejected, never truncated: a truncated id would point
    // the restore at the WRONG source.
    val id = optString("id")
    if (id.length > 64 || !PLUGIN_REF_ID_REGEX.matches(id)) {
        throw IllegalArgumentException("bad plugin ref id")
    }
    val version = optInt("version", 0)
    if (version < 1) throw IllegalArgumentException("bad plugin ref version")
    val origin = runCatching {
        com.exapps.mangaworld.core.source.plugins.PluginOrigin.valueOf(optString("origin"))
    }.getOrElse { throw IllegalArgumentException("bad plugin ref origin") }
    return PluginRef(id, version, origin)
}

// ─── M-2 import hardening helpers ────────────────────────────────────────────
// Top-level (no manager instance needed) so they are unit-testable without
// Room/Context, mirroring the plugin-ref helpers above. CappedBytes is
// reused (not replicated): it is pure-JVM (java.io only), lives in
// core.source.plugins, and this file already depends on that package
// (PluginIndexStore/PluginStatus) — no new layering smell.

/** Read [input] fully as UTF-8, throwing [CappedBytes.TooLarge] past [maxBytes]. */
internal fun readCappedBackupText(input: InputStream, maxBytes: Long): String =
    CappedBytes.read(input, maxBytes).toString(Charsets.UTF_8)

// M-2b (Round-3 C L-1): the former withStoredDeviceLocalSecurity
// snapshot-and-reapply helper is deleted — applyAppSettings simply
// never writes the trio, so no snapshot machinery is needed.
