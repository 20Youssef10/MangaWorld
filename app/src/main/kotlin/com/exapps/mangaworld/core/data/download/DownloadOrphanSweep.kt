package com.exapps.mangaworld.core.data.download

import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.readCappedBackupText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One on-disk manga directory summarised for orphan classification.
 *
 * [mangaId]/[sourceId] come from the directory's `metadata.json` sidecar
 * written by `DownloadQueueManager.saveCoverAndMetadata` (downloaded
 * format: `mangaId` + `source`) or the import flow (imported format:
 * `id` + `sourceId`). They are NEVER parsed from the directory name —
 * canonical names are sanitised + hash-suffixed and irreversible, and
 * legacy names are titles. A null id means "unknown" (missing,
 * unreadable, oversized or malformed metadata), which the classifier
 * always keeps.
 */
internal data class OrphanSweepCandidate(
    val directoryName: String,
    val mangaId: String?,
    val sourceId: String?,
    val imported: Boolean = false
)

/**
 * Pure orphan classifier for the boot sweep (B-F3) — no Android, no
 * `File`, no JSON, so it is JVM-unit-testable.
 *
 * A directory is deleted only on POSITIVE identification of an orphan:
 * its metadata parses with a non-blank mangaId and a real sourceId
 * (blank and `unknown` — the placeholder `syncFileSystemWithDatabase`
 * itself writes for absent sources — do not identify anything), it is
 * not an imported manga, and no DB table references it any more:
 *
 * | Condition | Verdict |
 * |---|---|
 * | `downloaded_manga` is empty | KEEP everything (empty-table guard) |
 * | mangaId/sourceId missing or blank | KEEP (unknown is not orphan) |
 * | imported manga | KEEP (user-owned local files, see below) |
 * | mangaId has a `downloaded_manga` row | KEEP |
 * | any task not `cancelled` (queued/running/paused/failed/completed/…) | KEEP |
 * | only `cancelled` tasks, or no tasks at all | DELETE |
 *
 * Empty-table guard: while `downloaded_manga` is empty this
 * metadata-inference lane deletes NOTHING. An empty table cannot
 * distinguish an account-wipe leftover (the B-F3 target) from a
 * crash/import-recovery directory that `syncFileSystemWithDatabase`
 * exists to resurrect — backup restore never empties the table
 * (import reads no download sections and clears nothing) and a fresh
 * install has no directories. Deleting user files on that ambiguity
 * is the worse failure. The exception is the pending-delete lane
 * (see [DownloadOrphanSweeper.consumePendingDeletes]): directories
 * the account-switch coordinator captured BEFORE its wipe carry
 * positive identification from the wipe itself, not from metadata
 * inference, so the pending lane deletes them even beside an empty
 * table — but only after the same DB-reference recheck below proves
 * the new account has not since re-downloaded that manga.
 *
 * `completed` tasks keep their directory (a deliberate narrowing of
 * the brief's "completed may be sweepable"): a completed task whose
 * `downloaded_manga` row vanished is a row-loss anomaly, and the
 * account-wipe leftover this sweep targets has NO task rows at all
 * (the wipe deletes tasks, batches and downloaded rows together), so
 * keeping completed-task dirs costs the target case nothing while
 * preserving resurrection for anomalies. Any other non-cancelled
 * status — including a future status string — likewise keeps.
 *
 * Imported manga (sidecar `isImported`, `sourceId == "imported"`, or
 * the `imported_` mangaId prefix the importer stamps) always keep:
 * they are the device user's own files, not an account's library, and
 * `syncFileSystemWithDatabase`'s imported-manga recovery is a designed
 * safety net the sweep must not silently defeat.
 *
 * `downloaded_manga` is matched on mangaId alone (its primary key);
 * the metadata sourceId is a presence gate, not a match gate — a
 * source string can drift (renamed ids, `unknown` placeholders on
 * sync-reconstructed rows) but the mangaId row is what dual-read
 * resolution points at.
 */
internal object DownloadOrphanClassifier {

    fun orphanDirectories(
        candidates: List<OrphanSweepCandidate>,
        downloadedMangaIds: Map<String, String>,
        taskStatusesByMangaId: Map<String, Collection<String>>
    ): List<String> {
        if (downloadedMangaIds.isEmpty()) return emptyList()
        return candidates
            .filter { isOrphan(it, downloadedMangaIds, taskStatusesByMangaId) }
            .map { it.directoryName }
    }

    private fun isOrphan(
        candidate: OrphanSweepCandidate,
        downloadedMangaIds: Map<String, String>,
        taskStatusesByMangaId: Map<String, Collection<String>>
    ): Boolean {
        val mangaId = candidate.mangaId?.takeIf { it.isNotBlank() } ?: return false
        val sourceId = candidate.sourceId
        if (sourceId.isNullOrBlank() || sourceId.equals("unknown", ignoreCase = true)) return false
        if (candidate.imported) return false
        if (mangaId in downloadedMangaIds) return false
        val statuses = taskStatusesByMangaId[mangaId].orEmpty()
        if (statuses.any { it != "cancelled" }) return false
        return true
    }
}

/** Count-only outcome of one boot sweep (no paths or names — C L-4). */
data class OrphanSweepResult(val scanned: Int, val deleted: Int)

/**
 * B-F3 boot orphan sweep: delete download directories that nothing in
 * the DB references any more, before `LocalStorageScreen`'s
 * `syncFileSystemWithDatabase()` can resurrect them as library rows
 * under the wrong account (the failed-delete remainder of the
 * account-switch wipe in `FirebaseStartupCoordinator`).
 *
 * Local-only (Room + files, `Dispatchers.IO`); never touches the
 * network. Wired in `MangaWorldApp` sequentially after
 * `recoverOrphanTasks()` and ahead of
 * `firebaseStartupCoordinator.initialize()`, so the status snapshot
 * read here is post-recovery truth. Each directory is re-classified
 * immediately before its delete against a FRESH task-status read plus
 * a re-parsed sidecar (a worker or enqueue that landed mid-sweep wins
 * over the stale classification); the `downloaded_manga` id set is
 * hoisted to one snapshot taken before the loop (CODE-F7 F-6) because
 * every concurrent writer that can attach a downloaded row during
 * this boot window writes/keeps a non-cancelled task row first (the
 * enqueue ordering: task upsert precedes the downloaded-row upsert),
 * so the fresh task recheck still closes that race. Deletion itself
 * goes through the descent-guarded
 * `DownloadStorage.deleteMangaDirectories`. Failures propagate to the
 * call site's `suspendRunCatching` — the sweep never crashes boot.
 *
 * Pending-delete lane (runs FIRST, before classification): entries the
 * account-switch coordinator persisted pre-wipe are consumed here —
 * including while `downloaded_manga` is empty — under a reference
 * guard (see [consumePendingDeletes]) that keeps any directory the
 * new account has since claimed. The general lane below is unchanged:
 * it still sweeps nothing beside an empty table, and non-pending
 * directories are never deleted by the pending lane.
 */
@Singleton
class DownloadOrphanSweeper @Inject constructor(
    private val downloadTaskDao: DownloadTaskDao,
    private val downloadedMangaDao: DownloadedMangaDao
) {

    suspend fun sweep(
        downloadsRoot: File?,
        pendingStoreFile: File? = null
    ): OrphanSweepResult = withContext(Dispatchers.IO) {
        if (downloadsRoot == null) return@withContext OrphanSweepResult(scanned = 0, deleted = 0)
        // Null = existing but unreadable root: sweep nothing rather
        // than guess (same distinction mangaDirectories makes for the
        // account-switch capture). Pending entries are likewise kept
        // for the next boot — an unreadable root cannot be validated
        // or deleted against, so nothing is resolved this pass.
        val directories = DownloadStorage.mangaDirectories(downloadsRoot)
        if (directories == null) {
            logW("Boot orphan sweep skipped: unreadable downloads root")
            return@withContext OrphanSweepResult(scanned = 0, deleted = 0)
        }

        // F-6: one downloaded-ids snapshot for the whole sweep (pending
        // guard, initial classification and every recheck). Task
        // statuses are NOT hoisted: they are re-read fresh per target.
        val downloadedSnapshot = downloadedIds()

        // Pending lane first: it may delete directories the classifier
        // would keep beside an empty table, and entries it resolves
        // (deleted / gone / re-claimed) must not be re-encountered by
        // the classification lane below.
        var deleted = 0
        if (pendingStoreFile != null) {
            deleted += consumePendingDeletes(downloadsRoot, pendingStoreFile, downloadedSnapshot)
        }
        if (directories.isEmpty()) {
            // Nothing was enumerated (missing/empty root). Pending
            // entries were still consumed above — their directories are
            // gone, so they resolve as cleared — but there is nothing
            // for the classifier to scan.
            if (deleted > 0) logW("Boot pending-delete consumption: deleted=$deleted")
            return@withContext OrphanSweepResult(scanned = 0, deleted = deleted)
        }
        // The pending lane may have deleted enumerated directories;
        // classify only what is still on disk.
        val remaining = directories.filter { it.exists() }

        val targets = DownloadOrphanClassifier.orphanDirectories(
            candidates = remaining.map { candidateOf(it) },
            downloadedMangaIds = downloadedSnapshot,
            taskStatusesByMangaId = taskStatuses()
        )
        targets.forEach { directoryName ->
            val dir = remaining.firstOrNull { it.name == directoryName } ?: return@forEach
            // Re-check right before deleting: a download enqueued (task row
            // written before its worker and before its downloaded row, by
            // construction) or a worker-claimed task landing during the
            // sweep must keep its directory, so the task-status read stays
            // fresh per target even though downloaded ids are hoisted. The
            // sidecar re-parse also catches a directory replaced since
            // enumeration.
            val stillOrphan = DownloadOrphanClassifier.orphanDirectories(
                candidates = listOf(candidateOf(dir)),
                downloadedMangaIds = downloadedSnapshot,
                taskStatusesByMangaId = taskStatuses()
            ).contains(directoryName)
            if (!stillOrphan) return@forEach
            DownloadStorage.deleteMangaDirectories(downloadsRoot, listOf(dir))
            if (!dir.exists()) deleted++
        }
        // Count-only logging: directory names are slug-derived (C L-4).
        logW("Boot orphan sweep: scanned=${directories.size} deleted=$deleted")
        OrphanSweepResult(scanned = directories.size, deleted = deleted)
    }

    /**
     * Consume persisted pending deletes (coordinator-captured pre-wipe
     * directories whose post-commit deletion failed or never ran).
     *
     * Per entry, in order:
     * - directory gone → clear the entry (its intent is fulfilled);
     * - directory's sidecar `ownerUid` stamp positively mismatches the
     *   entry's captured owner (DB-07) → clear the entry WITHOUT
     *   deleting: the directory was restamped by a re-download under a
     *   different account, so it is that account's live content;
     * - directory's sidecar mangaId is referenced by a
     *   `downloaded_manga` row OR a non-`cancelled` task → clear the
     *   entry WITHOUT deleting: the new account re-downloaded that
     *   manga into the same directory after the switch (enqueue writes
     *   the row before the worker touches pages, so a live claim is
     *   always visible here). Deleting would destroy the new account's
     *   files — this guard is load-bearing;
     * - otherwise → attempt the descent-guarded delete; clear the
     *   entry only when the directory is confirmed gone, and retain
     *   it on failure for the next boot (bounded, count-only logging).
     *
     * Positive identification is the coordinator capture itself, so
     * this lane runs even while `downloaded_manga` is empty and even
     * when the sidecar is missing/unreadable (no mangaId means no
     * reference can be proven, and a re-download always rewrites the
     * sidecar via `saveCoverAndMetadata` before pages land). Imported
     * sidecars get no exemption here: the pending list mirrors the
     * wipe's own capture intent (which captures every root child),
     * and only a live DB reference stops a pending deletion.
     *
     * @return count of directories actually deleted this pass.
     */
    private suspend fun consumePendingDeletes(
        downloadsRoot: File,
        pendingStoreFile: File,
        downloadedSnapshot: Map<String, String>
    ): Int {
        val entries = DownloadStorage.readPendingDeletes(pendingStoreFile, downloadsRoot)
        if (entries.isEmpty()) return 0
        var deleted = 0
        val resolved = mutableListOf<String>()
        entries.forEach { entry ->
            val dir = File(downloadsRoot, entry.directoryName)
            if (!dir.exists()) {
                resolved += entry.directoryName
                return@forEach
            }
            // Re-validate canonical descent (readPendingDeletes already
            // did; this closes a symlink swap between read and use).
            // A directory that fails validation keeps its pending entry
            // unresolved rather than being cleared or deleted.
            val canonicalDir = runCatching { dir.canonicalFile }.getOrNull()
            if (canonicalDir == null || !DownloadStorage.isMangaDirectory(downloadsRoot, canonicalDir)) {
                return@forEach
            }
            // DB-07 owner guard: a positive sidecar-stamp mismatch against
            // the captured owner means a re-download restamped this
            // directory for another account — keep the files, de-list.
            // Unknown stamps (legacy/unwritten) fall through unchanged.
            if (DownloadStorage.ownerUidMismatch(canonicalDir, entry.ownerUid)) {
                resolved += entry.directoryName
                return@forEach
            }
            val mangaId = candidateOf(canonicalDir).mangaId
            // Reference guard: fresh task read per entry (never hoisted,
            // same F-6 rationale as the classifier recheck); the row
            // check short-circuits first. `cancelled`-only tasks do not
            // reference — the wipe deletes task rows wholesale, so a
            // cancelled-only claim is a stale remnant, not live work.
            val referenced = mangaId != null && (
                mangaId in downloadedSnapshot ||
                    taskStatuses()[mangaId].orEmpty().any { it != "cancelled" }
                )
            if (referenced) {
                resolved += entry.directoryName
                return@forEach
            }
            DownloadStorage.deleteMangaDirectories(downloadsRoot, listOf(canonicalDir))
            if (!canonicalDir.exists()) {
                deleted++
                resolved += entry.directoryName
            }
        }
        if (resolved.isNotEmpty()) {
            DownloadStorage.clearPendingDeletes(pendingStoreFile, downloadsRoot, resolved)
        }
        // Count-only logging: directory names are slug-derived (C L-4).
        logW(
            "Boot pending-delete consumption: entries=${entries.size} " +
                "deleted=$deleted retained=${entries.size - resolved.size}"
        )
        return deleted
    }

    private suspend fun downloadedIds(): Map<String, String> =
        downloadedMangaDao.getAll().associate { it.mangaId to it.sourceId }

    private suspend fun taskStatuses(): Map<String, Collection<String>> =
        downloadTaskDao.getAllTaskStatuses().groupBy({ it.mangaId }, { it.status })

    /**
     * Bounded sidecar read mirroring `syncFileSystemWithDatabase`
     * (length pre-check + capped stream) — an oversized, malformed or
     * unreadable sidecar yields an unknown candidate, which the
     * classifier keeps. Deliberately does NOT mirror sync's
     * `dir.name` mangaId fallback: a sanitised directory name does
     * not identify a manga.
     */
    private fun candidateOf(directory: File): OrphanSweepCandidate {
        val unknown = OrphanSweepCandidate(directoryName = directory.name, mangaId = null, sourceId = null)
        val metadataFile = File(directory, "metadata.json")
        if (!metadataFile.isFile) return unknown
        if (metadataFile.length() > MAX_METADATA_BYTES) return unknown
        val json = runCatching {
            JSONObject(metadataFile.inputStream().use { readCappedBackupText(it, MAX_METADATA_BYTES) })
        }.getOrNull() ?: return unknown
        // Support both downloaded format ("mangaId"/"source") and
        // imported format ("id"/"sourceId"), exactly as the sync scan does.
        val mangaId = json.optString("mangaId", "").ifBlank { json.optString("id", "") }
        val sourceId = json.optString("source", "").ifBlank { json.optString("sourceId", "") }
        val imported = json.optBoolean("isImported", false) ||
            sourceId == "imported" ||
            mangaId.startsWith("imported_")
        return OrphanSweepCandidate(
            directoryName = directory.name,
            mangaId = mangaId.takeIf { it.isNotBlank() },
            sourceId = sourceId.takeIf { it.isNotBlank() },
            imported = imported
        )
    }

    private fun logW(message: String) {
        // runCatching: android.util.Log is a stub on the JVM, and the
        // sweep must stay unit-testable off-device.
        runCatching { android.util.Log.w(TAG, message) }
    }

    private companion object {
        const val TAG = "DownloadOrphanSweep"

        /** Mirrors `DownloadQueueManager.MAX_METADATA_BYTES` (its sync scan cap). */
        const val MAX_METADATA_BYTES = 1L * 1024L * 1024L
    }
}
