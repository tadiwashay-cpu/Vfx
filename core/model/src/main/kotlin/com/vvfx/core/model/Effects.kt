package com.vvfx.core.model

import kotlinx.serialization.Serializable

/** A tweakable parameter of an effect type. */
data class ParamSpec(
    val key: String,
    val label: String,
    val min: Float,
    val max: Float,
    val default: Float,
    /** Integer-stepped parameters render as discrete choices (e.g. mirror mode). */
    val steps: Int = 0,
) {
    /** Discrete parameters (choices) are not keyframed. */
    val animatable: Boolean get() = steps == 0
}

/** The effect catalog. Every type maps to one or more GPU passes in the FX renderer. */
@Serializable
enum class EffectType(val label: String, val params: List<ParamSpec>) {
    BLUR("Blur", listOf(ParamSpec("radius", "Radius", 0f, 40f, 8f))),
    SHARPEN("Sharpen", listOf(ParamSpec("amount", "Amount", 0f, 2f, 0.6f))),
    VIGNETTE(
        "Vignette",
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 0.5f),
            ParamSpec("radius", "Radius", 0.2f, 1.2f, 0.75f),
            ParamSpec("softness", "Softness", 0.05f, 1f, 0.45f),
        ),
    ),
    FILM_GRAIN(
        "Film grain",
        listOf(
            ParamSpec("amount", "Amount", 0f, 0.5f, 0.12f),
            ParamSpec("size", "Size", 1f, 4f, 1.5f),
        ),
    ),
    CHROMATIC("RGB split", listOf(ParamSpec("amount", "Amount", 0f, 2f, 0.6f))),
    PIXELATE("Pixelate", listOf(ParamSpec("size", "Cell size", 2f, 80f, 14f))),
    GLITCH(
        "Glitch",
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 0.45f),
            ParamSpec("speed", "Speed", 0.1f, 4f, 1f),
        ),
    ),
    MIRROR("Mirror", listOf(ParamSpec("mode", "Mode", 0f, 3f, 0f, steps = 4))),
    INVERT("Invert", listOf(ParamSpec("mix", "Mix", 0f, 1f, 1f))),
    MONO(
        "Mono tint",
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 1f),
            ParamSpec("hue", "Tint hue", 0f, 360f, 30f),
            ParamSpec("tint", "Tint", 0f, 1f, 0f),
        ),
    ),
    GLOW(
        "Glow",
        listOf(
            ParamSpec("threshold", "Threshold", 0f, 1f, 0.7f),
            ParamSpec("intensity", "Intensity", 0f, 2f, 0.8f),
            ParamSpec("radius", "Radius", 1f, 30f, 10f),
        ),
    ),
    ;

    fun defaultParams(): Map<String, Float> = params.associate { it.key to it.default }

    companion object {
        /** Labels for MIRROR's discrete modes. */
        val mirrorModes = listOf("Left → right", "Right → left", "Top → bottom", "Quad")
    }
}

/**
 * One effect in a clip's stack. The stack runs top to bottom, each effect feeding the next.
 *
 * Any continuous parameter can be animated: [keyframes] holds the keyframes of animated
 * parameters by key, in clip-local time like transform keyframes. An animated parameter ignores
 * its static value in [params], which keeps the value it had when its last keyframe was removed.
 */
@Serializable
data class Effect(
    val id: String,
    val type: EffectType,
    val params: Map<String, Float> = type.defaultParams(),
    val enabled: Boolean = true,
    val keyframes: Map<String, List<Keyframe>> = emptyMap(),
) {
    /** Static value of [key] (the value shown when it is not animated). */
    fun param(key: String): Float =
        params[key] ?: type.params.firstOrNull { it.key == key }?.default ?: 0f

    fun property(key: String): AnimatableProperty = AnimatableProperty(param(key), keyframes[key].orEmpty())

    fun withProperty(key: String, property: AnimatableProperty): Effect = copy(
        params = params + (key to property.value),
        keyframes = if (property.isAnimated) keyframes + (key to property.keyframes) else keyframes - key,
    )

    /** Value of [key] at clip-local time [localUs], following its keyframes. */
    fun valueAt(key: String, localUs: Long): Float = property(key).valueAt(localUs)

    val isAnimated: Boolean get() = keyframes.values.any { it.isNotEmpty() }

    fun isAnimated(key: String): Boolean = keyframes[key].orEmpty().isNotEmpty()

    fun keyframeTimes(): List<Long> = keyframes.values.flatMap { list -> list.map { it.timeUs } }

    /** This effect with every parameter evaluated at [localUs] and no keyframes, ready to render. */
    fun resolvedAt(localUs: Long): Effect =
        if (!isAnimated) this else copy(params = type.params.associate { it.key to valueAt(it.key, localUs) }, keyframes = emptyMap())

    /** Applies [block] to every animated parameter. */
    fun mapAnimated(block: (AnimatableProperty) -> AnimatableProperty): Effect =
        keyframes.keys.fold(this) { e, key -> e.withProperty(key, block(e.property(key))) }
}

/** Pure operations on an effect stack. */
object EffectStack {
    /** Effects the renderer should run, in order. */
    fun active(stack: List<Effect>): List<Effect> = stack.filter { it.enabled }

    /** Enabled effects with their parameters evaluated at clip-local time [localUs]. */
    fun resolve(stack: List<Effect>, localUs: Long): List<Effect> = active(stack).map { it.resolvedAt(localUs) }

    fun add(stack: List<Effect>, type: EffectType, id: String): List<Effect> = stack + Effect(id, type)

    fun remove(stack: List<Effect>, id: String): List<Effect> = stack.filterNot { it.id == id }

    fun update(stack: List<Effect>, id: String, block: (Effect) -> Effect): List<Effect> =
        stack.map { if (it.id == id) block(it) else it }

    /** Sets the static value of a parameter, ignoring keyframes. */
    fun setParam(stack: List<Effect>, id: String, key: String, value: Float): List<Effect> =
        update(stack, id) { it.copy(params = it.params + (key to value)) }

    /**
     * Sets a parameter at clip-local time [localUs]: an animated parameter gets (or updates) a
     * keyframe there, a static one changes its value.
     */
    fun setParamAt(stack: List<Effect>, id: String, key: String, value: Float, localUs: Long): List<Effect> =
        update(stack, id) { e -> e.withProperty(key, e.property(key).withValueAt(localUs, value)) }

    /** Adds a keyframe for [key] at [localUs], or removes the one that is there. */
    fun toggleKeyframe(stack: List<Effect>, id: String, key: String, localUs: Long): List<Effect> =
        update(stack, id) { e -> e.withProperty(key, e.property(key).toggleKeyframe(localUs)) }

    /** Removes every keyframe of [key], keeping the value it has at [localUs]. */
    fun clearKeyframes(stack: List<Effect>, id: String, key: String, localUs: Long): List<Effect> =
        update(stack, id) { e -> e.withProperty(key, AnimatableProperty(e.valueAt(key, localUs))) }

    fun setEasing(stack: List<Effect>, localUs: Long, easing: Easing): List<Effect> =
        stack.map { e -> e.mapAnimated { p -> if (p.keyframeNear(localUs) != null) p.setEasing(localUs, easing) else p } }

    /** Back to default values with no keyframes. */
    fun reset(stack: List<Effect>, id: String): List<Effect> =
        update(stack, id) { it.copy(params = it.type.defaultParams(), keyframes = emptyMap()) }

    /** Shifts all keyframes by [deltaUs] and drops those outside 0..[durationUs] (after trims and splits). */
    fun shiftedAndClipped(stack: List<Effect>, deltaUs: Long, durationUs: Long): List<Effect> =
        stack.map { e -> e.mapAnimated { it.shiftedAndClipped(deltaUs, durationUs) } }

    /** Stretches every effect animation in time; see [AnimatableProperty.timeScaled]. */
    fun timeScaled(stack: List<Effect>, factor: Double, durationUs: Long): List<Effect> =
        stack.map { e -> e.mapAnimated { it.timeScaled(factor, durationUs) } }

    fun keyframeTimes(stack: List<Effect>): List<Long> = stack.flatMap { it.keyframeTimes() }

    /** Moves an effect [delta] places (negative = earlier), clamped to the stack bounds. */
    fun move(stack: List<Effect>, id: String, delta: Int): List<Effect> {
        val from = stack.indexOfFirst { it.id == id }
        if (from < 0) return stack
        val to = (from + delta).coerceIn(0, stack.lastIndex)
        if (to == from) return stack
        return stack.toMutableList().apply { add(to, removeAt(from)) }
    }

    /** Copies the stack with fresh ids (used when duplicating or splitting clips). */
    fun withFreshIds(stack: List<Effect>, newId: () -> String): List<Effect> = stack.map { it.copy(id = newId()) }
}

/** How an overlay video combines with the layers under it. Formulas follow the usual compositor ones. */
@Serializable
enum class BlendMode(val label: String) {
    NORMAL("Normal"),
    SCREEN("Screen"),
    MULTIPLY("Multiply"),
    OVERLAY("Overlay"),
    ADD("Add"),
    LIGHTEN("Lighten"),
    DARKEN("Darken"),
    DIFFERENCE("Difference"),
    SOFT_LIGHT("Soft light"),
}

/**
 * Layer switch for how in-between frames are made when a clip plays slower or faster than its
 * source: repeat the nearest frame, cross-fade neighbouring frames, or interpolate motion.
 */
@Serializable
enum class FrameBlend(val label: String) {
    OFF("Off"),
    FRAME_MIX("Frame mix"),
    PIXEL_MOTION("Pixel motion"),
}
