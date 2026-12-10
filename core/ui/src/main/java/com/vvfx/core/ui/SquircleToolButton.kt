package com.vvfx.core.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/** Superellipse ("squircle") outlines: flatter sides and smoother corners than a rounded rect. */
object Squircle {
    /** Writes a squircle filling [bounds] into [out]. Higher [exponent] gives squarer shapes. */
    fun path(bounds: RectF, out: Path, exponent: Double = 5.0, segments: Int = 72) {
        out.reset()
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val rx = bounds.width() / 2f
        val ry = bounds.height() / 2f
        val e = 2.0 / exponent
        for (i in 0 until segments) {
            val t = 2 * Math.PI * i / segments
            val c = cos(t)
            val s = sin(t)
            val x = cx + rx * (sign(c) * abs(c).pow(e)).toFloat()
            val y = cy + ry * (sign(s) * abs(s).pow(e)).toFloat()
            if (i == 0) out.moveTo(x, y) else out.lineTo(x, y)
        }
        out.close()
    }
}

/**
 * Bottom-bar tool: an icon in a squircle tile with a label underneath. [active] marks the tool
 * whose panel is open. Press feedback is a 0.96 scale, as everywhere else in VVFX.
 */
class SquircleToolButton(
    context: Context,
    iconRes: Int,
    val label: String,
    private val tint: Int = VvfxColors.TEXT_PRIMARY,
) : View(context) {

    var active: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val icon: Drawable = ContextCompat.getDrawable(context, iconRes)!!.mutate()
    private val tile = RectF()
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10.5f)
        textAlign = Paint.Align.CENTER
    }

    init {
        contentDescription = label
        isClickable = true
        isFocusable = true
        pressScale()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(dp(62), widthMeasureSpec), resolveSize(dp(74), heightMeasureSpec))
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val size = dp(48f)
        val left = (w - size) / 2f
        tile.set(left, dp(4f), left + size, dp(4f) + size)
        Squircle.path(tile, path)
    }

    override fun onDraw(canvas: Canvas) {
        val enabled = isEnabled
        fill.color = if (active) VvfxColors.withAlpha(VvfxColors.CYAN, 0.14f) else VvfxColors.BG_ELEVATED
        canvas.drawPath(path, fill)
        stroke.color = if (active) VvfxColors.CYAN else VvfxColors.BORDER
        canvas.drawPath(path, stroke)

        val iconSize = dp(24)
        val l = (tile.centerX() - iconSize / 2f).toInt()
        val t = (tile.centerY() - iconSize / 2f).toInt()
        icon.setBounds(l, t, l + iconSize, t + iconSize)
        icon.setTint(
            when {
                !enabled -> VvfxColors.TEXT_DISABLED
                active -> VvfxColors.CYAN
                else -> tint
            },
        )
        icon.draw(canvas)

        text.color = when {
            !enabled -> VvfxColors.TEXT_DISABLED
            active -> VvfxColors.TEXT_PRIMARY
            else -> VvfxColors.TEXT_SECONDARY
        }
        val shown = TextUtils.ellipsize(label, text, width - dp(4f), TextUtils.TruncateAt.END).toString()
        canvas.drawText(shown, width / 2f, tile.bottom + dp(15f), text)
    }
}
