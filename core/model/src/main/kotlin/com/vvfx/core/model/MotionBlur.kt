package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Project-wide motion blur settings, used by layers whose motion blur switch is on. The shutter
 * works like a film camera's: [shutterAngle] is the exposure as a fraction of a frame in degrees
 * (180 = half a frame) and [shutterPhase] where it opens relative to the frame time (-90 with a
 * 180 degree shutter centres the exposure on the frame).
 */
@Serializable
data class MotionBlurSettings(
    val shutterAngle: Float = 180f,
    val shutterPhase: Float = -90f,
    /** Sub-frame samples; more is smoother and slower to render. */
    val samples: Int = 8,
) {
    companion object {
        const val MAX_ANGLE = 720f
        const val MIN_PHASE = -360f
        const val MAX_PHASE = 360f
        const val MIN_SAMPLES = 2
        const val MAX_SAMPLES = 16
    }
}

/** Transform motion blur: the layer is drawn at several sub-frame times across the shutter and averaged. */
object MotionBlur {

    /** Timeline times sampled for the frame at [timelineUs]. */
    fun sampleTimes(settings: MotionBlurSettings, fps: Int, timelineUs: Long): LongArray {
        val n = settings.samples.coerceIn(MotionBlurSettings.MIN_SAMPLES, MotionBlurSettings.MAX_SAMPLES)
        val frameUs = 1_000_000.0 / fps.coerceAtLeast(1)
        val start = timelineUs + settings.shutterPhase / 360.0 * frameUs
        val span = settings.shutterAngle.coerceIn(0f, MotionBlurSettings.MAX_ANGLE) / 360.0 * frameUs
        return LongArray(n) { i -> (start + (i + 0.5) / n * span).roundToLong() }
    }

    /**
     * World transforms of [clip] across the shutter at [timelineUs], or an empty list when the
     * shutter is closed or the clip (with its parents) does not move during it, so static layers
     * cost nothing.
     */
    fun transformSamples(project: Project, clip: Clip, timelineUs: Long): List<TransformValues> {
        val settings = project.motionBlur
        if (settings.shutterAngle <= 0f) return emptyList()
        val last = (clip.endUs - 1).coerceAtLeast(clip.startUs)
        val values = sampleTimes(settings, project.fps, timelineUs).map { t -> Parenting.world(project, clip, t.coerceIn(clip.startUs, last)) }
        val first = values.first()
        return if (values.all { same(it, first) }) emptyList() else values
    }

    private fun same(a: TransformValues, b: TransformValues): Boolean =
        abs(a.x - b.x) < EPS && abs(a.y - b.y) < EPS && abs(a.scale - b.scale) < EPS && abs(a.rotationDeg - b.rotationDeg) < 0.01f

    private const val EPS = 1e-5f
}
