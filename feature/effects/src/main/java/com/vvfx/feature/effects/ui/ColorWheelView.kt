package com.vvfx.feature.effects.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.vvfx.core.model.ColorMath
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import kotlin.math.hypot
import kotlin.math.min

/**
 * Lift / gamma / gain color wheel. The puck lives in the unit disk: its angle picks the hue to
 * push towards and its distance from the centre the strength. Drags are relative (moving the
 * finger moves the puck by a fraction of the distance) for fine control; double-tap resets.
 */
class ColorWheelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onChange: ((x: Float, y: Float, final: Boolean) -> Unit)? = null

    var puckX = 0f
        private set
    var puckY = 0f
        private set

    private var wheel: Bitmap? = null
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.BORDER
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1f)
        color = VvfxColors.withAlpha(Color.WHITE, 0.25f)
    }
    private val puckFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val puckStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.WHITE
    }
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    private val doubleTap = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            setPuck(0f, 0f)
            onChange?.invoke(0f, 0f, true)
            return true
        }
    })

    fun setPuck(x: Float, y: Float) {
        if (dragging) return
        val r = hypot(x, y)
        if (r > 1f) { puckX = x / r; puckY = y / r } else { puckX = x; puckY = y }
        invalidate()
    }

    private val radius: Float get() = min(width, height) / 2f - dp(8f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        wheel?.recycle()
        wheel = null
        if (w > 0 && h > 0) wheel = renderWheel((radius * 2).toInt().coerceAtLeast(1))
    }

    private fun renderWheel(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val r = size / 2f
        // Screen angles run clockwise; wheel math uses counter-clockwise hue, so reverse the sweep.
        val colors = IntArray(13) { k -> ColorMath.toArgb(ColorMath.hsvToRgb(1f - k / 12f, 0.85f, 0.9f)) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = SweepGradient(r, r, colors, null)
        c.drawCircle(r, r, r, paint)
        paint.shader = RadialGradient(r, r, r, intArrayOf(Color.rgb(60, 60, 62), Color.argb(150, 60, 60, 62), Color.TRANSPARENT), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(r, r, r, paint)
        return bmp
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = radius
        wheel?.let { canvas.drawBitmap(it, cx - r, cy - r, bitmapPaint) }
        canvas.drawCircle(cx, cy, r, ringPaint)
        canvas.drawLine(cx - dp(5f), cy, cx + dp(5f), cy, crossPaint)
        canvas.drawLine(cx, cy - dp(5f), cx, cy + dp(5f), crossPaint)
        val px = cx + puckX * r
        val py = cy - puckY * r
        val strength = hypot(puckX, puckY)
        val hue = ((kotlin.math.atan2(puckY, puckX) / (2 * Math.PI).toFloat()) + 1f) % 1f
        puckFill.color = ColorMath.toArgb(ColorMath.hsvToRgb(hue, strength, 0.6f + 0.4f * strength))
        canvas.drawCircle(px, py, dp(7f), puckFill)
        canvas.drawCircle(px, py, dp(7f), puckStroke)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        doubleTap.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val r = radius.coerceAtLeast(1f)
                var nx = puckX + (event.x - lastX) / r * SENSITIVITY
                var ny = puckY - (event.y - lastY) / r * SENSITIVITY
                val len = hypot(nx, ny)
                if (len > 1f) { nx /= len; ny /= len }
                puckX = nx
                puckY = ny
                lastX = event.x
                lastY = event.y
                invalidate()
                onChange?.invoke(puckX, puckY, false)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) onChange?.invoke(puckX, puckY, true)
                dragging = false
            }
        }
        return true
    }

    companion object {
        private const val SENSITIVITY = 0.6f
    }
}
