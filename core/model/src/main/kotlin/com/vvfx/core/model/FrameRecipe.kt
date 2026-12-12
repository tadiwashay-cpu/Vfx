package com.vvfx.core.model

/** A text clip resolved for one frame. */
data class TextDraw(
    val clip: TextClip,
    val transform: TransformValues,
    val animation: TextFrameState,
    /** World transforms across the shutter when the layer has motion blur and the text moves; else empty. */
    val motionSamples: List<TransformValues> = emptyList(),
    /** Clip-local time for the text animators; 0 when none of them changes over time, so still text is drawn once. */
    val animatorUs: Long = 0,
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
    /** Set when a v_Retime speed curve picks the source time: the renderer must always draw this frame itself. */
    val retimed: Boolean = false,
    /** v_Retime motion blur: shutter as a share of one output frame (0.5 = 180°), drawn along the motion. 0 = none. */
    val shutter: Float = 0f,
    /** Source time the clip moves on in one output frame, so the blur matches how fast it plays. */
    val stepUs: Long = 0,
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
    /** Set for a compound clip: the composition's frame, drawn instead of a video ([uri] is empty). */
    val comp: FrameRecipe? = null,
    /** Masks in the clip's own frame, top first; empty shows the whole clip. */
    val masks: List<MaskDraw> = emptyList(),
    /** Set for a shape layer: its contents, drawn in the layer frame instead of a video ([uri] is empty). */
    val shape: ShapeDraw? = null,
)

/** Effects from an adjustment clip active at this frame. */
data class AdjustmentDraw(
    val grade: ColorGrade,
    val effects: List<Effect>,
    /** Masks in the frame: the grade and effects only act inside them. Empty: everywhere. */
    val masks: List<MaskDraw> = emptyList(),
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
    /** Masks on the main clip, in its own frame, top first. */
    val masks: List<MaskDraw> = emptyList(),
    /** Overlay videos, bottom first. */
    val overlays: List<OverlayDraw> = emptyList(),
    val adjustments: List<AdjustmentDraw> = emptyList(),
    val texts: List<TextDraw> = emptyList(),
    val canvas: Canvas = Canvas.PORTRAIT_9_16,
    /**
     * Set when the main clip's frame is made by the renderer instead of taken from the player's
     * decoded video: a retimed clip with frame blending on, or any main clip inside a composition
     * (mode OFF then: the nearest source frame).
     */
    val mainBlend: BlendSource? = null,
    /** Set when the main clip is a compound clip: the composition's frame is the main picture. */
    val mainComp: FrameRecipe? = null,
    /**
     * True for a composition's frame drawn into a compound clip: it starts transparent, not black,
     * and nothing in it is decoded by the player.
     */
    val nested: Boolean = false,
    /** Tells apart the renderer's per-instance resources (text, targets) for nested frames; "" at the top. */
    val instanceKey: String = "",
) {
    /** Whether any clip in this frame, or in a composition it shows, is blended from neighbouring source frames. */
    val hasFrameBlend: Boolean
        get() = (mainBlend != null && (mainBlend.mode != FrameBlend.OFF || mainBlend.retimed)) ||
            mainComp?.hasFrameBlend == true ||
            overlays.any { it.frameBlend != FrameBlend.OFF || it.comp?.hasFrameBlend == true }

    /**
     * The same frame without frame blending: what the preview shows while playing, to stay light.
     * Main clips inside compositions are still decoded by the renderer, one frame each.
     */
    fun withoutFrameBlend(): FrameRecipe =
        if (!hasFrameBlend) {
            this
        } else {
            copy(
                mainBlend = if (nested || mainBlend?.retimed == true) mainBlend?.copy(mode = FrameBlend.OFF) else null,
                mainComp = mainComp?.withoutFrameBlend(),
                overlays = overlays.map { o ->
                    if (o.frameBlend == FrameBlend.OFF && o.comp?.hasFrameBlend != true) o else o.copy(frameBlend = FrameBlend.OFF, comp = o.comp?.withoutFrameBlend())
                },
            )
        }

    /** True when this frame, or a composition it shows, needs the renderer to decode video itself. */
    val decodesVideo: Boolean
        get() = mainBlend != null || mainComp != null || overlays.any { it.comp != null || it.frameBlend != FrameBlend.OFF }

    /** Changes when the set or order of GPU passes changes (not when only values change). */
    val structureKey: String
        get() = buildString {
            if (nested) append('n')
            append(grade.lutId); append('|')
            if (masks.isNotEmpty()) append('m')
            effects.forEach { append(it.type.ordinal).append(',') }
            append('|')
            mainComp?.let { append('{').append(it.structureKey).append('}') }
            overlays.forEach { o ->
                append(o.blend.ordinal).append(':').append(o.grade.lutId).append(':')
                if (o.masks.isNotEmpty()) append('m')
                o.effects.forEach { append(it.type.ordinal).append(',') }
                o.comp?.let { append('{').append(it.structureKey).append('}') }
                if (o.shape != null) append('s')
                append(';')
            }
            append('|')
            adjustments.forEach { a -> append(a.grade.lutId).append(':'); if (a.masks.isNotEmpty()) append('m'); a.effects.forEach { append(it.type.ordinal).append(',') }; append(';') }
        }

    companion object {
        val EMPTY = FrameRecipe(timelineUs = 0, clipId = null)
    }
}

object FrameRecipes {
    /** Source time of [clip] at clip-local [localUs] under its v_Retime speed curve, or null without one. */
    fun retimedSource(clip: MediaClip, localUs: Long): Long? {
        val effect = Retime.effectOf(clip) ?: return null
        val frameUs = 33_333L
        val last = (clip.sourceDurationUs - frameUs).coerceAtLeast(0)
        return Retime.sourceTime(effect, localUs, clip.trimInUs, clip.speed).coerceIn(0, last)
    }

    /**
     * How far (clip time, microseconds) v_Twitch's Time channel pushes a clip with effect [stack]
     * at clip-local [localUs]; 0 without a Twitch whose Time is on.
     */
    fun timePush(stack: List<Effect>?, localUs: Long, fps: Double): Long =
        stack?.sumOf { MotionFx.twitchTimeOffsetUs(it, localUs, fps) } ?: 0L

    private fun timeTwitched(stack: List<Effect>?, localUs: Long): Boolean =
        stack?.any { MotionFx.twitchTimeOn(it, localUs) } == true

    /**
     * Source time [m] shows at clip-local [localUs] pushed by [pushUs] (following its v_Retime
     * curve if it has one). A push may reach past the trim into the rest of the file, but never
     * past either end of it.
     */
    private fun pushedSource(m: MediaClip, localUs: Long, pushUs: Long): Long {
        val at = (localUs + pushUs).coerceAtLeast(0)
        retimedSource(m, at)?.let { return it }
        val last = (m.sourceDurationUs - 33_333L).coerceAtLeast(0)
        return (m.trimInUs + Speed.sourceSpan(at, m.speed)).coerceIn(0, last)
    }

    /** Pixel size a composition's frame is described at, for fitting it into a canvas (it fills it). */
    private const val COMP_SHORT_SIDE = 1080

    /**
     * Resolves the frame at [timelineUs]. [forClip] pins the main-layer clip (the exporter renders
     * one clip at a time); otherwise the clip under the playhead is used.
     */
    fun build(project: Project, timelineUs: Long, forClip: Clip? = null): FrameRecipe =
        build(project, timelineUs, forClip, nested = false, prefix = "", depth = 0)

    /**
     * [pushAdjustments] off: v_Twitch Time on adjustment layers is already applied (this is the
     * frame under them at the pushed time). [decodeMain]: the renderer decodes the main clip itself.
     */
    private fun build(
        project: Project,
        timelineUs: Long,
        forClip: Clip?,
        nested: Boolean,
        prefix: String,
        depth: Int,
        pushAdjustments: Boolean = true,
        decodeMain: Boolean = false,
    ): FrameRecipe {
        val clip = forClip ?: project.mainVisualAt(timelineUs)
        val media = clip as? MediaClip
        val compClip = clip as? CompClip
        val local = clip?.let { (timelineUs - it.startUs).coerceIn(0, it.durationUs) } ?: 0L
        val fps = project.fps.toDouble()
        val aspect = project.canvas.sizeForShortSide(COMP_SHORT_SIDE).let { (w, h) -> w.toFloat() / h }
        fun fx(stack: List<Effect>, localUs: Long) = EffectStack.resolveForFrame(stack, localUs, fps, aspect)
        val hiddenMain = project.mainLayer.hidden
        val (compW, compH) = project.canvas.sizeForShortSide(COMP_SHORT_SIDE)
        fun compFrame(c: CompClip, atUs: Long): FrameRecipe? {
            if (depth + 1 >= Compositions.MAX_DEPTH) return null
            val view = Compositions.view(project, c.compId) ?: return null
            return build(view, c.compTime(atUs), null, nested = true, prefix = prefix + c.id + "/", depth = depth + 1)
        }
        val adjustmentClips = project.layers
            .filter { it.type == LayerType.EFFECT && !it.hidden }
            .mapNotNull { l -> (l.clipAt(timelineUs) as? EffectClip) }
        val adjustments = adjustmentClips
            .map { AdjustmentDraw(it.grade, fx(it.effects, it.localTime(timelineUs)), Masks.resolve(it.masks, it.localTime(timelineUs))) }
            .filter { !it.grade.isIdentity || it.effects.isNotEmpty() }
        fun textsAt(atUs: Long) = project.layers.asReversed()
            .filter { it.type == LayerType.TEXT && !it.hidden }
            .mapNotNull { l -> (l.clipAt(atUs) as? TextClip)?.let { l to it } }
            .map { (l, t) ->
                val tl = t.localTime(atUs)
                TextDraw(
                    t,
                    Parenting.world(project, t, atUs),
                    TextAnimator.evaluate(t, tl),
                    motionSamples = if (l.motionBlur) MotionBlur.transformSamples(project, t, atUs) else emptyList(),
                    animatorUs = if (t.animators.any { it.enabled && (it.isAnimated || it.wiggly) }) tl else 0L,
                )
            }
        // v_Twitch Time on an adjustment layer pushes the video under it: the frame is the one
        // from the pushed time, with the adjustment layers and text (drawn above them) from now.
        // While Time is on the renderer decodes the main clip itself, so jumps don't switch sources.
        if (pushAdjustments) {
            val timed = adjustmentClips.filter { timeTwitched(it.effects, it.localTime(timelineUs)) }
            if (timed.isNotEmpty()) {
                val push = timed.sumOf { timePush(it.effects, it.localTime(timelineUs), fps) }
                val under = build(project, (timelineUs + push).coerceAtLeast(0), forClip, nested, prefix, depth, pushAdjustments = false, decodeMain = true)
                return under.copy(timelineUs = timelineUs, adjustments = adjustments, texts = textsAt(timelineUs))
            }
        }
        // Layers are listed top-first in the project, so overlays and text are drawn bottom-up.
        val overlays = project.layers.asReversed()
            .filter { (it.type == LayerType.VIDEO && !it.isMain || it.type == LayerType.SHAPE) && !it.hidden }
            .mapNotNull { l -> l.clipAt(timelineUs)?.takeIf { it is MediaClip || it is CompClip || it is ShapeClip }?.let { l to it } }
            .mapNotNull { (l, c) ->
                val cl = c.localTime(timelineUs)
                val samples = if (l.motionBlur) MotionBlur.transformSamples(project, c, timelineUs) else emptyList()
                val push = timePush(c.effectsOrNull, cl, fps)
                when (c) {
                    is MediaClip -> OverlayDraw(
                        clipId = prefix + c.id,
                        uri = c.uri,
                        sourceUs = if (push != 0L) pushedSource(c, cl, push) else retimedSource(c, cl) ?: c.sourceTime(timelineUs),
                        width = c.width,
                        height = c.height,
                        transform = Parenting.world(project, c, timelineUs),
                        fade = fadeGain(cl, c.durationUs, c.fadeInUs, c.fadeOutUs),
                        blend = c.blendMode,
                        grade = c.grade,
                        effects = fx(c.effects, cl),
                        motionSamples = samples,
                        frameBlend = Retime.effectOf(c)?.let(Retime::blendOf) ?: if (c.isRetimed) l.frameBlend else FrameBlend.OFF,
                        masks = Masks.resolve(c.masks, cl),
                    )
                    is CompClip -> compFrame(c, timelineUs + push)?.let { frame ->
                        OverlayDraw(
                            clipId = prefix + c.id,
                            uri = "",
                            sourceUs = c.compTime(timelineUs + push),
                            width = compW,
                            height = compH,
                            transform = Parenting.world(project, c, timelineUs),
                            fade = fadeGain(cl, c.durationUs, c.fadeInUs, c.fadeOutUs),
                            blend = c.blendMode,
                            grade = c.grade,
                            effects = fx(c.effects, cl),
                            motionSamples = samples,
                            comp = frame,
                            masks = Masks.resolve(c.masks, cl),
                        )
                    }
                    is ShapeClip -> OverlayDraw(
                        clipId = prefix + c.id,
                        uri = "",
                        sourceUs = cl,
                        width = compW,
                        height = compH,
                        transform = Parenting.world(project, c, timelineUs),
                        fade = 1f,
                        blend = c.blendMode,
                        grade = c.grade,
                        effects = fx(c.effects, cl),
                        motionSamples = samples,
                        masks = Masks.resolve(c.masks, cl),
                        shape = Shapes.resolve(c, cl, compW.toFloat(), compH.toFloat()),
                    )
                    else -> null
                }
            }
            .filter { it.transform.opacity * it.fade > 0f && it.transform.scale > 0f }
        val texts = textsAt(timelineUs)
        val fades = clip?.fades
        val mainPush = timePush(clip?.effectsOrNull, local, fps)
        return FrameRecipe(
            timelineUs = timelineUs,
            clipId = clip?.let { prefix + it.id },
            sourceWidth = media?.width ?: if (compClip != null) compW else 0,
            sourceHeight = media?.height ?: if (compClip != null) compH else 0,
            transform = clip?.let { Parenting.world(project, it, it.startUs + local) } ?: TransformValues.IDENTITY,
            motionSamples = if (clip != null && project.mainLayer.motionBlur) MotionBlur.transformSamples(project, clip, timelineUs) else emptyList(),
            fade = when {
                hiddenMain -> 0f
                clip == null || fades == null -> 1f
                else -> fadeGain(local, clip.durationUs, fades.first, fades.second)
            },
            grade = clip?.gradeOrNull ?: ColorGrade.IDENTITY,
            effects = clip?.effectsOrNull?.let { fx(it, local) } ?: emptyList(),
            masks = clip?.masksOrNull?.let { Masks.resolve(it, local) } ?: emptyList(),
            overlays = overlays,
            adjustments = adjustments,
            texts = texts,
            canvas = project.canvas,
            mainBlend = media?.let { m ->
                val retime = Retime.effectOf(m)
                val mode = if (m.isRetimed) project.mainLayer.frameBlend else FrameBlend.OFF
                when {
                    retime != null -> {
                        val at = (local + mainPush).coerceAtLeast(0)
                        val src = retimedSource(m, at)!!
                        val frameUs = (1_000_000.0 / project.fps.coerceAtLeast(1)).toLong()
                        BlendSource(
                            prefix + m.id, m.uri, src, Retime.blendOf(retime), retimed = true,
                            shutter = retime.valueAt("motionBlur", local) / 100f,
                            stepUs = kotlin.math.abs(retimedSource(m, at + frameUs)!! - src),
                        )
                    }
                    // v_Twitch Time picks the source frame, so the renderer draws the clip itself
                    // the whole time Time is on (not only on pushed frames).
                    decodeMain || timeTwitched(m.effects, local) ->
                        BlendSource(prefix + m.id, m.uri, pushedSource(m, local, mainPush), mode, retimed = true)
                    nested || (m.isRetimed && project.mainLayer.frameBlend != FrameBlend.OFF) ->
                        BlendSource(prefix + m.id, m.uri, m.sourceTime(m.startUs + local), mode)
                    else -> null
                }
            },
            mainComp = compClip?.let { compFrame(it, it.startUs + local + mainPush) },
            nested = nested,
            instanceKey = prefix,
        )
    }
}
