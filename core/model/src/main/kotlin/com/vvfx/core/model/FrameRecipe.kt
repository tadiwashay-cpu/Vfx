package com.vvfx.core.model

/** A text clip resolved for one frame. */
data class TextDraw(
    val clip: TextClip,
    val transform: TransformValues,
    val animation: TextFrameState,
)

/** Effects from an adjustment clip active at this frame. */
data class AdjustmentDraw(
    val grade: ColorGrade,
    val nodes: List<EffectNode>,
)

/**
 * Everything the FX renderer needs to draw one output frame on top of the decoded main-layer
 * video. Built from the project by [FrameRecipes] so the preview and the exporter render the same
 * thing.
 */
data class FrameRecipe(
    val timelineUs: Long,
    val clipId: String?,
    val transform: TransformValues = TransformValues.IDENTITY,
    /** Fade-to-black multiplier from the clip's fade in/out. */
    val fade: Float = 1f,
    val grade: ColorGrade = ColorGrade.IDENTITY,
    val nodes: List<EffectNode> = emptyList(),
    val adjustments: List<AdjustmentDraw> = emptyList(),
    val texts: List<TextDraw> = emptyList(),
    val canvas: Canvas = Canvas.PORTRAIT_9_16,
) {
    /** Changes when the set or order of GPU passes changes (not when only values change). */
    val structureKey: String
        get() = buildString {
            append(grade.lutId); append('|')
            nodes.forEach { append(it.type.ordinal).append(',') }
            append('|')
            adjustments.forEach { a -> append(a.grade.lutId).append(':'); a.nodes.forEach { append(it.type.ordinal).append(',') }; append(';') }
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
            .map { AdjustmentDraw(it.grade, it.graph.evaluateChain()) }
            .filter { !it.grade.isIdentity || it.nodes.isNotEmpty() }
        // Text layers are listed top-first in the project, so draw them bottom-up.
        val texts = project.layers.asReversed()
            .filter { it.type == LayerType.TEXT && !it.hidden }
            .mapNotNull { l -> l.clipAt(timelineUs) as? TextClip }
            .map { t ->
                val tl = t.localTime(timelineUs)
                TextDraw(t, t.transform.evaluate(tl), TextAnimator.evaluate(t, tl))
            }
        return FrameRecipe(
            timelineUs = timelineUs,
            clipId = clip?.id,
            transform = clip?.transform?.evaluate(local) ?: TransformValues.IDENTITY,
            fade = when {
                hiddenMain -> 0f
                clip == null -> 1f
                else -> fadeGain(local, clip.durationUs, clip.fadeInUs, clip.fadeOutUs)
            },
            grade = clip?.grade ?: ColorGrade.IDENTITY,
            nodes = clip?.graph?.evaluateChain() ?: emptyList(),
            adjustments = adjustments,
            texts = texts,
            canvas = project.canvas,
        )
    }
}
