package com.vvfx.feature.effects.shape

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import com.vvfx.core.model.FillKind
import com.vvfx.core.model.LineCap
import com.vvfx.core.model.LineJoin
import com.vvfx.core.model.ShapeDraw
import com.vvfx.core.model.ShapeDrawItem
import kotlin.math.hypot

/**
 * Draws a shape layer's resolved contents with Android's canvas. Coordinates come in reference
 * pixels from the layer centre; [draw] maps them onto a canvas of any size.
 *
 * Not thread safe (it reuses paints): give each thread its own instance.
 */
class ShapeRaster {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()

    /**
     * Draws [shape] onto [canvas], which covers the layer frame ([width] x [height] pixels; its
     * short side is 1080 reference pixels).
     */
    fun draw(canvas: Canvas, shape: ShapeDraw, width: Int, height: Int) {
        val k = minOf(width, height) / 1080f
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(k, k)
        shape.items.forEach { drawItem(canvas, it) }
        canvas.restore()
    }

    private fun drawItem(canvas: Canvas, item: ShapeDrawItem) {
        path.reset()
        path.fillType = Path.FillType.WINDING
        item.polys.forEach { p ->
            val pts = p.points
            if (pts.size < 4) return@forEach
            path.moveTo(pts[0], pts[1])
            var i = 2
            while (i < pts.size) { path.lineTo(pts[i], pts[i + 1]); i += 2 }
            if (p.closed) path.close()
        }
        item.fill?.let { color ->
            fill.shader = null
            fill.color = color
            val g = item.gradient
            if (item.fillKind != FillKind.SOLID && g != null) {
                fill.color = 0xFFFFFFFF.toInt()
                fill.shader = when (item.fillKind) {
                    FillKind.RADIAL -> RadialGradient(g[0], g[1], hypot(g[2] - g[0], g[3] - g[1]).coerceAtLeast(0.5f), color, item.fillColor2, Shader.TileMode.CLAMP)
                    else -> LinearGradient(g[0], g[1], g[2], g[3], color, item.fillColor2, Shader.TileMode.CLAMP)
                }
            }
            canvas.drawPath(path, fill)
        }
        item.stroke?.let { color ->
            stroke.color = color
            stroke.strokeWidth = item.strokeWidth
            stroke.strokeCap = when (item.cap) {
                LineCap.BUTT -> Paint.Cap.BUTT
                LineCap.ROUND -> Paint.Cap.ROUND
                LineCap.SQUARE -> Paint.Cap.SQUARE
            }
            stroke.strokeJoin = when (item.join) {
                LineJoin.MITER -> Paint.Join.MITER
                LineJoin.ROUND -> Paint.Join.ROUND
                LineJoin.BEVEL -> Paint.Join.BEVEL
            }
            stroke.pathEffect = item.dashes?.let { DashPathEffect(it, item.dashOffset) }
            canvas.drawPath(path, stroke)
        }
    }
}
