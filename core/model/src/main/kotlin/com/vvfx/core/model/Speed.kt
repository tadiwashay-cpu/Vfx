package com.vvfx.core.model

import kotlin.math.roundToLong

/**
 * A clip that plays its source at a constant speed. Its length on the timeline is the trimmed
 * source length divided by [speed]; keyframes, fades and effects stay in timeline time.
 */
interface Retimed {
    /** 0.5 plays at half speed (twice as long on the timeline), 2 at double speed. */
    val speed: Float
    /** With a changed speed, keep the sound's pitch; false lets it rise and fall with the speed, like tape. */
    val keepPitch: Boolean
    val trimInUs: Long
    val trimOutUs: Long
    val sourceDurationUs: Long

    val isRetimed: Boolean get() = speed != 1f
}

/** Conversions between source time and timeline time at a constant speed. */
object Speed {
    const val MIN = 0.1f
    const val MAX = 10f

    /** Quick choices in the speed editor. */
    val presets = listOf(0.25f, 0.5f, 1f, 1.5f, 2f, 4f)

    fun clamp(speed: Float): Float = if (speed.isNaN()) 1f else speed.coerceIn(MIN, MAX)

    /** Timeline length of [sourceUs] of media played at [speed]. */
    fun timelineSpan(sourceUs: Long, speed: Float): Long = if (speed == 1f) sourceUs else (sourceUs / speed.toDouble()).roundToLong()

    /** Source media covered by [timelineUs] of timeline at [speed]. */
    fun sourceSpan(timelineUs: Long, speed: Float): Long = if (speed == 1f) timelineUs else (timelineUs * speed.toDouble()).roundToLong()

    /** "50%", "2×" style label for the timeline and the speed editor. */
    fun label(speed: Float): String = when {
        speed == 1f -> "100%"
        speed < 1f -> "%.0f%%".format(speed * 100)
        speed == speed.toInt().toFloat() -> "%d×".format(speed.toInt())
        else -> "%.2f×".format(speed).replace(Regex("0+×$"), "×").replace(".×", "×")
    }
}
