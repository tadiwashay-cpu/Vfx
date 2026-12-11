package com.vvfx.core.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

/**
 * One frame of a v_ "move the picture" effect (v_Shake, v_Twitch, v_BlurMoCurves) or of v_Flicker,
 * worked out on the CPU so the shader only samples.
 *
 * [rows] holds, for each motion blur sample and each colour channel (R, G, B), the inverse
 * transform as two rows (a, b, tx, c, d, ty): source = (a*x + b*y + tx, c*x + d*y + ty) for an
 * output point (x, y). Points are centred pixels of a frame whose short side is [REFERENCE] pixels;
 * the renderer scales the translations to the output size. y points up.
 */
class WarpBake(
    val rows: FloatArray,
    val samples: Int,
    /** True when the channels move differently (rows differ per channel). */
    val rgbSplit: Boolean,
    val gain: FloatArray = floatArrayOf(1f, 1f, 1f),
    val tint: FloatArray = floatArrayOf(1f, 1f, 1f),
    val tintMix: Float = 0f,
    /** 0 none (outside is transparent), 1 tile, 2 reflect. */
    val wrap: Int = 0,
) {
    /** True when the bake changes nothing: no movement and no colour change. */
    val isIdentity: Boolean
        get() = samples == 1 && !rgbSplit && tintMix == 0f && gain.all { it == 1f } &&
            IDENTITY_ROWS.indices.all { abs(rows[it] - IDENTITY_ROWS[it]) < 1e-6f }

    companion object {
        const val REFERENCE = 1080f
        const val MAX_SAMPLES = 8
        private val IDENTITY_ROWS = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f)
    }
}

/** Builds [WarpBake]s from effect settings and keyframes. Deterministic: the same frame always looks the same. */
object MotionFx {
    /** Effects that render through the warp pass. */
    fun usesWarp(type: EffectType): Boolean =
        type == EffectType.V_SHAKE || type == EffectType.V_TWITCH || type == EffectType.V_BLUR_MO || type == EffectType.V_FLICKER

    /**
     * Frame at clip-local [localUs] of [effect] (with its keyframes), on a canvas of [aspect]
     * (width / height), at [fps] frames per second (sets the motion blur shutter).
     */
    fun bake(effect: Effect, localUs: Long, fps: Double, aspect: Float): WarpBake? = when (effect.type) {
        EffectType.V_SHAKE -> shake(effect, localUs, fps)
        EffectType.V_TWITCH -> twitch(effect, localUs, fps)
        EffectType.V_BLUR_MO -> blurMo(effect, localUs, fps, aspect)
        EffectType.V_FLICKER -> flicker(effect, localUs)
        else -> null
    }

    /** Frame size in reference pixels for [aspect]. */
    fun frameSize(aspect: Float): Pair<Float, Float> {
        val r = WarpBake.REFERENCE
        return if (aspect >= 1f) r * aspect to r else r to r / aspect
    }

    // region v_Shake ----------------------------------------------------------------------------------

    private fun shake(e: Effect, localUs: Long, fps: Double): WarpBake {
        val blur = e.valueAt("motionBlur", localUs) >= 0.5f
        val length = e.valueAt("blurLength", localUs)
        val times = shutterTimes(localUs, if (blur) length.toDouble() else 0.0, 0.0, fps)
        val amps = floatArrayOf(e.valueAt("redAmp", localUs), e.valueAt("greenAmp", localUs), e.valueAt("blueAmp", localUs))
        val split = !(amps[0] == amps[1] && amps[1] == amps[2])
        val rows = FloatArray(times.size * 18)
        times.forEachIndexed { i, us ->
            val m = shakeAt(e, us)
            for (c in 0..2) {
                val k = amps[c]
                writeInverse(rows, (i * 3 + c) * 6, m.dx * k, m.dy * k, 1f + (m.scale - 1f) * k, m.tilt * k, 0f, 0f)
            }
        }
        return WarpBake(rows, times.size, split, wrap = e.valueAt("wrap", localUs).toInt())
    }

    private class Motion(val dx: Float, val dy: Float, val scale: Float, val tilt: Float)

    private fun shakeAt(e: Effect, us: Long): Motion {
        val t = us / 1_000_000.0
        val amp = e.valueAt("amplitude", us)
        val freq = e.valueAt("frequency", us).toDouble()
        val seed = e.valueAt("seed", us).toDouble() * 1000.0
        val style = e.valueAt("style", us).toInt()
        var u = t * freq
        var env = 1.0
        if (style != 0) {
            val tf = e.valueAt("twitchFreq", us).toDouble().coerceAtLeast(0.01)
            val still = e.valueAt("stillness", us).toDouble()
            val drift = e.valueAt("drift", us).toDouble()
            val seg = floor(t * tf)
            val p = t * tf - seg
            val on = if (hash(seg, seed + 7.0) > still) 1.0 else 0.0
            val onPrev = if (hash(seg - 1, seed + 7.0) > still) 1.0 else 0.0
            val ramp = smooth((p / 0.2).coerceIn(0.0, 1.0))
            env = drift + (1 - drift) * (onPrev + (on - onPrev) * ramp)
            if (style == 2) u = floor(u * 4) / 4 // Jumpy: hold positions, then jump.
        }
        val a = amp * env
        fun axis(rand: String, randF: String, wave: String, waveF: String, phase: Double, salt: Double): Double {
            val r = e.valueAt(rand, us) * noise(u * e.valueAt(randF, us) + phase, seed + salt)
            val w = e.valueAt(wave, us) * sin(2 * PI * (u * e.valueAt(waveF, us) + phase))
            return (r + w) * a
        }
        val xp = e.valueAt("xPhase", us).toDouble()
        val yp = e.valueAt("yPhase", us).toDouble()
        val dx = axis("xRandAmp", "xRandFreq", "xWaveAmp", "xWaveFreq", xp, 11.0)
        val dy = axis("yRandAmp", "yRandFreq", "yWaveAmp", "yWaveFreq", yp, 23.0)
        val dz = axis("zRandAmp", "zRandFreq", "zWaveAmp", "zWaveFreq", 0.0, 37.0)
        val tilt = axis("tiltRandAmp", "tiltRandFreq", "tiltWaveAmp", "tiltWaveFreq", 0.0, 51.0)
        val z = max(0.05, e.valueAt("zDist", us) + dz)
        return Motion(dx.toFloat(), dy.toFloat(), (1.0 / z).toFloat(), tilt.toFloat())
    }

    // endregion

    // region v_Twitch ---------------------------------------------------------------------------------

    private fun twitch(e: Effect, localUs: Long, fps: Double): WarpBake {
        val t = localUs / 1_000_000.0
        val master = e.valueAt("amount", localUs) / 100.0
        val speed = e.valueAt("speed", localUs).toDouble()
        val rate = 2.0 + speed * 0.2
        val seed = e.valueAt("seed", localUs).toDouble() * 97.0
        fun on(key: String) = e.valueAt(key, localUs) >= 0.5f
        fun pulse(salt: Double): Double {
            val x = t * rate + hash(salt, seed) * 0.5
            val k = floor(x)
            val p = x - k
            val strength = hash(k, seed + salt)
            val active = if (strength > 0.35) (strength - 0.35) / 0.65 else 0.0
            val sign = if (hash(k, seed + salt + 3.0) > 0.5) 1.0 else -1.0
            return active * sin(PI * p) * sign
        }
        val slide = if (on("slideOn")) master * e.valueAt("slideAmount", localUs) / 100.0 * 90.0 * pulse(1.0) else 0.0
        val dir = e.valueAt("slideDirection", localUs) * PI / 180.0
        val scaleK = if (on("scaleOn")) 1.0 + master * e.valueAt("scaleAmount", localUs) / 100.0 * 0.25 * abs(pulse(2.0)) else 1.0
        val blurPx = if (on("blurOn")) master * e.valueAt("blurAmount", localUs) / 100.0 * 80.0 * abs(pulse(3.0)) else 0.0
        val lightV = if (on("lightOn")) master * e.valueAt("lightAmount", localUs) / 100.0 * pulse(4.0) else 0.0
        val colorV = if (on("colorOn")) master * e.valueAt("colorAmount", localUs) / 100.0 * abs(pulse(5.0)) else 0.0

        val ox = (e.valueAt("scaleOriginX", localUs) - 0.5f) * WarpBake.REFERENCE
        val oy = (0.5f - e.valueAt("scaleOriginY", localUs)) * WarpBake.REFERENCE
        val dx = (slide * cos(dir)).toFloat()
        val dy = (slide * sin(dir)).toFloat()
        val n = if (blurPx > 1.0) WarpBake.MAX_SAMPLES else 1
        val rows = FloatArray(n * 18)
        for (i in 0 until n) {
            val f = if (n == 1) 0.0 else i / (n - 1.0) - 0.5
            val bx = (f * blurPx * cos(dir)).toFloat()
            val by = (f * blurPx * sin(dir)).toFloat()
            for (c in 0..2) writeInverse(rows, (i * 3 + c) * 6, dx + bx, dy + by, scaleK.toFloat(), 0f, ox, oy)
        }
        val mode = e.valueAt("lightMode", localUs).toInt()
        val light = when (mode) {
            0 -> 1.0 + abs(lightV) * 2.0
            1 -> 1.0 - abs(lightV) * 0.9
            else -> 1.0 + lightV * 1.5
        }.toFloat().coerceAtLeast(0f)
        val tint = ColorMath.hsvToRgb(e.valueAt("colorHue", localUs) / 360f, 0.7f, 1f)
        return WarpBake(
            rows,
            n,
            rgbSplit = false,
            gain = floatArrayOf(light, light, light),
            tint = tint,
            tintMix = colorV.toFloat().coerceIn(0f, 1f),
            wrap = e.valueAt("wrap", localUs).toInt(),
        )
    }

    // endregion

    // region v_BlurMoCurves -----------------------------------------------------------------------------

    private class Pose(val cx: Float, val cy: Float, val scale: Float, val rot: Float, val sx: Float, val sy: Float)

    private fun blurMo(e: Effect, localUs: Long, fps: Double, aspect: Float): WarpBake {
        val (w, h) = frameSize(aspect)
        fun pose(us: Long) = Pose(
            (e.valueAt("centerX", us) - 0.5f) * w,
            (0.5f - e.valueAt("centerY", us)) * h,
            1f / e.valueAt("zDist", us).coerceAtLeast(0.05f),
            e.valueAt("rotate", us),
            e.valueAt("shiftX", us),
            -e.valueAt("shiftY", us),
        )
        val shutter = e.valueAt("shutter", localUs).toDouble().let { if (it <= 0.0) 0.5 else it }
        val times = shutterTimes(localUs, shutter, e.valueAt("shutterShift", localUs).toDouble(), fps)
        val blurOnly = e.valueAt("mode", localUs) >= 0.5f
        val now = pose(localUs)
        val rows = FloatArray(times.size * 18)
        times.forEachIndexed { i, us ->
            val p = pose(us)
            // Blur only: the motion between this sample and now, without the transform itself.
            val scale = if (blurOnly) p.scale / now.scale else p.scale
            val rot = if (blurOnly) p.rot - now.rot else p.rot
            val sx = if (blurOnly) p.sx - now.sx else p.sx
            val sy = if (blurOnly) p.sy - now.sy else p.sy
            for (c in 0..2) writeInverse(rows, (i * 3 + c) * 6, sx, sy, scale, rot, p.cx, p.cy)
        }
        val b = e.valueAt("brightness", localUs)
        return WarpBake(rows, times.size, false, gain = floatArrayOf(b, b, b), wrap = e.valueAt("wrap", localUs).toInt())
    }

    // endregion

    // region v_Flicker -----------------------------------------------------------------------------------

    private fun flicker(e: Effect, localUs: Long): WarpBake {
        val t = localUs / 1_000_000.0
        val seed = e.valueAt("seed", localUs).toDouble() * 1000.0
        val f = e.valueAt("randFreq", localUs).toDouble()
        val x = t * f
        val k = floor(x)
        val r = (hash(k, seed) * 2 - 1).let { a -> a + (hash(k + 1, seed) * 2 - 1 - a) * smooth(x - k) }
        val wave = sin(2 * PI * t * e.valueAt("waveFreq", localUs))
        val dev = e.valueAt("amplitude", localUs) * (e.valueAt("randAmp", localUs) * r + e.valueAt("waveAmp", localUs) * wave)
        val b = e.valueAt("brightness", localUs)
        val gain = floatArrayOf(
            (b * (1 + dev * e.valueAt("redAmp", localUs))).toFloat().coerceAtLeast(0f),
            (b * (1 + dev * e.valueAt("greenAmp", localUs))).toFloat().coerceAtLeast(0f),
            (b * (1 + dev * e.valueAt("blueAmp", localUs))).toFloat().coerceAtLeast(0f),
        )
        val rows = FloatArray(18)
        for (c in 0..2) writeInverse(rows, c * 6, 0f, 0f, 1f, 0f, 0f, 0f)
        return WarpBake(rows, 1, false, gain = gain)
    }

    // endregion

    // region Helpers ------------------------------------------------------------------------------------

    /** Sample times across a shutter of [frames] frames centred on [localUs] (moved by [shift] shutters). */
    private fun shutterTimes(localUs: Long, frames: Double, shift: Double, fps: Double): List<Long> {
        if (frames <= 0.0 || fps <= 0.0) return listOf(localUs)
        val span = frames / fps * 1_000_000.0
        val n = WarpBake.MAX_SAMPLES
        val centre = localUs + shift * span
        return List(n) { i -> (centre + (i / (n - 1.0) - 0.5) * span).toLong().coerceAtLeast(0) }
    }

    /**
     * Writes the inverse of: scale by [scale] and rotate by [rotDeg] about ([cx], [cy]), then move
     * by ([dx], [dy]). Maps an output point back to the source point it shows.
     */
    private fun writeInverse(out: FloatArray, at: Int, dx: Float, dy: Float, scale: Float, rotDeg: Float, cx: Float, cy: Float) {
        val s = scale.coerceAtLeast(0.001f)
        val r = -rotDeg * PI.toFloat() / 180f
        val c = cos(r) / s
        val sn = sin(r) / s
        // source = R(-θ)/s * (p - d - centre) + centre
        val px = -dx - cx
        val py = -dy - cy
        out[at] = c
        out[at + 1] = -sn
        out[at + 2] = c * px - sn * py + cx
        out[at + 3] = sn
        out[at + 4] = c
        out[at + 5] = sn * px + c * py + cy
    }

    /** Hash of (x, seed) to 0..1. */
    fun hash(x: Double, seed: Double): Double {
        val v = sin(x * 127.1 + seed * 311.7) * 43758.5453
        return v - floor(v)
    }

    private fun smooth(x: Double) = x * x * (3 - 2 * x)

    /** Smooth value noise in about -1..1, two octaves. */
    fun noise(x: Double, seed: Double): Double {
        fun octave(v: Double, s: Double): Double {
            val i = floor(v)
            val f = v - i
            val a = hash(i, s) * 2 - 1
            val b = hash(i + 1, s) * 2 - 1
            return a + (b - a) * smooth(f)
        }
        return (octave(x, seed) * 0.7 + octave(x * 2.1, seed + 19.0) * 0.3) / 0.85
    }

    // endregion
}

/** v_Retime: a speed curve inside a clip, like a retiming plugin's Speed % mode. */
object Retime {
    private const val STEP_US = 4_000L

    /** The clip's v_Retime effect, if it has an enabled one. */
    fun effectOf(clip: Clip): Effect? = clip.effectsOrNull?.lastOrNull { it.enabled && it.type == EffectType.V_RETIME }

    /**
     * Source time (in source media microseconds, before trim) shown at clip-local [localUs] when
     * [effect]'s speed curve plays the clip from [startSourceUs] at a base [clipSpeed].
     */
    fun sourceTime(effect: Effect, localUs: Long, startSourceUs: Long, clipSpeed: Float): Long {
        var acc = 0.0
        var t = 0L
        while (t < localUs) {
            val next = minOf(localUs, t + STEP_US)
            val mid = (t + next) / 2
            acc += effect.valueAt("speed", mid) / 100.0 * (next - t)
            t = next
        }
        return startSourceUs + (acc * clipSpeed).toLong()
    }

    /** Frame blending for a retimed clip from the effect's Frame interp setting. */
    fun blendOf(effect: Effect): FrameBlend = when (effect.param("interp").toInt()) {
        0 -> FrameBlend.OFF
        1 -> FrameBlend.FRAME_MIX
        else -> FrameBlend.PIXEL_MOTION
    }
}
