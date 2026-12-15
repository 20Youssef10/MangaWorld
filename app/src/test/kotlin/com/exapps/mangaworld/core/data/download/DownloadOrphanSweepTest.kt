package com.exapps.mangaworld.core.data.download

import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskStatusRow
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * B-F3 boot orphan sweep: the pure classifier table plus the sweeper's
 * enumeration/metadata/recheck behaviour over the REAL temp filesystem
 * (DownloadStorage + DownloadOrphanSweeper; only the DAOs are mocked —
 * the fake-DAO suite remains DownloadEngineTest's).
 */
class DownloadOrphanSweepTest {

    // ─── Pure classifier: delete only positive identification ────────────

    private fun candidate(
        directoryName: String = "azora_solo_hash",
        mangaId: String? = "azora_solo",
        sourceId: String? = "azora",
        imported: Boolean = false
    ) = OrphanSweepCandidate(directoryName, mangaId, sourceId, imported)

    /** One unrelated live row, so the empty-table guard does not fire. */
    private val otherRow = mapOf("olympus_other" to "olympus")

    @Test
    fun positiveOrphanWithNoReferencesIsDeleted() {
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = otherRow,
            taskStatusesByMangaId = emptyMap()
        )
        assertEquals(listOf("azora_solo_hash"), result)
    }

    @Test
    fun downloadedRowReferenceKeepsDir() {
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = mapOf("azora_solo" to "azora"),
            taskStatusesByMangaId = emptyMap()
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun downloadedRowWithDifferentSourceStillKeepsDir() {
        // MangaId is the downloaded_manga primary key; source drift in the
        // sidecar copy must never delete a referenced directory.
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = mapOf("azora_solo" to "olympus_old"),
            taskStatusesByMangaId = emptyMap()
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun activeAndFailedTasksKeepDir() {
        for (status in listOf("queued", "running", "paused", "failed")) {
            val result = DownloadOrphanClassifier.orphanDirectories(
                candidates = listOf(candidate()),
                downloadedMangaIds = otherRow,
                taskStatusesByMangaId = mapOf("azora_solo" to listOf(status))
            )
            assertTrue("status $status must keep the dir", result.isEmpty())
        }
    }

    @Test
    fun completedTaskKeepsDir() {
        // Deliberate narrowing: completed-without-row is a row-loss anomaly,
        // never the account-wipe profile (which has no task rows at all).
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = otherRow,
            taskStatusesByMangaId = mapOf("azora_solo" to listOf("completed"))
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun cancelledOnlyTasksDoNotKeepDir() {
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = otherRow,
            taskStatusesByMangaId = mapOf("azora_solo" to listOf("cancelled", "cancelled"))
        )
        assertEquals(listOf("azora_solo_hash"), result)
    }

    @Test
    fun missingOrBlankMetadataIdentityKeepsDir() {
        for (weak in listOf(
            candidate(mangaId = null),
            candidate(mangaId = "  "),
            candidate(sourceId = null),
            candidate(sourceId = ""),
            candidate(sourceId = "unknown")
        )) {
            val result = DownloadOrphanClassifier.orphanDirectories(
                candidates = listOf(weak),
                downloadedMangaIds = otherRow,
                taskStatusesByMangaId = emptyMap()
            )
            assertTrue("weak candidate $weak must be kept", result.isEmpty())
        }
    }

    @Test
    fun importedCandidateIsKept() {
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(
                candidate(
                    directoryName = "imported_solo_42",
                    mangaId = "imported_solo_42",
                    sourceId = "imported",
                    imported = true
                )
            ),
            downloadedMangaIds = otherRow,
            taskStatusesByMangaId = emptyMap()
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun emptyDownloadedTableDeletesNothing() {
        // Empty-table guard: an empty downloaded_manga cannot distinguish
        // wipe leftovers from crash/import recovery dirs.
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate()),
            downloadedMangaIds = emptyMap(),
            taskStatusesByMangaId = emptyMap()
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun legacyTitleNamedOrphanDirIsClassifiedForDeletion() {
        // Directory names are never parsed for identity — the sidecar
        // mangaId decides, so a pre-hashing title-root dir sweeps too.
        val result = DownloadOrphanClassifier.orphanDirectories(
            candidates = listOf(candidate(directoryName = "Solo Leveling")),
            downloadedMangaIds = otherRow,
            taskStatusesByMangaId = emptyMap()
        )
        assertEquals(listOf("Solo Leveling"), result)
    }

    // ─── Sweeper over the real filesystem (mocked DAOs) ───────────────────

    private fun downloadedRow(mangaId: String, sourceId: String = "azora") = DownloadedMangaEntity(
        mangaId = mangaId,
        slug = "solo",
        title = "Solo",
        coverUrl = "",
        sourceId = sourceId
    )

    private fun writeMetadata(dir: File, mangaId: String, source: String) {
        dir.mkdirs()
        File(dir, "metadata.json").writeText(
            JSONObject()
                .put("mangaId", mangaId)
                .put("slug", "solo")
                .put("title", "Solo")
                .put("source", source)
                .toString(2)
        )
        File(dir, "1.jpg").writeText("x")
    }

    private fun taskDaoWith(statuses: List<DownloadTaskStatusRow>): DownloadTaskDao =
        mockk<DownloadTaskDao>().also { dao ->
            coEvery { dao.getAllTaskStatuses() } returns statuses
        }

    private fun sweeper(
        downloadedRows: List<DownloadedMangaEntity>,
        taskDao: DownloadTaskDao = taskDaoWith(emptyList())
    ): DownloadOrphanSweeper {
        val mangaDao = mockk<DownloadedMangaDao>()
        coEvery { mangaDao.getAll() } returns downloadedRows
        return DownloadOrphanSweeper(taskDao, mangaDao)
    }

    @Test
    fun sweepDeletesPositiveOrphanKeepsReferencedUnknownOversizedAndImported() = runBlocking {
        val root = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            val kept = File(root, "azora_kept_hash").also { writeMetadata(it, "azora_kept", "azora") }
            val unknown = File(root, "mystery").apply { mkdirs() }
            val oversized = File(root, "big_hash").apply {
                mkdirs()
                File(this, "metadata.json").writeBytes(ByteArray(1024 * 1024 + 1) { 0x78 })
            }
            val imported = File(root, "imported_solo_7").apply {
                mkdirs()
                File(this, "metadata.json").writeText(
                    JSONObject()
                        .put("id", "imported_solo_7")
                        .put("title", "Solo")
                        .put("sourceId", "imported")
                        .put("isImported", true)
                        .toString()
                )
            }
            File(root, "stray-file").writeText("x")

            val result = sweeper(listOf(downloadedRow("azora_kept"))).sweep(root)

            assertEquals(5, result.scanned)
            assertEquals(1, result.deleted)
            assertFalse(orphan.exists())
            assertTrue(kept.exists())
            assertTrue(unknown.exists())
            assertTrue(oversized.exists())
            assertTrue(imported.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sweepDeletesLegacyTitleRootOrphan() = runBlocking {
        val root = temporaryDirectory()
        try {
            val legacy = File(root, "Solo Leveling").also { writeMetadata(it, "azora_old", "azora") }

            val result = sweeper(listOf(downloadedRow("olympus_other", "olympus"))).sweep(root)

            assertEquals(1, result.scanned)
            assertEquals(1, result.deleted)
            assertFalse(legacy.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sweepDeletesNothingWhenDownloadedTableEmpty() = runBlocking {
        val root = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }

            val result = sweeper(emptyList()).sweep(root)

            assertEquals(1, result.scanned)
            assertEquals(0, result.deleted)
            assertTrue(orphan.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sweepRecheckKeepsDirWhenQueuedTaskLandsMidSweep() = runBlocking {
        val root = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            // First read (initial classification) sees no tasks; the recheck
            // before the delete sees the freshly queued task and must keep.
            val taskDao = mockk<DownloadTaskDao>()
            var calls = 0
            coEvery { taskDao.getAllTaskStatuses() } coAnswers {
                calls++
                if (calls == 1) {
                    emptyList<DownloadTaskStatusRow>()
                } else {
                    listOf(DownloadTaskStatusRow("azora_old", "queued"))
                }
            }

            val result = sweeper(
                downloadedRows = listOf(downloadedRow("olympus_other", "olympus")),
                taskDao = taskDao
            ).sweep(root)

            assertEquals(0, result.deleted)
            assertTrue(orphan.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sweepHoistsDownloadedSnapshotButRechecksTaskStatusesPerTarget() = runBlocking {
        // CODE-F7 F-6: downloaded ids are read once before the loop; the
        // task-status race protection stays per-target fresh (initial
        // classification + one recheck per target). Pins both halves so a
        // future "optimise" that hoists task statuses too fails loudly.
        val root = temporaryDirectory()
        try {
            val first = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            val second = File(root, "azora_old2_hash").also { writeMetadata(it, "azora_old2", "azora") }
            var downloadedCalls = 0
            var taskCalls = 0
            val mangaDao = mockk<DownloadedMangaDao>()
            coEvery { mangaDao.getAll() } coAnswers {
                downloadedCalls++
                listOf(downloadedRow("olympus_other", "olympus"))
            }
            val taskDao = mockk<DownloadTaskDao>()
            coEvery { taskDao.getAllTaskStatuses() } coAnswers {
                taskCalls++
                emptyList<DownloadTaskStatusRow>()
            }
            val sweeper = DownloadOrphanSweeper(taskDao, mangaDao)

            val result = sweeper.sweep(root)

            assertEquals(2, result.deleted)
            assertFalse(first.exists())
            assertFalse(second.exists())
            assertEquals(1, downloadedCalls)
            assertEquals(3, taskCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sweepWithNullOrMissingRootReturnsZero() = runBlocking {
        val root = temporaryDirectory()
        try {
            val sweeper = sweeper(listOf(downloadedRow("azora_kept")))
            assertEquals(OrphanSweepResult(0, 0), sweeper.sweep(null))
            assertEquals(OrphanSweepResult(0, 0), sweeper.sweep(File(root, "missing")))
        } finally {
            root.deleteRecursively()
        }
    }

    // ─── Pending-delete store + boot-lane consumption ─────────────────────

    private fun pendingEntry(name: String, capturedAt: Long = 1_700_000_000_000L) =
        DownloadStorage.PendingDeleteEntry(capturedAt, name)

    @Test
    fun pendingDeleteWriteReadClearRoundTrip() {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            val first = File(root, "azora_old_hash").apply { mkdirs() }
            val second = File(root, "olympus_old_hash").apply { mkdirs() }
            DownloadStorage.recordPendingDeletes(
                store, root,
                listOf(pendingEntry(first.name, 100L), pendingEntry(second.name, 200L))
            )

            val read = DownloadStorage.readPendingDeletes(store, root)
            assertEquals(setOf(first.name, second.name), read.map { it.directoryName }.toSet())
            assertEquals(100L, read.first { it.directoryName == first.name }.capturedAtMillis)
            assertEquals(200L, read.first { it.directoryName == second.name }.capturedAtMillis)
            // Pure membership predicate (the filesystem-sync seam).
            assertTrue(DownloadStorage.isPendingDelete(first.name, read))
            assertFalse(DownloadStorage.isPendingDelete("never_recorded", read))

            // Re-recording the same name keeps the earliest capture.
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry(first.name, 300L)))
            val reread = DownloadStorage.readPendingDeletes(store, root)
            assertEquals(2, reread.size)
            assertEquals(100L, reread.first { it.directoryName == first.name }.capturedAtMillis)

            DownloadStorage.clearPendingDeletes(store, root, listOf(first.name))
            assertEquals(
                listOf(second.name),
                DownloadStorage.readPendingDeletes(store, root).map { it.directoryName }
            )

            DownloadStorage.clearPendingDeletes(store, root, listOf(second.name))
            assertTrue(DownloadStorage.readPendingDeletes(store, root).isEmpty())
            assertFalse(store.exists())
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteEscapeAndMalformedLinesAreDropped() {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            File(root, "valid_hash").mkdirs()
            // A symlink inside the root pointing outside must not validate.
            val outside = temporaryDirectory()
            try {
                File(outside, "1.jpg").writeText("x")
                java.nio.file.Files.createSymbolicLink(
                    File(root, "link_hash").toPath(), outside.toPath()
                )
                val store = DownloadStorage.pendingDeleteStoreFile(internal)
                store.writeText(
                    buildString {
                        appendLine("1700000000000\tvalid_hash")
                        appendLine("1700000000000\t../escape")
                        appendLine("1700000000000\t/abs/outside")
                        appendLine("1700000000000\ta/b")
                        appendLine("1700000000000\t..")
                        appendLine("not-a-timestamp\tother_hash")
                        appendLine("# comment")
                        appendLine("1700000001000\tvalid_hash")
                        appendLine("1700000000000\tlink_hash")
                        appendLine("")
                    }
                )

                val read = DownloadStorage.readPendingDeletes(store, root)

                assertEquals(listOf("valid_hash"), read.map { it.directoryName })
                assertEquals(1_700_000_000_000L, read.single().capturedAtMillis)
                assertTrue(outside.exists())
            } finally {
                outside.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteConsumedEvenWhenDownloadedTableEmpty() = runBlocking {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry(orphan.name)))

            // Empty downloaded_manga: the classifier lane deletes nothing,
            // but coordinator capture is positive identification, so the
            // pending lane still deletes (no DB reference can exist).
            val result = sweeper(emptyList()).sweep(root, store)

            assertEquals(1, result.scanned)
            assertEquals(1, result.deleted)
            assertFalse(orphan.exists())
            assertTrue(DownloadStorage.readPendingDeletes(store, root).isEmpty())
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteForRedownloadedMangaIsKeptAndDelisted() = runBlocking {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry(orphan.name)))

            // New account has since downloaded the same manga: the row
            // reference wins — files preserved, pending entry dropped.
            val result = sweeper(listOf(downloadedRow("azora_old"))).sweep(root, store)

            assertEquals(0, result.deleted)
            assertTrue(orphan.exists())
            assertTrue(DownloadStorage.readPendingDeletes(store, root).isEmpty())
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteWithLiveTaskIsKeptAndDelisted() = runBlocking {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry(orphan.name)))
            val taskDao = taskDaoWith(listOf(DownloadTaskStatusRow("azora_old", "queued")))

            val result = sweeper(
                downloadedRows = listOf(downloadedRow("olympus_other", "olympus")),
                taskDao = taskDao
            ).sweep(root, store)

            assertEquals(0, result.deleted)
            assertTrue(orphan.exists())
            assertTrue(DownloadStorage.readPendingDeletes(store, root).isEmpty())
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteFailureRetainsEntry() = runBlocking {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        val orphan = File(root, "azora_old_hash").also { writeMetadata(it, "azora_old", "azora") }
        try {
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry(orphan.name)))
            // Read-only directory: the unlink of its child must fail for a
            // non-root test runner, simulating a persistent delete failure.
            orphan.setReadOnly()

            val result = sweeper(listOf(downloadedRow("olympus_other", "olympus"))).sweep(root, store)

            assertEquals(0, result.deleted)
            assertTrue(orphan.exists())
            assertEquals(
                listOf(orphan.name),
                DownloadStorage.readPendingDeletes(store, root).map { it.directoryName }
            )
        } finally {
            orphan.setWritable(true)
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    @Test
    fun pendingDeleteForMissingDirectoryIsClearedWithoutDelete() = runBlocking {
        val root = temporaryDirectory()
        val internal = temporaryDirectory()
        try {
            val store = DownloadStorage.pendingDeleteStoreFile(internal)
            DownloadStorage.recordPendingDeletes(store, root, listOf(pendingEntry("already_gone_hash")))

            val result = sweeper(emptyList()).sweep(root, store)

            assertEquals(0, result.deleted)
            assertTrue(DownloadStorage.readPendingDeletes(store, root).isEmpty())
        } finally {
            root.deleteRecursively()
            internal.deleteRecursively()
        }
    }

    private fun temporaryDirectory(): File = File(
        System.getProperty("java.io.tmpdir"),
        "mangaworld-orphan-sweep-test-${System.nanoTime()}"
    ).apply { mkdirs() }
}
