package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong

/** Interpolation used for the segment that starts at a keyframe. */
@Serializable
enum class Easing(val label: String) {
    LINEAR("Linear"),
    EASE_IN("Ease in"),
    EASE_OUT("Ease out"),
    EASE_IN_OUT("Ease in-out"),
    BACK_OUT("Overshoot"),
    HOLD("Hold"),

    /** Custom bezier from the graph editor: the segment follows the keyframes' [TemporalEase] handles. */
    BEZIER("Custom");

    /** Maps linear progress [t] in 0..1 to eased progress. */
    fun apply(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return when (this) {
            LINEAR -> x
            EASE_IN -> x * x * x
            EASE_OUT -> 1f - (1f - x).pow(3)
            EASE_IN_OUT -> if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).pow(3) / 2f
            BACK_OUT -> {
                val c1 = 1.70158f
                val c3 = c1 + 1f
                1f + c3 * (x - 1f).pow(3) + c1 * (x - 1f).pow(2)
            }
            HOLD -> if (x >= 1f) 1f else 0f
            // Needs the keyframes' handles; AnimatableProperty evaluates it.
            BEZIER -> x
        }
    }

    companion object {
        /** Easings offered as one-tap presets (custom bezier comes from the graph editor). */
        val presets: List<Easing> = entries.filter { it != BEZIER }
    }
}

/**
 * Temporal ease of one side of a keyframe, as in a compositor's graph editor: the curve leaves
 * (or arrives at) the keyframe at [speed] property units per second, and its bezier handle
 * reaches [influence] of the way toward the neighbouring keyframe.
 */
@Serializable
data class TemporalEase(
    val speed: Float,
    val influence: Float = DEFAULT_INFLUENCE,
) {
    fun clamped(): TemporalEase = copy(influence = influence.coerceIn(MIN_INFLUENCE, 1f))

    companion object {
        const val MIN_INFLUENCE = 0.01f
        const val DEFAULT_INFLUENCE = 1f / 3f

        /** Zero speed with a third influence: a compositor's "easy ease". */
        val EASY = TemporalEase(0f, DEFAULT_INFLUENCE)
    }
}

/** One-tap ease operations on a keyframe, as in the graph editor's buttons. */
enum class KeyframeEase(val label: String) {
    EASY_EASE("Easy ease"),
    EASE_IN("Ease in"),
    EASE_OUT("Ease out"),
    LINEAR("Linear"),
    HOLD("Hold"),
}

/** A value pinned at [timeUs], measured from the start of the owning clip. */
@Serializable
data class Keyframe(
    val timeUs: Long,
    val value: Float,
    /** Interpolation of the segment that starts here. */
    val easing: Easing = Easing.EASE_IN_OUT,
    /** Handle arriving at this keyframe; used when the segment before it is [Easing.BEZIER]. */
    val inEase: TemporalEase? = null,
    /** Handle leaving this keyframe; used when [easing] is [Easing.BEZIER]. */
    val outEase: TemporalEase? = null,
)

/**
 * A float property that is either static ([value]) or animated by a sorted list of [keyframes].
 * Once a property has keyframes the static value is ignored for evaluation.
 */
@Serializable
data class AnimatableProperty(
    val value: Float,
    val keyframes: List<Keyframe> = emptyList(),
) {
    val isAnimated: Boolean get() = keyframes.isNotEmpty()

    fun valueAt(timeUs: Long): Float {
        val kfs = keyframes
        if (kfs.isEmpty()) return value
        if (timeUs <= kfs.first().timeUs) return kfs.first().value
        if (timeUs >= kfs.last().timeUs) return kfs.last().value
        // Binary search for the segment [i, i+1] containing timeUs.
        var lo = 0
        var hi = kfs.lastIndex
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (kfs[mid].timeUs <= timeUs) lo = mid else hi = mid
        }
        val a = kfs[lo]
        val b = kfs[hi]
        val span = (b.timeUs - a.timeUs).toFloat()
        if (span <= 0f) return b.value
        if (a.easing == Easing.BEZIER) {
            val (out, inn) = segmentHandles(lo)
            return BezierSegment.value(a.timeUs, a.value, b.timeUs, b.value, out, inn, timeUs)
        }
        val t = a.easing.apply((timeUs - a.timeUs) / span)
        return a.value + (b.value - a.value) * t
    }

    // region Graph editor --------------------------------------------------------------------------

    /**
     * Rate of change at [timeUs] in units per second. At a keyframe this is the speed leaving it
     * (or arriving, for the last one), as a graph editor's speed graph shows.
     */
    fun speedAt(timeUs: Long): Float {
        val kfs = keyframes
        if (kfs.size < 2 || timeUs < kfs.first().timeUs || timeUs > kfs.last().timeUs) return 0f
        var i = kfs.indexOfLast { it.timeUs <= timeUs }.coerceIn(0, kfs.lastIndex - 1)
        if (timeUs == kfs.last().timeUs) i = kfs.lastIndex - 1
        val a = kfs[i]
        val b = kfs[i + 1]
        if (b.timeUs <= a.timeUs) return 0f
        if (a.easing == Easing.HOLD) return 0f
        if (a.easing == Easing.BEZIER) {
            val (out, inn) = segmentHandles(i)
            return BezierSegment.slope(a.timeUs, a.value, b.timeUs, b.value, out, inn, timeUs)
        }
        // Presets: central difference inside the segment.
        val h = max(1L, (b.timeUs - a.timeUs) / 2000)
        val t0 = (timeUs - h).coerceIn(a.timeUs, b.timeUs)
        val t1 = (timeUs + h).coerceIn(a.timeUs, b.timeUs)
        if (t1 <= t0) return 0f
        val span = (b.timeUs - a.timeUs).toFloat()
        val v0 = a.value + (b.value - a.value) * a.easing.apply((t0 - a.timeUs) / span)
        val v1 = a.value + (b.value - a.value) * a.easing.apply((t1 - a.timeUs) / span)
        return (v1 - v0) / ((t1 - t0) / 1_000_000f)
    }

    /**
     * Handles of the segment starting at keyframe [i]: (leaving [i], arriving at [i]+1). Custom
     * segments use the stored eases (linear where missing); presets are expressed as the bezier
     * handles that match (or closely approximate) them, so dragging a handle starts from the
     * curve that is showing.
     */
    fun segmentHandles(i: Int): Pair<TemporalEase, TemporalEase> {
        val a = keyframes[i]
        val b = keyframes[i + 1]
        val seconds = ((b.timeUs - a.timeUs) / 1_000_000f).coerceAtLeast(1e-6f)
        val slope = (b.value - a.value) / seconds
        val third = TemporalEase.DEFAULT_INFLUENCE
        return when (a.easing) {
            Easing.BEZIER -> (a.outEase ?: TemporalEase(slope, third)).clamped() to (b.inEase ?: TemporalEase(slope, third)).clamped()
            Easing.LINEAR -> TemporalEase(slope, third) to TemporalEase(slope, third)
            Easing.EASE_IN -> TemporalEase(0f, third) to TemporalEase(3f * slope, third)
            Easing.EASE_OUT -> TemporalEase(3f * slope, third) to TemporalEase(0f, third)
            Easing.EASE_IN_OUT -> TemporalEase(0f, 0.65f) to TemporalEase(0f, 0.65f)
            Easing.BACK_OUT -> TemporalEase(slope * 1.56f / 0.34f, 0.34f) to TemporalEase(0f, 0.36f)
            Easing.HOLD -> TemporalEase(0f, third) to TemporalEase(0f, third)
        }
    }

    /** Moves keyframe [index] to [timeUs] and [newValue], keeping it between its neighbours. */
    fun moveKeyframe(index: Int, timeUs: Long, newValue: Float): AnimatableProperty {
        if (index !in keyframes.indices) return this
        val lo = if (index > 0) keyframes[index - 1].timeUs + MIN_KEYFRAME_GAP_US else 0L
        val hi = if (index < keyframes.lastIndex) keyframes[index + 1].timeUs - MIN_KEYFRAME_GAP_US else Long.MAX_VALUE
        val t = if (hi < lo) keyframes[index].timeUs else timeUs.coerceIn(lo, hi)
        return copy(keyframes = keyframes.mapIndexed { i, k -> if (i == index) k.copy(timeUs = t, value = newValue) else k })
    }

    /** Sets the handle leaving keyframe [index]; the segment after it becomes a custom bezier. */
    fun withOutEase(index: Int, ease: TemporalEase): AnimatableProperty {
        if (index !in 0 until keyframes.lastIndex) return this
        val list = keyframes.toMutableList()
        val (_, currentIn) = segmentHandles(index)
        if (list[index].easing != Easing.BEZIER) list[index + 1] = list[index + 1].copy(inEase = currentIn)
        list[index] = list[index].copy(easing = Easing.BEZIER, outEase = ease.clamped())
        return copy(keyframes = list)
    }

    /** Sets the handle arriving at keyframe [index]; the segment before it becomes a custom bezier. */
    fun withInEase(index: Int, ease: TemporalEase): AnimatableProperty {
        if (index !in 1..keyframes.lastIndex) return this
        val list = keyframes.toMutableList()
        val (currentOut, _) = segmentHandles(index - 1)
        if (list[index - 1].easing != Easing.BEZIER) list[index - 1] = list[index - 1].copy(easing = Easing.BEZIER, outEase = currentOut)
        list[index] = list[index].copy(inEase = ease.clamped())
        return copy(keyframes = list)
    }

    /** One-tap ease on keyframe [index], like a graph editor's ease buttons. */
    fun applyEase(index: Int, kind: KeyframeEase): AnimatableProperty {
        if (index !in keyframes.indices) return this
        return when (kind) {
            KeyframeEase.EASY_EASE -> withInEase(index, TemporalEase.EASY).withOutEase(index, TemporalEase.EASY)
            KeyframeEase.EASE_IN -> withInEase(index, TemporalEase.EASY)
            KeyframeEase.EASE_OUT -> withOutEase(index, TemporalEase.EASY)
            KeyframeEase.LINEAR -> {
                var r = this
                if (index > 0) r = r.withInEase(index, TemporalEase(segmentSlope(index - 1)))
                if (index < keyframes.lastIndex) r = r.withOutEase(index, TemporalEase(segmentSlope(index)))
                r
            }
            KeyframeEase.HOLD -> copy(keyframes = keyframes.mapIndexed { i, k -> if (i == index) k.copy(easing = Easing.HOLD) else k })
        }
    }

    /** Average speed of the segment starting at [i], units per second. */
    fun segmentSlope(i: Int): Float {
        val a = keyframes[i]
        val b = keyframes[i + 1]
        val seconds = ((b.timeUs - a.timeUs) / 1_000_000f).coerceAtLeast(1e-6f)
        return (b.value - a.value) / seconds
    }

    // endregion

    /** Keyframe within [toleranceUs] of [timeUs], if any. */
    fun keyframeNear(timeUs: Long, toleranceUs: Long = KEYFRAME_TOLERANCE_US): Keyframe? =
        keyframes.minByOrNull { abs(it.timeUs - timeUs) }?.takeIf { abs(it.timeUs - timeUs) <= toleranceUs }

    /**
     * Sets the property's value at [timeUs]. Static properties change their base value; animated
     * properties update the keyframe at that time or insert a new one.
     */
    fun withValueAt(timeUs: Long, newValue: Float): AnimatableProperty =
        if (!isAnimated) copy(value = newValue) else upsertKeyframe(timeUs, newValue)

    fun addKeyframe(timeUs: Long): AnimatableProperty = upsertKeyframe(timeUs, valueAt(timeUs))

    fun removeKeyframe(timeUs: Long, toleranceUs: Long = KEYFRAME_TOLERANCE_US): AnimatableProperty {
        val target = keyframeNear(timeUs, toleranceUs) ?: return this
        val remaining = keyframes - target
        // When the last keyframe goes away, keep the value the user was looking at.
        return if (remaining.isEmpty()) AnimatableProperty(target.value) else copy(keyframes = remaining)
    }

    fun toggleKeyframe(timeUs: Long): AnimatableProperty =
        if (keyframeNear(timeUs) != null) removeKeyframe(timeUs) else addKeyframe(timeUs)

    fun setEasing(timeUs: Long, easing: Easing): AnimatableProperty {
        val target = keyframeNear(timeUs) ?: return this
        return copy(keyframes = keyframes.map { if (it == target) it.copy(easing = easing) else it })
    }

    /** Shifts every keyframe by [deltaUs] and drops those that fall outside 0..[durationUs]. */
    fun shiftedAndClipped(deltaUs: Long, durationUs: Long): AnimatableProperty {
        if (!isAnimated) return this
        val shifted = keyframes.map { it.copy(timeUs = it.timeUs + deltaUs) }
        val inside = shifted.filter { it.timeUs in 0..durationUs }
        if (inside.isNotEmpty()) return copy(keyframes = inside)
        // Nothing left inside: freeze at the value the clip would have shown at its start.
        return AnimatableProperty(AnimatableProperty(value, shifted).valueAt(0))
    }

    /**
     * Stretches the animation in time by [factor] (a speed change from s to s' stretches by s/s'),
     * keeping keyframes within 0..[durationUs]. Handle speeds are per second, so they scale by 1/[factor].
     */
    fun timeScaled(factor: Double, durationUs: Long): AnimatableProperty {
        if (!isAnimated || factor == 1.0 || factor <= 0.0) return this
        val scaled = keyframes.map { k ->
            k.copy(
                timeUs = (k.timeUs * factor).roundToLong().coerceIn(0, durationUs),
                inEase = k.inEase?.let { it.copy(speed = (it.speed / factor).toFloat()) },
                outEase = k.outEase?.let { it.copy(speed = (it.speed / factor).toFloat()) },
            )
        }.distinctBy { it.timeUs }
        return copy(keyframes = scaled)
    }

    fun previousKeyframeTime(timeUs: Long): Long? = keyframes.lastOrNull { it.timeUs < timeUs - KEYFRAME_TOLERANCE_US }?.timeUs

    fun nextKeyframeTime(timeUs: Long): Long? = keyframes.firstOrNull { it.timeUs > timeUs + KEYFRAME_TOLERANCE_US }?.timeUs

    private fun upsertKeyframe(timeUs: Long, newValue: Float): AnimatableProperty {
        val existing = keyframeNear(timeUs)
        val updated = if (existing != null) {
            keyframes.map { if (it == existing) it.copy(value = newValue) else it }
        } else {
            val easing = keyframes.lastOrNull { it.timeUs < timeUs }?.easing ?: Easing.EASE_IN_OUT
            keyframes + Keyframe(timeUs.coerceAtLeast(0), newValue, easing)
        }
        return copy(keyframes = updated.sortedBy { it.timeUs })
    }

    companion object {
        /** Half a frame at 30 fps: taps within this distance address the same keyframe. */
        const val KEYFRAME_TOLERANCE_US = 16_666L

        /** Keyframes dragged in the graph editor stay at least this far from their neighbours. */
        const val MIN_KEYFRAME_GAP_US = 10_000L
    }
}

/**
 * A cubic bezier segment in (time, value) space, built from two [TemporalEase] handles like a
 * compositor's graph editor: the handle leaving the first keyframe ends at
 * (t0 + influence·T, v0 + speed·influence·T) and the one arriving at the second keyframe starts at
 * (t1 − influence·T, v1 − speed·influence·T). Influences are within 0..1, so time is monotonic
 * along the curve and each time has one value.
 */
internal object BezierSegment {

    fun value(t0: Long, v0: Float, t1: Long, v1: Float, out: TemporalEase, inn: TemporalEase, timeUs: Long): Float {
        val c = Controls(t0, v0, t1, v1, out, inn)
        val u = c.solve((timeUs - t0).toDouble())
        return c.y(u).toFloat()
    }

    /** dv/dt at [timeUs] in units per second. */
    fun slope(t0: Long, v0: Float, t1: Long, v1: Float, out: TemporalEase, inn: TemporalEase, timeUs: Long): Float {
        val c = Controls(t0, v0, t1, v1, out, inn)
        val u = c.solve((timeUs - t0).toDouble())
        val dx = c.dx(u)
        if (dx <= 1e-9) return if (u < 0.5) out.speed else inn.speed
        return (c.dy(u) / dx * 1_000_000.0).toFloat()
    }

    private class Controls(t0: Long, v0: Float, t1: Long, v1: Float, out: TemporalEase, inn: TemporalEase) {
        val span = (t1 - t0).toDouble()
        private val seconds = span / 1_000_000.0
        val x1 = out.influence * span
        val x2 = span - inn.influence * span
        val y0 = v0.toDouble()
        val y1 = v0 + out.speed * out.influence * seconds
        val y2 = v1 - inn.speed * inn.influence * seconds
        val y3 = v1.toDouble()

        fun x(u: Double): Double { val m = 1 - u; return 3 * m * m * u * x1 + 3 * m * u * u * x2 + u * u * u * span }
        fun dx(u: Double): Double { val m = 1 - u; return 3 * m * m * x1 + 6 * m * u * (x2 - x1) + 3 * u * u * (span - x2) }
        fun y(u: Double): Double { val m = 1 - u; return m * m * m * y0 + 3 * m * m * u * y1 + 3 * m * u * u * y2 + u * u * u * y3 }
        fun dy(u: Double): Double { val m = 1 - u; return 3 * m * m * (y1 - y0) + 6 * m * u * (y2 - y1) + 3 * u * u * (y3 - y2) }

        /** Curve parameter whose time is [x]: Newton steps, falling back to bisection. */
        fun solve(x: Double): Double {
            if (x <= 0) return 0.0
            if (x >= span) return 1.0
            var u = x / span
            repeat(8) {
                val err = x(u) - x
                if (abs(err) < 0.5) return u
                val d = dx(u)
                if (d < 1e-6) return@repeat
                u = (u - err / d).coerceIn(0.0, 1.0)
            }
            var lo = 0.0
            var hi = 1.0
            repeat(40) {
                val mid = (lo + hi) / 2
                if (x(mid) < x) lo = mid else hi = mid
            }
            return (lo + hi) / 2
        }
    }
}
