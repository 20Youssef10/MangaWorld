package com.exapps.mangaworld.core.data

import com.exapps.mangaworld.core.data.download.ChapterDownloadEngine
import com.exapps.mangaworld.core.data.download.hasStorageReserve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-2C residual pure seams: DB-11 cache-age arithmetic and the NET-11
 * auto-download reserve predicate (worker pre-flight decision). Slice A2
 * adds the DB-11 fallback-detection seam and the DB-06 export-refusal seam.
 */
class ResidualSeamsTest {

    @Test
    fun cacheAgeDaysIsWholeDaysAndNeverNegative() {
        val day = 86_400_000L
        assertEquals(0L, cacheAgeDays(1_000L, 1_000L))
        assertEquals(0L, cacheAgeDays(1_000L + day - 1, 1_000L + day - 1))
        assertEquals(3L, cacheAgeDays(0L, 3 * day + 123L))
        assertEquals(0L, cacheAgeDays(5 * day, 0L)) // clock skew → 0, never negative
    }

    // DB-11 (Slice A2): an unchanged cache stamp after a load means the
    // fallback was served (age surfaced); a replaced/vanished/absent row
    // means a fresh fetch (or nothing cached) — never a false fallback.
    @Test
    fun cacheFallbackAgeDaysOnlyWhenStampUnchanged() {
        val day = 86_400_000L
        val before = 0L
        assertEquals(3L, cacheFallbackAgeDays(before, before, 3 * day + 123L))
        assertEquals(0L, cacheFallbackAgeDays(before, before, before))
        // Fresh fetch re-inserted the row (stamp moved) → not a fallback.
        assertEquals(null, cacheFallbackAgeDays(before, 5L, 5L))
        // No row before, or row vanished after → not a fallback.
        assertEquals(null, cacheFallbackAgeDays(null, before, 3 * day))
        assertEquals(null, cacheFallbackAgeDays(before, null, 3 * day))
        assertEquals(null, cacheFallbackAgeDays(null, null, 3 * day))
    }

    // DB-06 (Slice A2): non-empty targets always refuse; SIZE-unknown (-1)
    // refuses unless the Uri came from this call's CreateDocument picker;
    // a known-empty target is always writable.
    @Test
    fun backupExportRefusalMatrix() {
        assertTrue(shouldRefuseBackupExport(1L, createdByPicker = false))
        assertTrue(shouldRefuseBackupExport(1L, createdByPicker = true))
        assertTrue(shouldRefuseBackupExport(-1L, createdByPicker = false))
        assertFalse(shouldRefuseBackupExport(-1L, createdByPicker = true))
        assertFalse(shouldRefuseBackupExport(0L, createdByPicker = false))
        assertFalse(shouldRefuseBackupExport(0L, createdByPicker = true))
    }

    @Test
    fun storageReserveMatchesEngineFloor() {
        assertTrue(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES))
        assertTrue(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES + 1))
        assertFalse(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES - 1))
        assertFalse(hasStorageReserve(0L))
    }
}
