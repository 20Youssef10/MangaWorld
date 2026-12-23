package com.exapps.mangaworld.presentation.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VM-11: pure reader helpers extracted for JVM testability (companion
 * precedent: ReaderSyncGateTest). No ViewModel instantiation and never
 * `loadChapter` (AGENTS.md unit-test trap) — these pin the extracted
 * seams directly: the next-chapter prefetch dedup guard and the fallback
 * chapter-number parser.
 */
class ReaderHelpersTest {

    // ─── PrefetchGuard ───

    @Test
    fun prefetchGuard_firstBeginClaims_andConcurrentSameUrlDeduped() {
        val guard = PrefetchGuard()
        assertTrue(guard.begin("https://x.com/next"))
        assertTrue(guard.isInFlight("https://x.com/next"))
        assertFalse(guard.isPrefetched("https://x.com/next"))
        // A concurrent call for the same URL is deduped while in flight.
        assertFalse(guard.begin("https://x.com/next"))
    }

    @Test
    fun prefetchGuard_failedFinishReleasesForRetry() {
        val guard = PrefetchGuard()
        assertTrue(guard.begin("https://x.com/next"))
        // VM-09: a failed/empty fetch must NOT suppress the next attempt.
        guard.finish("https://x.com/next", success = false)
        assertFalse(guard.isInFlight("https://x.com/next"))
        assertFalse(guard.isPrefetched("https://x.com/next"))
        assertTrue(guard.begin("https://x.com/next"))
    }

    @Test
    fun prefetchGuard_successfulFinishMarksPrefetchedForSession() {
        val guard = PrefetchGuard()
        assertTrue(guard.begin("https://x.com/next"))
        guard.finish("https://x.com/next", success = true)
        assertFalse(guard.isInFlight("https://x.com/next"))
        assertTrue(guard.isPrefetched("https://x.com/next"))
        assertFalse(guard.begin("https://x.com/next"))
    }

    @Test
    fun prefetchGuard_differentUrlsClaimIndependently() {
        val guard = PrefetchGuard()
        assertTrue(guard.begin("https://x.com/a"))
        assertTrue(guard.begin("https://x.com/b"))
        guard.finish("https://x.com/a", success = true)
        assertTrue(guard.isPrefetched("https://x.com/a"))
        assertTrue(guard.isInFlight("https://x.com/b"))
        assertFalse(guard.isPrefetched("https://x.com/b"))
    }

    @Test
    fun prefetchGuard_resetClearsPrefetchedAndInFlight() {
        val guard = PrefetchGuard()
        assertTrue(guard.begin("https://x.com/next"))
        guard.finish("https://x.com/next", success = true)
        assertTrue(guard.begin("https://x.com/other"))
        guard.reset()
        assertFalse(guard.isPrefetched("https://x.com/next"))
        assertFalse(guard.isInFlight("https://x.com/other"))
        // A new chapter re-claims from scratch.
        assertTrue(guard.begin("https://x.com/next"))
    }

    // ─── parseFallbackChapterNumber ───

    @Test
    fun parseFallback_canonicalExactLastSegment() {
        assertEquals(12f, ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/abc/12"))
        assertEquals(12.5f, ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/abc/12.5"))
        // Trailing slash: the canonical leg trims it before parsing.
        assertEquals(12f, ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/abc/12/"))
    }

    @Test
    fun parseFallback_regexStripFallbackLeg() {
        // Canonical leg rejects the non-numeric last segment; the fallback
        // strips every non [0-9.] character from it.
        assertEquals(
            12f,
            ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/chapter-12-special")
        )
    }

    @Test
    fun parseFallback_noDigitsYieldsZero() {
        assertEquals(0f, ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/title-only"))
        assertEquals(0f, ReaderViewModel.parseFallbackChapterNumber(""))
        // Multi-dot segment: neither leg can parse a Float.
        assertEquals(0f, ReaderViewModel.parseFallbackChapterNumber("https://x.com/manga/abc/12.5.6"))
    }
}
