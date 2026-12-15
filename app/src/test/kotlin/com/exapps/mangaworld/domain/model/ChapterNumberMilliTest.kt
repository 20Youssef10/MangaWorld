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

    // CODE-F7 F-1/F-4: milli / 1000f converted the Long to Float first, which
    // is lossy above 2^24 milli (chapter 16777.216). The Double-division form
    // must reproduce the Float a reachable milli came from. Expected values
    // below are the correctly rounded binary32 of milli/1000 (probe-checked);
    // each labelled case diverged under the old Long->Float-then-divide form.
    @Test
    fun toFloat_boundaryAroundTwoPow24Milli() {
        val cases = listOf(
            16777215L to 16777.21484375f,   // 2^24 - 1: exact under both forms
            16777216L to 16777.216796875f,  // 2^24
            16777217L to 16777.216796875f,  // same Float: spacing is 2 milli here
            16777219L to 16777.21875f,      // old form gave 16777.220703125f
            16777501L to 16777.501953125f   // old form gave 16777.5f
        )
        cases.forEach { (milli, expected) ->
            assertEquals(
                "toFloat($milli)",
                expected.toBits(),
                ChapterNumberMilli.toFloat(milli).toBits()
            )
        }
        // Below/at the spacing boundary the landing milli round-trips exactly;
        // 16777219 is the first milli above 2^24 whose old rendering drifted.
        assertMilli(16777215L, ChapterNumberMilli.fromFloat(ChapterNumberMilli.toFloat(16777215L)))
        assertMilli(16777219L, ChapterNumberMilli.fromFloat(ChapterNumberMilli.toFloat(16777219L)))
    }

    @Test
    fun toFloat_dateShapedFloatsRoundTripThroughMilli() {
        // Date-shaped integers are the reader-fallback misparse class. The
        // first three diverged under the old form (e.g. 20240000f rendered
        // back as 20239998f); 20240101f itself is not representable in
        // binary32 and snaps to 20240100f before conversion, so the identity
        // is pinned against the snapped value that actually arrives.
        val floats = listOf(20240000f, 20240086f, 20240170f, 20240101f, -20240000f)
        floats.forEach { f ->
            val milli = ChapterNumberMilli.fromFloat(f)!!
            assertEquals(
                "dateShaped roundTrip($f via $milli)",
                f.toBits(),
                ChapterNumberMilli.toFloat(milli).toBits()
            )
        }
        assertMilli(20240100000L, ChapterNumberMilli.fromFloat(20240101f))
    }

    @Test
    fun sampledRange_floatToMilliToFloatIdentityAboveTwoPow24() {
        // The wire-freeze invariant itself, sampled past 2^24 milli: every
        // Float produced from a milli must render back to itself after a
        // Float -> milli -> toFloat round trip (the landing milli may differ
        // from the seed milli above the spacing boundary; the Float must not).
        for (m in 0..20_000_000 step 137) {
            val f = ChapterNumberMilli.toFloat(m.toLong())
            assertTrue(
                "floatIdentity($m)",
                ChapterNumberMilli.toFloat(ChapterNumberMilli.fromFloat(f)!!).toBits() == f.toBits()
            )
        }
        for (m in -20_000_000..0 step 137) {
            val f = ChapterNumberMilli.toFloat(m.toLong())
            assertTrue(
                "floatIdentity($m)",
                ChapterNumberMilli.toFloat(ChapterNumberMilli.fromFloat(f)!!).toBits() == f.toBits()
            )
        }
    }
}
