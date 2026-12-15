package com.exapps.mangaworld.presentation.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SYNC-16: reader-triggered sync gates. Chapter-end full pushes are
 * capped at one per 15 min and position pushes at one per 5 min, checked
 * BEFORE the sync call (the manager loads the whole library before its
 * fingerprint debounce). Pure predicates — no ViewModel instantiation
 * (and never `loadChapter`, per the AGENTS.md unit-test trap).
 */
class ReaderSyncGateTest {

    @Test
    fun gateIntervalsMatchSpec() {
        assertEquals(15 * 60_000L, ReaderViewModel.READER_FULL_PUSH_INTERVAL_MS)
        assertEquals(5 * 60_000L, ReaderViewModel.READER_POSITION_PUSH_INTERVAL_MS)
    }

    @Test
    fun firstRunAlwaysPasses() {
        assertTrue(
            ReaderViewModel.shouldRunGatedSync(
                nowMs = 1_000_000L,
                lastRunMs = 0L,
                intervalMs = ReaderViewModel.READER_FULL_PUSH_INTERVAL_MS
            )
        )
    }

    @Test
    fun insideWindowIsGatedBoundaryPasses() {
        val interval = ReaderViewModel.READER_FULL_PUSH_INTERVAL_MS
        val last = 1_000_000L
        assertFalse(
            ReaderViewModel.shouldRunGatedSync(nowMs = last + interval - 1, lastRunMs = last, intervalMs = interval)
        )
        assertTrue(
            ReaderViewModel.shouldRunGatedSync(nowMs = last + interval, lastRunMs = last, intervalMs = interval)
        )
        assertTrue(
            ReaderViewModel.shouldRunGatedSync(nowMs = last + interval + 1, lastRunMs = last, intervalMs = interval)
        )
    }

    @Test
    fun positionGateUsesFiveMinuteInterval() {
        val interval = ReaderViewModel.READER_POSITION_PUSH_INTERVAL_MS
        val last = 5_000_000L
        assertFalse(
            ReaderViewModel.shouldRunGatedSync(nowMs = last + 60_000L, lastRunMs = last, intervalMs = interval)
        )
        assertTrue(
            ReaderViewModel.shouldRunGatedSync(nowMs = last + interval, lastRunMs = last, intervalMs = interval)
        )
    }
}
