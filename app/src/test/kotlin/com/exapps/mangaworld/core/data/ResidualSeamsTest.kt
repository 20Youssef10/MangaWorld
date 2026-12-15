package com.exapps.mangaworld.core.data

import com.exapps.mangaworld.core.data.download.ChapterDownloadEngine
import com.exapps.mangaworld.core.data.download.hasStorageReserve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-2C residual pure seams: DB-11 cache-age arithmetic and the NET-11
 * auto-download reserve predicate (worker pre-flight decision).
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

    @Test
    fun storageReserveMatchesEngineFloor() {
        assertTrue(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES))
        assertTrue(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES + 1))
        assertFalse(hasStorageReserve(ChapterDownloadEngine.MIN_FREE_BYTES - 1))
        assertFalse(hasStorageReserve(0L))
    }
}
