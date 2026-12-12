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
    /** Kept out of the settings list because a dedicated editor shows it (curve points, tool order). */
    val hidden: Boolean = false,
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

    // region After Effects built-ins (what .ffx presets use) ------------------------------------------

    BRIGHTNESS_CONTRAST(
        "Brightness & Contrast",
        listOf(
            ParamSpec("brightness", "Brightness", -150f, 150f, 0f),
            ParamSpec("contrast", "Contrast", -100f, 100f, 0f),
        ),
    ),
    EXPOSURE(
        "Exposure",
        listOf(
            ParamSpec("exposure", "Exposure", -5f, 5f, 0f),
            ParamSpec("offset", "Offset", -0.5f, 0.5f, 0f),
            ParamSpec("gamma", "Gamma correction", 0.1f, 4f, 1f),
        ),
    ),
    UNSHARP(
        "Unsharp Mask",
        listOf(
            ParamSpec("amount", "Amount", 0f, 500f, 50f),
            ParamSpec("radius", "Radius", 0.1f, 250f, 1f),
            ParamSpec("threshold", "Threshold", 0f, 255f, 0f),
        ),
    ),

    // endregion

    // region v_ effects: VVFX's own versions of the desktop plugin effects ------------------------------
    // Pixel sizes are at a 1080-pixel short side and scale with the output.

    V_SHAKE(
        "v_Shake",
        listOf(
            ParamSpec("amplitude", "Amplitude", 0f, 5f, 1f),
            ParamSpec("frequency", "Frequency", 0.1f, 30f, 2f),
            ParamSpec("style", "Style", 0f, 2f, 0f, steps = 3),
            ParamSpec("stillness", "Stillness", 0f, 1f, 0.5f),
            ParamSpec("twitchFreq", "Twitch frequency", 0.1f, 30f, 2f),
            ParamSpec("drift", "Drift", 0f, 1f, 0.3f),
            ParamSpec("xRandAmp", "X random amp", 0f, 400f, 50f),
            ParamSpec("xRandFreq", "X random freq", 0f, 4f, 1f),
            ParamSpec("xWaveAmp", "X wave amp", 0f, 400f, 0f),
            ParamSpec("xWaveFreq", "X wave freq", 0f, 4f, 0.5f),
            ParamSpec("xPhase", "X phase", -4f, 4f, 0f),
            ParamSpec("yRandAmp", "Y random amp", 0f, 400f, 50f),
            ParamSpec("yRandFreq", "Y random freq", 0f, 4f, 1f),
            ParamSpec("yWaveAmp", "Y wave amp", 0f, 400f, 0f),
            ParamSpec("yWaveFreq", "Y wave freq", 0f, 4f, 0.5f),
            ParamSpec("yPhase", "Y phase", -4f, 4f, 0f),
            ParamSpec("zDist", "Z distance", 0.1f, 5f, 1f),
            ParamSpec("zRandAmp", "Z random amp", 0f, 2f, 0f),
            ParamSpec("zRandFreq", "Z random freq", 0f, 4f, 1f),
            ParamSpec("zWaveAmp", "Z wave amp", 0f, 2f, 0f),
            ParamSpec("zWaveFreq", "Z wave freq", 0f, 4f, 0.5f),
            ParamSpec("tiltRandAmp", "Tilt random amp", 0f, 90f, 0f),
            ParamSpec("tiltRandFreq", "Tilt random freq", 0f, 4f, 1f),
            ParamSpec("tiltWaveAmp", "Tilt wave amp", 0f, 90f, 0f),
            ParamSpec("tiltWaveFreq", "Tilt wave freq", 0f, 4f, 0.5f),
            ParamSpec("redAmp", "Red amplitude", 0f, 4f, 1f),
            ParamSpec("greenAmp", "Green amplitude", 0f, 4f, 1f),
            ParamSpec("blueAmp", "Blue amplitude", 0f, 4f, 1f),
            ParamSpec("motionBlur", "Motion blur", 0f, 1f, 1f, steps = 2),
            ParamSpec("blurLength", "Blur length", 0f, 4f, 1f),
            ParamSpec("seed", "Seed", 0f, 1f, 0.12f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),
    V_FLICKER(
        "v_Flicker",
        listOf(
            ParamSpec("amplitude", "Amplitude", 0f, 2f, 0.3f),
            ParamSpec("randAmp", "Random amp", 0f, 2f, 1f),
            ParamSpec("randFreq", "Random freq", 0f, 60f, 15f),
            ParamSpec("waveAmp", "Wave amp", 0f, 2f, 0f),
            ParamSpec("waveFreq", "Wave freq", 0f, 60f, 10f),
            ParamSpec("redAmp", "Red amp", 0f, 2f, 1f),
            ParamSpec("greenAmp", "Green amp", 0f, 2f, 1f),
            ParamSpec("blueAmp", "Blue amp", 0f, 2f, 1f),
            ParamSpec("brightness", "Brightness", 0f, 4f, 1f),
            ParamSpec("seed", "Seed", 0f, 1f, 0.12f),
        ),
    ),
    V_TWITCH(
        "v_Twitch",
        listOf(
            ParamSpec("amount", "Amount", 0f, 500f, 100f),
            ParamSpec("speed", "Speed", 0f, 100f, 50f),
            ParamSpec("blurOn", "Blur", 0f, 1f, 1f, steps = 2),
            ParamSpec("colorOn", "Color", 0f, 1f, 0f, steps = 2),
            ParamSpec("lightOn", "Light", 0f, 1f, 1f, steps = 2),
            ParamSpec("scaleOn", "Scale", 0f, 1f, 0f, steps = 2),
            ParamSpec("slideOn", "Slide", 0f, 1f, 1f, steps = 2),
            ParamSpec("timeOn", "Time", 0f, 1f, 0f, steps = 2),
            ParamSpec("blurAmount", "Blur amount", 0f, 100f, 25f),
            ParamSpec("colorAmount", "Color amount", 0f, 100f, 50f),
            ParamSpec("colorHue", "Colorize hue", 0f, 360f, 40f),
            ParamSpec("lightAmount", "Light amount", 0f, 100f, 20f),
            ParamSpec("lightMode", "Light", 0f, 2f, 0f, steps = 3),
            ParamSpec("scaleAmount", "Scale amount", 0f, 500f, 50f),
            ParamSpec("scaleOriginX", "Scale origin X", 0f, 1f, 0.5f),
            ParamSpec("scaleOriginY", "Scale origin Y", 0f, 1f, 0.5f),
            ParamSpec("slideAmount", "Slide amount", 0f, 500f, 75f),
            ParamSpec("slideDirection", "Slide direction", -360f, 360f, 0f),
            ParamSpec("timeAmount", "Time amount", 0f, 500f, 50f),
            ParamSpec("timeDirection", "Time direction", 0f, 2f, 0f, steps = 3),
            ParamSpec("seed", "Seed", 0f, 100f, 0f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),
    V_BLUR_MO(
        "v_BlurMoCurves",
        listOf(
            ParamSpec("mode", "Effect", 0f, 1f, 0f, steps = 2),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("zDist", "Z distance", 0.1f, 5f, 1f),
            ParamSpec("rotate", "Rotate", -360f, 360f, 0f),
            ParamSpec("shiftX", "Shift X", -2000f, 2000f, 0f),
            ParamSpec("shiftY", "Shift Y", -2000f, 2000f, 0f),
            ParamSpec("shutter", "Shutter duration", 0f, 4f, 1f),
            ParamSpec("shutterShift", "Shutter shift", -1f, 1f, 0f),
            ParamSpec("brightness", "Brightness", 0f, 4f, 1f),
            ParamSpec("wrap", "Edges", 0f, 2f, 0f, steps = 3),
        ),
    ),
    V_LENS_BLUR(
        "v_LensBlur",
        listOf(
            ParamSpec("radius", "Iris scale", 0f, 100f, 10f),
            ParamSpec("sides", "Iris shape", 0f, 14f, 0f, steps = 15),
            ParamSpec("rotation", "Iris rotation", -180f, 180f, 0f),
            ParamSpec("gamma", "Gamma", 1f, 8f, 1f),
            ParamSpec("boost", "Highlight boost", 0f, 400f, 0f),
            ParamSpec("threshold", "Highlight threshold", 0f, 100f, 80f),
            ParamSpec("mix", "Mix with original", 0f, 100f, 0f),
        ),
    ),
    V_FILM_GLOW(
        "v_FilmGlow",
        listOf(
            ParamSpec("intensity", "Glow intensity", 0f, 40f, 5f),
            ParamSpec("radius", "Glow radius", 0f, 200f, 30f),
            ParamSpec("threshold", "Glow threshold", 0f, 100f, 50f),
            ParamSpec("desaturation", "Glow desaturation", 0f, 100f, 0f),
            ParamSpec("redScale", "Red scale", 0f, 200f, 100f),
            ParamSpec("greenScale", "Green scale", 0f, 200f, 100f),
            ParamSpec("blueScale", "Blue scale", 0f, 200f, 100f),
            ParamSpec("mode", "Apply mode", 0f, 2f, 0f, steps = 3),
        ),
    ),
    V_SHARPEN(
        "v_Sharpen",
        listOf(
            ParamSpec("amount", "Sharpen amp", 0f, 10f, 1f),
            ParamSpec("edgeThreshold", "Edge threshold", 0f, 1f, 0.1f),
            ParamSpec("smallSize", "Small detail size", 0.5f, 10f, 2f),
            ParamSpec("tiny", "Scale tiny details", 0f, 4f, 1f),
            ParamSpec("small", "Scale small details", 0f, 4f, 1f),
            ParamSpec("medium", "Scale medium details", 0f, 4f, 1f),
            ParamSpec("large", "Scale large details", 0f, 4f, 0f),
            ParamSpec("width", "Sharpen width", 1f, 100f, 20f),
            ParamSpec("luma", "Sharpen luma", 0f, 1f, 1f),
            ParamSpec("chroma", "Sharpen chroma", 0f, 1f, 1f),
        ),
    ),
    V_RETIME(
        "v_Retime",
        listOf(
            ParamSpec("speed", "Speed %", 1f, 1000f, 100f),
            ParamSpec("interp", "Frame interp", 0f, 2f, 2f, steps = 3),
            ParamSpec("motionBlur", "Motion blur", 0f, 100f, 0f),
        ),
    ),
    V_LOOKS("v_Looks", Looks.params()),
    V_DIFFUSION(
        "v_Diffusion",
        listOf(
            ParamSpec("size", "Size", 0f, 400f, 40f),
            ParamSpec("strength", "Strength", 0f, 100f, 50f),
            ParamSpec("highlights", "Highlights only", 0f, 100f, 0f),
            ParamSpec("bias", "Highlights bias", 0f, 100f, 50f),
            ParamSpec("brightness", "Brightness", -2f, 2f, 0f),
            ParamSpec("tintHue", "Tint hue", 0f, 360f, 30f),
            ParamSpec("tint", "Tint", 0f, 1f, 0f),
        ),
    ),
    V_HAZE(
        "v_Haze",
        listOf(
            ParamSpec("size", "Size", 0f, 400f, 40f),
            ParamSpec("strength", "Strength", 0f, 100f, 50f),
            ParamSpec("veil", "Veil", 0f, 100f, 50f),
            ParamSpec("brightness", "Brightness", -4f, 2f, -1f),
            ParamSpec("hazeHue", "Haze hue", 0f, 360f, 220f),
            ParamSpec("hazeColor", "Haze color", 0f, 1f, 0f),
        ),
    ),
    V_EDGE_SOFT(
        "v_EdgeSoftness",
        listOf(
            ParamSpec("size", "Size", 0f, 200f, 30f),
            ParamSpec("strength", "Strength", 0f, 100f, 100f),
            ParamSpec("radius", "Radius", 0.2f, 2f, 1f),
            ParamSpec("feather", "Feather", 0f, 1f, 0.5f),
        ),
    ),

    // Warps. Centers are 0..1 across the frame (y down); sizes are pixels at a 1080 short side.
    V_FISHEYE(
        "v_Fisheye",
        listOf(
            ParamSpec("amount", "Amount", -100f, 100f, 50f),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("zoom", "Zoom", 25f, 400f, 100f),
            ParamSpec("fringe", "Edge fringe", 0f, 100f, 0f),
            ParamSpec("wrap", "Edges", 0f, 2f, 0f, steps = 3),
        ),
    ),
    V_SQUEEZE(
        "v_Squeeze",
        listOf(
            ParamSpec("amount", "Amount", -100f, 100f, 50f),
            ParamSpec("axis", "Axis", 0f, 2f, 0f, steps = 3),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
        ),
    ),
    V_BULGE(
        "v_Bulge",
        listOf(
            ParamSpec("amount", "Amount", -100f, 100f, 50f),
            ParamSpec("radius", "Radius", 0f, 2000f, 350f),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),
    V_TWIRL(
        "v_Twirl",
        listOf(
            ParamSpec("angle", "Angle", -1080f, 1080f, 90f),
            ParamSpec("radius", "Radius", 0f, 2000f, 450f),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),
    V_WAVES(
        "v_Waves",
        listOf(
            ParamSpec("waveType", "Wave type", 0f, 3f, 0f, steps = 4),
            ParamSpec("height", "Wave height", 0f, 400f, 20f),
            ParamSpec("width", "Wave width", 4f, 2000f, 160f),
            ParamSpec("direction", "Direction", -360f, 360f, 90f),
            ParamSpec("speed", "Wave speed", -10f, 10f, 1f),
            ParamSpec("phase", "Phase", -360f, 360f, 0f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),
    V_RIPPLE(
        "v_Ripple",
        listOf(
            ParamSpec("height", "Wave height", 0f, 200f, 12f),
            ParamSpec("width", "Wave width", 4f, 1000f, 90f),
            ParamSpec("speed", "Wave speed", -10f, 10f, 1f),
            ParamSpec("radius", "Radius", 0f, 4000f, 900f),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("phase", "Phase", -360f, 360f, 0f),
            ParamSpec("wrap", "Edges", 0f, 2f, 2f, steps = 3),
        ),
    ),

    // Wipes: animate Completion. The wiped part turns transparent, so the layer below shows.
    V_CIRCLE_WIPE(
        "v_CircleWipe",
        listOf(
            ParamSpec("completion", "Completion", 0f, 100f, 0f),
            ParamSpec("centerX", "Center X", 0f, 1f, 0.5f),
            ParamSpec("centerY", "Center Y", 0f, 1f, 0.5f),
            ParamSpec("feather", "Feather", 0f, 500f, 0f),
            ParamSpec("invert", "Invert", 0f, 1f, 0f, steps = 2),
        ),
    ),
    V_LINEAR_WIPE(
        "v_LinearWipe",
        listOf(
            ParamSpec("completion", "Completion", 0f, 100f, 0f),
            ParamSpec("angle", "Wipe angle", -360f, 360f, 90f),
            ParamSpec("feather", "Feather", 0f, 500f, 0f),
        ),
    ),

    // Texture and glitch.
    V_SCRATCHES(
        "v_Scratches",
        listOf(
            ParamSpec("count", "Lines", 0f, 24f, 5f),
            ParamSpec("thickness", "Thickness", 0.5f, 12f, 2f),
            ParamSpec("opacity", "Opacity", 0f, 100f, 75f),
            ParamSpec("tone", "Tone", 0f, 2f, 2f, steps = 3),
            ParamSpec("rate", "Changes per second", 0f, 30f, 12f),
            ParamSpec("wobble", "Wobble", 0f, 40f, 6f),
            ParamSpec("dust", "Dust", 0f, 100f, 20f),
            ParamSpec("seed", "Seed", 0f, 100f, 0f),
        ),
    ),
    V_SLICE_SHIFT(
        "v_SliceShift",
        listOf(
            ParamSpec("amount", "Shift", 0f, 1080f, 120f),
            ParamSpec("slices", "Slices", 2f, 120f, 14f),
            ParamSpec("variation", "Height variation", 0f, 100f, 60f),
            ParamSpec("rate", "Speed", 0f, 30f, 4f),
            ParamSpec("motion", "Motion", 0f, 1f, 0f, steps = 2),
            ParamSpec("axis", "Strips", 0f, 1f, 0f, steps = 2),
            ParamSpec("rgbSplit", "RGB split", 0f, 100f, 0f),
            ParamSpec("seed", "Seed", 0f, 100f, 0f),
            ParamSpec("wrap", "Edges", 0f, 2f, 1f, steps = 3),
        ),
    ),

    // endregion
    ;

    fun defaultParams(): Map<String, Float> = params.associate { it.key to it.default }

    companion object {
        /** Labels for MIRROR's discrete modes. */
        val mirrorModes = listOf("Left → right", "Right → left", "Top → bottom", "Quad")

        /** Labels for the discrete settings of the v_ and built-in effects, by parameter key. */
        fun choices(type: EffectType, key: String): List<String>? = when (key) {
            "mode" -> when (type) {
                MIRROR -> mirrorModes
                V_BLUR_MO -> listOf("Transform and blur", "Blur only")
                V_FILM_GLOW -> listOf("Screen", "Add", "Normal")
                else -> null
            }
            "style" -> listOf("Normal", "Twitchy", "Jumpy")
            "wrap" -> listOf("None", "Tile", "Reflect")
            "lightMode" -> listOf("Brighter", "Darker", "Both")
            "interp" -> listOf("Nearest", "Blend", "Motion")
            "sides" -> listOf("Circle") + (3..16).map { "$it sides" }
            "motionBlur", "blurOn", "colorOn", "lightOn", "scaleOn", "slideOn", "timeOn", "filterLuma", "invert" -> listOf("Off", "On")
            "timeDirection" -> listOf("Both", "Forward", "Backward")
            "axis" -> when (type) {
                V_SLICE_SHIFT -> listOf("Horizontal", "Vertical")
                else -> listOf("Horizontal", "Vertical", "Both")
            }
            "waveType" -> listOf("Sine", "Triangle", "Square", "Sawtooth")
            "tone" -> listOf("Light", "Dark", "Both")
            "motion" -> listOf("Smooth", "Jumpy")
            else -> null
        }

        /**
         * Settings that make a palette thumbnail show what an effect does, where its defaults do
         * nothing visible (a wipe at 0% completion).
         */
        fun thumbnailParams(type: EffectType): Map<String, Float> = when (type) {
            V_CIRCLE_WIPE, V_LINEAR_WIPE -> mapOf("completion" to 45f)
            else -> emptyMap()
        }

        /** Effects VVFX made as its own versions of desktop plugin effects (shown with a v_ name). */
        val vEffects: List<EffectType> get() = entries.filter { it.name.startsWith("V_") }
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
    /** Set on a frame's resolved copy of a v_ warp effect: the transforms and gains to draw it with. Never saved. */
    @kotlinx.serialization.Transient val warp: WarpBake? = null,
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

    /**
     * What the renderer draws at clip-local [localUs]: enabled effects with values evaluated, v_
     * warp effects baked for the frame (they need their keyframes across the shutter), and
     * v_Retime left out (it changes which source frame is shown instead).
     */
    fun resolveForFrame(stack: List<Effect>, localUs: Long, fps: Double, aspect: Float): List<Effect> =
        active(stack).filter { it.type != EffectType.V_RETIME }.map { e ->
            val r = e.resolvedAt(localUs)
            when {
                MotionFx.usesWarp(e.type) -> r.copy(warp = MotionFx.bake(e, localUs, fps, aspect))
                else -> r
            }
        }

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

    /**
     * The keyframe time where the stack is furthest from its resting values (each animated
     * setting's distance from its default, as a share of its range), so a still picture of the
     * stack shows it at its strongest. 0 when nothing is animated.
     */
    fun liveliestTime(stack: List<Effect>): Long {
        val times = keyframeTimes(stack).distinct()
        if (times.isEmpty()) return 0
        return times.maxBy { t ->
            stack.filter { it.enabled }.sumOf { e ->
                e.type.params.filter { e.isAnimated(it.key) }.sumOf { spec ->
                    val range = (spec.max - spec.min).takeIf { it > 0f } ?: 1f
                    (kotlin.math.abs(e.valueAt(spec.key, t) - spec.default) / range).toDouble()
                }
            }
        }
    }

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
