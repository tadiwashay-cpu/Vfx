package com.vvfx.core.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat

/**
 * Segmented tab bar for the editor modes (Timeline, Node Graph, Color, Audio). Draws an animated
 * pill behind the selected tab; no ripples, no elevation.
 */
class ModeSwitcherView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class Item(val label: String, val iconRes: Int)

    var items: List<Item> = emptyList()
        set(value) {
            field = value
            icons = value.map { ContextCompat.getDrawable(context, it.iconRes)?.mutate() }
            requestLayout()
            invalidate()
        }

    var selectedIndex: Int = 0
        private set

    var onSelected: ((Int) -> Unit)? = null

    private var icons: List<Drawable?> = emptyList()
    private var pillPosition = 0f
    private var animator: ValueAnimator? = null

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.BG_ELEVATED }
    private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.BORDER
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(12f)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val rect = RectF()
    private val iconSize = dp(16)

    init {
        isClickable = true
        isFocusable = true
    }

    fun select(index: Int, animate: Boolean = true, notify: Boolean = false) {
        if (index !in items.indices) return
        selectedIndex = index
        animator?.cancel()
        if (animate && isLaidOut) {
            animator = ValueAnimator.ofFloat(pillPosition, index.toFloat()).apply {
                duration = 220
                interpolator = VvfxEase
                addUpdateListener { pillPosition = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            pillPosition = index.toFloat()
            invalidate()
        }
        if (notify) onSelected?.invoke(index)
    }

    override fun onDraw(canvas: Canvas) {
        if (items.isEmpty()) return
        val segW = width.toFloat() / items.size
        val inset = dp(3f)
        rect.set(pillPosition * segW + inset, inset, (pillPosition + 1) * segW - inset, height - inset)
        canvas.drawRoundRect(rect, dp(8f), dp(8f), pillPaint)
        canvas.drawRoundRect(rect, dp(8f), dp(8f), pillStroke)

        items.forEachIndexed { i, item ->
            val selected = i == selectedIndex
            val color = if (selected) VvfxColors.CYAN else VvfxColors.TEXT_SECONDARY
            textPaint.color = color
            val textW = textPaint.measureText(item.label)
            val gap = dp(6f)
            val total = iconSize + gap + textW
            val left = i * segW + (segW - total) / 2f
            val cy = height / 2f
            icons.getOrNull(i)?.let { d ->
                d.setTint(color)
                d.setBounds(left.toInt(), (cy - iconSize / 2).toInt(), (left + iconSize).toInt(), (cy + iconSize / 2).toInt())
                d.draw(canvas)
            }
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2
            canvas.drawText(item.label, left + iconSize + gap, baseline, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (items.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val index = (event.x / (width.toFloat() / items.size)).toInt().coerceIn(0, items.lastIndex)
                if (index != selectedIndex) {
                    select(index, animate = true, notify = true)
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = items.getOrNull(selectedIndex)?.label?.let { "Mode: $it" }
    }
}
