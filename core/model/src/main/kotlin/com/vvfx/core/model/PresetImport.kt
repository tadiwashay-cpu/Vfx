package com.vvfx.core.model

import kotlin.math.roundToLong

/** Something an imported preset asked for that VVFX could not (fully) give, for the import log. */
data class ImportNote(
    /** The preset's effect, e.g. "S_Shake" or "Magic Bullet Looks". */
    val effect: String,
    val message: String,
    /** True when the whole effect is missing (nothing was added for it). */
    val missing: Boolean,
)

/** A preset turned into VVFX effects, not yet placed on any clip. Keyframes start at time 0. */
data class PresetConversion(
    val effects: List<Effect>,
    /** Layer opacity the preset animates (0..1), if any. */
    val opacity: AnimatableProperty?,
    /** Length of the animation (last keyframe), 0 when nothing is animated. */
    val spanUs: Long,
    val notes: List<ImportNote>,
    /** Which v_ (or built-in) effect each preset effect became, for the import summary. */
    val mapped: List<Pair<String, String>>,
) {
    val missingEffects: List<ImportNote> get() = notes.filter { it.missing }
}

/** Where an imported preset goes. */
sealed interface PresetTarget {
    /** Onto an existing clip's effect stack (its transform for opacity). */
    data class OnClip(val clipId: String) : PresetTarget

    /** Onto a new adjustment layer clip from [startUs] lasting [durationUs]. */
    data class NewAdjustment(val startUs: Long, val durationUs: Long) : PresetTarget
}

/**
 * Turns After Effects presets into VVFX effects: each plugin effect becomes its v_ counterpart
 * with the preset's settings and keyframes (time, value and ease), After Effects' own effects
 * become VVFX's built-ins, and anything without a counterpart yet is listed in the notes so it can
 * be made.
 */
object PresetImport {
    /** Reference short side of v_ pixel settings; presets saved at other sizes are scaled to it. */
    private const val REF = 1080.0

    /**
     * Converts [preset]. [timeScale] stretches its timing (2 = twice as long), e.g. to fit a clip.
     */
    fun convert(preset: FfxPreset, newId: () -> String = Ids::new, timeScale: Double = 1.0): PresetConversion {
        val notes = ArrayList<ImportNote>()
        val mapped = ArrayList<Pair<String, String>>()
        val px = REF / minOf(preset.width, preset.height).coerceAtLeast(1)
        val ctx = Ctx(timeScale, px, preset.width.coerceAtLeast(1).toDouble(), preset.height.coerceAtLeast(1).toDouble())
        val effects = preset.effects.flatMap { fx ->
            val label = label(fx)
            val converter = converters.entries.firstOrNull { (prefix, _) -> fx.matchName.startsWith(prefix) }?.value
            if (converter == null) {
                notes += ImportNote(label, missingMessage(fx), missing = true)
                emptyList()
            } else {
                val effectNotes = ArrayList<String>()
                val made = converter(fx, ctx, newId, effectNotes)
                effectNotes.forEach { notes += ImportNote(label, it, missing = false) }
                if (made.isNotEmpty()) mapped += label to made.joinToString(" + ") { it.type.label }
                made
            }
        }
        var opacity: AnimatableProperty? = null
        for (p in preset.layerProperties) {
            when (p.matchName) {
                "ADBE Opacity" -> opacity = ctx.prop(p, 1f, scale = 0.01)
                else -> notes += ImportNote("Layer", "${p.name.ifBlank { p.matchName }} is not applied yet", missing = false)
            }
        }
        val span = (preset.animatedSpanSec * 1_000_000 * timeScale).roundToLong()
        return PresetConversion(effects, opacity, span, notes, mapped)
    }

    /**
     * Places [conversion] on [target] with its keyframes starting at [atUs] (timeline time).
     * Returns the new project and the id of the clip that got the effects.
     */
    fun apply(project: Project, conversion: PresetConversion, target: PresetTarget, atUs: Long, newId: () -> String = Ids::new): Pair<Project, String?> =
        when (target) {
            is PresetTarget.OnClip -> {
                val clip = project.clip(target.clipId) ?: return project to null
                val offset = (atUs - clip.startUs).coerceIn(0, clip.durationUs)
                val shifted = conversion.effects.map { shift(it, offset) }
                val stack = clip.effectsOrNull
                var updated = if (stack != null) clip.withEffects(stack + shifted) else clip
                val transform = updated.transformOrNull
                if (conversion.opacity != null && transform != null) {
                    updated = updated.withTransform(transform.copy(opacity = shiftProp(conversion.opacity, offset)))
                }
                TimelineEditor.updateClip(project, clip.id) { updated } to clip.id
            }
            is PresetTarget.NewAdjustment -> {
                val clip = EffectClip(
                    id = newId(),
                    startUs = target.startUs,
                    durationUs = target.durationUs.coerceAtLeast(MIN_CLIP_US),
                    name = "Preset",
                    effects = conversion.effects.filter { it.type != EffectType.V_RETIME }.map { shift(it, (atUs - target.startUs).coerceAtLeast(0)) },
                )
                TimelineEditor.addClip(project, LayerType.EFFECT, clip, newId) to clip.id
            }
        }

    private fun shift(e: Effect, offsetUs: Long): Effect =
        if (offsetUs == 0L) e else e.mapAnimated { p -> shiftProp(p, offsetUs) }

    private fun shiftProp(p: AnimatableProperty, offsetUs: Long) =
        p.copy(keyframes = p.keyframes.map { it.copy(timeUs = it.timeUs + offsetUs) })

    private fun label(fx: FfxEffect): String = fx.displayName.ifBlank { fx.matchName }.removeSuffix(" OBSOLETE").trim()

    private fun missingMessage(fx: FfxEffect): String = when {
        fx.matchName.startsWith("Magic_Bullet_Suite") -> "${label(fx)} has no v_ version yet"
        fx.matchName.startsWith("FC ") -> "FilmConvert has no v_ version yet"
        else -> "No v_ version yet"
    }

    // region Conversion helpers ---------------------------------------------------------------------

    /** [px] scales the preset's pixels to the 1080 reference; [width] and [height] are its frame size. */
    internal class Ctx(val timeScale: Double, val px: Double, val width: Double = REF, val height: Double = REF) {
        /** Property from [p] (or [default] when the preset lacks it), values mapped by v * scale + offset. */
        fun prop(p: FfxParam?, default: Float, scale: Double = 1.0, offset: Double = 0.0): AnimatableProperty {
            if (p == null) return AnimatableProperty(default)
            if (!p.isAnimated) return AnimatableProperty(((p.value ?: return AnimatableProperty(default)) * scale + offset).toFloat())
            val keys = p.keys
            val kfs = keys.mapIndexed { i, k ->
                val next = keys.getOrNull(i + 1)
                val prev = keys.getOrNull(i - 1)
                val easing = when {
                    k.outInterp == 3 -> Easing.HOLD
                    next != null && k.outInterp == 1 && next.inInterp == 1 -> Easing.LINEAR
                    else -> Easing.BEZIER
                }
                fun slope(a: FfxKey, b: FfxKey) = if (b.timeSec > a.timeSec) (b.value - a.value) / (b.timeSec - a.timeSec) else 0.0
                val inSpeed = if (k.inInterp == 1 && prev != null) slope(prev, k) else k.inSpeed
                val outSpeed = if (k.outInterp == 1 && next != null) slope(k, next) else k.outSpeed
                Keyframe(
                    timeUs = (k.timeSec * 1_000_000 * timeScale).roundToLong(),
                    value = (k.value * scale + offset).toFloat(),
                    easing = easing,
                    inEase = TemporalEase((inSpeed * scale / timeScale).toFloat(), k.inInfluence.toFloat()).clamped(),
                    outEase = TemporalEase((outSpeed * scale / timeScale).toFloat(), k.outInfluence.toFloat()).clamped(),
                )
            }.sortedBy { it.timeUs }
            return AnimatableProperty(kfs.first().value, kfs)
        }
    }

    /** Builds an effect of [type] from (key, property) pairs; keys not given keep their defaults. */
    internal fun build(type: EffectType, id: String, props: List<Pair<String, AnimatableProperty>>): Effect =
        props.fold(Effect(id, type)) { e, (key, prop) -> e.withProperty(key, prop) }

    /** 0-based menu index from a 1-based preset menu value. */
    private fun menu(p: FfxParam?, default: Int): AnimatableProperty =
        AnimatableProperty(((p?.value?.toInt() ?: (default + 1)) - 1).coerceAtLeast(0).toFloat())

    private fun flag(p: FfxParam?, default: Boolean): AnimatableProperty =
        AnimatableProperty(if (p?.isOn ?: default) 1f else 0f)

    private fun noteIfOn(fx: FfxEffect, name: String, notes: MutableList<String>, message: String = "$name is not supported yet") {
        if (fx.param(name)?.isOn == true) notes += message
    }

    private fun noteIfSet(fx: FfxEffect, name: String, default: Double, notes: MutableList<String>, message: String = "$name is not supported yet") {
        val p = fx.param(name) ?: return
        if (p.isAnimated || (p.value != null && kotlin.math.abs(p.value!! - default) > 1e-6)) notes += message
    }

    private fun hueOf(argb: List<Double>): Float {
        if (argb.size < 4) return 40f
        val (h, _, _) = ColorMath.rgbToHsv(argb[1].toFloat() / 255f, argb[2].toFloat() / 255f, argb[3].toFloat() / 255f)
        return h * 360f
    }

    // endregion

    // region Converters ----------------------------------------------------------------------------------

    /** Match-name prefix → converter. Order matters only for overlapping prefixes. */
    private val converters: Map<String, (FfxEffect, Ctx, () -> String, MutableList<String>) -> List<Effect>> = linkedMapOf(
        "S_Shake" to one(::shake),
        "S_Flicker" to one(::flicker),
        "S_BlurMoCurves" to one(::blurMo),
        "S_Sharpen" to one(::sharpen),
        "Videocopilot Twitch" to one(::twitch),
        "Twixtor" to one(::twixtor),
        "BCC6LensBlur" to one(::lensBlur),
        "BCC Lens Blur" to one(::lensBlur),
        "BCC Fast Film Glow" to one(::filmGlow),
        "MB LookSuite" to LooksImport::convert,
        "ADBE Brightness & Contrast 2" to one(::brightnessContrast),
        "ADBE Exposure2" to one(::exposure),
        "ADBE Unsharp Mask2" to one(::unsharp),
        "ADBE Optics Compensation" to one(::opticsCompensation),
        "ADBE Bulge" to one(::bulge),
        "ADBE Twirl" to one(::twirl),
        "ADBE Wave Warp" to one(::waveWarp),
        "ADBE Ripple" to one(::ripple),
        "ADBE Linear Wipe" to one(::linearWipe),
        "S_WarpFishEye" to one(::fisheye),
        "S_WarpBubble" to one(::bulge),
        "S_WarpTwist" to one(::twirl),
        "S_WarpWaves" to one(::waveWarp),
        "S_WarpPuddle" to one(::ripple),
        "S_WipeCircle" to one(::circleWipe),
        "BCC Bulge" to one(::bulge),
        "BCC6Bulge" to one(::bulge),
        "BCC Twirl" to one(::twirl),
        "BCC6Twirl" to one(::twirl),
        "BCC Wave" to one(::waveWarp),
        "BCC6Wave" to one(::waveWarp),
        "BCC Ripple" to one(::ripple),
        "BCC6Ripple" to one(::ripple),
    )

    /** A converter that makes at most one effect. */
    private fun one(f: (FfxEffect, Ctx, String, MutableList<String>) -> Effect?): (FfxEffect, Ctx, () -> String, MutableList<String>) -> List<Effect> =
        { fx, c, newId, notes -> listOfNotNull(f(fx, c, newId(), notes)) }

    private fun shake(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float, scale: Double = 1.0) = c.prop(fx.param(name), def, scale)
        noteIfSet(fx, "Center Bias", 0.0, notes)
        noteIfSet(fx, "RGB Randomness", 0.0, notes)
        if (fx.param("Wrap Y")?.value != fx.param("Wrap X")?.value) notes += "Wrap Y differs from Wrap X; Wrap X is used for both"
        return build(
            EffectType.V_SHAKE, id,
            listOf(
                "amplitude" to p("Amplitude", 1f),
                "frequency" to p("Frequency", 2f),
                "style" to menu(fx.param("Style"), 0),
                "stillness" to p("Stillness", 0.5f),
                "twitchFreq" to p("Twitch Frequency", 2f),
                "drift" to p("Drift", 0.3f),
                "xRandAmp" to p("X Rand Amp", 50f, c.px),
                "xRandFreq" to p("X Rand Freq", 1f),
                "xWaveAmp" to p("X Wave Amp", 0f, c.px),
                "xWaveFreq" to p("X Wave Freq", 0.5f),
                "xPhase" to p("X Phase", 0f),
                "yRandAmp" to p("Y Rand Amp", 50f, c.px),
                "yRandFreq" to p("Y Rand Freq", 1f),
                "yWaveAmp" to p("Y Wave Amp", 0f, c.px),
                "yWaveFreq" to p("Y Wave Freq", 0.5f),
                "yPhase" to p("Y Phase", 0f),
                "zDist" to p("Z Dist", 1f),
                "zRandAmp" to p("Z Rand Amp", 0f),
                "zRandFreq" to p("Z Rand Freq", 1f),
                "zWaveAmp" to p("Z Wave Amp", 0f),
                "zWaveFreq" to p("Z Wave Freq", 0.5f),
                "tiltRandAmp" to p("Tilt Rand Amp", 0f),
                "tiltRandFreq" to p("Tilt Rand Freq", 1f),
                "tiltWaveAmp" to p("Tilt Wave Amp", 0f),
                "tiltWaveFreq" to p("Tilt Wave Freq", 0.5f),
                "redAmp" to p("Red Amplitude", 1f),
                "greenAmp" to p("Green Amplitude", 1f),
                "blueAmp" to p("Blue Amplitude", 1f),
                "motionBlur" to flag(fx.param("Motion Blur"), true),
                "blurLength" to p("Mo Blur Length", 1f),
                "seed" to p("Seed", 0.12f),
                "wrap" to menu(fx.param("Wrap X"), 2),
            ),
        )
    }

    private fun flicker(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float) = c.prop(fx.param(name), def)
        noteIfSet(fx, "Rand Color Amp", 0.0, notes, "Rand Color Amp is not supported yet (luma flicker only)")
        return build(
            EffectType.V_FLICKER, id,
            listOf(
                "amplitude" to p("Amplitude", 0.3f),
                "randAmp" to p("Rand Luma Amp", 1f),
                "randFreq" to p("Rand Freq", 15f),
                "waveAmp" to p("Wave Amp", 0f),
                "waveFreq" to p("Wave Freq", 10f),
                "redAmp" to p("Red Amp", 1f),
                "greenAmp" to p("Green Amp", 1f),
                "blueAmp" to p("Blue Amp", 1f),
                "brightness" to p("Brightness", 1f),
                "seed" to p("Seed", 0.12f),
            ),
        )
    }

    private fun blurMo(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float, scale: Double = 1.0) = c.prop(fx.param(name), def, scale)
        val center = fx.param("Center XY")?.values
        noteIfSet(fx, "Exposure Bias", 0.5, notes)
        return build(
            EffectType.V_BLUR_MO, id,
            listOf(
                "mode" to menu(fx.param("Effect"), 0),
                "centerX" to AnimatableProperty(center?.getOrNull(0)?.toFloat() ?: 0.5f),
                "centerY" to AnimatableProperty(center?.getOrNull(1)?.toFloat() ?: 0.5f),
                "zDist" to p("Z Dist", 1f),
                "rotate" to p("Rotate", 0f),
                "shiftX" to p("Shift X", 0f, c.px),
                "shiftY" to p("Shift Y", 0f, c.px),
                "shutter" to p("Shutter Duration", 1f),
                "shutterShift" to p("Shutter Shift", 0f),
                "brightness" to p("Brightness", 1f),
                "wrap" to menu(fx.param("Wrap X"), 0),
            ),
        )
    }

    private fun sharpen(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float, scale: Double = 1.0) = c.prop(fx.param(name), def, scale)
        return build(
            EffectType.V_SHARPEN, id,
            listOf(
                "amount" to p("Sharpen Amp", 1f),
                "edgeThreshold" to p("Edge Threshold", 0.1f),
                "smallSize" to p("Small Detail Size", 2f, c.px),
                "tiny" to p("Scale Tiny Details", 1f),
                "small" to p("Scale Small Details", 1f),
                "medium" to p("Scale Medium Details", 1f),
                "large" to p("Scale Large Details", 0f),
                "width" to p("Sharpen Width", 20f, c.px),
                "luma" to p("Sharpen Luma", 1f),
                "chroma" to p("Sharpen Chroma", 1f),
            ),
        )
    }

    private fun twitch(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float) = c.prop(fx.param(name), def)
        val origin = fx.param("Scale Origin")?.values
        val timeDirection = fx.param("Time Direction")?.choice?.lowercase().let { choice ->
            when {
                choice == null -> menu(fx.param("Time Direction"), 0)
                choice.startsWith("for") -> AnimatableProperty(1f)
                choice.startsWith("back") -> AnimatableProperty(2f)
                else -> AnimatableProperty(0f)
            }
        }
        return build(
            EffectType.V_TWITCH, id,
            listOf(
                "amount" to p("Amount", 100f),
                "speed" to p("speed", 50f),
                "blurOn" to flag(fx.param("Blur"), true),
                "colorOn" to flag(fx.param("Color"), false),
                "lightOn" to flag(fx.param("Light"), true),
                "scaleOn" to flag(fx.param("Scale"), false),
                "slideOn" to flag(fx.param("Slide"), true),
                "blurAmount" to p("Blur Amount", 25f),
                "colorAmount" to p("Color Amount", 50f),
                "colorHue" to AnimatableProperty(fx.param("Colorize")?.values?.let(::hueOf) ?: 40f),
                "lightAmount" to p("Light Amount", 20f),
                "lightMode" to menu(fx.param("Light Behaviour"), 0),
                "scaleAmount" to p("Scale Amount", 50f),
                "scaleOriginX" to AnimatableProperty(origin?.getOrNull(0)?.toFloat() ?: 0.5f),
                "scaleOriginY" to AnimatableProperty(origin?.getOrNull(1)?.toFloat() ?: 0.5f),
                "slideAmount" to p("Slide Amount", 75f),
                "slideDirection" to p("Slide Direction", 0f),
                // The first "Time" is the channel's switch; the operator group repeats the name.
                "timeOn" to flag(fx.param("Time"), false),
                "timeAmount" to p("Time Amount", 50f),
                "timeDirection" to timeDirection,
                "seed" to p("Seed", 0f),
                "wrap" to AnimatableProperty(2f),
            ),
        )
    }

    // region Warps and wipes ---------------------------------------------------------------------------
    // After Effects' own warps have known setting names; Sapphire and BCC ones are matched by the
    // usual names and noted as approximate.

    /** The first of [names] the effect has. */
    private fun anyParam(fx: FfxEffect, vararg names: String): FfxParam? = names.firstNotNullOfOrNull { fx.param(it) }

    /** A 2D point setting as 0..1 across the preset's frame (y down), or [def]. */
    private fun point(fx: FfxEffect, c: Ctx, vararg names: String, def: Float = 0.5f): Pair<AnimatableProperty, AnimatableProperty> {
        val v = anyParam(fx, *names)?.values
        fun norm(i: Int, size: Double): Float {
            val raw = v?.getOrNull(i) ?: return def
            // Points are stored either as 0..1 or in pixels of the preset's frame.
            return (if (raw > 1.5) raw / size else raw).toFloat().coerceIn(-1f, 2f)
        }
        return AnimatableProperty(norm(0, c.width)) to AnimatableProperty(norm(1, c.height))
    }

    private fun approximate(fx: FfxEffect, notes: MutableList<String>) {
        if (!fx.matchName.startsWith("ADBE")) notes += "Settings are matched approximately"
    }

    private fun opticsCompensation(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        // Reverse Lens Distortion on gives the bulging fisheye look; off pinches the middle.
        val sign = if (fx.param("Reverse Lens Distortion")?.isOn == true) 1.0 else -1.0
        val (cx, cy) = point(fx, c, "View Center")
        return build(
            EffectType.V_FISHEYE, id,
            listOf(
                "amount" to c.prop(fx.param("Field Of View (FOV)") ?: fx.param("Field Of View"), 0f, scale = sign * 100.0 / 180.0),
                "centerX" to cx,
                "centerY" to cy,
            ),
        )
    }

    private fun fisheye(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val (cx, cy) = point(fx, c, "Center", "Lens Center")
        return build(
            EffectType.V_FISHEYE, id,
            listOf(
                "amount" to c.prop(anyParam(fx, "Amount", "Distortion", "Strength"), 50f, scale = if (fx.matchName.startsWith("S_")) 100.0 else 1.0),
                "centerX" to cx,
                "centerY" to cy,
            ),
        )
    }

    private fun bulge(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val h = anyParam(fx, "Horizontal Radius", "Radius", "Size")
        val v = fx.param("Vertical Radius")
        if (h != null && v != null && kotlin.math.abs((h.value ?: 0.0) - (v.value ?: 0.0)) > 1.0) notes += "An oval bulge is shown as a circle"
        val (cx, cy) = point(fx, c, "Bulge Center", "Center")
        return build(
            EffectType.V_BULGE, id,
            listOf(
                "amount" to c.prop(anyParam(fx, "Bulge Height", "Amount", "Strength"), 50f, scale = if (fx.param("Bulge Height") != null) 50.0 else 1.0),
                "radius" to c.prop(h, 350f, c.px),
                "centerX" to cx,
                "centerY" to cy,
            ),
        )
    }

    private fun twirl(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val (cx, cy) = point(fx, c, "Twirl Center", "Center")
        val pct = fx.param("Twirl Radius")
        return build(
            EffectType.V_TWIRL, id,
            listOf(
                "angle" to c.prop(anyParam(fx, "Angle", "Twist", "Amount"), 90f),
                // After Effects gives the radius in percent of the layer; others in pixels.
                "radius" to if (pct != null) c.prop(pct, 450f, scale = REF / 100.0 * 1.5) else c.prop(anyParam(fx, "Radius", "Size"), 450f, c.px),
                "centerX" to cx,
                "centerY" to cy,
            ),
        )
    }

    private fun waveWarp(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val type = when (fx.param("Wave Type")?.choice?.lowercase()) {
            null, "sine" -> 0f
            "triangle" -> 1f
            "square" -> 2f
            "sawtooth" -> 3f
            else -> {
                notes += "Wave type \"${fx.param("Wave Type")?.choice}\" is shown as Sine"
                0f
            }
        }
        val frequency = fx.param("Frequency")
        return build(
            EffectType.V_WAVES, id,
            listOf(
                "waveType" to AnimatableProperty(type),
                "height" to c.prop(anyParam(fx, "Wave Height", "Amplitude", "Height"), 20f, c.px),
                "width" to if (frequency != null && fx.param("Wave Width") == null) {
                    // Cycles across the frame.
                    AnimatableProperty((REF / (frequency.value ?: 6.75).coerceAtLeast(0.01)).toFloat().coerceIn(4f, 2000f))
                } else {
                    c.prop(anyParam(fx, "Wave Width", "Wavelength", "Width"), 160f, c.px)
                },
                "direction" to c.prop(anyParam(fx, "Direction", "Angle", "Rotate"), 90f),
                "speed" to c.prop(anyParam(fx, "Wave Speed", "Speed"), 1f),
                "phase" to c.prop(anyParam(fx, "Phase", "Ripple Phase"), 0f),
            ),
        )
    }

    private fun ripple(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val (cx, cy) = point(fx, c, "Center of Ripple", "Center")
        val radius = fx.param("Radius")
        return build(
            EffectType.V_RIPPLE, id,
            listOf(
                "height" to c.prop(anyParam(fx, "Wave Height", "Amplitude", "Height"), 12f, c.px),
                "width" to c.prop(anyParam(fx, "Wave Width", "Wavelength", "Width"), 90f, c.px),
                "speed" to c.prop(anyParam(fx, "Wave Speed", "Speed"), 1f),
                // After Effects' radius is a percent of the layer.
                "radius" to c.prop(radius, 900f, scale = if (fx.matchName.startsWith("ADBE")) REF / 100.0 * 1.5 else c.px),
                "centerX" to cx,
                "centerY" to cy,
                "phase" to c.prop(anyParam(fx, "Ripple Phase", "Phase"), 0f),
            ),
        )
    }

    private fun linearWipe(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect =
        build(
            EffectType.V_LINEAR_WIPE, id,
            listOf(
                "completion" to c.prop(anyParam(fx, "Transition Completion", "Completion"), 0f),
                "angle" to c.prop(fx.param("Wipe Angle"), 90f),
                "feather" to c.prop(fx.param("Feather"), 0f, c.px),
            ),
        )

    private fun circleWipe(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        approximate(fx, notes)
        val (cx, cy) = point(fx, c, "Center")
        return build(
            EffectType.V_CIRCLE_WIPE, id,
            listOf(
                "completion" to c.prop(anyParam(fx, "Wipe Percent", "Transition Completion", "Completion", "Wipe"), 0f),
                "centerX" to cx,
                "centerY" to cy,
                "feather" to c.prop(anyParam(fx, "Soft Edge", "Feather", "Softness"), 0f, c.px),
            ),
        )
    }

    // endregion

    private fun twixtor(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect? {
        val mode = fx.param("Time Remap Mode")?.choice
        if (mode != null && mode != "Speed") {
            notes += "Time Remap Mode \"$mode\" is not supported yet (Speed is)"
            return null
        }
        val interp = when (fx.param("Frame Interp")?.choice) {
            "Nearest" -> 0f
            "Blend" -> 1f
            else -> 2f
        }
        if (fx.params.any { it.name.startsWith("FG") && it.name.endsWith("Matte") && (it.value ?: 0.0) > 0.0 }) {
            notes += "Foreground mattes are not supported yet"
        }
        return build(
            EffectType.V_RETIME, id,
            listOf(
                "speed" to c.prop(fx.param("Speed %"), 100f),
                "interp" to AnimatableProperty(interp),
            ),
        )
    }

    private fun lensBlur(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float, scale: Double = 1.0) = c.prop(fx.param(name), def, scale)
        val gamma = (fx.param("Gamma")?.value ?: 100.0) / 100.0
        noteIfSet(fx, "Noise Intensity", 0.0, notes)
        if (fx.param("Mode")?.choice?.let { it != "Off" } == true) notes += "Z map depth is not supported yet"
        return build(
            EffectType.V_LENS_BLUR, id,
            listOf(
                "radius" to p("Iris Scale", 10f),
                "sides" to menu(fx.param("Iris Shape"), 0),
                "rotation" to p("Iris Rotation", 0f),
                "gamma" to AnimatableProperty(gamma.coerceIn(1.0, 8.0).toFloat()),
                "boost" to p("Highlight Boost", 0f),
                "threshold" to p("Highlight Threshold", 80f),
                "mix" to p("Mix with Original", 0f),
            ),
        )
    }

    private fun filmGlow(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        fun p(name: String, def: Float, scale: Double = 1.0) = c.prop(fx.param(name), def, scale)
        val mode = when (fx.param("Glow Apply Mode")?.choice) {
            "Screen", null -> 0f
            "Add" -> 1f
            "Normal" -> 2f
            else -> {
                notes += "Glow Apply Mode \"${fx.param("Glow Apply Mode")?.choice}\" is shown as Screen"
                0f
            }
        }
        val color = fx.param("Glow Color")?.values
        if (color != null && color.size >= 4 && color.drop(1).take(3).any { it < 254.0 }) notes += "Glow Color tint is not supported yet"
        return build(
            EffectType.V_FILM_GLOW, id,
            listOf(
                "intensity" to p("Glow Intensity", 5f),
                "radius" to p("Glow Radius", 30f, c.px),
                "threshold" to p("Glow Threshold", 50f),
                "desaturation" to p("Glow Desaturation", 0f),
                "redScale" to p("Red Scale", 100f),
                "greenScale" to p("Green Scale", 100f),
                "blueScale" to p("Blue Scale", 100f),
                "mode" to AnimatableProperty(mode),
            ),
        )
    }

    private fun brightnessContrast(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        noteIfOn(fx, "Use Legacy (supports HDR)", notes, "Legacy mode is shown with the current formula")
        return build(
            EffectType.BRIGHTNESS_CONTRAST, id,
            listOf(
                "brightness" to c.prop(fx.param("Brightness"), 0f),
                "contrast" to c.prop(fx.param("Contrast"), 0f),
            ),
        )
    }

    private fun exposure(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect {
        if (fx.param("Channels:")?.choice?.let { it != "Master" } == true) notes += "Per-channel exposure is not supported yet (Master is)"
        return build(
            EffectType.EXPOSURE, id,
            listOf(
                "exposure" to c.prop(fx.param("Exposure"), 0f),
                "offset" to c.prop(fx.param("Offset"), 0f),
                "gamma" to c.prop(fx.param("Gamma Correction"), 1f),
            ),
        )
    }

    private fun unsharp(fx: FfxEffect, c: Ctx, id: String, notes: MutableList<String>): Effect =
        build(
            EffectType.UNSHARP, id,
            listOf(
                "amount" to c.prop(fx.param("Amount"), 50f),
                "radius" to c.prop(fx.param("Radius"), 1f, c.px),
                "threshold" to c.prop(fx.param("Threshold"), 0f),
            ),
        )

    // endregion
}
