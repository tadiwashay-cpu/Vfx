package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.pow

/** Interpolation used for the segment that starts at a keyframe. */
@Serializable
enum class Easing(val label: String) {
    LINEAR("Linear"),
    EASE_IN("Ease in"),
    EASE_OUT("Ease out"),
    EASE_IN_OUT("Ease in-out"),
    BACK_OUT("Overshoot"),
    HOLD("Hold");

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
        }
    }
}

/** A value pinned at [timeUs], measured from the start of the owning clip. */
@Serializable
data class Keyframe(
    val timeUs: Long,
    val value: Float,
    val easing: Easing = Easing.EASE_IN_OUT,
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
        val t = a.easing.apply((timeUs - a.timeUs) / span)
        return a.value + (b.value - a.value) * t
    }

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
    }
}
