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
)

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

/** One effect in a clip's stack. The stack runs top to bottom, each effect feeding the next. */
@Serializable
data class Effect(
    val id: String,
    val type: EffectType,
    val params: Map<String, Float> = type.defaultParams(),
    val enabled: Boolean = true,
) {
    fun param(key: String): Float =
        params[key] ?: type.params.firstOrNull { it.key == key }?.default ?: 0f
}

/** Pure operations on an effect stack. */
object EffectStack {
    /** Effects the renderer should run, in order. */
    fun active(stack: List<Effect>): List<Effect> = stack.filter { it.enabled }

    fun add(stack: List<Effect>, type: EffectType, id: String): List<Effect> = stack + Effect(id, type)

    fun remove(stack: List<Effect>, id: String): List<Effect> = stack.filterNot { it.id == id }

    fun update(stack: List<Effect>, id: String, block: (Effect) -> Effect): List<Effect> =
        stack.map { if (it.id == id) block(it) else it }

    fun setParam(stack: List<Effect>, id: String, key: String, value: Float): List<Effect> =
        update(stack, id) { it.copy(params = it.params + (key to value)) }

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
