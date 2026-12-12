package com.vvfx.core.model

import kotlinx.serialization.Serializable

/**
 * Static values and keyframes of a set of named numbers, for contents that carry many of them
 * (text animators, shape contents and their operators). A key with no entry uses the default of
 * its [ParamSpec]. Times are clip-local, like every other keyframe.
 */
@Serializable
data class AnimParams(
    val values: Map<String, Float> = emptyMap(),
    val keys: Map<String, List<Keyframe>> = emptyMap(),
) {
    fun property(spec: ParamSpec): AnimatableProperty = property(spec.key, spec.default)

    fun property(key: String, default: Float): AnimatableProperty = AnimatableProperty(values[key] ?: default, keys[key].orEmpty())

    fun with(key: String, p: AnimatableProperty): AnimParams = copy(
        values = values + (key to p.value),
        keys = if (p.isAnimated) keys + (key to p.keyframes) else keys - key,
    )

    fun withValue(key: String, value: Float): AnimParams = copy(values = values + (key to value))

    fun valueAt(spec: ParamSpec, localUs: Long): Float = valueAt(spec.key, spec.default, localUs)

    fun valueAt(key: String, default: Float, localUs: Long): Float {
        val k = keys[key]
        return if (k.isNullOrEmpty()) values[key] ?: default else AnimatableProperty(values[key] ?: default, k).valueAt(localUs)
    }

    fun isAnimated(key: String): Boolean = !keys[key].isNullOrEmpty()

    val isAnimated: Boolean get() = keys.values.any { it.isNotEmpty() }

    fun keyframeTimes(): List<Long> = keys.values.flatMap { list -> list.map { it.timeUs } }

    /** Applies [f] to every animated property; static values are left alone. */
    fun mapAnimated(f: (AnimatableProperty) -> AnimatableProperty): AnimParams {
        if (keys.isEmpty()) return this
        var out = this
        for ((k, list) in keys) out = out.with(k, f(AnimatableProperty(values[k] ?: 0f, list)))
        return out
    }
}

/** Path keyframes of a shape path, shifted, clipped or rescaled with the clip like other keys. */
internal object PathKeys {
    fun shiftedAndClipped(keys: List<PathKeyframe>, deltaUs: Long, durationUs: Long): List<PathKeyframe> {
        if (keys.isEmpty()) return keys
        val shifted = keys.map { it.copy(timeUs = it.timeUs + deltaUs) }
        val inside = shifted.filter { it.timeUs in 0..durationUs }
        if (inside.size == shifted.size) return inside
        // Keep the shape at the new edges where keys were cut away.
        fun at(t: Long): MaskPath {
            if (t <= shifted.first().timeUs) return shifted.first().path
            if (t >= shifted.last().timeUs) return shifted.last().path
            val i = shifted.indexOfLast { it.timeUs <= t }
            val a = shifted[i]
            val b = shifted[i + 1]
            val span = (b.timeUs - a.timeUs).toFloat()
            return if (span <= 0f) b.path else a.path.lerp(b.path, a.easing.apply((t - a.timeUs) / span))
        }
        val out = inside.toMutableList()
        if (shifted.first().timeUs < 0 && out.none { it.timeUs == 0L }) out.add(0, PathKeyframe(0, at(0)))
        if (shifted.last().timeUs > durationUs && out.none { it.timeUs == durationUs }) out.add(PathKeyframe(durationUs, at(durationUs)))
        return out.sortedBy { it.timeUs }
    }

    fun timeScaled(keys: List<PathKeyframe>, factor: Double, durationUs: Long): List<PathKeyframe> =
        keys.map { it.copy(timeUs = (it.timeUs * factor).toLong().coerceIn(0, durationUs)) }.distinctBy { it.timeUs }

    /** Moves the key at [fromUs] to [toUs]; null when that would land on another key. */
    fun move(keys: List<PathKeyframe>, fromUs: Long, toUs: Long, toleranceUs: Long): List<PathKeyframe>? {
        val i = keys.indexOfFirst { kotlin.math.abs(it.timeUs - fromUs) <= toleranceUs }
        if (i < 0) return keys
        if (keys.withIndex().any { (j, k) -> j != i && kotlin.math.abs(k.timeUs - toUs) < AnimatableProperty.MIN_KEYFRAME_GAP_US }) return null
        return keys.mapIndexed { j, k -> if (j == i) k.copy(timeUs = toUs) else k }.sortedBy { it.timeUs }
    }
}
