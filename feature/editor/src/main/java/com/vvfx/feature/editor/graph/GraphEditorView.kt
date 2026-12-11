package com.vvfx.feature.editor.graph

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.TextPaint
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import com.vvfx.core.model.AnimatableProperty
import com.vvfx.core.model.Easing
import com.vvfx.core.model.TemporalEase
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * A compositor-style graph editor for one animated property, drawn on a [Canvas].
 *
 * - **Value graph**: the property's value over time. Drag a keyframe to move it in time and
 *   value; drag one of the selected keyframe's bezier handles to shape the curve (the handle's
 *   length is its influence, its slope the speed).
 * - **Speed graph**: the rate of change over time. Drag a keyframe sideways to retime it; drag a
 *   handle up or down for speed and sideways for influence.
 *
 * Time is clip-local. Tap a keyframe to select it, tap the ruler or empty space to move the
 * playhead, drag empty space to pan, pinch to zoom time, double-tap to fit. The vertical range
 * fits the curve automatically and is frozen while dragging so the curve does not jump under the
 * finger. The view never edits the property itself; it reports intents through [Listener].
 */
class GraphEditorView(context: Context) : View(context) {

    enum class Mode { VALUE, SPEED }

    enum class Side { IN, OUT }

    interface Listener {
        fun onKeyframeDragged(index: Int, timeUs: Long, value: Float, final: Boolean)
        fun onEaseDragged(index: Int, side: Side, ease: TemporalEase, final: Boolean)
        fun onKeyframeSelected(index: Int?)
        fun onSeek(localUs: Long)
        fun onDragActive(active: Boolean) {}
    }

    var listener: Listener? = null

    var mode: Mode = Mode.VALUE
        set(value) {
            if (field != value) {
                field = value
                fitVertical()
                invalidate()
            }
        }

    var selectedIndex: Int? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var property: AnimatableProperty? = null
    private var durationUs = 1_000_000L
    private var playheadUs = 0L
    private var frameUs = 33_333L
    private var curveColor = VvfxColors.ACCENT
    private var format: (Float) -> String = { "%.2f".format(it) }
    private var dataKey: Any? = null

    // Visible window.
    private var t0 = 0.0
    private var usPerPx = 10_000.0
    private var vMin = 0f
    private var vMax = 1f
    private var fittedFor: Any? = null

    // region Paints and metrics -------------------------------------------------------------------

    private val leftW = dp(46f)
    private val rulerH = dp(22f)
    private val rightPad = dp(12f)
    private val bottomPad = dp(10f)
    private val keySize = dp(5f)
    private val handleR = dp(5.5f)
    private val hitR = dp(24f)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val grid = Paint().apply { strokeWidth = dp(1f) }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(9.5f)
        color = VvfxColors.TEXT_SECONDARY
        typeface = Typeface.MONOSPACE
    }
    private val path = Path()

    // endregion

    /** Updates the curve. [format] renders values for the axis labels. */
    fun setData(
        property: AnimatableProperty?,
        durationUs: Long,
        playheadLocalUs: Long,
        fps: Int,
        color: Int,
        format: (Float) -> String,
        identity: Any?,
    ) {
        this.property = property
        this.durationUs = max(durationUs, 1L)
        this.playheadUs = playheadLocalUs
        this.frameUs = 1_000_000L / fps.coerceAtLeast(1)
        this.curveColor = color
        this.format = format
        val sel = selectedIndex
        if (property == null || (sel != null && sel !in property.keyframes.indices)) selectedIndex = null
        if (identity != dataKey) {
            // A different property: fit both axes to it.
            dataKey = identity
            fitTime()
            fitVertical()
        } else if (drag == Drag.NONE) {
            fitVertical()
        }
        invalidate()
    }

    // region Geometry -----------------------------------------------------------------------------

    private val plotL get() = leftW
    private val plotR get() = width - rightPad
    private val plotT get() = rulerH
    private val plotB get() = height - bottomPad

    private fun xOf(t: Double): Float = (plotL + (t - t0) / usPerPx).toFloat()
    private fun timeAt(x: Float): Double = t0 + (x - plotL) * usPerPx
    private fun yOf(v: Float): Float = plotB - (v - vMin) / (vMax - vMin) * (plotB - plotT)
    private fun valueAt(y: Float): Float = vMin + (plotB - y) / (plotB - plotT) * (vMax - vMin)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fitTime()
    }

    /** Shows the whole clip (and every keyframe) with a small margin. */
    fun fitTime() {
        val w = plotR - plotL
        if (w <= 0f) return
        val kfs = property?.keyframes.orEmpty()
        val start = min(0L, kfs.firstOrNull()?.timeUs ?: 0L).toDouble()
        val end = max(durationUs, kfs.lastOrNull()?.timeUs ?: 0L).toDouble()
        val span = max(end - start, 100_000.0)
        usPerPx = span * 1.08 / w
        t0 = start - span * 0.04
    }

    /** Fits the value (or speed) axis to the curve and the selected keyframe's handles. */
    private fun fitVertical() {
        val p = property
        if (p == null || p.keyframes.isEmpty()) {
            vMin = 0f
            vMax = 1f
            return
        }
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        fun include(v: Float) {
            if (v.isNaN() || v.isInfinite()) return
            lo = min(lo, v)
            hi = max(hi, v)
        }
        val first = p.keyframes.first().timeUs
        val last = p.keyframes.last().timeUs
        val n = 160
        for (i in 0..n) {
            val t = first + (last - first) * i / n
            include(if (mode == Mode.VALUE) p.valueAt(t) else p.speedAt(t))
        }
        if (mode == Mode.SPEED) include(0f)
        p.keyframes.forEach { include(if (mode == Mode.VALUE) it.value else 0f) }
        selectedIndex?.let { i -> handlePoints(p, i).forEach { (_, _, v) -> include(v.second) } }
        if (lo > hi) {
            lo = 0f
            hi = 1f
        }
        var range = hi - lo
        if (range < 1e-4f) {
            val pad = max(abs(hi) * 0.1f, 0.05f)
            lo -= pad
            hi += pad
            range = hi - lo
        }
        vMin = lo - range * 0.12f
        vMax = hi + range * 0.12f
    }

    /** Point of keyframe [i] in the current mode: (time, value or speed). */
    private fun keyPoint(p: AnimatableProperty, i: Int): Pair<Double, Float> {
        val k = p.keyframes[i]
        return if (mode == Mode.VALUE) {
            k.timeUs.toDouble() to k.value
        } else {
            val speed = when {
                i < p.keyframes.lastIndex && p.keyframes[i].easing != Easing.HOLD -> p.segmentHandles(i).first.speed
                i > 0 && p.keyframes[i - 1].easing != Easing.HOLD -> p.segmentHandles(i - 1).second.speed
                else -> 0f
            }
            k.timeUs.toDouble() to speed
        }
    }

    /**
     * Handles of keyframe [i] that can be dragged: side, anchor (time, value) and handle end
     * (time, value), in the current mode. Hold segments have no handles.
     */
    private fun handlePoints(p: AnimatableProperty, i: Int): List<Triple<Side, Pair<Double, Float>, Pair<Double, Float>>> {
        val kfs = p.keyframes
        val out = mutableListOf<Triple<Side, Pair<Double, Float>, Pair<Double, Float>>>()
        val k = kfs[i]
        if (i > 0 && kfs[i - 1].easing != Easing.HOLD) {
            val ease = p.segmentHandles(i - 1).second
            val gap = (k.timeUs - kfs[i - 1].timeUs).toDouble()
            val ht = k.timeUs - ease.influence * gap
            out += if (mode == Mode.VALUE) {
                Triple(Side.IN, k.timeUs.toDouble() to k.value, ht to (k.value - ease.speed * ease.influence * (gap / 1e6).toFloat()))
            } else {
                Triple(Side.IN, k.timeUs.toDouble() to ease.speed, ht to ease.speed)
            }
        }
        if (i < kfs.lastIndex && k.easing != Easing.HOLD) {
            val ease = p.segmentHandles(i).first
            val gap = (kfs[i + 1].timeUs - k.timeUs).toDouble()
            val ht = k.timeUs + ease.influence * gap
            out += if (mode == Mode.VALUE) {
                Triple(Side.OUT, k.timeUs.toDouble() to k.value, ht to (k.value + ease.speed * ease.influence * (gap / 1e6).toFloat()))
            } else {
                Triple(Side.OUT, k.timeUs.toDouble() to ease.speed, ht to ease.speed)
            }
        }
        return out
    }

    // endregion

    // region Drawing ------------------------------------------------------------------------------

    override fun onDraw(c: Canvas) {
        c.drawColor(VvfxColors.BG_PRIMARY)
        fill.color = VvfxColors.BG_SURFACE
        c.drawRect(plotL, plotT, plotR, plotB, fill)
        drawValueGrid(c)
        drawTimeRuler(c)
        val p = property
        if (p == null || p.keyframes.isEmpty()) {
            label.color = VvfxColors.TEXT_SECONDARY
            c.drawText("No keyframes", plotL + dp(10f), (plotT + plotB) / 2f, label)
            return
        }
        c.save()
        c.clipRect(plotL, plotT, plotR, plotB)
        drawClipRange(c)
        if (mode == Mode.VALUE) drawValueCurve(c, p) else drawSpeedCurve(c, p)
        drawKeyframes(c, p)
        drawPlayhead(c)
        c.restore()
    }

    private fun niceStep(range: Double, targetLines: Int): Double {
        if (range <= 0) return 1.0
        val raw = range / targetLines
        val mag = 10.0.pow(floor(log10(raw)))
        val norm = raw / mag
        val nice = when {
            norm < 1.5 -> 1.0
            norm < 3.5 -> 2.0
            norm < 7.5 -> 5.0
            else -> 10.0
        }
        return nice * mag
    }

    private fun drawValueGrid(c: Canvas) {
        val step = niceStep((vMax - vMin).toDouble(), 4)
        var v = ceil(vMin / step) * step
        grid.color = VvfxColors.BORDER
        label.color = VvfxColors.TEXT_SECONDARY
        while (v <= vMax) {
            val y = yOf(v.toFloat())
            c.drawLine(plotL, y, plotR, y, grid)
            val text = if (mode == Mode.SPEED) format(v.toFloat()) + "/s" else format(v.toFloat())
            val tw = label.measureText(text)
            c.drawText(text, (plotL - tw - dp(4f)).coerceAtLeast(dp(2f)), y + dp(3.5f), label)
            v += step
        }
        if (mode == Mode.SPEED && 0f in vMin..vMax) {
            grid.color = VvfxColors.TEXT_DISABLED
            c.drawLine(plotL, yOf(0f), plotR, yOf(0f), grid)
        }
    }

    private fun drawTimeRuler(c: Canvas) {
        fill.color = VvfxColors.BG_PRIMARY
        c.drawRect(plotL, 0f, plotR, plotT, fill)
        val span = (plotR - plotL) * usPerPx
        val step = max(niceStep(span, 5), frameUs.toDouble())
        var t = ceil(timeAt(plotL) / step) * step
        grid.color = VvfxColors.TEXT_DISABLED
        label.color = VvfxColors.TEXT_SECONDARY
        while (t <= timeAt(plotR)) {
            val x = xOf(t)
            c.drawLine(x, plotT - dp(6f), x, plotT, grid)
            val s = t / 1_000_000.0
            c.drawText(if (step >= 1_000_000) "%.0fs".format(s) else "%.2fs".format(s), x + dp(2f), plotT - dp(8f), label)
            grid.color = VvfxColors.withAlpha(VvfxColors.BORDER, 0.6f)
            c.drawLine(x, plotT, x, plotB, grid)
            grid.color = VvfxColors.TEXT_DISABLED
            t += step
        }
        grid.color = VvfxColors.BORDER
        c.drawLine(plotL, plotT, plotR, plotT, grid)
    }

    /** Dims the time outside the clip. */
    private fun drawClipRange(c: Canvas) {
        fill.color = VvfxColors.withAlpha(VvfxColors.BG_PRIMARY, 0.55f)
        val x0 = xOf(0.0)
        val x1 = xOf(durationUs.toDouble())
        if (x0 > plotL) c.drawRect(plotL, plotT, x0, plotB, fill)
        if (x1 < plotR) c.drawRect(x1, plotT, plotR, plotB, fill)
    }

    private fun drawValueCurve(c: Canvas, p: AnimatableProperty) {
        path.reset()
        val step = dp(2f)
        var x = plotL
        var first = true
        while (x <= plotR + step) {
            val t = timeAt(x).toLong()
            val y = yOf(p.valueAt(t))
            if (first) path.moveTo(x, y) else path.lineTo(x, y)
            first = false
            x += step
        }
        curvePaint.color = curveColor
        c.drawPath(path, curvePaint)
    }

    private fun drawSpeedCurve(c: Canvas, p: AnimatableProperty) {
        val kfs = p.keyframes
        curvePaint.color = VvfxColors.withAlpha(curveColor, 0.35f)
        // At rest before the first and after the last keyframe.
        c.drawLine(plotL, yOf(0f), xOf(kfs.first().timeUs.toDouble()), yOf(0f), curvePaint)
        c.drawLine(xOf(kfs.last().timeUs.toDouble()), yOf(0f), plotR, yOf(0f), curvePaint)
        curvePaint.color = curveColor
        val step = dp(2f)
        for (i in 0 until kfs.lastIndex) {
            val a = kfs[i].timeUs
            val b = kfs[i + 1].timeUs
            val xa = max(xOf(a.toDouble()), plotL - step)
            val xb = min(xOf(b.toDouble()), plotR + step)
            if (xb < plotL || xa > plotR) continue
            path.reset()
            var x = xa
            var firstPt = true
            while (true) {
                val t = timeAt(x).toLong().coerceIn(a, b)
                val y = yOf(p.speedAt(if (t == b) b - 1 else t))
                if (firstPt) path.moveTo(x, y) else path.lineTo(x, y)
                firstPt = false
                if (x >= xb) break
                x = min(x + step, xb)
            }
            c.drawPath(path, curvePaint)
        }
    }

    private fun drawKeyframes(c: Canvas, p: AnimatableProperty) {
        val sel = selectedIndex
        if (sel != null && sel in p.keyframes.indices) {
            stroke.strokeWidth = dp(1.25f)
            stroke.color = VvfxColors.withAlpha(VvfxColors.TEXT_PRIMARY, 0.8f)
            for ((_, anchor, end) in handlePoints(p, sel)) {
                val ax = xOf(anchor.first)
                val ay = yOf(anchor.second)
                val hx = xOf(end.first)
                val hy = yOf(end.second)
                c.drawLine(ax, ay, hx, hy, stroke)
                fill.color = VvfxColors.ACCENT
                c.drawCircle(hx, hy, handleR, fill)
                stroke.color = VvfxColors.BG_PRIMARY
                c.drawCircle(hx, hy, handleR, stroke)
                stroke.color = VvfxColors.withAlpha(VvfxColors.TEXT_PRIMARY, 0.8f)
            }
        }
        for (i in p.keyframes.indices) {
            val (t, v) = keyPoint(p, i)
            val x = xOf(t)
            val y = yOf(v)
            val s = if (i == sel) keySize * 1.3f else keySize
            fill.color = if (i == sel) VvfxColors.ACCENT else VvfxColors.KEYFRAME
            c.drawRect(x - s, y - s, x + s, y + s, fill)
            stroke.strokeWidth = dp(1.25f)
            stroke.color = if (i == sel) VvfxColors.TEXT_PRIMARY else VvfxColors.BG_PRIMARY
            c.drawRect(x - s, y - s, x + s, y + s, stroke)
        }
    }

    private fun drawPlayhead(c: Canvas) {
        val x = xOf(playheadUs.toDouble())
        if (x < plotL || x > plotR) return
        grid.color = VvfxColors.ACCENT
        c.drawLine(x, plotT, x, plotB, grid)
        path.reset()
        path.moveTo(x - dp(5f), plotT)
        path.lineTo(x + dp(5f), plotT)
        path.lineTo(x, plotT + dp(6f))
        path.close()
        fill.color = VvfxColors.ACCENT
        c.drawPath(path, fill)
    }

    // endregion

    // region Touch --------------------------------------------------------------------------------

    private enum class Drag { NONE, PAN, SCRUB, KEYFRAME, HANDLE }

    private var drag = Drag.NONE
    private var dragIndex = -1
    private var dragSide = Side.OUT
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var moved = false
    private var multiTouch = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val focusT = timeAt(detector.focusX)
            usPerPx = (usPerPx / detector.scaleFactor).coerceIn(100.0, 2_000_000.0)
            t0 = focusT - (detector.focusX - plotL) * usPerPx
            invalidate()
            return true
        }
    })

    private val doubleTap = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            fitTime()
            fitVertical()
            invalidate()
            return true
        }
    })

    private fun hitHandle(x: Float, y: Float): Side? {
        val p = property ?: return null
        val sel = selectedIndex ?: return null
        if (sel !in p.keyframes.indices) return null
        return handlePoints(p, sel)
            .map { (side, _, end) -> side to hypot(xOf(end.first) - x, yOf(end.second) - y) }
            .filter { it.second <= hitR }
            .minByOrNull { it.second }?.first
    }

    private fun hitKeyframe(x: Float, y: Float): Int? {
        val p = property ?: return null
        return p.keyframes.indices
            .map { i -> val (t, v) = keyPoint(p, i); i to hypot(xOf(t) - x, yOf(v) - y) }
            .filter { it.second <= hitR }
            .minByOrNull { it.second }?.first
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        doubleTap.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                downY = e.y
                lastX = e.x
                moved = false
                multiTouch = false
                val side = hitHandle(e.x, e.y)
                val key = if (side == null) hitKeyframe(e.x, e.y) else null
                drag = when {
                    side != null -> {
                        dragIndex = selectedIndex ?: -1
                        dragSide = side
                        Drag.HANDLE
                    }
                    key != null -> {
                        dragIndex = key
                        Drag.KEYFRAME
                    }
                    e.y < plotT -> Drag.SCRUB
                    else -> Drag.PAN
                }
                if (drag == Drag.SCRUB) seek(e.x)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger turns any drag into a pinch.
                if (drag == Drag.KEYFRAME || drag == Drag.HANDLE) finishDrag(commit = true)
                drag = Drag.NONE
                multiTouch = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (multiTouch) return true
                if (!moved && hypot(e.x - downX, e.y - downY) < touchSlop) return true
                if (!moved) {
                    moved = true
                    if (drag == Drag.KEYFRAME || drag == Drag.HANDLE) {
                        listener?.onDragActive(true)
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        if (drag == Drag.KEYFRAME && selectedIndex != dragIndex) {
                            selectedIndex = dragIndex
                            listener?.onKeyframeSelected(dragIndex)
                        }
                    }
                }
                when (drag) {
                    Drag.PAN -> {
                        t0 -= (e.x - lastX) * usPerPx
                        invalidate()
                    }
                    Drag.SCRUB -> seek(e.x)
                    Drag.KEYFRAME -> dragKeyframe(e.x, e.y, final = false)
                    Drag.HANDLE -> dragHandle(e.x, e.y, final = false)
                    Drag.NONE -> Unit
                }
                lastX = e.x
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && !multiTouch) tap(e.x, e.y) else finishDrag(commit = true, x = e.x, y = e.y)
                drag = Drag.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                finishDrag(commit = true)
                drag = Drag.NONE
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun tap(x: Float, y: Float) {
        performClick()
        val p = property
        val key = hitKeyframe(x, y)
        if (key != null && p != null) {
            selectedIndex = key
            listener?.onKeyframeSelected(key)
            listener?.onSeek(p.keyframes[key].timeUs)
            fitVertical()
            invalidate()
            return
        }
        if (hitHandle(x, y) != null) return
        seek(x)
    }

    private fun seek(x: Float) {
        val t = timeAt(x.coerceIn(plotL, plotR)).toLong().coerceIn(0L, durationUs)
        listener?.onSeek(t)
    }

    private fun finishDrag(commit: Boolean, x: Float = lastX, y: Float = downY) {
        if (!moved) return
        when (drag) {
            Drag.KEYFRAME -> if (commit) dragKeyframe(x, y, final = true)
            Drag.HANDLE -> if (commit) dragHandle(x, y, final = true)
            else -> Unit
        }
        if (drag == Drag.KEYFRAME || drag == Drag.HANDLE) {
            listener?.onDragActive(false)
            drag = Drag.NONE
            fitVertical()
            invalidate()
        }
    }

    private fun snapTime(t: Double): Long = (Math.round(t / frameUs) * frameUs).coerceAtLeast(0L)

    private fun dragKeyframe(x: Float, y: Float, final: Boolean) {
        val p = property ?: return
        if (dragIndex !in p.keyframes.indices) return
        val k = p.keyframes[dragIndex]
        val t = snapTime(timeAt(x))
        val v = if (mode == Mode.VALUE) valueAt(y) else k.value
        listener?.onKeyframeDragged(dragIndex, t, v, final)
    }

    private fun dragHandle(x: Float, y: Float, final: Boolean) {
        val p = property ?: return
        val i = dragIndex
        if (i !in p.keyframes.indices) return
        val kfs = p.keyframes
        val k = kfs[i]
        val ease = when (dragSide) {
            Side.OUT -> {
                if (i >= kfs.lastIndex) return
                val gap = (kfs[i + 1].timeUs - k.timeUs).toDouble()
                val influence = ((timeAt(x) - k.timeUs) / gap).toFloat().coerceIn(TemporalEase.MIN_INFLUENCE, 1f)
                val speed = if (mode == Mode.VALUE) (valueAt(y) - k.value) / (influence * (gap / 1e6).toFloat()) else valueAt(y)
                TemporalEase(speed, influence)
            }
            Side.IN -> {
                if (i <= 0) return
                val gap = (k.timeUs - kfs[i - 1].timeUs).toDouble()
                val influence = ((k.timeUs - timeAt(x)) / gap).toFloat().coerceIn(TemporalEase.MIN_INFLUENCE, 1f)
                val speed = if (mode == Mode.VALUE) (k.value - valueAt(y)) / (influence * (gap / 1e6).toFloat()) else valueAt(y)
                TemporalEase(speed, influence)
            }
        }
        listener?.onEaseDragged(i, dragSide, ease, final)
    }

    // endregion
}
