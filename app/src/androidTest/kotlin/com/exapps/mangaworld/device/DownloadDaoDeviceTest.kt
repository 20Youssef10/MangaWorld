package com.exapps.mangaworld.device

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.entity.DownloadBatchEntity
import com.exapps.mangaworld.core.data.local.entity.DownloadTaskEntity
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * DL fix round (H-4): real-SQLite coverage of the download DAO predicates
 * the JVM fakes mirror — `clearCompleted` after the batch GC, the GC
 * child-task sweep, and the Round-2 account-switch contracts
 * (the three abstract deletes inside one `withTransaction`, mirroring
 * the coordinator wipe shape — Round-3 D-1/B-F1 — plus
 * `hasDownloadData`). Mirrored by
 * `DownloadEngineTest`'s fake-DAO cases on the JVM; this suite proves the
 * SQL itself, which no fake can.
 */
@RunWith(AndroidJUnit4::class)
class DownloadDaoDeviceTest {

    private lateinit var db: MangaDatabase

    @Before
    fun openDb() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MangaDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun closeDb() {
        db.close()
    }

    private fun task(
        id: String,
        status: String,
        batchId: String? = null,
        failureNotified: Boolean = false,
        updatedAt: Long = 1_000L
    ) = DownloadTaskEntity(
        id = id,
        mangaId = "azora_solo",
        mangaTitle = "Solo",
        chapterUrl = "https://x.com/solo/$id",
        sourceId = "azora",
        batchId = batchId,
        targetDir = "/downloads/azora_solo/$id",
        status = status,
        failureNotified = failureNotified,
        createdAt = updatedAt,
        updatedAt = updatedAt
    )

    private fun batch(
        id: String,
        notified: Boolean,
        updatedAt: Long
    ) = DownloadBatchEntity(
        id = id,
        mangaId = "azora_solo",
        mangaTitle = "Solo",
        totalChapters = 2,
        completionNotified = notified,
        createdAt = updatedAt,
        updatedAt = updatedAt
    )

    @Test
    fun clearCompletedClearsTasksWhoseBatchWasGcDeleted() = runTest {
        val tasks = db.downloadTaskDao()
        val batches = db.downloadBatchDao()
        batches.upsert(batch("gc_gone", notified = true, updatedAt = 1_000L))
        tasks.upsert(task("c1", "completed", batchId = "gc_gone"))
        tasks.upsert(task("f1", "failed", batchId = "gc_gone"))
        tasks.upsert(task("q1", "queued", batchId = "gc_gone"))

        // Simulate the pre-fix GC: parent row deleted, children stranded.
        assertEquals(1, batches.deleteTerminalBefore(2_000L))
        assertNull(batches.getById("gc_gone"))
        assertNotNull(tasks.getById("c1"))

        tasks.clearCompleted()

        assertNull(tasks.getById("c1"))
        assertNull(tasks.getById("f1"))
        assertNotNull(tasks.getById("q1")) // non-terminal is never cleared
    }

    @Test
    fun clearCompletedKeepsTasksOfUnnotifiedBatch() = runTest {
        val tasks = db.downloadTaskDao()
        val batches = db.downloadBatchDao()
        batches.upsert(batch("pending", notified = false, updatedAt = 1_000L))
        tasks.upsert(task("c1", "completed", batchId = "pending"))
        tasks.upsert(task("f1", "failed", batchId = "pending"))

        tasks.clearCompleted()

        assertNotNull(tasks.getById("c1"))
        assertNotNull(tasks.getById("f1"))

        batches.upsert(batch("pending", notified = true, updatedAt = 2_000L))
        tasks.clearCompleted()

        assertNull(tasks.getById("c1"))
        assertNull(tasks.getById("f1"))
    }

    @Test
    fun gcSweepDeletesTerminalChildrenWithTheirBatch() = runTest {
        val tasks = db.downloadTaskDao()
        val batches = db.downloadBatchDao()
        batches.upsert(batch("old", notified = true, updatedAt = 1_000L))
        batches.upsert(batch("recent", notified = true, updatedAt = 9_000L))
        tasks.upsert(task("c1", "completed", batchId = "old"))
        tasks.upsert(task("f1", "failed", batchId = "old"))
        tasks.upsert(task("q1", "queued", batchId = "old"))
        tasks.upsert(task("c2", "completed", batchId = "recent"))

        // The manager wraps this pair in one transaction; at DAO level the
        // two statements must agree on the cutoff.
        assertEquals(2, tasks.deleteTerminalForGc(5_000L))
        assertEquals(1, batches.deleteTerminalBefore(5_000L))

        assertNull(tasks.getById("c1"))
        assertNull(tasks.getById("f1"))
        assertNotNull(tasks.getById("q1"))
        assertNotNull(tasks.getById("c2"))
        assertNull(batches.getById("old"))
        assertNotNull(batches.getById("recent"))
    }

    @Test
    fun deleteAllDownloadsAndHasDownloadDataSpanAllTables() = runTest {
        val tasks = db.downloadTaskDao()
        assertFalse(tasks.hasDownloadData())

        db.downloadBatchDao().upsert(batch("b1", notified = false, updatedAt = 1_000L))
        tasks.upsert(task("t1", "failed", batchId = "b1"))
        db.downloadedMangaDao().upsert(
            DownloadedMangaEntity(mangaId = "azora_solo", slug = "solo", title = "Solo", coverUrl = "https://cdn.x.com/cover.jpg", sourceId = "azora")
        )
        assertTrue(tasks.hasDownloadData())

        // Coordinator shape (Round-3 D-1/B-F1): the three abstract
        // deletes inside one ambient transaction — the plain
        // deleteAllDownloads() helper is not transactional standalone.
        db.withTransaction {
            tasks.deleteAllTasks()
            tasks.deleteAllBatches()
            tasks.deleteAllDownloadedManga()
        }

        assertFalse(tasks.hasDownloadData())
        assertNull(tasks.getById("t1"))
        assertNull(db.downloadBatchDao().getById("b1"))
        assertNull(db.downloadedMangaDao().get("azora_solo"))
    }
}
