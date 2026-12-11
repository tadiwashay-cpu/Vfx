package com.vvfx.core.model

/** A text clip resolved for one frame. */
data class TextDraw(
    val clip: TextClip,
    val transform: TransformValues,
    val animation: TextFrameState,
    /** World transforms across the shutter when the layer has motion blur and the text moves; else empty. */
    val motionSamples: List<TransformValues> = emptyList(),
)

/**
 * A clip whose frame the renderer builds itself from two neighbouring source frames, because it
 * plays at a changed speed on a layer with frame blending on.
 */
data class BlendSource(
    val clipId: String,
    val uri: String,
    /** Source media time to show; usually between two frames. */
    val sourceUs: Long,
    val mode: FrameBlend,
)

/** A video on an overlay layer, resolved for one frame. Drawn over the main video in layer order. */
data class OverlayDraw(
    val clipId: String,
    val uri: String,
    /** Source media time to show, in microseconds. */
    val sourceUs: Long,
    /** Display size of the source (rotation applied), used to fit it into the canvas. */
    val width: Int,
    val height: Int,
    val transform: TransformValues,
    /** Fade in/out multiplier, applied to opacity. */
    val fade: Float,
    val blend: BlendMode,
    val grade: ColorGrade,
    val effects: List<Effect>,
    /** World transforms across the shutter when the layer has motion blur and the clip moves; else empty. */
    val motionSamples: List<TransformValues> = emptyList(),
    /** Frame blending between the two source frames around [sourceUs]; OFF at 100% speed. */
    val frameBlend: FrameBlend = FrameBlend.OFF,
)

/** Effects from an adjustment clip active at this frame. */
data class AdjustmentDraw(
    val grade: ColorGrade,
    val effects: List<Effect>,
)

/**
 * Everything the FX renderer needs to draw one output frame on top of the decoded main-layer
 * video. Built from the project by [FrameRecipes] so the preview and the exporter render the same
 * thing.
 */
data class FrameRecipe(
    val timelineUs: Long,
    val clipId: String?,
    /** Display size of the main clip's source (rotation applied), so effects stay inside its frame. 0 if unknown. */
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val transform: TransformValues = TransformValues.IDENTITY,
    /** Main clip world transforms across the shutter when its layer has motion blur and it moves; else empty. */
    val motionSamples: List<TransformValues> = emptyList(),
    /** Fade-to-black multiplier from the clip's fade in/out. */
    val fade: Float = 1f,
    val grade: ColorGrade = ColorGrade.IDENTITY,
    val effects: List<Effect> = emptyList(),
    /** Overlay videos, bottom first. */
    val overlays: List<OverlayDraw> = emptyList(),
    val adjustments: List<AdjustmentDraw> = emptyList(),
    val texts: List<TextDraw> = emptyList(),
    val canvas: Canvas = Canvas.PORTRAIT_9_16,
    /** Set when the main clip's frame is blended by the renderer instead of taken from the decoded video. */
    val mainBlend: BlendSource? = null,
) {
    /** Whether any clip in this frame is blended from neighbouring source frames. */
    val hasFrameBlend: Boolean get() = mainBlend != null || overlays.any { it.frameBlend != FrameBlend.OFF }

    /** The same frame without frame blending: what the preview shows while playing, to stay light. */
    fun withoutFrameBlend(): FrameRecipe =
        if (!hasFrameBlend) {
            this
        } else {
            copy(mainBlend = null, overlays = overlays.map { if (it.frameBlend == FrameBlend.OFF) it else it.copy(frameBlend = FrameBlend.OFF) })
        }

    /** Changes when the set or order of GPU passes changes (not when only values change). */
    val structureKey: String
        get() = buildString {
            append(grade.lutId); append('|')
            effects.forEach { append(it.type.ordinal).append(',') }
            append('|')
            overlays.forEach { o -> append(o.blend.ordinal).append(':').append(o.grade.lutId).append(':'); o.effects.forEach { append(it.type.ordinal).append(',') }; append(';') }
            append('|')
            adjustments.forEach { a -> append(a.grade.lutId).append(':'); a.effects.forEach { append(it.type.ordinal).append(',') }; append(';') }
        }

    companion object {
        val EMPTY = FrameRecipe(timelineUs = 0, clipId = null)
    }
}

object FrameRecipes {
    /**
     * Resolves the frame at [timelineUs]. [forClip] pins the main-layer clip (the exporter renders
     * one clip at a time); otherwise the clip under the playhead is used.
     */
    fun build(project: Project, timelineUs: Long, forClip: MediaClip? = null): FrameRecipe {
        val clip = forClip ?: project.mainClipAt(timelineUs)
        val local = clip?.let { (timelineUs - it.startUs).coerceIn(0, it.durationUs) } ?: 0L
        val hiddenMain = project.mainLayer.hidden
        val adjustments = project.layers
            .filter { it.type == LayerType.EFFECT && !it.hidden }
            .mapNotNull { l -> (l.clipAt(timelineUs) as? EffectClip) }
            .map { AdjustmentDraw(it.grade, EffectStack.resolve(it.effects, it.localTime(timelineUs))) }
            .filter { !it.grade.isIdentity || it.effects.isNotEmpty() }
        // Layers are listed top-first in the project, so overlays and text are drawn bottom-up.
        val overlays = project.layers.asReversed()
            .filter { it.type == LayerType.VIDEO && !it.isMain && !it.hidden }
            .mapNotNull { l -> (l.clipAt(timelineUs) as? MediaClip)?.let { l to it } }
            .map { (l, c) ->
                val cl = c.localTime(timelineUs)
                OverlayDraw(
                    clipId = c.id,
                    uri = c.uri,
                    sourceUs = c.sourceTime(timelineUs),
                    width = c.width,
                    height = c.height,
                    transform = Parenting.world(project, c, timelineUs),
                    fade = fadeGain(cl, c.durationUs, c.fadeInUs, c.fadeOutUs),
                    blend = c.blendMode,
                    grade = c.grade,
                    effects = EffectStack.resolve(c.effects, cl),
                    motionSamples = if (l.motionBlur) MotionBlur.transformSamples(project, c, timelineUs) else emptyList(),
                    frameBlend = if (c.isRetimed) l.frameBlend else FrameBlend.OFF,
                )
            }
            .filter { it.transform.opacity * it.fade > 0f && it.transform.scale > 0f }
        val texts = project.layers.asReversed()
            .filter { it.type == LayerType.TEXT && !it.hidden }
            .mapNotNull { l -> (l.clipAt(timelineUs) as? TextClip)?.let { l to it } }
            .map { (l, t) ->
                val tl = t.localTime(timelineUs)
                TextDraw(
                    t,
                    Parenting.world(project, t, timelineUs),
                    TextAnimator.evaluate(t, tl),
                    motionSamples = if (l.motionBlur) MotionBlur.transformSamples(project, t, timelineUs) else emptyList(),
                )
            }
        return FrameRecipe(
            timelineUs = timelineUs,
            clipId = clip?.id,
            sourceWidth = clip?.width ?: 0,
            sourceHeight = clip?.height ?: 0,
            transform = clip?.let { Parenting.world(project, it, it.startUs + local) } ?: TransformValues.IDENTITY,
            motionSamples = if (clip != null && project.mainLayer.motionBlur) MotionBlur.transformSamples(project, clip, timelineUs) else emptyList(),
            fade = when {
                hiddenMain -> 0f
                clip == null -> 1f
                else -> fadeGain(local, clip.durationUs, clip.fadeInUs, clip.fadeOutUs)
            },
            grade = clip?.grade ?: ColorGrade.IDENTITY,
            effects = clip?.let { EffectStack.resolve(it.effects, local) } ?: emptyList(),
            overlays = overlays,
            adjustments = adjustments,
            texts = texts,
            canvas = project.canvas,
            mainBlend = clip?.takeIf { it.isRetimed && project.mainLayer.frameBlend != FrameBlend.OFF }?.let {
                BlendSource(it.id, it.uri, it.sourceTime(it.startUs + local), project.mainLayer.frameBlend)
            },
        )
    }
}
