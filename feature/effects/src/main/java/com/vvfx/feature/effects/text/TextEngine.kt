package com.vvfx.feature.effects.text

import android.graphics.BlurMaskFilter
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
import com.vvfx.core.model.TextAnimators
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
        if (draw.clip.animators.any { it.enabled }) {
            drawGlyphs(canvas, layout, draw, canvasW, canvasH, alpha)
            canvas.restore()
            return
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

    // region Per-character animators

    private var clusterText: String? = null
    private var clusterStarts = IntArray(0)
    private val blurFilters = HashMap<Int, BlurMaskFilter>()

    /** Where each user-perceived character starts, so emoji and accents stay whole. */
    private fun clusters(text: String): IntArray {
        if (text == clusterText) return clusterStarts
        val it = android.icu.text.BreakIterator.getCharacterInstance()
        it.setText(text)
        val out = ArrayList<Int>()
        var b = it.first()
        while (b != android.icu.text.BreakIterator.DONE && b < text.length) {
            out += b
            b = it.next()
        }
        clusterText = text
        clusterStarts = out.toIntArray()
        return clusterStarts
    }

    /**
     * Draws the laid-out text one character at a time, each moved, turned, scaled, faded,
     * spaced, blurred and tinted by the clip's animators. Characters turn and scale around the
     * middle of their baseline. The canvas is already in the text box's frame.
     */
    private fun drawGlyphs(canvas: Canvas, layout: StaticLayout, draw: TextDraw, canvasW: Int, canvasH: Int, alpha: Float) {
        val style = draw.clip.style
        val text = layout.text.toString()
        if (text.isEmpty()) return
        val starts = clusters(text)
        val lineOf = IntArray(starts.size) { layout.getLineForOffset(starts[it]) }
        val states = TextAnimators.evaluate(draw.clip.animators, text, starts, lineOf, draw.animatorUs)
        val k = kotlin.math.min(canvasW, canvasH) / 1080f
        // Tracking spreads each line out from its alignment point.
        val spread = FloatArray(layout.lineCount)
        for (i in starts.indices) spread[lineOf[i]] += states[i].tracking * k
        val strokeOn = style.strokeWidth > 0f
        if (strokeOn) {
            strokePaint.set(fillPaint)
            strokePaint.style = Paint.Style.STROKE
            strokePaint.strokeJoin = Paint.Join.ROUND
            strokePaint.strokeWidth = style.strokeWidth * fillPaint.textSize
            strokePaint.clearShadowLayer()
        }
        fillPaint.style = Paint.Style.FILL
        var line = -1
        var shift = 0f
        for (i in starts.indices) {
            val g = states[i]
            if (lineOf[i] != line) {
                line = lineOf[i]
                shift = when (style.align) {
                    TextAlign.LEFT -> 0f
                    TextAlign.CENTER -> -spread[line] / 2f
                    TextAlign.RIGHT -> -spread[line]
                }
            }
            val start = starts[i]
            val end = if (i + 1 < starts.size) starts[i + 1] else text.length
            val piece = text.substring(start, end)
            val x = layout.getPrimaryHorizontal(start) + shift
            shift += g.tracking * k
            val a = (alpha * g.opacity).coerceIn(0f, 1f)
            if (piece.isBlank() || a <= 0.002f || g.scale <= 0f) continue
            val w = fillPaint.measureText(piece)
            canvas.save()
            canvas.translate(x + w / 2f + g.dx * k, layout.getLineBaseline(line) + g.dy * k)
            if (g.rotationDeg != 0f) canvas.rotate(g.rotationDeg)
            if (g.scale != 1f) canvas.scale(g.scale, g.scale)
            val blur = (g.blur * k).toInt()
            val filter = if (blur >= 1) blurFilters.getOrPut(blur) { BlurMaskFilter(blur.toFloat(), BlurMaskFilter.Blur.NORMAL) } else null
            if (strokeOn) {
                strokePaint.color = style.strokeColor
                strokePaint.alpha = (Color.alpha(style.strokeColor) * a).toInt()
                strokePaint.maskFilter = filter
                canvas.drawText(piece, -w / 2f, 0f, strokePaint)
            }
            val color = if (g.colorMix > 0f) TextAnimators.mixColor(style.color, g.color, g.colorMix) else style.color
            fillPaint.color = color
            fillPaint.alpha = (Color.alpha(color) * a).toInt()
            fillPaint.maskFilter = filter
            if (style.shadow && filter == null) {
                fillPaint.setShadowLayer(fillPaint.textSize * 0.08f, 0f, fillPaint.textSize * 0.04f, Color.argb((150 * a).toInt(), 0, 0, 0))
            } else {
                fillPaint.clearShadowLayer()
            }
            canvas.drawText(piece, -w / 2f, 0f, fillPaint)
            canvas.restore()
        }
        fillPaint.maskFilter = null
        strokePaint.maskFilter = null
    }

    // endregion
}
