package com.exapps.mangaworld.core.data

import com.exapps.mangaworld.domain.model.MangaCollection
import io.mockk.mockk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F-cluster (backup & restore) pure-logic tests. The managers' DataStore /
 * SharedPreferences / Room backends are untestable on JVM, so everything
 * asserted here goes through the internal merge/parse helpers; the thin
 * storage wrappers are covered by inspection + CI lint.
 */
class BackupMergeLogicTest {

    private val collections = CollectionManager(mockk(relaxed = true))
    private val bookmarks = BookmarkManager(mockk(relaxed = true))
    private val stats = ReadingStatsStore(mockk(relaxed = true))
    private val backup = LocalBackupManager(
        context = mockk(relaxed = true),
        database = FakeMangaDatabase(),
        favoriteDao = mockk(relaxed = true),
        historyDao = mockk(relaxed = true),
        readChapterDao = mockk(relaxed = true),
        progressDao = mockk(relaxed = true),
        annotationDao = mockk(relaxed = true),
        readingStatsStore = mockk(relaxed = true),
        collectionManager = mockk(relaxed = true),
        bookmarkManager = mockk(relaxed = true),
        settingsRepository = mockk(relaxed = true),
        pluginIndex = mockk(relaxed = true),
        pluginSyncScheduler = mockk(relaxed = true),
        downloadTaskDao = mockk(relaxed = true),
        pluginStore = mockk(relaxed = true)
    )

    // ─── BK-1 collections ─────────────────────────────────────────────────

    @Test
    fun mergeCollections_newestWinsKeepsOrderAndAppends() {
        val existing = listOf(
            MangaCollection("c1", "Old", mangaIds = listOf("m1"), updatedAt = 100L),
            MangaCollection("c2", "Keep", mangaIds = listOf("m2"), updatedAt = 100L)
        )
        val incoming = listOf(
            MangaCollection("c1", "New", mangaIds = listOf("m1", "m3"), updatedAt = 200L),
            MangaCollection("c3", "Added", mangaIds = listOf("m9"), updatedAt = 50L)
        )
        val merged = collections.mergeCollections(existing, incoming)
        assertEquals(listOf("c1", "c2", "c3"), merged.map { it.id })
        assertEquals("New", merged[0].name)
        assertEquals(listOf("m1", "m3"), merged[0].mangaIds)
        assertEquals("Keep", merged[1].name)
    }

    @Test
    fun mergeCollections_staleIncomingDoesNotClobber() {
        val existing = listOf(MangaCollection("c1", "Fresh", updatedAt = 500L))
        val merged = collections.mergeCollections(
            existing,
            listOf(MangaCollection("c1", "Stale", updatedAt = 100L))
        )
        assertEquals("Fresh", merged.single().name)
    }

    // DB-14 (Slice A2): restore merges honour the 500-collection cap
    // (existing order kept first; the newest tail truncates).
    @Test
    fun mergeCollections_capsAtMaxCollections() {
        val existing = (0 until 501).map { MangaCollection("c$it", "T$it") }
        val merged = collections.mergeCollections(existing, emptyList())
        assertEquals(500, merged.size)
        assertEquals("c0", merged.first().id)
    }

    // ─── BK-1 bookmarks ───────────────────────────────────────────────────

    @Test
    fun mergeBookmarks_unionsByIdIncomingWins() {
        val existing = listOf(
            Bookmark("b1", "m1", "ch1", 3, "old note"),
            Bookmark("b2", "m1", "ch2", 0)
        )
        val incoming = listOf(
            Bookmark("b1", "m1", "ch1", 3, "edited note"),
            Bookmark("b3", "m1", "ch9", 1)
        )
        val merged = bookmarks.mergeBookmarks(existing, incoming)
        assertEquals(listOf("b1", "b2", "b3"), merged.map { it.id })
        assertEquals("edited note", merged[0].note)
    }

    // DB-14 (Slice A2): restore merges honour the 5000-per-manga bookmark cap.
    @Test
    fun mergeBookmarks_capsAtMaxPerManga() {
        val existing = (0 until 5001).map { Bookmark("b$it", "m1", "ch$it", 0) }
        val merged = bookmarks.mergeBookmarks(existing, emptyList())
        assertEquals(5000, merged.size)
    }

    // DB-14 (Slice A2): saved-filter ids are UUIDs — rapid successive saves
    // can no longer collide (timestamp ids overwrote same-millisecond saves).
    @Test
    fun newSavedFilterId_isUniqueAndPrefixed() {
        val first = SavedFiltersManager.newSavedFilterId()
        val second = SavedFiltersManager.newSavedFilterId()
        assertTrue(first.startsWith("filter_"))
        assertFalse(first == second)
    }

    // ─── BK-2 enabledSources guard ────────────────────────────────────────

    @Test
    fun effectiveEnabledSources_absentKeepsStored() {
        with(backup) {
            assertEquals(
                setOf("azora", "asq3"),
                JSONObject().effectiveEnabledSources(setOf("azora", "asq3"))
            )
        }
    }

    @Test
    fun effectiveEnabledSources_presentEmptyHonorsExplicitDisableAll() {
        with(backup) {
            val json = JSONObject().put("enabledSources", org.json.JSONArray())
            assertTrue(json.effectiveEnabledSources(setOf("azora")).isEmpty())
        }
    }

    @Test
    fun effectiveEnabledSources_presentValuesWin() {
        with(backup) {
            val json = JSONObject().put("enabledSources", org.json.JSONArray(listOf("asq3")))
            assertEquals(setOf("asq3"), json.effectiveEnabledSources(setOf("azora")))
        }
    }

    @Test
    fun effectiveEnabledSources_capsRunawayArrayAt1000() {
        with(backup) {
            val many = (0 until 1500).map { "source$it" }
            val json = JSONObject().put("enabledSources", org.json.JSONArray(many))
            assertEquals(1000, json.effectiveEnabledSources(emptySet()).size)
        }
    }

    // ─── BK-4 stats merge ─────────────────────────────────────────────────

    @Test
    fun mergeIntMapJson_takesPerDateMax() {
        val merged = JSONObject(stats.mergeIntMapJson(
            """{"2026-09-10":5,"2026-09-11":3}""",
            """{"2026-09-11":7,"2026-09-12":2}"""
        ))
        assertEquals(5, merged.getInt("2026-09-10"))
        assertEquals(7, merged.getInt("2026-09-11"))
        assertEquals(2, merged.getInt("2026-09-12"))
    }

    @Test
    fun mergeLongMapJson_takesPerDateMaxAndToleratesGarbage() {
        val merged = JSONObject(stats.mergeLongMapJson("not-json", """{"2026-09-11":9000}"""))
        assertEquals(9000L, merged.getLong("2026-09-11"))
    }

    @Test
    fun mergeIntMapJson_dropsNonDateKeysAndNegativeValues() {
        val merged = JSONObject(stats.mergeIntMapJson(
            """{"2026-09-10":5,"not-a-date":99}""",
            """{"2026-09-11":-3,"2026-09-12":2}"""
        ))
        assertEquals(5, merged.getInt("2026-09-10"))
        assertEquals(0, merged.getInt("2026-09-11"))
        assertEquals(2, merged.getInt("2026-09-12"))
        assertTrue(!merged.has("not-a-date"))
    }

    // ─── 2026-12-15 stats input bound (parse-before-filter hardening) ─────
    // Mirrors ReadingStatsStore.MAX_DAILY_STATS_JSON_CHARS (128 KiB): the
    // constant is private to the store, so pin the value here — if the cap
    // changes, this boundary test must change with it, loudly.

    private val statsCapChars = 128 * 1024

    /** A >cap JSON object string built programmatically (no giant literals). */
    private fun overCapStatsJson(): String = buildString {
        append("{")
        repeat(20_000) { append("\"2026-09-10\":1,") }
        append("\"2026-09-11\":2}")
    }

    @Test
    fun mergeIntMapJson_overCapIncomingKeepsLocal() {
        val overCap = overCapStatsJson()
        assertTrue(overCap.length > statsCapChars)
        // Over-cap incoming contributes nothing (the malformed-incoming
        // behaviour): local entries survive, incoming key never appears.
        val merged = JSONObject(stats.mergeIntMapJson(
            """{"2026-09-10":5}""",
            overCap
        ))
        assertEquals(5, merged.getInt("2026-09-10"))
        assertTrue(!merged.has("2026-09-11"))
        assertEquals(1, merged.length())
    }

    @Test
    fun mergeLongMapJson_overCapIncomingKeepsLocal() {
        val overCap = overCapStatsJson()
        assertTrue(overCap.length > statsCapChars)
        val merged = JSONObject(stats.mergeLongMapJson(
            """{"2026-09-10":5000}""",
            overCap
        ))
        assertEquals(5000L, merged.getLong("2026-09-10"))
        assertTrue(!merged.has("2026-09-11"))
        assertEquals(1, merged.length())
    }

    @Test
    fun mergeIntMapJson_overCapLocalKeptVerbatim() {
        val overCapLocal = overCapStatsJson()
        assertTrue(overCapLocal.length > statsCapChars)
        // Over-cap stored blob is kept exactly as stored: the merge is a
        // no-op for this key rather than emptying legitimate stats (and
        // the valid incoming entry is not merged in).
        assertEquals(
            overCapLocal,
            stats.mergeIntMapJson(overCapLocal, """{"2026-09-12":3}""")
        )
        // Both sides over cap: still the stored blob, verbatim.
        assertEquals(
            overCapLocal,
            stats.mergeIntMapJson(overCapLocal, overCapStatsJson())
        )
    }

    @Test
    fun mergeLongMapJson_overCapLocalKeptVerbatim() {
        val overCapLocal = overCapStatsJson()
        assertTrue(overCapLocal.length > statsCapChars)
        assertEquals(
            overCapLocal,
            stats.mergeLongMapJson(overCapLocal, """{"2026-09-12":3000}""")
        )
    }

    @Test
    fun mergeIntMapJson_atCapValidIncomingPreserved() {
        // Exactly at the cap (whitespace-padded to the boundary): parses
        // normally and its entries merge in.
        val base = """{"2026-09-11":7}"""
        val atCap = base.dropLast(1) + " ".repeat(statsCapChars - base.length) + "}"
        assertEquals(statsCapChars, atCap.length)
        val merged = JSONObject(stats.mergeIntMapJson(
            """{"2026-09-10":5}""",
            atCap
        ))
        assertEquals(5, merged.getInt("2026-09-10"))
        assertEquals(7, merged.getInt("2026-09-11"))
    }

    @Test
    fun mergeIntMapJson_oneCharOverCapIncomingIgnored() {
        // One char past the cap flips the incoming side to "contributes
        // nothing" — the boundary is a hard pre-parse length check.
        val base = """{"2026-09-11":7}"""
        val overCap = base.dropLast(1) + " ".repeat(statsCapChars - base.length + 1) + "}"
        assertEquals(statsCapChars + 1, overCap.length)
        val merged = JSONObject(stats.mergeIntMapJson(
            """{"2026-09-10":5}""",
            overCap
        ))
        assertEquals(5, merged.getInt("2026-09-10"))
        assertTrue(!merged.has("2026-09-11"))
    }

    // ─── 2026-12-15 stored-blob guard (record / prune / display) ─────────
    // DataStore is untestable on JVM, so these pin the extracted pure
    // helpers the production paths delegate to: null is the abort signal
    // and the DataStore callers assign only non-null results, leaving
    // the stored string untouched on over-cap. Over-cap inputs are the
    // programmatic overCapStatsJson() / at-cap padding above.

    @Test
    fun parseMapBounded_overCapIsNullMalformedIsEmpty() {
        assertNull(stats.parseMapBounded(overCapStatsJson()))
        assertTrue(stats.parseMapBounded("not-json")!!.isEmpty())
        assertEquals(5, stats.parseMapBounded("""{"2026-09-10":5}""")!!["2026-09-10"])
        assertNull(stats.parseLongMapBounded(overCapStatsJson()))
        assertTrue(stats.parseLongMapBounded("not-json")!!.isEmpty())
        assertEquals(5000L, stats.parseLongMapBounded("""{"2026-09-10":5000}""")!!["2026-09-10"])
    }

    @Test
    fun updatedPagesJson_overCapStoredReturnsNullSoCallerWritesNothing() {
        val overCap = overCapStatsJson()
        assertTrue(overCap.length > statsCapChars)
        // recordPageRead assigns only a non-null result; null here is
        // exactly its abort-without-writing branch, so the stored
        // over-cap string is never replaced by a singleton map.
        assertNull(stats.updatedPagesJson(overCap, "2026-09-10", 3))
    }

    @Test
    fun updatedPagesJson_oneCharOverCapStoredReturnsNull() {
        val base = """{"2026-09-10":5}"""
        val overCap = base.dropLast(1) + " ".repeat(statsCapChars - base.length + 1) + "}"
        assertEquals(statsCapChars + 1, overCap.length)
        assertNull(stats.updatedPagesJson(overCap, "2026-09-10", 3))
    }

    @Test
    fun updatedPagesJson_atCapStoredStillUpdatesNormally() {
        val base = """{"2026-09-10":5}"""
        val atCap = base.dropLast(1) + " ".repeat(statsCapChars - base.length) + "}"
        assertEquals(statsCapChars, atCap.length)
        val updated = JSONObject(stats.updatedPagesJson(atCap, "2026-09-10", 3)!!)
        assertEquals(8, updated.getInt("2026-09-10"))
    }

    @Test
    fun updatedPagesJson_underCapAddsToExistingDay() {
        val updated = JSONObject(stats.updatedPagesJson(
            """{"2026-09-10":5,"2026-09-11":2}""", "2026-09-10", 3)!!)
        assertEquals(8, updated.getInt("2026-09-10"))
        assertEquals(2, updated.getInt("2026-09-11"))
    }

    @Test
    fun updatedPagesJson_malformedStoredHealsToSingletonAsBefore() {
        // Short garbage keeps its pre-guard behaviour: empty base plus
        // today, overwriting the garbage. Only over-cap aborts.
        val updated = JSONObject(stats.updatedPagesJson("not-json", "2026-09-10", 3)!!)
        assertEquals(3, updated.getInt("2026-09-10"))
        assertEquals(1, updated.length())
    }

    @Test
    fun updatedTimeJson_overCapStoredReturnsNullSoCallerWritesNothing() {
        assertNull(stats.updatedTimeJson(overCapStatsJson(), "2026-09-10", 3000L))
    }

    @Test
    fun updatedTimeJson_underCapAddsAndMalformedHeals() {
        val updated = JSONObject(stats.updatedTimeJson(
            """{"2026-09-10":5000}""", "2026-09-10", 3000L)!!)
        assertEquals(8000L, updated.getLong("2026-09-10"))
        val healed = JSONObject(stats.updatedTimeJson("not-json", "2026-09-10", 3000L)!!)
        assertEquals(3000L, healed.getLong("2026-09-10"))
        assertEquals(1, healed.length())
    }

    @Test
    fun prunedStatsJson_overCapOnEitherSideReturnsNull() {
        val overCap = overCapStatsJson()
        val healthy = """{"2026-09-10":5}"""
        // Either side over-cap aborts the whole prune: pruneOldStats
        // writes neither key on null, so the healthy side is untouched too.
        assertNull(stats.prunedStatsJson(overCap, healthy, "2026-09-01"))
        assertNull(stats.prunedStatsJson(healthy, overCap, "2026-09-01"))
        assertNull(stats.prunedStatsJson(overCap, overCap, "2026-09-01"))
    }

    @Test
    fun prunedStatsJson_underCapDropsOldEntriesOnly() {
        val pruned = stats.prunedStatsJson(
            """{"2026-01-01":9,"2026-09-10":5}""",
            """{"2026-01-01":9000,"2026-09-10":5000}""",
            "2026-09-01"
        )!!
        val pages = JSONObject(pruned.first)
        assertEquals(5, pages.getInt("2026-09-10"))
        assertTrue(!pages.has("2026-01-01"))
        val time = JSONObject(pruned.second)
        assertEquals(5000L, time.getLong("2026-09-10"))
        assertTrue(!time.has("2026-01-01"))
    }

    @Test
    fun prunedStatsJson_malformedStoredHealsToEmptyAsBefore() {
        val pruned = stats.prunedStatsJson("not-json", "not-json", "2026-09-01")!!
        assertEquals("{}", pruned.first)
        assertEquals("{}", pruned.second)
    }

    @Test
    fun parseDailyStats_overCapSideDisplaysEmptyOtherSideStillShows() {
        val overCap = overCapStatsJson()
        val pagesOver = stats.parseDailyStats(overCap, """{"2026-09-10":5000}""")
        assertEquals(1, pagesOver.size)
        assertEquals("2026-09-10", pagesOver[0].date)
        assertEquals(0, pagesOver[0].pagesRead)
        assertEquals(5000L, pagesOver[0].readingTimeMs)

        val timeOver = stats.parseDailyStats("""{"2026-09-10":7}""", overCap)
        assertEquals(1, timeOver.size)
        assertEquals(7, timeOver[0].pagesRead)
        assertEquals(0L, timeOver[0].readingTimeMs)

        assertTrue(stats.parseDailyStats(overCap, overCap).isEmpty())
    }

    @Test
    fun parseDailyStats_atCapStoredStillParsesNormally() {
        val base = """{"2026-09-10":7}"""
        val atCap = base.dropLast(1) + " ".repeat(statsCapChars - base.length) + "}"
        assertEquals(statsCapChars, atCap.length)
        val rows = stats.parseDailyStats(atCap, """{"2026-09-10":5000}""")
        assertEquals(1, rows.size)
        assertEquals(7, rows[0].pagesRead)
        assertEquals(5000L, rows[0].readingTimeMs)
    }

    @Test
    fun parseDailyStats_malformedAndAbsentFallbackStayEmpty() {
        // "[]" is the dailyStats flow's absent-key fallback; both it and
        // short garbage keep the pre-guard empty-display behaviour.
        assertTrue(stats.parseDailyStats("not-json", "[]").isEmpty())
        assertTrue(stats.parseDailyStats("[]", "[]").isEmpty())
    }

    // ACC-08: the pure reset key list removes totals, streaks, last-read
    // date and both daily blobs — every flow then reads its zero default,
    // so nothing of the outgoing account can display or push onwards.
    @Test
    fun removeReadingStats_clearsTotalsStreaksAndDailyMaps() {
        val prefs = androidx.datastore.preferences.core.preferencesOf(
            ReadingStatsStore.totalReadingTimeKey to 123_456L,
            ReadingStatsStore.dailyPagesKey to """{"2026-09-10":7}""",
            ReadingStatsStore.dailyTimeKey to """{"2026-09-10":5000}""",
            ReadingStatsStore.lastReadDateKey to "2026-09-10",
            ReadingStatsStore.currentStreakKey to 4,
            ReadingStatsStore.longestStreakKey to 9,
            ReadingStatsStore.totalMangaReadKey to 42
        ).toMutablePreferences()

        prefs.removeReadingStats()

        assertNull(prefs[ReadingStatsStore.totalReadingTimeKey])
        assertNull(prefs[ReadingStatsStore.dailyPagesKey])
        assertNull(prefs[ReadingStatsStore.dailyTimeKey])
        assertNull(prefs[ReadingStatsStore.lastReadDateKey])
        assertNull(prefs[ReadingStatsStore.currentStreakKey])
        assertNull(prefs[ReadingStatsStore.longestStreakKey])
        assertNull(prefs[ReadingStatsStore.totalMangaReadKey])
    }

    @Test
    fun mergeLastReadDate_picksLaterDate() {
        assertEquals("2026-09-12", stats.mergeLastReadDate("2026-09-10", "2026-09-12"))
        assertEquals("2026-09-10", stats.mergeLastReadDate("2026-09-10", ""))
        assertEquals("", stats.mergeLastReadDate("", ""))
    }
}
