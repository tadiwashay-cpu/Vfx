package com.vvfx.feature.timeline

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp

/**
 * Overlay drawn above [TimelineView]: the fixed centre playhead line with its cap. Kept separate
 * so the timeline can redraw clips without repainting the playhead and vice versa. It never
 * consumes touches.
 */
class PlayheadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var playheadX: Float = -1f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = VvfxColors.PLAYHEAD
        strokeWidth = dp(2f)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = VvfxColors.withAlpha(VvfxColors.PLAYHEAD, 0.18f)
        strokeWidth = dp(6f)
    }
    private val capPath = Path()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val x = if (playheadX >= 0) playheadX else width / 2f
        canvas.drawLine(x, 0f, x, height.toFloat(), glowPaint)
        canvas.drawLine(x, 0f, x, height.toFloat(), linePaint)
        val w = dp(6f)
        capPath.reset()
        capPath.moveTo(x - w, 0f)
        capPath.lineTo(x + w, 0f)
        capPath.lineTo(x + w, dp(8f))
        capPath.lineTo(x, dp(14f))
        capPath.lineTo(x - w, dp(8f))
        capPath.close()
        canvas.drawPath(capPath, linePaint)
    }
}
