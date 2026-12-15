package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.data.ReadingPositionSyncManager
import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-11/U-12 — tombstone predicates + push guards.
 *
 * Restore-vs-resurrect and position newest-wins go through the pure
 * [FirebaseSyncMerge] predicates the sync/restore paths delegate to.
 * No MockK, no Firestore, no Room — the predicates are the logic under test.
 */
class SyncTombstoneTest {

    private fun annotation(updatedAt: Long = 100L) = ReaderAnnotationEntity(
        mangaId = "m1",
        chapterUrl = "http://example/ch1",
        pageIndex = 0,
        note = "note",
        isBookmarked = true,
        updatedAt = updatedAt
    )

    private fun tombstonesOf(vararg tombstones: SyncTombstone): Map<String, SyncTombstone> =
        FirebaseSyncMerge.newestTombstones(tombstones.toList())

    // ─── isTombstoned — equal timestamps suppress ─────────────────────────

    @Test
    fun tombstone_newerThanRow_suppresses() {
        val map = tombstonesOf(SyncTombstone("favorites", "m1", deletedAt = 200L))
        assertTrue(FirebaseSyncMerge.isTombstoned("favorites", "m1", 100L, map))
    }

    @Test
    fun tombstone_equalToRow_suppresses() {
        // deletedAt >= updatedAt — the tombstone wins ties (restore≠resurrect).
        val map = tombstonesOf(SyncTombstone("favorites", "m1", deletedAt = 100L))
        assertTrue(FirebaseSyncMerge.isTombstoned("favorites", "m1", 100L, map))
    }

    @Test
    fun tombstone_olderThanRow_keeps() {
        val map = tombstonesOf(SyncTombstone("favorites", "m1", deletedAt = 50L))
        assertFalse(FirebaseSyncMerge.isTombstoned("favorites", "m1", 100L, map))
    }

    @Test
    fun tombstone_missing_keeps() {
        assertFalse(FirebaseSyncMerge.isTombstoned("favorites", "m1", 100L, emptyMap()))
    }

    // ─── Annotation dual-scheme (FS-9) ────────────────────────────────────

    @Test
    fun annotation_legacyTombstone_suppresses() {
        // The old pull only checked the new scheme; legacy deletions came back.
        val entity = annotation(updatedAt = 100L)
        val map = tombstonesOf(
            SyncTombstone("readerAnnotations", FirebaseSyncMerge.legacyAnnotationDocId(entity), deletedAt = 200L)
        )
        assertTrue(FirebaseSyncMerge.isAnnotationTombstoned(entity, map))
    }

    @Test
    fun annotation_newTombstone_suppresses() {
        val entity = annotation(updatedAt = 100L)
        val map = tombstonesOf(
            SyncTombstone("readerAnnotations", FirebaseSyncMerge.annotationDocId(entity), deletedAt = 200L)
        )
        assertTrue(FirebaseSyncMerge.isAnnotationTombstoned(entity, map))
    }

    @Test
    fun annotation_olderTombstone_keeps() {
        val entity = annotation(updatedAt = 100L)
        val map = tombstonesOf(
            SyncTombstone("readerAnnotations", FirebaseSyncMerge.legacyAnnotationDocId(entity), deletedAt = 50L)
        )
        assertFalse(FirebaseSyncMerge.isAnnotationTombstoned(entity, map))
    }

    // ─── newestTombstones — newest per key wins ───────────────────────────

    @Test
    fun newestTombstones_picksMaxDeletedAt() {
        val map = tombstonesOf(
            SyncTombstone("favorites", "m1", deletedAt = 100L),
            SyncTombstone("favorites", "m1", deletedAt = 300L),
            SyncTombstone("favorites", "m2", deletedAt = 50L)
        )
        assertEquals(300L, map["favorites|m1"]!!.deletedAt)
        assertEquals(50L, map["favorites|m2"]!!.deletedAt)
    }

    // ─── FS-1 push guard (entity rows) ────────────────────────────────────

    @Test
    fun shouldPushLocal_newer_pushes() {
        assertTrue(FirebaseSyncMerge.shouldPushLocal(localTs = 200L, remoteTs = 100L))
    }

    @Test
    fun shouldPushLocal_equal_keepsCloud() {
        assertFalse(FirebaseSyncMerge.shouldPushLocal(localTs = 100L, remoteTs = 100L))
    }

    @Test
    fun shouldPushLocal_stale_skips() {
        assertFalse(FirebaseSyncMerge.shouldPushLocal(localTs = 50L, remoteTs = 100L))
    }

    @Test
    fun shouldPushLocal_absentRemote_pushes() {
        assertTrue(FirebaseSyncMerge.shouldPushLocal(localTs = 50L, remoteTs = null))
    }

    // ─── U-12 position push guard (mirror of pull) ────────────────────────

    @Test
    fun shouldPushPosition_newer_pushes() {
        assertTrue(ReadingPositionSyncManager.shouldPushPosition(200L, 100L))
    }

    @Test
    fun shouldPushPosition_stale_skips() {
        assertFalse(ReadingPositionSyncManager.shouldPushPosition(50L, 100L))
    }

    @Test
    fun shouldPushPosition_equal_keepsCloud() {
        assertFalse(ReadingPositionSyncManager.shouldPushPosition(100L, 100L))
    }

    @Test
    fun shouldPushPosition_absentRemote_pushes() {
        assertTrue(ReadingPositionSyncManager.shouldPushPosition(50L, null))
    }

    @Test
    fun positionNewestWins_byTimestampNotPushOrder() {
        // Device A pushes at t=200; device B's stale snapshot (t=100) pushes
        // later — the guard must still skip B's older value.
        assertFalse(ReadingPositionSyncManager.shouldPushPosition(100L, 200L))
        assertTrue(ReadingPositionSyncManager.shouldPushPosition(200L, 100L))
    }

    // ─── SYNC-11: milli-direct position keys + dual lookup ───────────────

    @Test
    fun positionKeyMilli_distinctWhereFloatRenderingCollapses() {
        // Date-shaped magnitude: milli values 1 apart must never share a key
        // (their Float renderings at this scale are not milli-exact).
        val a = ReadingPositionSyncManager.positionKeyMilli("m", 20_000_000L)
        val b = ReadingPositionSyncManager.positionKeyMilli("m", 20_000_001L)
        assertEquals("m_20000000", a)
        assertEquals("m_20000001", b)
        assertFalse(a == b)
        // Realistic chapters keep the legacy rendering available for lookup.
        assertEquals(
            "m_12.5",
            ReadingPositionSyncManager.legacyPositionKey("m", 12_500L)
        )
    }

    @Test
    fun remotePositionUpdatedAt_dualLookupTakesNewestOfEitherKey() {
        val milliKey = ReadingPositionSyncManager.positionKeyMilli("m", 12_500L)
        val legacyKey = ReadingPositionSyncManager.legacyPositionKey("m", 12_500L)
        // Old-build copy only (legacy key): its timestamp is respected.
        assertEquals(
            300L,
            ReadingPositionSyncManager.remotePositionUpdatedAt(
                mapOf(legacyKey to 300L), milliKey, legacyKey
            )
        )
        // Both keys present: the NEWEST blocks the push, whichever scheme.
        assertEquals(
            400L,
            ReadingPositionSyncManager.remotePositionUpdatedAt(
                mapOf(milliKey to 200L, legacyKey to 400L), milliKey, legacyKey
            )
        )
        assertEquals(
            400L,
            ReadingPositionSyncManager.remotePositionUpdatedAt(
                mapOf(milliKey to 400L, legacyKey to 200L), milliKey, legacyKey
            )
        )
        // Absent under both keys: push allowed.
        assertTrue(
            ReadingPositionSyncManager.remotePositionUpdatedAt(emptyMap(), milliKey, legacyKey) == null
        )
    }

    // ─── SYNC-04: chunk plan dedupe (monotonic union) ────────────────────

    private fun progress(mangaId: String, milli: Long, page: Int = 0, updatedAt: Long = 100L) =
        com.exapps.mangaworld.core.data.local.entity.ReadingProgressEntity(
            mangaId = mangaId,
            chapterNumberMilli = milli,
            currentPage = page,
            totalPages = 10,
            updatedAt = updatedAt
        )

    @Test
    fun planPositionChunks_noKeyAppearsInTwoChunks() {
        // 201 distinct positions + a duplicate of the first (layout-shift
        // shape): the plan must contain each key exactly once.
        val positions = (0 until 201).map { progress("m$it", 1000L) } +
            progress("m0", 1000L, page = 99)
        val chunks = ReadingPositionSyncManager.planPositionChunks(positions, chunkSize = 200)
        assertEquals(listOf(200, 1), chunks.map { it.size })
        val keys = chunks.flatten().map { it.mangaId to it.chapterNumberMilli }
        assertEquals(201, keys.size)
        assertEquals(201, keys.toSet().size)
        // First occurrence wins.
        assertEquals(0, chunks.flatten().first { it.mangaId == "m0" }.currentPage)
    }

    @Test
    fun dedupePositionsByNewest_picksMaxUpdatedAtAcrossChunks() {
        val stale = progress("m", 1000L, updatedAt = 100L)
        val fresh = progress("m", 1000L, updatedAt = 300L)
        val other = progress("m", 2000L, updatedAt = 50L)
        val deduped = ReadingPositionSyncManager.dedupePositionsByNewest(listOf(stale, other, fresh))
        assertEquals(2, deduped.size)
        assertEquals(fresh, deduped.first { it.chapterNumberMilli == 1000L })
    }

    // ─── SYNC-12: watermark only on cleanup success ──────────────────────

    @Test
    fun shouldStampPositionWatermark_onlyOnCleanupSuccess() {
        assertTrue(ReadingPositionSyncManager.shouldStampPositionWatermark(cleanupSucceeded = true))
        assertFalse(ReadingPositionSyncManager.shouldStampPositionWatermark(cleanupSucceeded = false))
    }

    // ─── SYNC-16 pull cache + SYNC-10 truncation predicate ───────────────

    @Test
    fun shouldPullPositions_cacheGateAndForce() {
        val interval = ReadingPositionSyncManager.POSITION_PULL_CACHE_MS
        val uid = "uid-1"
        // First pull ever (no cache entry) runs.
        assertTrue(
            ReadingPositionSyncManager.shouldPullPositions(
                nowMs = 10_000L, lastPullMs = 0L, lastPullUid = null, uid = uid, force = false
            )
        )
        // Inside the window for the same account: cached.
        assertFalse(
            ReadingPositionSyncManager.shouldPullPositions(
                nowMs = 10_000L + interval - 1, lastPullMs = 10_000L, lastPullUid = uid, uid = uid, force = false
            )
        )
        // At the boundary: runs again.
        assertTrue(
            ReadingPositionSyncManager.shouldPullPositions(
                nowMs = 10_000L + interval, lastPullMs = 10_000L, lastPullUid = uid, uid = uid, force = false
            )
        )
        // Account switch invalidates; force (destructive restore) bypasses.
        assertTrue(
            ReadingPositionSyncManager.shouldPullPositions(
                nowMs = 10_001L, lastPullMs = 10_000L, lastPullUid = "uid-2", uid = uid, force = false
            )
        )
        assertTrue(
            ReadingPositionSyncManager.shouldPullPositions(
                nowMs = 10_001L, lastPullMs = 10_000L, lastPullUid = uid, uid = uid, force = true
            )
        )
    }

    @Test
    fun isPullTruncated_fullPageAtCapOnly() {
        assertTrue(ReadingPositionSyncManager.isPullTruncated(pages = 500, lastPageSize = 50, pageSize = 50, maxPages = 500))
        // Partial final page = exhausted collection, not truncation.
        assertFalse(ReadingPositionSyncManager.isPullTruncated(pages = 500, lastPageSize = 49, pageSize = 50, maxPages = 500))
        assertFalse(ReadingPositionSyncManager.isPullTruncated(pages = 499, lastPageSize = 50, pageSize = 50, maxPages = 500))
    }
}
