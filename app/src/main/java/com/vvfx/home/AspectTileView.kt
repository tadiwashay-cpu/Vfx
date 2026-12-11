package com.vvfx.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp

/** A frame outline drawn at a canvas aspect ratio, with its label underneath. */
class AspectTileView(context: Context, private val ratioW: Int, private val ratioH: Int, private val label: String) : View(context) {

    private val frame = RectF()
    private val box = RectF()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(12f)
        textAlign = Paint.Align.CENTER
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Aspect ratio $label"
    }

    override fun setSelected(selected: Boolean) {
        super.setSelected(selected)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(getDefaultSize(dp(56), widthMeasureSpec), resolveSize(dp(84), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val labelSpace = dp(22f)
        box.set(dp(4f), dp(4f), width - dp(4f), height - labelSpace)
        fill.color = if (isSelected) VvfxColors.withAlpha(VvfxColors.ACCENT, 0.08f) else VvfxColors.BG_ELEVATED
        val radius = dp(8f)
        canvas.drawRoundRect(box, radius, radius, fill)
        stroke.color = if (isSelected) VvfxColors.ACCENT else VvfxColors.BORDER
        canvas.drawRoundRect(box, radius, radius, stroke)

        // Frame preview fitted into the inner box.
        val pad = dp(10f)
        val availW = box.width() - pad * 2
        val availH = box.height() - pad * 2
        val aspect = ratioW.toFloat() / ratioH
        val w: Float
        val h: Float
        if (availW / availH > aspect) {
            h = availH
            w = h * aspect
        } else {
            w = availW
            h = w / aspect
        }
        frame.set(box.centerX() - w / 2, box.centerY() - h / 2, box.centerX() + w / 2, box.centerY() + h / 2)
        stroke.color = if (isSelected) VvfxColors.ACCENT else VvfxColors.TEXT_SECONDARY
        canvas.drawRoundRect(frame, dp(2f), dp(2f), stroke)

        text.color = if (isSelected) VvfxColors.TEXT_PRIMARY else VvfxColors.TEXT_SECONDARY
        canvas.drawText(label, width / 2f, height - dp(6f), text)
    }
}
