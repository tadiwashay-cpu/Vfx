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
    /** Masks in the video's own frame, top first. */
    val masks: List<Mask> = emptyList(),
) : Clip, Retimed {
    override val durationUs: Long get() = Speed.timelineSpan(trimOutUs - trimInUs, speed)
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)

    /** Source media time shown at [timelineUs]. */
    fun sourceTime(timelineUs: Long): Long = (trimInUs + Speed.sourceSpan(localTime(timelineUs), speed)).coerceAtMost(trimOutUs)
}

/**
 * A compound clip: a [Composition] placed on a video layer, like a precomp layer in a compositor.
 * It shows the composition from [trimInUs] (composition time) for [durationUs], and has its own
 * transform, grade, effects, fades, blend mode and sound level on top of what is inside. Several
 * compound clips can show the same composition; editing it changes all of them.
 */
@Serializable
@SerialName("comp")
data class CompClip(
    override val id: String,
    val compId: String,
    val name: String,
    override val startUs: Long,
    /** The composition's length; trims stay inside it. Kept in step by [Compositions]. */
    val sourceDurationUs: Long,
    val trimInUs: Long = 0,
    val trimOutUs: Long = sourceDurationUs,
    val volume: Float = 1f,
    val muted: Boolean = false,
    val fadeInUs: Long = 0,
    val fadeOutUs: Long = 0,
    val transform: Transform = Transform(),
    val grade: ColorGrade = ColorGrade(),
    val effects: List<Effect> = emptyList(),
    val parentId: String? = null,
    /** How it combines with what is under it on an overlay layer. Ignored on the main layer. */
    val blendMode: BlendMode = BlendMode.NORMAL,
    /** Masks in the composition's frame, top first. */
    val masks: List<Mask> = emptyList(),
) : Clip {
    override val durationUs: Long get() = trimOutUs - trimInUs
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)

    /** Composition time shown at [timelineUs]. */
    fun compTime(timelineUs: Long): Long = trimInUs + localTime(timelineUs)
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
    /** Per-character animators, applied in order on top of the in and out animations. */
    val animators: List<TextAnimatorDef> = emptyList(),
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
    /** Masks in the frame: the grade and effects only act inside them. */
    val masks: List<Mask> = emptyList(),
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
        is CompClip -> transform
        is ShapeClip -> transform
        else -> null
    }

/** Returns the clip with [transform] replaced; clips without a transform are returned unchanged. */
fun Clip.withTransform(transform: Transform): Clip = when (this) {
    is MediaClip -> copy(transform = transform)
    is TextClip -> copy(transform = transform)
    is NullClip -> copy(transform = transform)
    is CompClip -> copy(transform = transform)
    is ShapeClip -> copy(transform = transform)
    else -> this
}

val Clip.parentIdOrNull: String?
    get() = when (this) {
        is MediaClip -> parentId
        is TextClip -> parentId
        is NullClip -> parentId
        is CompClip -> parentId
        is ShapeClip -> parentId
        else -> null
    }

fun Clip.withParentId(parentId: String?): Clip = when (this) {
    is MediaClip -> copy(parentId = parentId)
    is TextClip -> copy(parentId = parentId)
    is NullClip -> copy(parentId = parentId)
    is CompClip -> copy(parentId = parentId)
    is ShapeClip -> copy(parentId = parentId)
    else -> this
}

/** Grade of clips that carry one (media, compound and adjustment clips). */
val Clip.gradeOrNull: ColorGrade?
    get() = when (this) {
        is MediaClip -> grade
        is EffectClip -> grade
        is CompClip -> grade
        is ShapeClip -> grade
        else -> null
    }

/** Returns the clip with [grade] replaced; clips without a grade are returned unchanged. */
fun Clip.withGrade(grade: ColorGrade): Clip = when (this) {
    is MediaClip -> copy(grade = grade)
    is EffectClip -> copy(grade = grade)
    is CompClip -> copy(grade = grade)
    is ShapeClip -> copy(grade = grade)
    else -> this
}

/** Effect stack of clips that carry one (media, compound and adjustment clips). */
val Clip.effectsOrNull: List<Effect>?
    get() = when (this) {
        is MediaClip -> effects
        is EffectClip -> effects
        is CompClip -> effects
        is ShapeClip -> effects
        else -> null
    }

/** Returns the clip with [effects] replaced; clips without an effect stack are returned unchanged. */
fun Clip.withEffects(effects: List<Effect>): Clip = when (this) {
    is MediaClip -> copy(effects = effects)
    is EffectClip -> copy(effects = effects)
    is CompClip -> copy(effects = effects)
    is ShapeClip -> copy(effects = effects)
    else -> this
}

/** Masks of clips that carry them (video, compound and adjustment clips). */
val Clip.masksOrNull: List<Mask>?
    get() = when (this) {
        is MediaClip -> masks
        is EffectClip -> masks
        is CompClip -> masks
        is ShapeClip -> masks
        else -> null
    }

/** Returns the clip with [masks] replaced; clips without masks are returned unchanged. */
fun Clip.withMasks(masks: List<Mask>): Clip = when (this) {
    is MediaClip -> copy(masks = masks)
    is EffectClip -> copy(masks = masks)
    is CompClip -> copy(masks = masks)
    is ShapeClip -> copy(masks = masks)
    else -> this
}

/** Fade in and out of clips that have them (media, audio and compound clips), else (0, 0). */
val Clip.fades: Pair<Long, Long>
    get() = when (this) {
        is MediaClip -> fadeInUs to fadeOutUs
        is AudioClip -> fadeInUs to fadeOutUs
        is CompClip -> fadeInUs to fadeOutUs
        else -> 0L to 0L
    }

/** Sorted distinct times (clip-local) of every keyframe on the clip: transform, effect parameters and masks. */
fun Clip.keyframeTimes(): List<Long> =
    ((transformOrNull?.keyframeTimes() ?: emptyList()) + EffectStack.keyframeTimes(effectsOrNull ?: emptyList()) + Masks.keyframeTimes(masksOrNull ?: emptyList()) +
        ClipContents.keyframeTimes(this))
        .distinct().sorted()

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

/**
 * Moves every keyframe at clip-local [fromUs] (transform, effect parameters and masks alike) to [toUs],
 * clamped to the clip. Returns null when the move would land on another keyframe of the same
 * property, so a drag can stop at the neighbour instead of merging two keys.
 */
fun Clip.moveKeyframes(fromUs: Long, toUs: Long, toleranceUs: Long = AnimatableProperty.KEYFRAME_TOLERANCE_US): Clip? {
    val to = toUs.coerceIn(0L, durationUs)
    var blocked = false
    fun shift(p: AnimatableProperty): AnimatableProperty {
        val i = p.keyframes.indexOfFirst { kotlin.math.abs(it.timeUs - fromUs) <= toleranceUs }
        if (i < 0) return p
        if (p.keyframes.withIndex().any { (j, k) -> j != i && kotlin.math.abs(k.timeUs - to) < AnimatableProperty.MIN_KEYFRAME_GAP_US }) {
            blocked = true
            return p
        }
        return p.copy(keyframes = p.keyframes.mapIndexed { j, k -> if (j == i) k.copy(timeUs = to) else k }.sortedBy { it.timeUs })
    }
    var out: Clip = this
    transformOrNull?.let { out = out.withTransform(it.map(::shift)) }
    effectsOrNull?.let { stack -> out = out.withEffects(stack.map { e -> e.mapAnimated(::shift) }) }
    masksOrNull?.takeIf { it.isNotEmpty() }?.let { masks ->
        val moved = Masks.moveKeys(masks, fromUs, to, toleranceUs)
        if (moved == null) blocked = true else out = out.withMasks(moved)
    }
    out = ClipContents.mapAnimated(out, ::shift)
    if (out is ShapeClip) {
        val items = out.items.map { item ->
            val keys = PathKeys.move(item.pathKeys, fromUs, to, toleranceUs)
            if (keys == null) { blocked = true; item } else item.copy(pathKeys = keys)
        }
        out = out.copy(items = items)
    }
    return if (blocked) null else out
}

/** Animated contents beyond transform, effects and masks: text animators and shape layer contents. */
object ClipContents {
    fun keyframeTimes(clip: Clip): List<Long> = when (clip) {
        is TextClip -> TextAnimators.keyframeTimes(clip.animators)
        is ShapeClip -> Shapes.keyframeTimes(clip.items)
        else -> emptyList()
    }

    /** Applies [f] to every animated number of the contents (not to path keys). */
    fun mapAnimated(clip: Clip, f: (AnimatableProperty) -> AnimatableProperty): Clip = when (clip) {
        is TextClip -> clip.copy(animators = clip.animators.map { a -> a.copy(params = a.params.mapAnimated(f)) })
        is ShapeClip -> clip.copy(
            items = clip.items.map { item ->
                item.copy(params = item.params.mapAnimated(f), ops = item.ops.map { op -> op.copy(params = op.params.mapAnimated(f)) })
            },
        )
        else -> clip
    }

    fun shiftedAndClipped(clip: Clip, deltaUs: Long, durationUs: Long): Clip = when (clip) {
        is TextClip -> clip.copy(animators = TextAnimators.shiftedAndClipped(clip.animators, deltaUs, durationUs))
        is ShapeClip -> clip.copy(items = Shapes.shiftedAndClipped(clip.items, deltaUs, durationUs))
        else -> clip
    }

    fun timeScaled(clip: Clip, factor: Double, durationUs: Long): Clip = when (clip) {
        is TextClip -> clip.copy(animators = TextAnimators.timeScaled(clip.animators, factor, durationUs))
        is ShapeClip -> clip.copy(items = Shapes.timeScaled(clip.items, factor, durationUs))
        else -> clip
    }

    fun withFreshIds(clip: Clip, newId: () -> String): Clip = when (clip) {
        is TextClip -> clip.copy(animators = TextAnimators.withFreshIds(clip.animators, newId))
        is ShapeClip -> clip.copy(items = Shapes.withFreshIds(clip.items, newId))
        else -> clip
    }
}
