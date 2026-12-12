package com.vvfx.feature.timeline

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.TextPaint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.core.content.ContextCompat
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.Bookmark
import com.vvfx.core.model.Clip
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.Layer
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Project
import com.vvfx.core.model.Retimed
import com.vvfx.core.model.Speed
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.TimelineEditor
import com.vvfx.core.model.TrimEdge
import com.vvfx.core.model.fades
import com.vvfx.core.model.keyframeTimes
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.VvfxEase
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import com.vvfx.core.ui.R as UiR

/**
 * Multi-layer timeline drawn entirely on a [Canvas].
 *
 * The playhead is fixed in the middle of the screen and the content scrolls under it, so
 * scrubbing is a horizontal drag anywhere on the timeline. Layers stack vertically in project
 * order with a sticky header column on the left (collapsible from the corner cell) and a sticky
 * ruler on top. Each header carries the layer's switches: graph editor, motion blur, frame
 * blending and visibility (or mute for audio).
 *
 * Gestures:
 * - horizontal drag / fling: scrub; vertical drag: scroll layers
 * - pinch (simultaneous or one finger after the other): zoom the time axis around the playhead
 * - tap a clip: select it; tap empty space: clear the selection; tap the ruler: seek
 * - double-tap a compound clip: open its composition
 * - in select mode ([selectMode]), taps on clips and layer headers add them to or take them
 *   out of a multiple selection instead; trimming and moving are off
 * - drag a trim handle of the selected clip: trim, with snapping and edge auto-scroll
 * - long-press a clip: pick it up and move it, across layers of the same type
 *
 * The view never mutates the project. It reports intents through [Listener] and the editor sends
 * back the updated project via [setProject]. Trim and move positions are always expressed against
 * the project as it was when the gesture started, so live updates during a drag do not feed back.
 */
class TimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        /** The user moved the playhead by scrolling, flinging or tapping the ruler. */
        fun onScrub(positionUs: Long)
        /** True while the user is scrubbing, flinging or dragging; editors pause playback. */
        fun onInteractionChanged(active: Boolean) {}
        fun onClipSelected(clipId: String?)
        fun onClipMoved(clipId: String, newStartUs: Long, targetLayerId: String)
        fun onClipTrimmed(clipId: String, edge: TrimEdge, edgeUs: Long, final: Boolean)
        fun onLayerHeaderTap(layerId: String)
        /** One of the layer's header switches was tapped. */
        fun onLayerSwitch(layerId: String, switch: LayerSwitch)
        fun onKeyframeTap(clipId: String, timelineUs: Long)
        /**
         * Keyframes that were at clip-local [fromUs] when the drag began are being dragged to
         * [toUs]; [final] on release. Returns false when they can't go there (another keyframe is
         * in the way), in which case they stay at [lastUs].
         */
        fun onKeyframesMoved(clipId: String, fromUs: Long, toUs: Long, lastUs: Long, final: Boolean): Boolean = false
        fun onAddMedia()
        /** A bookmark flag on the ruler was tapped. */
        fun onBookmarkTap(bookmarkId: String) {}
        /** A bookmark flag is being dragged along the ruler; [final] on release. */
        fun onBookmarkMoved(bookmarkId: String, timeUs: Long, final: Boolean) {}
        fun onZoomChanged(pixelsPerSecond: Float) {}
        /** A compound clip was double-tapped: open it. */
        fun onOpenComp(clipId: String) {}
        /** Select mode: a clip was tapped. */
        fun onClipToggled(clipId: String) {}
        /** Select mode: a layer header (outside its switches) was tapped. */
        fun onLayerToggled(layerId: String) {}
    }

    var listener: Listener? = null

    var visuals: TimelineVisuals? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Overlay that draws the playhead. It must cover exactly the same bounds as this view. */
    var playheadView: PlayheadView? = null
        set(value) {
            field = value
            syncPlayhead()
        }

    /** Layer whose graph editor is open; its graph switch lights up. */
    var graphLayerId: String? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var project: Project? = null
    private var layers: List<Layer> = emptyList()
    private var selectedClipId: String? = null
    private var multiClipIds: Set<String> = emptySet()
    private var multiLayerIds: Set<String> = emptySet()

    /** Select mode: taps build a multiple selection (for precomposing) instead of selecting one clip. */
    var selectMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }
    private var rowTops = FloatArray(0)
    private var contentHeight = 0f
    private var contentEndUs = 0L

    var positionUs: Long = 0L
        private set

    private val minPps = dp(4f)
    private val maxPps = dp(1200f)

    /** Zoom: horizontal pixels per second of timeline. */
    var pixelsPerSecond: Float = dp(80f)
        set(value) {
            val v = value.coerceIn(minPps, maxPps)
            if (v != field) {
                field = v
                invalidate()
                listener?.onZoomChanged(v)
            }
        }

    private val headerExpandedW = dp(112f)
    private val headerCollapsedW = dp(36f)
    private var headerWidth = headerExpandedW
    private var headerAnimator: ValueAnimator? = null

    var headerCollapsed: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            headerAnimator?.cancel()
            headerAnimator = ValueAnimator.ofFloat(headerWidth, if (value) headerCollapsedW else headerExpandedW).apply {
                duration = 200
                interpolator = VvfxEase
                addUpdateListener {
                    headerWidth = it.animatedValue as Float
                    syncPlayhead()
                    invalidate()
                }
                start()
            }
        }

    // region Metrics and paints --------------------------------------------------------------------

    private val rulerH = dp(24f)
    private val rowCollapsedH = dp(48f)
    private val rowExpandedH = dp(96f)
    private val rowGap = dp(4f)
    private val clipInsetV = dp(3f)
    private val clipRadius = dp(8f)
    private val handleW = dp(12f)
    private val bottomSlack = dp(56f)
    private var scrollYPx = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linePaint = Paint().apply { strokeWidth = dp(1f) }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1.2f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = VvfxColors.ACCENT
        pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(4f)), 0f)
    }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(11f)
        color = VvfxColors.TEXT_PRIMARY
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val rulerTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10f)
        color = VvfxColors.TEXT_SECONDARY
        typeface = Typeface.MONOSPACE
    }
    private val headerTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(12f)
        color = VvfxColors.TEXT_PRIMARY
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val rect = RectF()
    private val dst = RectF()
    private val src = Rect()
    private val path = Path()
    private var waveLines = FloatArray(512)
    private val icons = HashMap<Int, Drawable>()

    // endregion

    // region Gesture state ----------------------------------------------------------------------------

    private enum class Mode { NONE, TRIM, MOVE, BOOKMARK, KEYFRAME }

    private var mode = Mode.NONE
    private var scrollAxis = 0
    private var ignoreUntilUp = false
    private var touching = false
    private var flinging = false
    private var interacting = false

    private var dragClipId: String? = null
    /** Keyframe drag: where the dragged keys sit now (clip-local), and whether the finger has moved. */
    private var kfLocalUs = 0L
    private var kfOriginUs = 0L
    private var kfDownX = 0f
    private var kfMoved = false
    private var dragEdge = TrimEdge.START
    private var dragGrabOffsetUs = 0L
    private var dragEdgeUs = 0L
    private var dragDurationUs = 0L
    private var dragOriginalStartUs = 0L
    private var dragNewStartUs = 0L
    private var dragSourceRow = -1
    private var dragTargetRow = -1
    private var snapPoints: List<Long> = emptyList()
    private var snapLineUs: Long? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var dragBookmarkId: String? = null
    private var bookmarkDownX = 0f
    private var bookmarkMoved = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val scroller = OverScroller(context)
    private val vScroller = OverScroller(context)

    // endregion

    init {
        isFocusable = true
        contentDescription = "Timeline"
    }

    // region Public API ---------------------------------------------------------------------------------

    fun setProject(project: Project, selectedClipId: String?) {
        this.project = project
        this.layers = project.layers
        this.selectedClipId = selectedClipId
        contentEndUs = maxOf(project.allClips.maxOfOrNull { it.endUs } ?: 0L, if (project.isCompView) project.durationUs else 0L)
        layoutRows()
        if (mode == Mode.NONE && positionUs > maxPositionUs(false)) positionUs = maxPositionUs(false)
        invalidate()
    }

    /** The clips and whole layers picked in select mode, highlighted. */
    fun setMultiSelection(clipIds: Set<String>, layerIds: Set<String>) {
        if (clipIds == multiClipIds && layerIds == multiLayerIds) return
        multiClipIds = clipIds
        multiLayerIds = layerIds
        invalidate()
    }

    /** Playhead position from the player. Ignored while the user is touching or flinging. */
    fun setPosition(us: Long) {
        if (touching || flinging || mode != Mode.NONE) return
        val v = us.coerceIn(0, maxPositionUs(false))
        if (v != positionUs) {
            positionUs = v
            invalidate()
        }
    }

    val isUserInteracting: Boolean get() = interacting

    /** Zooms so the whole project fits in the clip area. */
    fun zoomToFit() {
        val dur = max(contentEndUs, 1_000_000L)
        if (width == 0) {
            post { zoomToFit() }
            return
        }
        // At time zero the whole project sits right of the playhead.
        val area = (width - playheadX) * 0.9f
        pixelsPerSecond = area / (dur / 1_000_000f)
    }

    // endregion

    // region Geometry -----------------------------------------------------------------------------------

    /** The playhead stays at the centre of the screen (right of the header if the view is very narrow). */
    private val playheadX: Float get() = max(width / 2f, headerWidth + dp(32f))

    private fun xOf(us: Long): Float = playheadX + (us - positionUs) * pixelsPerSecond / 1_000_000f

    private fun timeAt(x: Float): Long = positionUs + usForPx(x - playheadX)

    private fun usForPx(px: Float): Long = (px / pixelsPerSecond * 1_000_000f).toLong()

    private fun pxForUs(us: Long): Float = us * pixelsPerSecond / 1_000_000f

    private fun rowHeight(layer: Layer): Float = if (layer.expanded) rowExpandedH else rowCollapsedH

    private fun maxPositionUs(dragging: Boolean): Long = if (dragging) contentEndUs + 30_000_000L else contentEndUs

    private fun layoutRows() {
        rowTops = FloatArray(layers.size)
        var y = rulerH + rowGap
        layers.forEachIndexed { i, layer ->
            rowTops[i] = y
            y += rowHeight(layer) + rowGap
        }
        contentHeight = y + bottomSlack
        scrollYPx = scrollYPx.coerceIn(0f, maxScrollY())
    }

    private fun maxScrollY(): Float = max(0f, contentHeight - height)

    private fun rowTop(i: Int): Float = rowTops[i] - scrollYPx

    private fun rowIndexAt(y: Float): Int? {
        if (y < rulerH) return null
        for (i in layers.indices) {
            val top = rowTop(i)
            if (y >= top - rowGap / 2 && y < top + rowHeight(layers[i]) + rowGap / 2) return i
        }
        return null
    }

    private fun clipRect(i: Int, clip: Clip, out: RectF, startUs: Long = clip.startUs) {
        val top = rowTop(i) + clipInsetV
        val bottom = rowTop(i) + rowHeight(layers[i]) - clipInsetV
        out.set(xOf(startUs) + dp(0.5f), top, xOf(startUs + clip.durationUs) - dp(0.5f), bottom)
    }

    private fun syncPlayhead() {
        playheadView?.playheadX = playheadX
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scrollYPx = scrollYPx.coerceIn(0f, maxScrollY())
        syncPlayhead()
    }

    // endregion

    // region Drawing ------------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(VvfxColors.BG_PRIMARY)
        val w = width.toFloat()
        val h = height.toFloat()

        // Rows and clips.
        canvas.save()
        canvas.clipRect(headerWidth, rulerH, w, h)
        drawRowBackgrounds(canvas)
        drawOutOfRange(canvas)
        for (i in layers.indices) drawLayerClips(canvas, i)
        drawBookmarkLines(canvas)
        drawAddButton(canvas)
        drawDragOverlay(canvas)
        canvas.restore()

        drawRuler(canvas)
        drawHeaders(canvas)
        drawCorner(canvas)
    }

    private fun drawRowBackgrounds(c: Canvas) {
        fillPaint.color = VvfxColors.BG_SURFACE
        for (i in layers.indices) {
            val top = rowTop(i)
            val bottom = top + rowHeight(layers[i])
            if (bottom < rulerH || top > height) continue
            c.drawRect(headerWidth, top, width.toFloat(), bottom, fillPaint)
        }
    }

    /** Darkens the area before zero (and past a composition's end) so its bounds are obvious. */
    private fun drawOutOfRange(c: Canvas) {
        val zeroX = xOf(0)
        fillPaint.color = VvfxColors.withAlpha(VvfxColors.BG_PRIMARY, 0.7f)
        if (zeroX > headerWidth) c.drawRect(headerWidth, rulerH, zeroX, height.toFloat(), fillPaint)
        val p = project ?: return
        if (p.isCompView) {
            val endX = xOf(p.durationUs)
            if (endX < width) c.drawRect(max(endX, headerWidth), rulerH, width.toFloat(), height.toFloat(), fillPaint)
        }
    }

    private fun drawLayerClips(c: Canvas, i: Int) {
        val layer = layers[i]
        val top = rowTop(i)
        if (top + rowHeight(layer) < rulerH || top > height) return
        val dim = layer.hidden || (layer.type == LayerType.AUDIO && layer.muted)
        val alpha = when {
            layer.locked -> 0.55f
            dim -> 0.45f
            else -> 1f
        }
        for (clip in layer.clips) {
            if (mode == Mode.MOVE && clip.id == dragClipId) {
                // Placeholder where the picked-up clip came from.
                clipRect(i, clip, rect)
                dashPaint.color = VvfxColors.withAlpha(VvfxColors.TEXT_SECONDARY, 0.6f)
                c.drawRoundRect(rect, clipRadius, clipRadius, dashPaint)
                dashPaint.color = VvfxColors.ACCENT
                continue
            }
            clipRect(i, clip, rect)
            if (rect.right < headerWidth || rect.left > width) continue
            val picked = selectMode && (clip.id in multiClipIds || layer.id in multiLayerIds)
            drawClip(c, layer, clip, rect, alpha, if (selectMode) picked else clip.id == selectedClipId)
        }
    }

    private fun clipColors(clip: Clip): Pair<Int, Int> = when (clip) {
        is MediaClip -> VvfxColors.CLIP_VIDEO to VvfxColors.CLIP_VIDEO_EDGE
        is AudioClip -> VvfxColors.CLIP_AUDIO to VvfxColors.CLIP_AUDIO_EDGE
        is TextClip -> VvfxColors.CLIP_TEXT to VvfxColors.CLIP_TEXT_EDGE
        is EffectClip -> VvfxColors.CLIP_EFFECT to VvfxColors.CLIP_EFFECT_EDGE
        is NullClip -> VvfxColors.CLIP_NULL to VvfxColors.CLIP_NULL_EDGE
        is CompClip -> VvfxColors.CLIP_COMP to VvfxColors.CLIP_COMP_EDGE
        is ShapeClip -> VvfxColors.CLIP_SHAPE to VvfxColors.CLIP_SHAPE_EDGE
    }

    private fun drawClip(c: Canvas, layer: Layer, clip: Clip, r: RectF, alpha: Float, selected: Boolean) {
        val (bg, edge) = clipColors(clip)
        val radius = min(clipRadius, r.width() / 2f)
        val a = (alpha * 255).toInt()

        fillPaint.color = bg
        fillPaint.alpha = a
        c.drawRoundRect(r, radius, radius, fillPaint)

        c.save()
        path.reset()
        path.addRoundRect(r, radius, radius, Path.Direction.CW)
        c.clipPath(path)
        when (clip) {
            is MediaClip -> {
                val thumbBottom = if (layer.expanded) r.top + rowCollapsedH - 2 * clipInsetV else r.bottom
                drawThumbnails(c, clip, r, r.top, thumbBottom, a)
                if (layer.expanded && clip.hasAudio) {
                    drawWaveform(c, clip.uri, clip.trimInUs, clip.speed, r, thumbBottom, r.bottom, edge, a)
                }
            }
            is AudioClip -> drawWaveform(c, clip.uri, clip.trimInUs, clip.speed, r, r.top + dp(14f), r.bottom, edge, a)
            is CompClip -> drawCompStripes(c, r, edge, a)
            is TextClip, is EffectClip, is NullClip, is ShapeClip -> Unit
        }
        drawFades(c, clip, r)
        c.restore()

        drawLabel(c, clip, r, selected)
        // Keyframes are always shown, so a diamond appears as soon as one is set.
        drawKeyframes(c, clip, r, selected)

        if (selected) {
            // Soft outer ring so the selection reads at a glance.
            strokePaint.strokeWidth = dp(4f)
            strokePaint.color = VvfxColors.withAlpha(VvfxColors.ACCENT, 0.28f)
            rect.set(r)
            rect.inset(-dp(1.5f), -dp(1.5f))
            c.drawRoundRect(rect, radius + dp(1.5f), radius + dp(1.5f), strokePaint)
        }
        strokePaint.strokeWidth = if (selected) dp(2.5f) else dp(1f)
        strokePaint.color = if (selected) VvfxColors.ACCENT else VvfxColors.withAlpha(edge, 0.55f * alpha)
        rect.set(r)
        rect.inset(strokePaint.strokeWidth / 2, strokePaint.strokeWidth / 2)
        c.drawRoundRect(rect, radius, radius, strokePaint)
        if (selected && !layer.locked && !selectMode) drawHandles(c, r)
    }

    /** Thin bands at a compound clip's top and bottom, so it reads as a container of layers. */
    private fun drawCompStripes(c: Canvas, r: RectF, edge: Int, alpha: Int) {
        fillPaint.color = edge
        fillPaint.alpha = (alpha * 0.22f).toInt()
        val band = dp(3f)
        val gap = dp(2f)
        var y = r.bottom - band
        repeat(2) {
            c.drawRect(r.left, y, r.right, y + band * 0.6f, fillPaint)
            y -= band + gap
        }
        fillPaint.alpha = 255
    }

    private fun drawThumbnails(c: Canvas, clip: MediaClip, r: RectF, top: Float, bottom: Float, alpha: Int) {
        val thumbH = bottom - top
        if (thumbH <= 1f) return
        val aspect = if (clip.width > 0 && clip.height > 0) clip.width.toFloat() / clip.height else 16f / 9f
        val tileW = (thumbH * aspect).coerceIn(thumbH * 0.5f, thumbH * 2.5f)
        val visL = max(r.left, headerWidth)
        val visR = min(r.right, width.toFloat())
        var i = floor((visL - r.left) / tileW).toInt().coerceAtLeast(0)
        bitmapPaint.alpha = alpha
        while (true) {
            val tl = r.left + i * tileW
            if (tl >= visR) break
            val sourceUs = (clip.trimInUs + Speed.sourceSpan(usForPx(i * tileW + tileW / 2), clip.speed)).coerceIn(0, max(0, clip.trimOutUs - 1))
            val bmp = visuals?.thumbnail(clip.uri, sourceUs, thumbH.toInt())
            dst.set(tl, top, tl + tileW, bottom)
            if (bmp != null && !bmp.isRecycled) {
                centerCrop(bmp, dst.width() / dst.height())
                c.drawBitmap(bmp, src, dst, bitmapPaint)
            } else {
                fillPaint.color = VvfxColors.withAlpha(VvfxColors.CLIP_VIDEO_EDGE, 0.12f)
                c.drawRect(dst.left + dp(0.5f), dst.top, dst.right - dp(0.5f), dst.bottom, fillPaint)
            }
            i++
        }
    }

    private fun centerCrop(bmp: Bitmap, dstAspect: Float) {
        val bw = bmp.width
        val bh = bmp.height
        if (bw.toFloat() / bh > dstAspect) {
            val sw = (bh * dstAspect).toInt()
            val l = (bw - sw) / 2
            src.set(l, 0, l + sw, bh)
        } else {
            val sh = (bw / dstAspect).toInt()
            val t = (bh - sh) / 2
            src.set(0, t, bw, t + sh)
        }
    }

    private fun drawWaveform(c: Canvas, uri: String, sourceStartUs: Long, speed: Float, r: RectF, top: Float, bottom: Float, color: Int, alpha: Int) {
        val v = visuals ?: return
        val peaks = v.waveform(uri) ?: return
        if (peaks.isEmpty()) return
        val rate = v.waveformRate
        val cy = (top + bottom) / 2f
        val half = (bottom - top) / 2f - dp(2f)
        val step = dp(2.5f)
        val visL = max(r.left, headerWidth)
        val visR = min(r.right, width.toFloat())
        var x = r.left + floor((visL - r.left) / step) * step
        var n = 0
        while (x < visR) {
            val s0 = sourceStartUs + Speed.sourceSpan(usForPx(x - r.left), speed)
            val s1 = s0 + Speed.sourceSpan(usForPx(step), speed)
            val i0 = (s0 * rate / 1_000_000L).toInt()
            val i1 = max(i0 + 1, (s1 * rate / 1_000_000L).toInt())
            var amp = 0f
            var i = i0.coerceAtLeast(0)
            while (i < i1 && i < peaks.size) {
                if (peaks[i] > amp) amp = peaks[i]
                i++
            }
            val hh = max(dp(0.6f), amp * half)
            if (n + 4 > waveLines.size) waveLines = waveLines.copyOf(waveLines.size * 2)
            waveLines[n++] = x
            waveLines[n++] = cy - hh
            waveLines[n++] = x
            waveLines[n++] = cy + hh
            x += step
        }
        wavePaint.color = color
        wavePaint.alpha = (alpha * 0.9f).toInt()
        c.drawLines(waveLines, 0, n, wavePaint)
    }

    private fun drawFades(c: Canvas, clip: Clip, r: RectF) {
        val (fadeIn, fadeOut) = clip.fades
        fillPaint.color = VvfxColors.withAlpha(VvfxColors.BG_PRIMARY, 0.45f)
        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = VvfxColors.withAlpha(VvfxColors.TEXT_PRIMARY, 0.7f)
        if (fadeIn > 0) {
            val fx = r.left + min(pxForUs(fadeIn), r.width())
            path.reset()
            path.moveTo(r.left, r.top)
            path.lineTo(fx, r.top)
            path.lineTo(r.left, r.bottom)
            path.close()
            c.drawPath(path, fillPaint)
            c.drawLine(r.left, r.bottom, fx, r.top, strokePaint)
        }
        if (fadeOut > 0) {
            val fx = r.right - min(pxForUs(fadeOut), r.width())
            path.reset()
            path.moveTo(r.right, r.top)
            path.lineTo(fx, r.top)
            path.lineTo(r.right, r.bottom)
            path.close()
            c.drawPath(path, fillPaint)
            c.drawLine(r.right, r.bottom, fx, r.top, strokePaint)
        }
    }

    private fun drawLabel(c: Canvas, clip: Clip, r: RectF, selected: Boolean) {
        val pad = dp(6f)
        val handles = selected && !selectMode
        var left = max(r.left, headerWidth) + pad + if (handles) handleW else 0f
        val right = r.right - pad - if (handles) handleW else 0f
        if (clip is CompClip && right - left > dp(30f)) {
            // Compound clips lead with the precomp glyph.
            drawIcon(c, UiR.drawable.ic_precomp, left + dp(6f), r.top + dp(10f), dp(12f), if (selected) VvfxColors.ACCENT else VvfxColors.CLIP_COMP_EDGE)
            left += dp(15f)
        }
        val avail = right - left
        if (avail < dp(14f)) return
        val name = when (clip) {
            is TextClip -> "T  " + clip.displayName
            else -> clip.displayName
        }
        // A retimed clip shows its speed first, so it stays visible on short clips.
        val text = (clip as? Retimed)?.takeIf { it.isRetimed }?.let { Speed.label(it.speed) + "  " + name } ?: name
        val count = labelPaint.breakText(text, true, avail, null)
        if (count <= 0) return
        val shown = if (count < text.length) text.substring(0, max(1, count - 1)) + "…" else text
        val baseline = r.top + dp(14f)
        if (clip is MediaClip || clip is CompClip || selected) {
            val tw = labelPaint.measureText(shown)
            fillPaint.color = if (selected) VvfxColors.ACCENT else VvfxColors.withAlpha(VvfxColors.BG_PRIMARY, 0.55f)
            rect.set(left - dp(3f), r.top + dp(3f), left + tw + dp(3f), baseline + dp(4f))
            c.drawRoundRect(rect, dp(3f), dp(3f), fillPaint)
        }
        labelPaint.color = if (selected) VvfxColors.BG_PRIMARY else VvfxColors.TEXT_PRIMARY
        c.drawText(shown, left, baseline, labelPaint)
        labelPaint.color = VvfxColors.TEXT_PRIMARY
        if (selected && r.height() > dp(36f)) {
            val dur = TimeFormat.short(clip.durationUs)
            val dw = rulerTextPaint.measureText(dur)
            if (dw + dp(8f) < avail) {
                rulerTextPaint.color = VvfxColors.TEXT_PRIMARY
                c.drawText(dur, right - dw, r.bottom - dp(6f), rulerTextPaint)
                rulerTextPaint.color = VvfxColors.TEXT_SECONDARY
            }
        }
    }

    private fun keyframeTimes(clip: Clip): List<Long> = clip.keyframeTimes()

    private fun diamond(cx: Float, cy: Float, s: Float) {
        path.reset()
        path.moveTo(cx, cy - s)
        path.lineTo(cx + s, cy)
        path.lineTo(cx, cy + s)
        path.lineTo(cx - s, cy)
        path.close()
    }

    private fun drawKeyframes(c: Canvas, clip: Clip, r: RectF, selected: Boolean) {
        val times = keyframeTimes(clip)
        if (times.isEmpty()) return
        val cy = r.bottom - dp(8f)
        val s = if (selected) dp(5f) else dp(4f)
        val tol = usForPx(dp(3f)).coerceAtLeast(KEYFRAME_TOLERANCE_US)
        for (t in times) {
            val x = xOf(clip.startUs + t)
            if (x < r.left - s || x > r.right + s) continue
            val atPlayhead = abs(clip.startUs + t - positionUs) <= tol
            diamond(x, cy, s)
            fillPaint.color = VvfxColors.KEYFRAME
            c.drawPath(path, fillPaint)
            strokePaint.strokeWidth = if (atPlayhead) dp(1.5f) else dp(1f)
            strokePaint.color = if (atPlayhead) VvfxColors.TEXT_PRIMARY else VvfxColors.BG_PRIMARY
            c.drawPath(path, strokePaint)
        }
    }

    // region Bookmarks ----------------------------------------------------------------------------

    private val bookmarkTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** Tag drawn at the top of the ruler for [b]: its left edge sits on the bookmark time. */
    private fun bookmarkTag(b: Bookmark, out: RectF) {
        val x = xOf(b.timeUs)
        val w = if (b.name.isBlank()) dp(9f) else min(bookmarkTextPaint.measureText(b.name), dp(110f)) + dp(10f)
        if (b.name.isBlank()) out.set(x - w / 2, dp(1f), x + w / 2, dp(14f)) else out.set(x - dp(1f), dp(1f), x - dp(1f) + w, dp(15f))
    }

    private fun readableOn(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return if (0.299 * r + 0.587 * g + 0.114 * b > 140) VvfxColors.BG_PRIMARY else VvfxColors.TEXT_PRIMARY
    }

    private fun drawBookmarkLines(c: Canvas) {
        val p = project ?: return
        linePaint.strokeWidth = dp(1f)
        for (b in p.bookmarks) {
            val x = xOf(b.timeUs)
            if (x < headerWidth || x > width) continue
            linePaint.color = VvfxColors.withAlpha(b.color, 0.5f)
            c.drawLine(x, rulerH, x, height.toFloat(), linePaint)
        }
    }

    private fun drawBookmarkFlags(c: Canvas) {
        val p = project ?: return
        for (b in p.bookmarks) {
            val x = xOf(b.timeUs)
            bookmarkTag(b, rect)
            if (rect.right < headerWidth || rect.left > width) continue
            fillPaint.color = b.color
            if (b.name.isBlank()) {
                // Ribbon shape pointing down at the time.
                path.reset()
                path.moveTo(rect.left, rect.top)
                path.lineTo(rect.right, rect.top)
                path.lineTo(rect.right, rect.bottom)
                path.lineTo(x, rect.bottom - dp(4f))
                path.lineTo(rect.left, rect.bottom)
                path.close()
                c.drawPath(path, fillPaint)
            } else {
                c.drawRoundRect(rect, dp(3f), dp(3f), fillPaint)
                bookmarkTextPaint.color = readableOn(b.color)
                val avail = rect.width() - dp(10f)
                val n = bookmarkTextPaint.breakText(b.name, true, avail, null)
                val shown = if (n < b.name.length) b.name.substring(0, max(1, n - 1)) + "…" else b.name
                c.drawText(shown, rect.left + dp(5f), rect.bottom - dp(4f), bookmarkTextPaint)
            }
            c.drawRect(x - dp(1f), rect.bottom - dp(2f), x + dp(1f), rulerH, fillPaint)
        }
    }

    private fun bookmarkAt(x: Float, y: Float): Bookmark? {
        val p = project ?: return null
        if (y > rulerH || x < headerWidth) return null
        // Topmost (last drawn) first.
        for (b in p.bookmarks.asReversed()) {
            bookmarkTag(b, rect)
            rect.inset(-dp(6f), -dp(4f))
            if (rect.contains(x, y)) return b
        }
        return null
    }

    private fun tryStartBookmark(x: Float, y: Float): Boolean {
        val b = bookmarkAt(x, y) ?: return false
        mode = Mode.BOOKMARK
        dragBookmarkId = b.id
        bookmarkDownX = x
        bookmarkMoved = false
        dragGrabOffsetUs = timeAt(x) - b.timeUs
        snapPoints = TimelineEditor.snapPoints(project!!, null, positionUs).filter { it != b.timeUs }
        return true
    }

    /** Keyframe diamond under (x, y): the clip and its clip-local key time. */
    private fun keyframeAt(x: Float, y: Float): Pair<Clip, Long>? {
        if (selectMode || x < headerWidth || y < rulerH) return null
        val row = rowIndexAt(y) ?: return null
        if (layers[row].locked) return null
        for (clip in layers[row].clips) {
            clipRect(row, clip, rect)
            if (abs(y - (rect.bottom - dp(8f))) > dp(16f)) continue
            val hit = keyframeTimes(clip).minByOrNull { abs(xOf(clip.startUs + it) - x) } ?: continue
            if (abs(xOf(clip.startUs + hit) - x) <= dp(16f)) return clip to hit
        }
        return null
    }

    private fun tryStartKeyframe(x: Float, y: Float): Boolean {
        val (clip, t) = keyframeAt(x, y) ?: return false
        mode = Mode.KEYFRAME
        dragClipId = clip.id
        kfLocalUs = t
        kfOriginUs = t
        kfDownX = x
        kfMoved = false
        dragOriginalStartUs = clip.startUs
        dragGrabOffsetUs = timeAt(x) - (clip.startUs + t)
        snapPoints = TimelineEditor.snapPoints(project!!, null, positionUs)
        return true
    }

    // endregion

    private fun drawHandles(c: Canvas, r: RectF) {
        fillPaint.color = VvfxColors.ACCENT
        val radius = min(clipRadius, r.width() / 4f)
        rect.set(r.left, r.top, r.left + handleW, r.bottom)
        c.drawRoundRect(rect, radius, radius, fillPaint)
        rect.set(r.right - handleW, r.top, r.right, r.bottom)
        c.drawRoundRect(rect, radius, radius, fillPaint)
        linePaint.color = VvfxColors.BG_PRIMARY
        linePaint.strokeWidth = dp(1.5f)
        val gh = min(dp(14f), r.height() / 3f)
        val cy = r.centerY()
        val lx = r.left + handleW / 2
        val rx = r.right - handleW / 2
        c.drawLine(lx, cy - gh / 2, lx, cy + gh / 2, linePaint)
        c.drawLine(rx, cy - gh / 2, rx, cy + gh / 2, linePaint)
        linePaint.strokeWidth = dp(1f)
    }

    private fun addButtonRect(out: RectF): Boolean {
        val mainIndex = layers.indexOfFirst { it.isMain }
        if (mainIndex < 0) return false
        val main = layers[mainIndex]
        val endUs = main.clips.maxOfOrNull { it.endUs } ?: 0L
        val top = rowTop(mainIndex) + clipInsetV
        val size = rowCollapsedH - 2 * clipInsetV
        val left = xOf(endUs) + dp(8f)
        out.set(left, top, left + size, top + size)
        return true
    }

    private fun drawAddButton(c: Canvas) {
        if (mode == Mode.MOVE) return
        if (!addButtonRect(dst)) return
        fillPaint.color = VvfxColors.BG_ELEVATED
        c.drawRoundRect(dst, clipRadius, clipRadius, fillPaint)
        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = VvfxColors.BORDER
        c.drawRoundRect(dst, clipRadius, clipRadius, strokePaint)
        drawIcon(c, UiR.drawable.ic_add, dst.centerX(), dst.centerY(), dp(20f), VvfxColors.TEXT_PRIMARY)
        if (project?.mainLayer?.clips?.isEmpty() == true) {
            labelPaint.color = VvfxColors.TEXT_SECONDARY
            c.drawText("Add media", dst.right + dp(10f), dst.centerY() + dp(4f), labelPaint)
            labelPaint.color = VvfxColors.TEXT_PRIMARY
        }
    }

    private fun drawDragOverlay(c: Canvas) {
        snapLineUs?.let { t ->
            val x = xOf(t)
            c.drawLine(x, rulerH, x, height.toFloat(), dashPaint)
        }
        if (mode != Mode.MOVE) return
        val id = dragClipId ?: return
        val src = layers.getOrNull(dragSourceRow) ?: return
        val clip = src.clips.firstOrNull { it.id == id } ?: return
        val row = if (dragTargetRow >= 0) dragTargetRow else dragSourceRow
        if (layers[row].isMain) drawInsertionMarker(c, layers[row], clip)
        clipRect(row, clip, rect, dragNewStartUs)
        rect.offset(0f, -dp(2f))
        drawClip(c, layers[row], clip, RectF(rect), 0.92f, selected = false)
        strokePaint.strokeWidth = dp(2f)
        strokePaint.color = VvfxColors.ACCENT
        c.drawRoundRect(rect, clipRadius, clipRadius, strokePaint)
    }

    private fun drawInsertionMarker(c: Canvas, main: Layer, clip: Clip) {
        val others = main.clips.filter { it.id != clip.id }.sortedBy { it.startUs }
        val centre = dragNewStartUs + clip.durationUs / 2
        val index = others.indexOfFirst { centre < it.startUs + it.durationUs / 2 }.let { if (it < 0) others.size else it }
        val boundaryUs = when {
            others.isEmpty() -> 0L
            index < others.size -> others[index].startUs
            else -> others.last().endUs
        }
        val i = layers.indexOf(main)
        val x = xOf(boundaryUs)
        fillPaint.color = VvfxColors.ACCENT
        c.drawRect(x - dp(1.5f), rowTop(i), x + dp(1.5f), rowTop(i) + rowHeight(main), fillPaint)
    }

    private fun drawRuler(c: Canvas) {
        val w = width.toFloat()
        c.save()
        c.clipRect(headerWidth, 0f, w, rulerH)
        fillPaint.color = VvfxColors.BG_PRIMARY
        c.drawRect(headerWidth, 0f, w, rulerH, fillPaint)

        val fps = project?.fps ?: 30
        val frameUs = 1_000_000L / fps
        val minMajorPx = dp(72f)
        val frameSteps = intArrayOf(1, 2, 5, 10)
        val secondSteps = longArrayOf(1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 1200)
        val majorFrames = frameSteps.firstOrNull { pxForUs(it * frameUs) >= minMajorPx }
        val startUs = max(0L, timeAt(headerWidth))
        val endUs = timeAt(w)
        linePaint.color = VvfxColors.TEXT_DISABLED

        if (majorFrames != null) {
            // Frame-accurate ruler at high zoom: a tick per frame, labels on multiples.
            var f = startUs * fps / 1_000_000L
            while (true) {
                val t = f * 1_000_000L / fps
                if (t > endUs) break
                val x = xOf(t)
                val major = f % majorFrames == 0L
                c.drawLine(x, rulerH - if (major) dp(8f) else dp(4f), x, rulerH, linePaint)
                if (major) {
                    val label = if (f % fps == 0L) secondsLabel(t) else "${f % fps}f"
                    c.drawText(label, x + dp(3f), dp(11f), rulerTextPaint)
                }
                f++
            }
        } else {
            val majorS = secondSteps.firstOrNull { pxForUs(it * 1_000_000L) >= minMajorPx } ?: secondSteps.last()
            val majorUs = majorS * 1_000_000L
            val minorUs = if (pxForUs(majorUs / 5) >= dp(6f)) majorUs / 5 else majorUs / 2
            var t = (startUs / minorUs) * minorUs
            while (t <= endUs) {
                val x = xOf(t)
                val major = t % majorUs == 0L
                c.drawLine(x, rulerH - if (major) dp(8f) else dp(4f), x, rulerH, linePaint)
                if (major) c.drawText(secondsLabel(t), x + dp(3f), dp(11f), rulerTextPaint)
                t += minorUs
            }
        }
        // Program end marker.
        project?.let { p ->
            val x = xOf(p.durationUs)
            if (p.durationUs > 0 && x in headerWidth..w) {
                fillPaint.color = VvfxColors.ACCENT_DIM
                c.drawRect(x - dp(1f), rulerH - dp(10f), x + dp(1f), rulerH, fillPaint)
            }
        }
        // Keyframes of the selected clip, so they stay visible when its row is scrolled away.
        project?.let { p ->
            val sel = selectedClipId?.let(p::clip)
            if (sel != null) {
                fillPaint.color = VvfxColors.KEYFRAME
                for (t in keyframeTimes(sel)) {
                    val x = xOf(sel.startUs + t)
                    if (x < headerWidth || x > w) continue
                    diamond(x, rulerH - dp(4f), dp(3.5f))
                    c.drawPath(path, fillPaint)
                }
            }
        }
        drawBookmarkFlags(c)
        linePaint.color = VvfxColors.BORDER
        c.drawLine(headerWidth, rulerH - 0.5f, w, rulerH - 0.5f, linePaint)
        c.restore()
    }

    private fun secondsLabel(us: Long): String {
        val total = us / 1_000_000L
        return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
    }

    private fun drawHeaders(c: Canvas) {
        val h = height.toFloat()
        c.save()
        c.clipRect(0f, rulerH, headerWidth, h)
        fillPaint.color = VvfxColors.BG_PRIMARY
        c.drawRect(0f, rulerH, headerWidth, h, fillPaint)
        val selectedLayer = selectedClipId?.let { id -> layers.indexOfFirst { l -> l.clips.any { it.id == id } } } ?: -1
        val collapsed = headerWidth < headerExpandedW * 0.6f
        for (i in layers.indices) {
            val layer = layers[i]
            val top = rowTop(i)
            val rh = rowHeight(layer)
            if (top + rh < rulerH || top > h) continue
            val isSelected = if (selectMode) layer.id in multiLayerIds else i == selectedLayer
            fillPaint.color = if (isSelected) VvfxColors.BG_ELEVATED else VvfxColors.BG_SURFACE
            rect.set(dp(4f), top, headerWidth - dp(4f), top + rh)
            c.drawRoundRect(rect, dp(6f), dp(6f), fillPaint)
            if (isSelected) {
                strokePaint.strokeWidth = dp(1.5f)
                strokePaint.color = VvfxColors.ACCENT
                rect.inset(dp(0.75f), dp(0.75f))
                c.drawRoundRect(rect, dp(6f), dp(6f), strokePaint)
                fillPaint.color = VvfxColors.ACCENT
                c.drawRoundRect(dp(4f), top + dp(8f), dp(7f), top + rh - dp(8f), dp(1.5f), dp(1.5f), fillPaint)
            }
            val edge = when (layer.type) {
                LayerType.VIDEO -> VvfxColors.CLIP_VIDEO_EDGE
                LayerType.AUDIO -> VvfxColors.CLIP_AUDIO_EDGE
                LayerType.TEXT -> VvfxColors.CLIP_TEXT_EDGE
                LayerType.EFFECT -> VvfxColors.CLIP_EFFECT_EDGE
                LayerType.NULL -> VvfxColors.CLIP_NULL_EDGE
                LayerType.SHAPE -> VvfxColors.CLIP_SHAPE_EDGE
            }
            val typeIcon = when {
                layer.locked -> UiR.drawable.ic_lock
                layer.type == LayerType.VIDEO -> UiR.drawable.ic_video
                layer.type == LayerType.AUDIO -> UiR.drawable.ic_audio
                layer.type == LayerType.TEXT -> UiR.drawable.ic_text
                layer.type == LayerType.NULL -> UiR.drawable.ic_null
                layer.type == LayerType.SHAPE -> UiR.drawable.ic_shape
                else -> UiR.drawable.ic_effect
            }
            if (collapsed) {
                drawIcon(c, typeIcon, headerWidth / 2f, top + min(rh, rowCollapsedH) / 2f, dp(16f), if (isSelected) VvfxColors.ACCENT else edge)
                continue
            }
            val nameY = top + dp(16f)
            drawIcon(c, typeIcon, dp(16f), nameY, dp(14f), if (isSelected) VvfxColors.ACCENT else edge)
            val nameLeft = dp(28f)
            val avail = headerWidth - dp(8f) - nameLeft
            val name = if (layer.solo) "S · " + layer.name else layer.name
            val n = headerTextPaint.breakText(name, true, avail, null)
            val shown = if (n < name.length) name.substring(0, max(1, n - 1)) + "…" else name
            headerTextPaint.color = when {
                isSelected -> VvfxColors.ACCENT
                layer.locked -> VvfxColors.TEXT_SECONDARY
                else -> VvfxColors.TEXT_PRIMARY
            }
            c.drawText(shown, nameLeft, nameY + dp(4f), headerTextPaint)
            val switches = switchesFor(layer)
            switches.forEachIndexed { k, sw -> drawSwitch(c, layer, sw, switchX(k, switches.size), switchY(top)) }
        }
        linePaint.color = VvfxColors.BORDER
        c.drawLine(headerWidth - 0.5f, rulerH, headerWidth - 0.5f, h, linePaint)
        c.restore()
    }

    /** Switches shown on a layer's header, left to right. */
    private fun switchesFor(layer: Layer): List<LayerSwitch> = when (layer.type) {
        LayerType.VIDEO -> listOf(LayerSwitch.GRAPH, LayerSwitch.MOTION_BLUR, LayerSwitch.FRAME_BLEND, LayerSwitch.VISIBILITY)
        LayerType.TEXT -> listOf(LayerSwitch.GRAPH, LayerSwitch.MOTION_BLUR, LayerSwitch.VISIBILITY)
        LayerType.EFFECT -> listOf(LayerSwitch.GRAPH, LayerSwitch.VISIBILITY)
        LayerType.NULL -> listOf(LayerSwitch.GRAPH)
        LayerType.SHAPE -> listOf(LayerSwitch.GRAPH, LayerSwitch.MOTION_BLUR, LayerSwitch.VISIBILITY)
        LayerType.AUDIO -> listOf(LayerSwitch.VISIBILITY)
    }

    private val switchPitch get() = dp(23f)

    /** Centre x of switch [k] of [count]; switches are right-aligned in the header. */
    private fun switchX(k: Int, count: Int): Float = headerWidth - dp(17f) - (count - 1 - k) * switchPitch

    private fun switchY(rowTop: Float): Float = rowTop + rowCollapsedH - dp(14f)

    private fun drawSwitch(c: Canvas, layer: Layer, sw: LayerSwitch, cx: Float, cy: Float) {
        val (icon, on, tint) = when (sw) {
            LayerSwitch.VISIBILITY -> if (layer.type == LayerType.AUDIO) {
                Triple(if (layer.muted) UiR.drawable.ic_mute else UiR.drawable.ic_volume, false, if (layer.muted) VvfxColors.RED else VvfxColors.TEXT_SECONDARY)
            } else {
                Triple(if (layer.hidden) UiR.drawable.ic_eye_off else UiR.drawable.ic_eye, false, if (layer.hidden) VvfxColors.RED else VvfxColors.TEXT_SECONDARY)
            }
            LayerSwitch.MOTION_BLUR -> Triple(UiR.drawable.ic_motion_blur, layer.motionBlur, if (layer.motionBlur) VvfxColors.ACCENT else VvfxColors.TEXT_DISABLED)
            LayerSwitch.FRAME_BLEND -> when (layer.frameBlend) {
                FrameBlend.OFF -> Triple(UiR.drawable.ic_frame_blend, false, VvfxColors.TEXT_DISABLED)
                FrameBlend.FRAME_MIX -> Triple(UiR.drawable.ic_frame_blend, true, VvfxColors.ACCENT)
                FrameBlend.PIXEL_MOTION -> Triple(UiR.drawable.ic_frame_blend_motion, true, VvfxColors.ACCENT)
            }
            LayerSwitch.GRAPH -> {
                val open = graphLayerId == layer.id
                val animated = layer.clips.any { it.keyframeTimes().isNotEmpty() }
                Triple(UiR.drawable.ic_graph, open, when {
                    open -> VvfxColors.ACCENT
                    animated -> VvfxColors.KEYFRAME
                    else -> VvfxColors.TEXT_DISABLED
                })
            }
        }
        if (on) {
            fillPaint.color = VvfxColors.withAlpha(VvfxColors.ACCENT, 0.16f)
            val half = dp(10.5f)
            c.drawRoundRect(cx - half, cy - half, cx + half, cy + half, dp(5f), dp(5f), fillPaint)
        }
        drawIcon(c, icon, cx, cy, dp(15f), tint)
    }

    /** The header switch under ([x], [y]) in row [row], if any. */
    private fun switchAt(row: Int, x: Float, y: Float): LayerSwitch? {
        val layer = layers[row]
        val cy = switchY(rowTop(row))
        if (abs(y - cy) > dp(13f)) return null
        val switches = switchesFor(layer)
        val k = switches.indices.minByOrNull { abs(switchX(it, switches.size) - x) } ?: return null
        return switches[k].takeIf { abs(switchX(k, switches.size) - x) <= switchPitch / 2f + dp(1f) }
    }

    private fun drawCorner(c: Canvas) {
        fillPaint.color = VvfxColors.BG_PRIMARY
        c.drawRect(0f, 0f, headerWidth, rulerH, fillPaint)
        drawIcon(c, UiR.drawable.ic_layers, min(headerWidth / 2f, dp(18f)), rulerH / 2f, dp(15f), if (headerCollapsed) VvfxColors.ACCENT else VvfxColors.TEXT_SECONDARY)
        linePaint.color = VvfxColors.BORDER
        c.drawLine(0f, rulerH - 0.5f, headerWidth, rulerH - 0.5f, linePaint)
        c.drawLine(headerWidth - 0.5f, 0f, headerWidth - 0.5f, rulerH, linePaint)
    }

    private fun drawIcon(c: Canvas, res: Int, cx: Float, cy: Float, size: Float, tint: Int) {
        val d = icons.getOrPut(res) { ContextCompat.getDrawable(context, res)!!.mutate() }
        val half = (size / 2).toInt()
        d.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
        d.setTint(tint)
        d.draw(c)
    }

    // endregion

    // region Touch ------------------------------------------------------------------------------------

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            handleTap(e.x, e.y)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (selectMode || e.x < headerWidth || e.y < rulerH) return false
            val row = rowIndexAt(e.y) ?: return false
            val clip = layers[row].clips.firstOrNull { c ->
                clipRect(row, c, rect)
                e.x >= rect.left && e.x <= rect.right
            } as? CompClip ?: return false
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            listener?.onOpenComp(clip.id)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scaleDetector.isInProgress) return true
            if (scrollAxis == 0) {
                val tx = abs(e2.x - (e1?.x ?: e2.x))
                val ty = abs(e2.y - (e1?.y ?: e2.y))
                scrollAxis = if (tx >= ty) 1 else 2
            }
            if (scrollAxis == 1) {
                setInteraction(true)
                seekInternal(positionUs + usForPx(distanceX), notify = true, dragging = false)
            } else {
                scrollYPx = (scrollYPx + distanceY).coerceIn(0f, maxScrollY())
                invalidate()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (scrollAxis == 1) {
                val maxPx = pxForUs(maxPositionUs(false)).toInt()
                scroller.fling(pxForUs(positionUs).toInt(), 0, -velocityX.toInt(), 0, 0, maxPx, 0, 0)
                flinging = true
                setInteraction(true)
                postInvalidateOnAnimation()
            } else if (scrollAxis == 2) {
                vScroller.fling(0, scrollYPx.toInt(), 0, -velocityY.toInt(), 0, 0, 0, maxScrollY().toInt())
                postInvalidateOnAnimation()
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (!ignoreUntilUp) tryStartMove(e.x, e.y)
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            ignoreUntilUp = true
            scroller.forceFinished(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pixelsPerSecond *= detector.scaleFactor
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (project == null) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                ignoreUntilUp = false
                scrollAxis = 0
                if (!scroller.isFinished) {
                    scroller.forceFinished(true)
                    flinging = false
                }
                vScroller.forceFinished(true)
                parent?.requestDisallowInterceptTouchEvent(true)
                lastTouchX = e.x
                lastTouchY = e.y
                if (tryStartBookmark(e.x, e.y)) return true
                if (tryStartKeyframe(e.x, e.y)) return true
                if (tryStartTrim(e.x, e.y)) return true
            }
        }

        if (mode != Mode.NONE) {
            handleDrag(e)
            return true
        }

        scaleDetector.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !ignoreUntilUp) {
            // A second finger turns the gesture into a pinch; stop the scroll so lifting one
            // finger later does not make the timeline jump.
            ignoreUntilUp = true
            val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
            gestureDetector.onTouchEvent(cancel)
            cancel.recycle()
        }
        if (!ignoreUntilUp) gestureDetector.onTouchEvent(e)

        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            touching = false
            if (!flinging) setInteraction(false)
        }
        return true
    }

    private fun setInteraction(active: Boolean) {
        if (interacting != active) {
            interacting = active
            listener?.onInteractionChanged(active)
        }
    }

    private fun seekInternal(us: Long, notify: Boolean, dragging: Boolean) {
        val v = us.coerceIn(0, maxPositionUs(dragging))
        if (v != positionUs) {
            positionUs = v
            invalidate()
            if (notify) listener?.onScrub(v)
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            seekInternal(usForPx(scroller.currX.toFloat()), notify = true, dragging = false)
            postInvalidateOnAnimation()
        } else if (flinging) {
            flinging = false
            if (!touching) setInteraction(false)
        }
        if (vScroller.computeScrollOffset()) {
            scrollYPx = vScroller.currY.toFloat().coerceIn(0f, maxScrollY())
            postInvalidateOnAnimation()
        }
    }

    private fun handleTap(x: Float, y: Float) {
        val p = project ?: return
        if (y < rulerH) {
            if (x < headerWidth) headerCollapsed = !headerCollapsed else seekInternal(timeAt(x), notify = true, dragging = false)
            return
        }
        if (x < headerWidth) {
            val row = rowIndexAt(y) ?: return
            val layer = layers[row]
            val collapsed = headerWidth < headerExpandedW * 0.6f
            val sw = if (collapsed) null else switchAt(row, x, y)
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            when {
                sw != null -> listener?.onLayerSwitch(layer.id, sw)
                selectMode -> listener?.onLayerToggled(layer.id)
                else -> listener?.onLayerHeaderTap(layer.id)
            }
            return
        }
        if (addButtonRect(dst)) {
            dst.inset(-dp(4f), -dp(4f))
            if (dst.contains(x, y)) {
                listener?.onAddMedia()
                return
            }
        }
        val row = rowIndexAt(y)
        if (row != null) {
            val layer = layers[row]
            // Keyframe diamonds first: they sit on top of clips.
            for (clip in layer.clips) {
                clipRect(row, clip, rect)
                val cy = rect.bottom - dp(8f)
                if (abs(y - cy) > dp(14f)) continue
                val hit = keyframeTimes(clip).minByOrNull { abs(xOf(clip.startUs + it) - x) }
                if (hit != null && abs(xOf(clip.startUs + hit) - x) <= dp(14f)) {
                    listener?.onKeyframeTap(clip.id, clip.startUs + hit)
                    return
                }
            }
            val clip = layer.clips.firstOrNull { c ->
                clipRect(row, c, rect)
                x >= rect.left && x <= rect.right && y >= rect.top - dp(2f) && y <= rect.bottom + dp(2f)
            }
            if (clip != null && selectMode) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listener?.onClipToggled(clip.id)
                return
            }
            if (clip != null) {
                selectedClipId = clip.id
                invalidate()
                listener?.onClipSelected(clip.id)
                return
            }
        }
        if (selectMode) return
        if (selectedClipId != null) {
            selectedClipId = null
            invalidate()
        }
        listener?.onClipSelected(null)
        if (p.mainLayer.clips.isEmpty()) listener?.onAddMedia()
    }

    private fun tryStartTrim(x: Float, y: Float): Boolean {
        if (selectMode) return false
        val id = selectedClipId ?: return false
        val row = layers.indexOfFirst { l -> l.clips.any { it.id == id } }
        if (row < 0 || layers[row].locked) return false
        val clip = layers[row].clips.first { it.id == id }
        clipRect(row, clip, rect)
        if (y < rect.top - dp(6f) || y > rect.bottom + dp(6f) || x < headerWidth) return false
        val reach = dp(14f)
        val dl = abs(x - (rect.left + handleW / 2))
        val dr = abs(x - (rect.right - handleW / 2))
        val edge = when {
            dl <= reach && dl <= dr -> TrimEdge.START
            dr <= reach -> TrimEdge.END
            else -> return false
        }
        mode = Mode.TRIM
        dragClipId = id
        dragEdge = edge
        dragSourceRow = row
        dragEdgeUs = if (edge == TrimEdge.START) clip.startUs else clip.endUs
        dragGrabOffsetUs = timeAt(x) - dragEdgeUs
        snapPoints = TimelineEditor.snapPoints(project!!, id, positionUs)
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        setInteraction(true)
        invalidate()
        return true
    }

    private fun tryStartMove(x: Float, y: Float) {
        if (selectMode || x < headerWidth || y < rulerH) return
        val row = rowIndexAt(y) ?: return
        val layer = layers[row]
        if (layer.locked) return
        val clip = layer.clips.firstOrNull { c ->
            clipRect(row, c, rect)
            x >= rect.left && x <= rect.right
        } ?: return
        if (selectedClipId != clip.id) {
            selectedClipId = clip.id
            listener?.onClipSelected(clip.id)
        }
        mode = Mode.MOVE
        dragClipId = clip.id
        dragSourceRow = row
        dragTargetRow = row
        dragDurationUs = clip.durationUs
        dragOriginalStartUs = clip.startUs
        dragNewStartUs = clip.startUs
        dragGrabOffsetUs = timeAt(x) - clip.startUs
        snapPoints = TimelineEditor.snapPoints(project!!, clip.id, positionUs)
        lastTouchX = x
        lastTouchY = y
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        setInteraction(true)
        invalidate()
    }

    private fun handleDrag(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.BOOKMARK && !bookmarkMoved) {
                    if (abs(e.x - bookmarkDownX) < touchSlop) return
                    bookmarkMoved = true
                    setInteraction(true)
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                if (mode == Mode.KEYFRAME && !kfMoved) {
                    if (abs(e.x - kfDownX) < touchSlop) return
                    kfMoved = true
                    setInteraction(true)
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                lastTouchX = e.x
                lastTouchY = e.y
                updateDrag()
                ensureAutoScroll()
            }
            MotionEvent.ACTION_UP -> finishDrag(commit = true)
            MotionEvent.ACTION_CANCEL -> finishDrag(commit = false)
        }
    }

    private fun snapTolerance(): Long = usForPx(dp(8f))

    private fun updateDrag() {
        val id = dragClipId ?: dragBookmarkId ?: return
        val tol = snapTolerance()
        when (mode) {
            Mode.TRIM -> {
                val raw = timeAt(lastTouchX) - dragGrabOffsetUs
                val snapped = TimelineEditor.snap(raw, snapPoints, tol)
                updateSnapLine(if (snapped != raw) snapped else null)
                if (snapped != dragEdgeUs) {
                    dragEdgeUs = snapped
                    listener?.onClipTrimmed(id, dragEdge, snapped, final = false)
                }
            }
            Mode.MOVE -> {
                val raw = timeAt(lastTouchX) - dragGrabOffsetUs
                val byStart = TimelineEditor.snap(raw, snapPoints, tol)
                val byEnd = TimelineEditor.snap(raw + dragDurationUs, snapPoints, tol) - dragDurationUs
                val startSnapped = byStart != raw
                val endSnapped = byEnd != raw
                val chosen = when {
                    startSnapped && endSnapped -> if (abs(byStart - raw) <= abs(byEnd - raw)) byStart else byEnd
                    startSnapped -> byStart
                    endSnapped -> byEnd
                    else -> raw
                }.coerceAtLeast(0)
                updateSnapLine(
                    when (chosen) {
                        raw -> null
                        byStart -> byStart
                        else -> byEnd + dragDurationUs
                    },
                )
                dragNewStartUs = chosen
                // Clips move between rows of the same kind; videos also move between the main
                // layer and overlay layers.
                val source = layers[dragSourceRow]
                val r = rowIndexAt(lastTouchY)
                dragTargetRow = if (r != null && layers[r].type == source.type && !layers[r].locked) r else dragSourceRow
                invalidate()
            }
            Mode.BOOKMARK -> {
                val bid = dragBookmarkId ?: return
                if (!bookmarkMoved) return
                val raw = (timeAt(lastTouchX) - dragGrabOffsetUs).coerceAtLeast(0)
                val snapped = TimelineEditor.snap(raw, snapPoints, tol)
                updateSnapLine(if (snapped != raw) snapped else null)
                dragEdgeUs = snapped
                listener?.onBookmarkMoved(bid, snapped, final = false)
            }
            Mode.KEYFRAME -> {
                val cid = dragClipId ?: return
                if (!kfMoved) return
                val raw = timeAt(lastTouchX) - dragGrabOffsetUs
                val snapped = TimelineEditor.snap(raw, snapPoints, tol)
                updateSnapLine(if (snapped != raw) snapped else null)
                val to = (snapped - dragOriginalStartUs).coerceAtLeast(0)
                if (to != kfLocalUs && listener?.onKeyframesMoved(cid, kfOriginUs, to, kfLocalUs, final = false) == true) {
                    kfLocalUs = to
                }
            }
            Mode.NONE -> Unit
        }
    }

    private fun updateSnapLine(t: Long?) {
        if (t != null && t != snapLineUs) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        snapLineUs = t
        invalidate()
    }

    private fun finishDrag(commit: Boolean) {
        val id = dragClipId
        when (mode) {
            Mode.TRIM -> if (id != null) {
                listener?.onClipTrimmed(id, dragEdge, dragEdgeUs, final = true)
            }
            Mode.MOVE -> if (id != null && commit) {
                val target = layers.getOrNull(dragTargetRow) ?: layers[dragSourceRow]
                if (dragNewStartUs != dragOriginalStartUs || dragTargetRow != dragSourceRow) {
                    listener?.onClipMoved(id, dragNewStartUs, target.id)
                }
            }
            Mode.BOOKMARK -> dragBookmarkId?.let { bid ->
                if (bookmarkMoved) {
                    if (commit) listener?.onBookmarkMoved(bid, dragEdgeUs, final = true)
                } else if (commit) {
                    listener?.onBookmarkTap(bid)
                }
            }
            Mode.KEYFRAME -> if (id != null && commit) {
                if (kfMoved) {
                    listener?.onKeyframesMoved(id, kfOriginUs, kfLocalUs, kfLocalUs, final = true)
                } else {
                    listener?.onKeyframeTap(id, dragOriginalStartUs + kfLocalUs)
                }
            }
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        kfMoved = false
        dragClipId = null
        dragBookmarkId = null
        bookmarkMoved = false
        dragTargetRow = -1
        snapLineUs = null
        autoScrolling = false
        removeCallbacks(autoScroll)
        touching = false
        setInteraction(false)
        invalidate()
    }

    private var autoScrolling = false
    private var autoScrollLastMs = 0L

    private fun autoScrollSpeed(): Float {
        val zone = dp(40f)
        return when {
            lastTouchX < headerWidth + zone -> -((headerWidth + zone - lastTouchX) / zone)
            lastTouchX > width - zone -> (lastTouchX - (width - zone)) / zone
            else -> 0f
        }.coerceIn(-1f, 1f)
    }

    private fun ensureAutoScroll() {
        if (autoScrolling || autoScrollSpeed() == 0f) return
        autoScrolling = true
        autoScrollLastMs = SystemClock.uptimeMillis()
        postOnAnimation(autoScroll)
    }

    private val autoScroll = object : Runnable {
        override fun run() {
            if (!autoScrolling || mode == Mode.NONE) {
                autoScrolling = false
                return
            }
            val speed = autoScrollSpeed()
            if (speed == 0f) {
                autoScrolling = false
                return
            }
            val now = SystemClock.uptimeMillis()
            val dt = (now - autoScrollLastMs).coerceIn(0, 50) / 1000f
            autoScrollLastMs = now
            seekInternal(positionUs + usForPx(speed * dp(600f) * dt), notify = true, dragging = true)
            updateDrag()
            postOnAnimation(this)
        }
    }

    companion object {
        private const val KEYFRAME_TOLERANCE_US = 20_000L
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(autoScroll)
        headerAnimator?.cancel()
        scroller.forceFinished(true)
    }

    // endregion
}
