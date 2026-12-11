package com.vvfx.core.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import androidx.core.content.ContextCompat

/**
 * Bottom-bar tool: an icon over a label, no tile. [active] marks the tool whose panel is open or
 * whose mode is on: a filled pill behind the icon (shape, not just colour) and white text, the
 * way Android's navigation bar marks the current destination.
 *
 * The label is in sp and the button grows with it, so it follows the phone's text size.
 * [tint] colours the icon only where colour carries meaning: amber for Keyframe, red for Delete.
 */
class ToolButton(
    context: Context,
    iconRes: Int,
    val label: String,
    private val tint: Int = VvfxColors.ICON,
) : View(context) {

    var active: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                isSelected = value
                invalidate()
            }
        }

    private val icon: Drawable = ContextCompat.getDrawable(context, iconRes)!!.mutate()
    private val pill = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(12f)
        textAlign = Paint.Align.CENTER
    }

    init {
        contentDescription = label
        isClickable = true
        isFocusable = true
        pressScale()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(dp(WIDTH_DP), widthMeasureSpec), resolveSize(naturalHeight(context), heightMeasureSpec))
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val pw = dp(48f)
        val top = dp(TOP_DP.toFloat())
        pill.set((w - pw) / 2f, top, (w + pw) / 2f, top + dp(PILL_H_DP.toFloat()))
    }

    override fun onDraw(canvas: Canvas) {
        val enabled = isEnabled
        if (active) {
            fill.color = VvfxColors.BG_PRESSED
            canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, fill)
        }
        val iconSize = dp(24)
        val l = (pill.centerX() - iconSize / 2f).toInt()
        val t = (pill.centerY() - iconSize / 2f).toInt()
        icon.setBounds(l, t, l + iconSize, t + iconSize)
        icon.setTint(
            when {
                !enabled -> VvfxColors.TEXT_DISABLED
                active && tint == VvfxColors.ICON -> VvfxColors.ACCENT
                else -> tint
            },
        )
        icon.draw(canvas)

        text.color = when {
            !enabled -> VvfxColors.TEXT_DISABLED
            active -> VvfxColors.ACCENT
            else -> VvfxColors.TEXT_SECONDARY
        }
        text.isFakeBoldText = active
        val shown = TextUtils.ellipsize(label, text, width - dp(4f), TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, width / 2f, pill.bottom + dp(4f) - text.ascent(), text)
    }

    companion object {
        private const val WIDTH_DP = 60
        private const val TOP_DP = 8
        private const val PILL_H_DP = 32

        /** Height the button needs at the phone's current text size. */
        fun naturalHeight(context: Context): Int {
            val p = TextPaint().apply { textSize = context.sp(12f) }
            val fm = p.fontMetrics
            return context.dp(TOP_DP + PILL_H_DP + 4 + 8) + (fm.descent - fm.ascent).toInt()
        }
    }
}
