package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * One color wheel (lift, gamma or gain). [x]/[y] is the puck position inside the unit disk, which
 * picks a hue (angle) and a strength (radius). [master] is the luminance ring below the wheel.
 */
@Serializable
data class ColorWheel(
    val x: Float = 0f,
    val y: Float = 0f,
    val master: Float = 0f,
) {
    val isNeutral: Boolean get() = x == 0f && y == 0f && master == 0f

    /** Clamps the puck to the unit disk. */
    fun normalized(): ColorWheel {
        val r = hypot(x, y)
        return if (r <= 1f) this else copy(x = x / r, y = y / r)
    }
}

/** Primary color correction for a clip (applied before node graph effects). */
@Serializable
data class ColorGrade(
    /** Exposure in stops, -3..3. */
    val exposure: Float = 0f,
    /** Contrast multiplier around mid-grey, 0..2. */
    val contrast: Float = 1f,
    /** Saturation multiplier, 0..2. */
    val saturation: Float = 1f,
    /** Warm (+) / cool (-) white balance shift, -1..1. */
    val temperature: Float = 0f,
    /** Magenta (+) / green (-) shift, -1..1. */
    val tint: Float = 0f,
    /** Hue rotation in degrees, -180..180. */
    val hueShift: Float = 0f,
    val lift: ColorWheel = ColorWheel(),
    val gamma: ColorWheel = ColorWheel(),
    val gain: ColorWheel = ColorWheel(),
    /** LUT reference, see [LutRef]. */
    val lutId: String? = null,
    val lutIntensity: Float = 1f,
) {
    val isIdentity: Boolean
        get() = exposure == 0f && contrast == 1f && saturation == 1f && temperature == 0f &&
            tint == 0f && hueShift == 0f && lift.isNeutral && gamma.isNeutral && gain.isNeutral &&
            (lutId == null || lutIntensity == 0f)

    companion object {
        val IDENTITY = ColorGrade()
    }
}

/** Grade controls exposed as sliders, with their ranges. */
enum class GradeSlider(val label: String, val min: Float, val max: Float, val default: Float) {
    EXPOSURE("Exposure", -3f, 3f, 0f),
    CONTRAST("Contrast", 0f, 2f, 1f),
    SATURATION("Saturation", 0f, 2f, 1f),
    TEMPERATURE("Temperature", -1f, 1f, 0f),
    TINT("Tint", -1f, 1f, 0f),
    HUE("Hue", -180f, 180f, 0f),
    LUT_INTENSITY("LUT mix", 0f, 1f, 1f);

    fun get(g: ColorGrade): Float = when (this) {
        EXPOSURE -> g.exposure
        CONTRAST -> g.contrast
        SATURATION -> g.saturation
        TEMPERATURE -> g.temperature
        TINT -> g.tint
        HUE -> g.hueShift
        LUT_INTENSITY -> g.lutIntensity
    }

    fun set(g: ColorGrade, v: Float): ColorGrade = when (this) {
        EXPOSURE -> g.copy(exposure = v)
        CONTRAST -> g.copy(contrast = v)
        SATURATION -> g.copy(saturation = v)
        TEMPERATURE -> g.copy(temperature = v)
        TINT -> g.copy(tint = v)
        HUE -> g.copy(hueShift = v)
        LUT_INTENSITY -> g.copy(lutIntensity = v)
    }
}

/** Identifies a LUT: built-ins are generated in code, imported ones live in app storage. */
object LutRef {
    private const val BUILTIN = "builtin:"
    private const val FILE = "file:"

    fun builtin(lut: BuiltInLut): String = BUILTIN + lut.name
    fun file(id: String): String = FILE + id

    fun builtinOf(ref: String?): BuiltInLut? =
        ref?.takeIf { it.startsWith(BUILTIN) }?.removePrefix(BUILTIN)?.let { n -> BuiltInLut.entries.firstOrNull { it.name == n } }

    fun fileIdOf(ref: String?): String? = ref?.takeIf { it.startsWith(FILE) }?.removePrefix(FILE)
}

/**
 * CPU reference for the grading math. The GLSL grade shader implements exactly these steps; the
 * functions here are used for LUT baking, UI swatches and unit tests.
 */
object ColorMath {
    private const val LR = 0.2126f
    private const val LG = 0.7152f
    private const val LB = 0.0722f

    /** How far a fully pushed wheel moves each channel. */
    const val LIFT_RANGE = 0.25f
    const val GAMMA_RANGE = 0.5f
    const val GAIN_RANGE = 0.5f

    fun luma(r: Float, g: Float, b: Float): Float = LR * r + LG * g + LB * b

    /**
     * Chroma offset for a wheel puck: the hue at the puck's angle with its luma removed, scaled by
     * the puck radius, plus the master ring on all channels.
     */
    fun wheelOffset(w: ColorWheel, range: Float): FloatArray {
        val n = w.normalized()
        val radius = hypot(n.x, n.y)
        val out = FloatArray(3) { n.master * range }
        if (radius > 0f) {
            val hue = ((atan2(n.y, n.x) / (2f * Math.PI.toFloat())) + 1f) % 1f
            val rgb = hsvToRgb(hue, 1f, 1f)
            val l = luma(rgb[0], rgb[1], rgb[2])
            for (i in 0..2) out[i] += (rgb[i] - l) * radius * range
        }
        return out
    }

    fun liftRgb(g: ColorGrade): FloatArray = wheelOffset(g.lift, LIFT_RANGE)
    fun gammaRgb(g: ColorGrade): FloatArray = wheelOffset(g.gamma, GAMMA_RANGE).map { max(0.1f, 1f + it) }.toFloatArray()
    fun gainRgb(g: ColorGrade): FloatArray = wheelOffset(g.gain, GAIN_RANGE).map { max(0f, 1f + it) }.toFloatArray()

    /** White balance multipliers for temperature/tint. */
    fun whiteBalance(g: ColorGrade): FloatArray = floatArrayOf(
        1f + 0.2f * g.temperature + 0.05f * g.tint,
        1f - 0.2f * g.tint,
        1f - 0.2f * g.temperature + 0.05f * g.tint,
    )

    /** 3x3 hue rotation matrix (row-major) around the grey axis. */
    fun hueMatrix(degrees: Float): FloatArray {
        val a = Math.toRadians(degrees.toDouble())
        val c = cos(a).toFloat()
        val s = sin(a).toFloat()
        val k = 1f / 3f
        val sq = kotlin.math.sqrt(k)
        return floatArrayOf(
            c + (1 - c) * k, k * (1 - c) - sq * s, k * (1 - c) + sq * s,
            k * (1 - c) + sq * s, c + k * (1 - c), k * (1 - c) - sq * s,
            k * (1 - c) - sq * s, k * (1 - c) + sq * s, c + k * (1 - c),
        )
    }

    /** Applies everything except the LUT step. Input and output are display-referred 0..1 RGB. */
    fun applyGrade(rgb: FloatArray, g: ColorGrade): FloatArray {
        var r = rgb[0]
        var gr = rgb[1]
        var b = rgb[2]
        // 1. Exposure.
        val ex = 2f.pow(g.exposure)
        r *= ex; gr *= ex; b *= ex
        // 2. White balance.
        val wb = whiteBalance(g)
        r *= wb[0]; gr *= wb[1]; b *= wb[2]
        // 3. Lift / gamma / gain: out = (gain * (in + lift * (1 - in))) ^ (1 / gamma).
        val lift = liftRgb(g)
        val gam = gammaRgb(g)
        val gain = gainRgb(g)
        val c = floatArrayOf(r, gr, b)
        for (i in 0..2) {
            val lifted = c[i] + lift[i] * (1f - c[i])
            c[i] = max(0f, gain[i] * lifted).pow(1f / gam[i])
        }
        // 4. Contrast around mid grey.
        for (i in 0..2) c[i] = (c[i] - 0.5f) * g.contrast + 0.5f
        // 5. Saturation.
        val l = luma(c[0], c[1], c[2])
        for (i in 0..2) c[i] = l + (c[i] - l) * g.saturation
        // 6. Hue rotation.
        if (g.hueShift != 0f) {
            val m = hueMatrix(g.hueShift)
            val o0 = m[0] * c[0] + m[1] * c[1] + m[2] * c[2]
            val o1 = m[3] * c[0] + m[4] * c[1] + m[5] * c[2]
            val o2 = m[6] * c[0] + m[7] * c[1] + m[8] * c[2]
            c[0] = o0; c[1] = o1; c[2] = o2
        }
        for (i in 0..2) c[i] = c[i].coerceIn(0f, 1f)
        return c
    }

    fun hsvToRgb(h: Float, s: Float, v: Float): FloatArray {
        val hh = ((h % 1f) + 1f) % 1f * 6f
        val i = hh.toInt()
        val f = hh - i
        val p = v * (1f - s)
        val q = v * (1f - s * f)
        val t = v * (1f - s * (1f - f))
        return when (i % 6) {
            0 -> floatArrayOf(v, t, p)
            1 -> floatArrayOf(q, v, p)
            2 -> floatArrayOf(p, v, t)
            3 -> floatArrayOf(p, q, v)
            4 -> floatArrayOf(t, p, v)
            else -> floatArrayOf(v, p, q)
        }
    }

    fun rgbToHsv(r: Float, g: Float, b: Float): FloatArray {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        val h = when {
            d == 0f -> 0f
            mx == r -> ((g - b) / d + 6f) % 6f
            mx == g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        } / 6f
        val s = if (mx == 0f) 0f else d / mx
        return floatArrayOf(h, s, mx)
    }

    /** Packs 0..1 RGB into an opaque ARGB int. */
    fun toArgb(rgb: FloatArray): Int {
        val r = (rgb[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val g = (rgb[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        val b = (rgb[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
