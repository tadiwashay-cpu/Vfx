package com.vvfx.feature.editor.panels

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.vvfx.core.model.Looks
import com.vvfx.core.model.MonotoneCurve
import com.vvfx.core.ui.VvfxColors
import kotlin.math.abs
import kotlin.math.hypot

/**
 * A curves editor: one curve per channel (master, red, green, blue) from black to white, with up
 * to [Looks.MAX_CURVE_POINTS] points between. Tap to add a point on the curve, drag a point to
 * move it, long-press a point to remove it. A swipe that starts off the points scrolls the panel.
 * Other channels show faintly behind.
 */
class CurveView(context: Context) : View(context) {
    /** Called with the channel ("M", "R", "G", "B") and its points; final is true when the finger lifts. */
    var onChange: ((String, List<Pair<Float, Float>>, Boolean) -> Unit)? = null

    var channel: String = "M"
        set(value) {
            field = value
            invalidate()
        }

    private val curves = HashMap<String, List<Pair<Float, Float>>>()
    private var dragging = -1
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private val longPress = Runnable {
        if (dragging >= 0 && !moved) {
            val pts = points().toMutableList().apply { removeAt(dragging) }
            dragging = -1
            moved = true // the lift that ends this press must not add a point back
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            set(channel, pts)
            onChange?.invoke(channel, pts, true)
        }
    }

    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.BORDER; strokeWidth = density }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * density }
    private val faint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * density }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * density; color = Color.BLACK }
    private val path = Path()

    fun set(channel: String, points: List<Pair<Float, Float>>) {
        curves[channel] = points.sortedBy { it.first }
        invalidate()
    }

    /** True while a finger is on the curve, so outside updates don't fight the drag. */
    val isEditing: Boolean get() = dragging >= 0

    private fun points() = curves[channel].orEmpty()

    private fun colorOf(ch: String) = when (ch) {
        "R" -> Color.rgb(255, 90, 90)
        "G" -> Color.rgb(90, 220, 110)
        "B" -> Color.rgb(100, 150, 255)
        else -> VvfxColors.ACCENT
    }

    private val pad get() = 10f * density
    private val box get() = minOf(width, height) - 2 * pad
    private fun left() = (width - box) / 2f
    private fun sx(x: Float) = left() + x * box
    private fun sy(y: Float) = pad + (1 - y) * box
    private fun vx(px: Float) = ((px - left()) / box).coerceIn(0f, 1f)
    private fun vy(py: Float) = (1 - (py - pad) / box).coerceIn(0f, 1f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, minOf(w, (220 * density).toInt()))
    }

    override fun onDraw(canvas: Canvas) {
        val l = left()
        val b = box
        for (i in 0..4) {
            val t = i / 4f
            canvas.drawLine(l + t * b, pad, l + t * b, pad + b, grid)
            canvas.drawLine(l, pad + t * b, l + b, pad + t * b, grid)
        }
        for (ch in Looks.curveChannels) {
            if (ch == channel) continue
            val pts = curves[ch].orEmpty()
            if (pts.isEmpty()) continue
            faint.color = colorOf(ch)
            faint.alpha = 90
            drawCurve(canvas, pts, faint)
        }
        curvePaint.color = colorOf(channel)
        drawCurve(canvas, points(), curvePaint)
        dot.color = colorOf(channel)
        points().forEachIndexed { i, (x, y) ->
            val r = (if (i == dragging) 7f else 5.5f) * density
            canvas.drawCircle(sx(x), sy(y), r, dot)
            canvas.drawCircle(sx(x), sy(y), r, ring)
        }
    }

    private fun drawCurve(canvas: Canvas, pts: List<Pair<Float, Float>>, paint: Paint) {
        val curve = MonotoneCurve(pts)
        path.reset()
        val steps = 64
        for (i in 0..steps) {
            val x = i / steps.toFloat()
            val y = curve(x.toDouble()).toFloat()
            if (i == 0) path.moveTo(sx(x), sy(y)) else path.lineTo(sx(x), sy(y))
        }
        canvas.drawPath(path, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                moved = false
                val hit = points().indexOfFirst { (x, y) -> hypot(sx(x) - event.x, sy(y) - event.y) < 22 * density }
                dragging = hit
                if (hit >= 0) {
                    // A point is under the finger: the drag is ours, not the panel's scroll.
                    parent?.requestDisallowInterceptTouchEvent(true)
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && hypot(event.x - downX, event.y - downY) > slop) {
                    moved = true
                    removeCallbacks(longPress)
                }
                if (dragging < 0 || !moved) return true
                onChange?.invoke(channel, dragTo(event.x, event.y), false)
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (dragging >= 0 && moved) {
                    onChange?.invoke(channel, dragTo(event.x, event.y), true)
                } else if (dragging < 0 && !moved) {
                    addPointAt(vx(event.x))
                }
                endTouch()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (dragging >= 0 && moved) onChange?.invoke(channel, points(), true)
                endTouch()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** Moves the dragged point under the finger at ([px], [py]) and returns the channel's points. */
    private fun dragTo(px: Float, py: Float): List<Pair<Float, Float>> {
        val pts = points().toMutableList()
        // A point stays between its neighbours so the order (and the drag) is stable.
        val lo = (pts.getOrNull(dragging - 1)?.first ?: 0f) + MIN_GAP
        val hi = (pts.getOrNull(dragging + 1)?.first ?: 1f) - MIN_GAP
        pts[dragging] = vx(px).coerceIn(lo, maxOf(lo, hi)) to vy(py)
        curves[channel] = pts
        invalidate()
        return pts
    }

    /** A tap adds a point on the curve itself, so nothing changes until it is dragged. */
    private fun addPointAt(x: Float) {
        val pts = points()
        if (pts.size >= Looks.MAX_CURVE_POINTS) return
        if (x < MIN_GAP || x > 1 - MIN_GAP || pts.any { abs(it.first - x) < MIN_GAP }) return
        val y = MonotoneCurve(pts)(x.toDouble()).toFloat().coerceIn(0f, 1f)
        val next = pts + (x to y)
        set(channel, next)
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onChange?.invoke(channel, points(), true)
    }

    private fun endTouch() {
        dragging = -1
        parent?.requestDisallowInterceptTouchEvent(false)
        invalidate()
    }

    private companion object {
        const val MIN_GAP = 0.02f
    }
}
