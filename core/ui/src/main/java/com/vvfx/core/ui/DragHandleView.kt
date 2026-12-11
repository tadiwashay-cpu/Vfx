package com.vvfx.core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * The grabber at the top of the smart panel. Reports vertical drags so the editor can resize the
 * panel, and taps so it can toggle between collapsed and open.
 */
class DragHandleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onHandleDrag(dy: Float)
        fun onHandleRelease(velocityY: Float)
        fun onHandleTap()
    }

    var listener: Listener? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.TEXT_DISABLED }
    private var lastY = 0f
    private var downY = 0f
    private var lastTime = 0L
    private var velocity = 0f
    private var dragging = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    init {
        contentDescription = "Resize panel"
    }

    override fun onDraw(canvas: Canvas) {
        val w = dp(36f)
        val h = dp(4f)
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawRoundRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, h / 2, h / 2, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.rawY
                lastY = event.rawY
                lastTime = event.eventTime
                velocity = 0f
                dragging = false
                paint.color = VvfxColors.ACCENT
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && kotlin.math.abs(event.rawY - downY) > touchSlop) dragging = true
                if (dragging) {
                    val dy = event.rawY - lastY
                    val dt = (event.eventTime - lastTime).coerceAtLeast(1)
                    velocity = dy / dt * 1000f
                    listener?.onHandleDrag(dy)
                }
                lastY = event.rawY
                lastTime = event.eventTime
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                paint.color = VvfxColors.TEXT_DISABLED
                invalidate()
                if (dragging) listener?.onHandleRelease(velocity) else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    listener?.onHandleTap()
                    performClick()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
