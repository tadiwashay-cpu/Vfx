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

/**
 * Trimmed source media (video with optional audio) on a video layer. On the main layer clips play
 * back to back; on overlay layers they sit anywhere and are composited over the main video.
 */
@Serializable
@SerialName("media")
data class MediaClip(
    override val id: String,
    val uri: String,
    val name: String,
    override val startUs: Long,
    override val sourceDurationUs: Long,
    override val trimInUs: Long = 0,
    override val trimOutUs: Long = sourceDurationUs,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = true,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
    val transform: Transform = Transform(),
    val grade: ColorGrade = ColorGrade(),
    val effects: List<Effect> = emptyList(),
    /** Null clip whose transform this clip inherits, like layer parenting in a compositor. */
    val parentId: String? = null,
    /** How an overlay combines with what is under it. Ignored on the main layer. */
    val blendMode: BlendMode = BlendMode.NORMAL,
    override val speed: Float = 1f,
    override val keepPitch: Boolean = true,
) : Clip, Retimed {
    override val durationUs: Long get() = Speed.timelineSpan(trimOutUs - trimInUs, speed)
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)

    /** Source media time shown at [timelineUs]. */
    fun sourceTime(timelineUs: Long): Long = (trimInUs + Speed.sourceSpan(localTime(timelineUs), speed)).coerceAtMost(trimOutUs)
}

/** Music, voice-over or sound effects on an audio layer. */
@Serializable
@SerialName("audio")
data class AudioClip(
    override val id: String,
    val uri: String,
    val name: String,
    override val startUs: Long,
    override val sourceDurationUs: Long,
    override val trimInUs: Long = 0,
    override val trimOutUs: Long = sourceDurationUs,
    val volume: Float = 1f,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
    override val speed: Float = 1f,
    override val keepPitch: Boolean = true,
) : Clip, Retimed {
    override val durationUs: Long get() = Speed.timelineSpan(trimOutUs - trimInUs, speed)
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
    val parentId: String? = null,
) : Clip {
    override val displayName: String get() = text.lineSequence().firstOrNull().orEmpty().ifBlank { "Text" }
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/**
 * Adjustment clip: its grade and effect stack are applied to everything on the main layer while the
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
    val effects: List<Effect> = emptyList(),
) : Clip {
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/**
 * Null object: an invisible transform that other clips can be parented to. Moving, scaling or
 * rotating the null carries its children with it. It is never drawn in the output.
 */
@Serializable
@SerialName("null")
data class NullClip(
    override val id: String,
    override val startUs: Long,
    override val durationUs: Long,
    val name: String = "Null",
    val transform: Transform = Transform(),
    val parentId: String? = null,
) : Clip {
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/** Transform of clips that have one (media, text, null). */
val Clip.transformOrNull: Transform?
    get() = when (this) {
        is MediaClip -> transform
        is TextClip -> transform
        is NullClip -> transform
        else -> null
    }

/** Returns the clip with [transform] replaced; clips without a transform are returned unchanged. */
fun Clip.withTransform(transform: Transform): Clip = when (this) {
    is MediaClip -> copy(transform = transform)
    is TextClip -> copy(transform = transform)
    is NullClip -> copy(transform = transform)
    else -> this
}

val Clip.parentIdOrNull: String?
    get() = when (this) {
        is MediaClip -> parentId
        is TextClip -> parentId
        is NullClip -> parentId
        else -> null
    }

fun Clip.withParentId(parentId: String?): Clip = when (this) {
    is MediaClip -> copy(parentId = parentId)
    is TextClip -> copy(parentId = parentId)
    is NullClip -> copy(parentId = parentId)
    else -> this
}

/** Grade of clips that carry one (media and adjustment clips). */
val Clip.gradeOrNull: ColorGrade?
    get() = when (this) {
        is MediaClip -> grade
        is EffectClip -> grade
        else -> null
    }

/** Effect stack of clips that carry one (media and adjustment clips). */
val Clip.effectsOrNull: List<Effect>?
    get() = when (this) {
        is MediaClip -> effects
        is EffectClip -> effects
        else -> null
    }

/** Sorted distinct times (clip-local) of every keyframe on the clip: transform and effect parameters. */
fun Clip.keyframeTimes(): List<Long> =
    ((transformOrNull?.keyframeTimes() ?: emptyList()) + EffectStack.keyframeTimes(effectsOrNull ?: emptyList())).distinct().sorted()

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
