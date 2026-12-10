package com.vvfx.feature.effects.text

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.vvfx.core.model.FontStyle
import com.vvfx.core.model.TextAlign
import com.vvfx.core.model.TextDraw

/** Maps the project's font choices to system typefaces (no downloadable fonts required). */
object FontManager {
    private val cache = HashMap<FontStyle, Typeface>()

    fun typeface(font: FontStyle): Typeface = cache.getOrPut(font) {
        when (font) {
            FontStyle.SANS -> Typeface.create("sans-serif", Typeface.NORMAL)
            FontStyle.SANS_BOLD -> Typeface.create("sans-serif", Typeface.BOLD)
            FontStyle.DISPLAY -> Typeface.create("sans-serif-black", Typeface.NORMAL)
            FontStyle.CONDENSED -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
            FontStyle.SERIF -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
            FontStyle.MONO -> Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
    }
}

/**
 * Lays out and draws text clips. The same code renders the editor preview overlay and the GPU
 * overlay used in export, so titles look identical in both.
 *
 * Geometry is resolution independent: the font size is a fraction of the canvas height and the
 * position a fraction of the canvas size, with +y pointing down.
 *
 * Not thread safe (it reuses paints): give each thread its own instance.
 */
class TextEngine {

    /** Where a text clip sits on the canvas, for hit-testing and selection handles. */
    data class Placement(
        val centerX: Float,
        val centerY: Float,
        /** Unrotated box around the centre. */
        val width: Float,
        val height: Float,
        val rotationDeg: Float,
        val scale: Float,
    ) {
        fun contains(x: Float, y: Float): Boolean {
            val rad = Math.toRadians(-rotationDeg.toDouble())
            val dx = x - centerX
            val dy = y - centerY
            val lx = (dx * kotlin.math.cos(rad) - dy * kotlin.math.sin(rad)).toFloat()
            val ly = (dx * kotlin.math.sin(rad) + dy * kotlin.math.cos(rad)).toFloat()
            return kotlin.math.abs(lx) <= width * scale / 2 && kotlin.math.abs(ly) <= height * scale / 2
        }
    }

    private val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boxRect = RectF()

    private fun layout(draw: TextDraw, canvasW: Int, canvasH: Int, paint: TextPaint): StaticLayout {
        val style = draw.clip.style
        paint.typeface = FontManager.typeface(style.font)
        paint.textSize = (style.size * canvasH).coerceAtLeast(1f)
        paint.letterSpacing = style.letterSpacing
        val text = draw.clip.text.let { t -> if (draw.animation.visibleChars < t.length) t.substring(0, draw.animation.visibleChars) else t }
        val align = when (style.align) {
            TextAlign.LEFT -> Layout.Alignment.ALIGN_NORMAL
            TextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        }
        val maxWidth = (canvasW * 0.9f).toInt().coerceAtLeast(1)
        // Measure the full text so typewriter reveals do not re-centre each line.
        val fullWidth = draw.clip.text.lineSequence().maxOfOrNull { paint.measureText(it) } ?: 0f
        val width = kotlin.math.ceil(fullWidth).toInt().coerceIn(1, maxWidth)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(align)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()
    }

    fun placement(draw: TextDraw, canvasW: Int, canvasH: Int): Placement {
        val l = layout(draw, canvasW, canvasH, fillPaint)
        val pad = padding(draw, canvasH)
        return Placement(
            centerX = canvasW / 2f + draw.transform.x * canvasW,
            centerY = canvasH / 2f + (draw.transform.y + draw.animation.offsetY) * canvasH,
            width = l.width + pad * 2,
            height = l.height + pad * 2,
            rotationDeg = draw.transform.rotationDeg,
            scale = draw.transform.scale * draw.animation.scale,
        )
    }

    private fun padding(draw: TextDraw, canvasH: Int): Float = draw.clip.style.size * canvasH * 0.3f

    /** Draws [draw] onto [canvas], which covers the full output frame. */
    fun draw(canvas: Canvas, draw: TextDraw, canvasW: Int, canvasH: Int) {
        val alpha = (draw.transform.opacity * draw.animation.alpha).coerceIn(0f, 1f)
        if (alpha <= 0.001f || draw.clip.text.isEmpty()) return
        val style = draw.clip.style
        val layout = layout(draw, canvasW, canvasH, fillPaint)
        val p = placement(draw, canvasW, canvasH)
        val pad = padding(draw, canvasH)

        canvas.save()
        canvas.translate(p.centerX, p.centerY)
        canvas.rotate(p.rotationDeg)
        canvas.scale(p.scale, p.scale)
        canvas.translate(-layout.width / 2f, -layout.height / 2f)

        val a = (alpha * 255).toInt()
        if (Color.alpha(style.backgroundColor) > 0) {
            boxPaint.color = style.backgroundColor
            boxPaint.alpha = (Color.alpha(style.backgroundColor) * alpha).toInt()
            boxRect.set(-pad, -pad * 0.6f, layout.width + pad, layout.height + pad * 0.6f)
            canvas.drawRoundRect(boxRect, pad * 0.6f, pad * 0.6f, boxPaint)
        }
        if (style.strokeWidth > 0f) {
            strokePaint.set(fillPaint)
            strokePaint.style = Paint.Style.STROKE
            strokePaint.strokeJoin = Paint.Join.ROUND
            strokePaint.strokeWidth = style.strokeWidth * fillPaint.textSize
            strokePaint.color = style.strokeColor
            strokePaint.alpha = (Color.alpha(style.strokeColor) * alpha).toInt()
            strokePaint.clearShadowLayer()
            layoutWith(draw, canvasW, canvasH, strokePaint).draw(canvas)
        }
        fillPaint.style = Paint.Style.FILL
        fillPaint.color = style.color
        fillPaint.alpha = (Color.alpha(style.color) * alpha).toInt().coerceAtMost(a)
        if (style.shadow) {
            fillPaint.setShadowLayer(fillPaint.textSize * 0.08f, 0f, fillPaint.textSize * 0.04f, Color.argb((150 * alpha).toInt(), 0, 0, 0))
        } else {
            fillPaint.clearShadowLayer()
        }
        layout.draw(canvas)
        canvas.restore()
    }

    private fun layoutWith(draw: TextDraw, w: Int, h: Int, paint: TextPaint): StaticLayout = layout(draw, w, h, paint)
}
