package com.vvfx.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.min

/** Something placed on the timeline. All times are microseconds. */
@Serializable
sealed interface Clip {
    val id: String
    /** Position of the clip's first frame on the timeline. */
    val startUs: Long
    val durationUs: Long
    val endUs: Long get() = startUs + durationUs
    val displayName: String

    fun withStart(startUs: Long): Clip

    fun contains(timelineUs: Long): Boolean = timelineUs >= startUs && timelineUs < endUs

    /** Time relative to the clip start, clamped into the clip. */
    fun localTime(timelineUs: Long): Long = (timelineUs - startUs).coerceIn(0, maxOf(0, durationUs - 1))
}

/** Trimmed source media (video with optional audio) on the main video layer. */
@Serializable
@SerialName("media")
data class MediaClip(
    override val id: String,
    val uri: String,
    val name: String,
    override val startUs: Long,
    val sourceDurationUs: Long,
    val trimInUs: Long = 0,
    val trimOutUs: Long = sourceDurationUs,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = true,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
    val transform: Transform = Transform(),
    val grade: ColorGrade = ColorGrade(),
    val graph: NodeGraph = NodeGraph(),
) : Clip {
    override val durationUs: Long get() = trimOutUs - trimInUs
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)

    /** Source media time shown at [timelineUs]. */
    fun sourceTime(timelineUs: Long): Long = trimInUs + localTime(timelineUs)
}

/** Music, voice-over or sound effects on an audio layer. */
@Serializable
@SerialName("audio")
data class AudioClip(
    override val id: String,
    val uri: String,
    val name: String,
    override val startUs: Long,
    val sourceDurationUs: Long,
    val trimInUs: Long = 0,
    val trimOutUs: Long = sourceDurationUs,
    val volume: Float = 1f,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
) : Clip {
    override val durationUs: Long get() = trimOutUs - trimInUs
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

@Serializable
@SerialName("text")
data class TextClip(
    override val id: String,
    override val startUs: Long,
    override val durationUs: Long,
    val text: String,
    val style: TextStyle = TextStyle(),
    val transform: Transform = Transform(),
    val animationIn: TextAnimation = TextAnimation.FADE,
    val animationOut: TextAnimation = TextAnimation.FADE,
) : Clip {
    override val displayName: String get() = text.lineSequence().firstOrNull().orEmpty().ifBlank { "Text" }
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/**
 * Adjustment clip: its grade and node graph are applied to everything on the main layer while the
 * clip is active, like an adjustment layer in a compositor.
 */
@Serializable
@SerialName("effect")
data class EffectClip(
    override val id: String,
    override val startUs: Long,
    override val durationUs: Long,
    val name: String = "Adjustment",
    val grade: ColorGrade = ColorGrade(),
    val graph: NodeGraph = NodeGraph(),
) : Clip {
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/** Fade envelope for clips with fade in/out, evaluated at clip-local time. */
fun fadeGain(localUs: Long, durationUs: Long, fadeInUs: Long, fadeOutUs: Long): Float {
    var g = 1f
    if (fadeInUs > 0 && localUs < fadeInUs) g = min(g, localUs.toFloat() / fadeInUs)
    val outStart = durationUs - fadeOutUs
    if (fadeOutUs > 0 && localUs > outStart) g = min(g, (durationUs - localUs).toFloat() / fadeOutUs)
    return g.coerceIn(0f, 1f)
}

/** Minimum length a clip can be trimmed to. */
const val MIN_CLIP_US = 100_000L
