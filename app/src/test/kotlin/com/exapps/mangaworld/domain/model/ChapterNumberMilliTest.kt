package com.exapps.mangaworld.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F7 (Room v18): pins the milli codec contract from the design section 6.1
 * table. Expected values are computed from the binary values, not from
 * decimal intuition — in particular 10.1235f rounds DOWN because the stored
 * binary32 value sits just below the decimal tie, and 20240101f snaps to the
 * nearest binary32 integer (20240100) before conversion.
 */
class ChapterNumberMilliTest {

    private fun assertMilli(expected: Long, actual: Long?) {
        assertEquals(expected, actual!!)
    }

    @Test
    fun fromFloat_tableValues() {
        val cases = listOf(
            0f to 0L,
            -0.0f to 0L,
            0.5f to 500L,
            10.5f to 10500L,
            10.1f to 10100L,
            0.1f to 100L,
            0.001f to 1L,
            10.125f to 10125L,
            1234.5678f to 1234568L,
            10.1234f to 10123L,
            10.1235f to 10123L,
            2.5f to 2500L,
            7.5f to 7500L,
            -1.5f to -1500L,
            -10.5f to -10500L,
            10.49f to 10490L,
            10.51f to 10510L
        )
        cases.forEach { (input, expected) ->
            assertEquals("fromFloat($input)", expected, ChapterNumberMilli.fromFloat(input)!!)
        }
        // "10.10" parses to the same binary32 as 10.1; a Double narrowed to
        // Float converges on the same milli — the F7 convergence assertion.
        assertMilli(10100L, ChapterNumberMilli.fromFloat("10.10".toFloat()))
        assertMilli(10100L, ChapterNumberMilli.fromFloat(10.1.toFloat()))
    }

    @Test
    fun fromFloat_dateShapedValueDoesNotOverflow() {
        // Binary32 cannot represent 20240101 exactly (spacing is 2 there):
        // the Float literal snaps to 20240100, and conversion follows the
        // binary value. The Double path keeps the exact integer. Both fit
        // comfortably in Long milli (the Int-milli overflow the design
        // rejected would have broken the Double-shaped value).
        assertMilli(20240100000L, ChapterNumberMilli.fromFloat(20240101f))
        assertMilli(20240101000L, ChapterNumberMilli.fromDouble(20240101.0))
    }

    @Test
    fun fromFloatAndFromDouble_rejectNonFiniteAndOutOfRange() {
        assertNull(ChapterNumberMilli.fromFloat(Float.NaN))
        assertNull(ChapterNumberMilli.fromFloat(Float.POSITIVE_INFINITY))
        assertNull(ChapterNumberMilli.fromFloat(Float.NEGATIVE_INFINITY))
        assertNull(ChapterNumberMilli.fromDouble(Double.NaN))
        assertNull(ChapterNumberMilli.fromDouble(Double.POSITIVE_INFINITY))
        assertNull(ChapterNumberMilli.fromDouble(1e20))
        assertNull(ChapterNumberMilli.fromDouble(-1e20))
    }

    @Test
    fun fromDouble_binaryTieRoundsDownForFloatButUpForDouble() {
        // Pins the binary-value semantics: 10.1235f is just below the tie,
        // while the binary64 nearest to 10.1235 is just above it.
        assertMilli(10123L, ChapterNumberMilli.fromFloat(10.1235f))
        assertMilli(10124L, ChapterNumberMilli.fromDouble(10.1235))
    }

    @Test
    fun roundTrip_tableMilliValues() {
        val millis = listOf(0L, 1L, 100L, 500L, 10100L, 10125L, 10500L, 2500L, 1234568L, -1500L, -10500L, 10490L, 10510L)
        millis.forEach { milli ->
            assertEquals("roundTrip($milli)", milli, ChapterNumberMilli.fromFloat(ChapterNumberMilli.toFloat(milli))!!)
        }
    }

    @Test
    fun sampledRange_fromDoubleConverges() {
        // The design section 2 convergence claim over a sampled range:
        // every milli value in range survives Double -> milli, both signs.
        for (m in 0..2_000_000 step 137) {
            assertTrue(
                "fromDouble($m)",
                ChapterNumberMilli.fromDouble(m / 1000.0) == m.toLong()
            )
        }
        for (m in -2_000_000..0 step 137) {
            assertTrue(
                "fromDouble($m)",
                ChapterNumberMilli.fromDouble(m / 1000.0) == m.toLong()
            )
        }
    }

    @Test
    fun sampledRange_floatRoundTripConverges() {
        for (m in 0..2_000_000 step 137) {
            assertTrue(
                "floatRoundTrip($m)",
                ChapterNumberMilli.fromFloat(ChapterNumberMilli.toFloat(m.toLong())) == m.toLong()
            )
        }
    }
}
