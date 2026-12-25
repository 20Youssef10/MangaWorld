package com.exapps.mangaworld.presentation.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure seams behind the wave-2 Arabic relativisation of guest date strings
 * (detail chapter rows + Latest rows): unit selection from epoch, and the
 * English "N <unit> ago" fallback parse. Formatting itself (plurals) is
 * resource-driven and covered by the resource compiler.
 */
class RelativeTimeFormatTest {

    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val hour = 60L * minute
    private val day = 24L * hour

    @Test
    fun epochUnderAnHourReadsMinutes() {
        assertEquals(
            RelativeAmount(1, RelativeTimeUnit.MINUTES),
            relativeAmountFromEpoch(now - 30_000L, now)
        )
        assertEquals(
            RelativeAmount(45, RelativeTimeUnit.MINUTES),
            relativeAmountFromEpoch(now - 45 * minute, now)
        )
    }

    @Test
    fun epochUnderADayReadsHours() {
        assertEquals(
            RelativeAmount(3, RelativeTimeUnit.HOURS),
            relativeAmountFromEpoch(now - 3 * hour, now)
        )
    }

    @Test
    fun epochUnderAMonthReadsDays() {
        assertEquals(
            RelativeAmount(12, RelativeTimeUnit.DAYS),
            relativeAmountFromEpoch(now - 12 * day, now)
        )
    }

    @Test
    fun epochUnderAYearReadsMonths() {
        assertEquals(
            RelativeAmount(5, RelativeTimeUnit.MONTHS),
            relativeAmountFromEpoch(now - 150 * day, now)
        )
    }

    @Test
    fun epochYearsReadYears() {
        // The reported device string: "2 years ago".
        assertEquals(
            RelativeAmount(2, RelativeTimeUnit.YEARS),
            relativeAmountFromEpoch(now - 730 * day, now)
        )
    }

    @Test
    fun futureEpochClampsToOneMinute() {
        assertEquals(
            RelativeAmount(1, RelativeTimeUnit.MINUTES),
            relativeAmountFromEpoch(now + day, now)
        )
    }

    @Test
    fun englishAgoParsesAllUnits() {
        assertEquals(RelativeAmount(1, RelativeTimeUnit.MINUTES), parseEnglishRelativeAgo("1 minute ago"))
        assertEquals(RelativeAmount(2, RelativeTimeUnit.MINUTES), parseEnglishRelativeAgo("2 minutes ago"))
        assertEquals(RelativeAmount(5, RelativeTimeUnit.HOURS), parseEnglishRelativeAgo("5 hours ago"))
        assertEquals(RelativeAmount(1, RelativeTimeUnit.DAYS), parseEnglishRelativeAgo("1 day ago"))
        assertEquals(RelativeAmount(14, RelativeTimeUnit.DAYS), parseEnglishRelativeAgo("2 weeks ago"))
        assertEquals(RelativeAmount(11, RelativeTimeUnit.MONTHS), parseEnglishRelativeAgo("11 months ago"))
        assertEquals(RelativeAmount(2, RelativeTimeUnit.YEARS), parseEnglishRelativeAgo("2 years ago"))
        assertEquals(RelativeAmount(1, RelativeTimeUnit.YEARS), parseEnglishRelativeAgo("1 Year Ago"))
    }

    @Test
    fun englishAgoRejectsNonMatchingShapes() {
        assertNull(parseEnglishRelativeAgo("منذ سنتين"))
        assertNull(parseEnglishRelativeAgo("2024-12-11"))
        assertNull(parseEnglishRelativeAgo("years ago"))
        assertNull(parseEnglishRelativeAgo(""))
    }

    @Test
    fun epochWinsOverRawText() {
        assertEquals(
            RelativeAmount(2, RelativeTimeUnit.YEARS),
            relativeAmount(now - 730 * day, "2 years ago", now)
        )
        assertEquals(
            RelativeAmount(2, RelativeTimeUnit.YEARS),
            relativeAmount(null, "2 years ago", now)
        )
        assertNull(relativeAmount(null, "منذ سنتين", now))
    }
}
