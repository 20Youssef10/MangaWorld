package com.exapps.mangaworld.domain.model

import kotlin.math.floor

/**
 * Canonical chapter-number key: decimal chapter x 1000, rounded half away from
 * zero in binary64. Float/Double are accepted only at this seam and converted
 * via Double (never Float arithmetic: 0.1f-type error must not be amplified).
 * Returns null for non-finite or out-of-range input; callers skip the write
 * (repository) or drop the row (backup/sync pull). Negative values are preserved
 * (guest-shaped data exists today; see design section 5 E-3). -0.0 maps to 0.
 */
object ChapterNumberMilli {
    const val SCALE = 1000.0

    /** Largest |chapter| accepted: milli must fit comfortably in a Long. */
    const val MAX_ABS_CHAPTER = 9.0e12

    fun fromFloat(f: Float): Long? = fromDouble(f.toDouble())

    fun fromDouble(d: Double): Long? {
        if (!d.isFinite() || d > MAX_ABS_CHAPTER || d < -MAX_ABS_CHAPTER) return null
        val scaled = d * SCALE
        val rounded = if (scaled >= 0) floor(scaled + 0.5) else -floor(-scaled + 0.5)
        return rounded.toLong()
    }

    fun toFloat(milli: Long): Float = milli / 1000f
    fun toDouble(milli: Long): Double = milli / 1000.0
}
