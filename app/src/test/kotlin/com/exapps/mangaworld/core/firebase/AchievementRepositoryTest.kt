package com.exapps.mangaworld.core.firebase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure mapping/merge seams of [AchievementRepository]: Firestore doc maps in,
 * display models out. No Firestore instance is touched — the streams
 * themselves are thin snapshot-listener plumbing over these functions, and
 * the ViewModel tests cover their rendering with mocked repositories.
 */
class AchievementRepositoryTest {

    private fun definitionFields(metric: String = "TOTAL_PAGES", threshold: Number = 100) = mapOf<String, Any?>(
        "title" to "دودة الكتب",
        "description" to "اقرأ 100 صفحة",
        "icon" to "📚",
        "metric" to metric,
        "threshold" to threshold,
        "order" to 2L,
        "isActive" to true,
    )

    @Test
    fun parseDefinition_acceptsServerDoc() {
        val parsed = parseAchievementDefinition("bookworm", definitionFields())
        assertEquals("bookworm", parsed?.id)
        assertEquals("TOTAL_PAGES", parsed?.metric)
        assertEquals(100, parsed?.threshold)
        assertEquals(2, parsed?.order)
        assertTrue(parsed?.isActive == true)
    }

    @Test
    fun parseDefinition_rejectsUnknownMetricAndBadThreshold() {
        assertNull(parseAchievementDefinition("x", definitionFields(metric = "PAGES_PER_HOUR")))
        assertNull(parseAchievementDefinition("x", definitionFields(threshold = 0)))
        assertNull(parseAchievementDefinition("x", definitionFields().minus("title")))
        assertNull(parseAchievementDefinition("", definitionFields()))
    }

    @Test
    fun parseProgress_skipsMetricsDocAndReadsAward() {
        assertNull(parseUserAchievementProgress("_metrics", mapOf("totalPagesRead" to 5L)))
        val progress = parseUserAchievementProgress(
            "bookworm",
            mapOf("achievementId" to "bookworm", "value" to 120L, "awarded" to true, "awardedAt" to 42L),
        )
        assertEquals(120, progress?.value)
        assertTrue(progress?.awarded == true)
        assertEquals(42L, progress?.awardedAt)
    }

    @Test
    fun parseMetrics_defaultsMissingDocToZero() {
        assertEquals(AchievementMetrics(), parseAchievementMetrics(null))
        val metrics = parseAchievementMetrics(
            mapOf("totalPagesRead" to 7L, "totalChaptersRead" to 3.0, "pagesOnBestDay" to 9L, "longestStreakDays" to 4L),
        )
        assertEquals(7, metrics.totalPagesRead)
        assertEquals(3, metrics.totalChaptersRead)
        assertEquals(9, metrics.pagesOnBestDay)
        assertEquals(4, metrics.longestStreakDays)
    }

    @Test
    fun mergeAchievementUi_ordersFiltersInactiveAndDefaultsMissingProgress() {
        val defs = listOf(
            AchievementDefinition("b", "B", "d", "x", "TOTAL_PAGES", 10, order = 2),
            AchievementDefinition("a", "A", "d", "x", "TOTAL_CHAPTERS", 1, order = 1),
            AchievementDefinition("off", "Off", "d", "x", "STREAK_DAYS", 7, order = 0, isActive = false),
        )
        val progress = listOf(
            UserAchievementProgress("a", value = 1, awarded = true, awardedAt = 5L),
            UserAchievementProgress("ghost", value = 99, awarded = true),
        )
        val merged = mergeAchievementUi(defs, progress)
        assertEquals(listOf("a", "b"), merged.map { it.definition.id })
        assertTrue(merged[0].isUnlocked)
        // No progress doc → zero, not awarded (fresh-user rendering).
        assertEquals(0, merged[1].progress.value)
        assertTrue(!merged[1].isUnlocked)
    }
}
