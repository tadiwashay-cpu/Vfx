package com.vvfx.feature.editor.panels

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.vvfx.core.model.ColorScopes
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.feature.effects.ScopeFrame
import com.vvfx.feature.effects.ScopeTap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.exp
import kotlin.math.min

/**
 * Colour scopes of the preview frame: luma waveform, RGB parade, vectorscope or histogram. Feed it
 * frames with [show]; it keeps the last one so switching [mode] redraws at once.
 */
class ScopeView(context: Context) : View(context) {

    enum class Mode(val label: String) { WAVEFORM("Waveform"), PARADE("Parade"), VECTORSCOPE("Vectorscope"), HISTOGRAM("Histogram") }

    var mode: Mode = Mode.WAVEFORM
        set(value) {
            if (field == value) return
            field = value
            rebuild()
        }

    private var frame: ScopeFrame? = null
    private var trace: Bitmap? = null
    private val box = RectF()
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.BG_SURFACE }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat()
        color = VvfxColors.BORDER
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat() * 0.75f
        color = 0x33FFFFFF
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = VvfxColors.TEXT_SECONDARY
        textSize = dp(9).toFloat()
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val traceFilter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val target = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1).toFloat()
    }

    init {
        contentDescription = "Colour scope"
    }

    /** Called when the scope starts listening, so the owner can redraw a paused frame for it. */
    var onStartListening: (() -> Unit)? = null

    /** Whether the scope wants frames. It only listens while it is also attached and on screen. */
    var live: Boolean = false
        set(value) {
            field = value
            updateListening()
        }

    private var attached = false
    private var onScreen = false

    // At most one frame waits for the main thread; a newer one replaces it.
    private val pending = AtomicReference<ScopeFrame?>(null)
    private val tap: (ScopeFrame) -> Unit = { f ->
        if (pending.getAndSet(f) == null) post { pending.getAndSet(null)?.let(::show) }
    }

    fun show(f: ScopeFrame) {
        frame = f
        rebuild()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        updateListening()
    }

    override fun onDetachedFromWindow() {
        attached = false
        updateListening()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        onScreen = isVisible
        updateListening()
    }

    private fun updateListening() {
        val want = live && attached && onScreen
        val listening = ScopeTap.listener === tap
        if (want && !listening) {
            ScopeTap.listener = tap
            onStartListening?.invoke()
        } else if (!want && listening) {
            ScopeTap.listener = null
        }
    }

    private fun rebuild() {
        val f = frame ?: return
        trace = when (mode) {
            Mode.WAVEFORM -> waveform(f, listOf(ColorScopes.LUMA to TRACE))
            Mode.PARADE -> waveform(f, listOf(0 to 0xFF6464, 1 to 0x6CFF84, 2 to 0x6EA8FF))
            Mode.VECTORSCOPE -> vectorscope(f)
            Mode.HISTOGRAM -> histogram(f)
        }
        invalidate()
    }

    // region Traces ------------------------------------------------------------------------------------

    /** One waveform per (channel, rgb colour), side by side. */
    private fun waveform(f: ScopeFrame, channels: List<Pair<Int, Int>>): Bitmap {
        val levels = ColorScopes.LEVELS
        val w = f.width * channels.size
        val px = IntArray(w * levels)
        // A column sitting at one level is fully lit; spread out it fades.
        val k = 12.0 / f.height
        channels.forEachIndexed { i, (channel, rgb) ->
            val counts = ColorScopes.waveform(f.rgba, f.width, f.height, channel)
            for (x in 0 until f.width) for (lv in 0 until levels) {
                val c = counts[x * levels + lv]
                if (c == 0) continue
                val a = ((1.0 - exp(-c * k)) * 255).toInt().coerceIn(40, 255)
                px[(levels - 1 - lv) * w + i * f.width + x] = (a shl 24) or rgb
            }
        }
        return Bitmap.createBitmap(px, w, levels, Bitmap.Config.ARGB_8888)
    }

    private fun vectorscope(f: ScopeFrame): Bitmap {
        val size = VECTOR_SIZE
        val counts = ColorScopes.vectorscope(f.rgba, f.width, f.height, size)
        val px = IntArray(size * size)
        for (i in counts.indices) {
            val c = counts[i]
            if (c == 0) continue
            val a = ((1.0 - exp(-c * 0.6)) * 255).toInt().coerceIn(60, 255)
            px[i] = (a shl 24) or TRACE
        }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun histogram(f: ScopeFrame): Bitmap {
        val bins = HISTOGRAM_BINS
        val rows = HISTOGRAM_ROWS
        val hist = ColorScopes.histogram(f.rgba, f.width, f.height, bins)
        // Scale to the tallest bin away from the clipped ends, so a black border doesn't flatten the rest.
        val top = (0..2).maxOf { c -> (1 until bins - 1).maxOf { hist[c][it] } }.coerceAtLeast(1)
        val px = IntArray(bins * rows)
        val colours = intArrayOf(0xFF5050, 0x50FF6C, 0x5A96FF)
        for (x in 0 until bins) {
            val heights = IntArray(3) { c -> (hist[c][x].toFloat() / top * rows).toInt().coerceAtMost(rows) }
            for (y in 0 until rows) {
                val fromBottom = rows - 1 - y
                var r = 0
                var g = 0
                var b = 0
                var any = false
                for (c in 0..2) if (fromBottom < heights[c]) {
                    any = true
                    r += colours[c] shr 16 and 0xFF
                    g += colours[c] shr 8 and 0xFF
                    b += colours[c] and 0xFF
                }
                if (any) px[y * bins + x] = (0xB0 shl 24) or (r.coerceAtMost(255) shl 16) or (g.coerceAtMost(255) shl 8) or b.coerceAtMost(255)
            }
        }
        return Bitmap.createBitmap(px, bins, rows, Bitmap.Config.ARGB_8888)
    }

    // endregion

    override fun onDraw(canvas: Canvas) {
        val r = dp(8).toFloat()
        val inset = dp(1).toFloat()
        box.set(inset, inset, width - inset, height - inset)
        canvas.drawRoundRect(box, r, r, bg)
        val pad = dp(8).toFloat()
        val area = RectF(pad + dp(18), pad, width - pad, height - pad)
        when (mode) {
            Mode.WAVEFORM, Mode.PARADE -> drawLevels(canvas, area)
            Mode.HISTOGRAM -> drawHistogramGrid(canvas, area)
            Mode.VECTORSCOPE -> {
                val s = min(area.width(), area.height())
                area.set(width / 2f - s / 2f, height / 2f - s / 2f, width / 2f + s / 2f, height / 2f + s / 2f)
                drawVectorGrid(canvas, area)
            }
        }
        trace?.let { canvas.drawBitmap(it, null, area, traceFilter) }
        if (mode == Mode.VECTORSCOPE) drawTargets(canvas, area)
        if (frame == null) {
            val msg = "Waiting for a frame"
            canvas.drawText(msg, width / 2f - label.measureText(msg) / 2f, height / 2f, label)
        }
        canvas.drawRoundRect(box, r, r, border)
    }

    private fun drawLevels(canvas: Canvas, area: RectF) {
        for (pct in listOf(0, 25, 50, 75, 100)) {
            val y = area.bottom - area.height() * pct / 100f
            canvas.drawLine(area.left, y, area.right, y, grid)
            canvas.drawText(pct.toString(), dp(6).toFloat(), y + label.textSize / 3f, label)
        }
        if (mode == Mode.PARADE) {
            for (i in 1..2) {
                val x = area.left + area.width() * i / 3f
                canvas.drawLine(x, area.top, x, area.bottom, grid)
            }
        }
    }

    private fun drawHistogramGrid(canvas: Canvas, area: RectF) {
        for (i in 0..4) {
            val x = area.left + area.width() * i / 4f
            canvas.drawLine(x, area.top, x, area.bottom, grid)
        }
        canvas.drawLine(area.left, area.bottom, area.right, area.bottom, grid)
    }

    private fun drawVectorGrid(canvas: Canvas, area: RectF) {
        val cx = area.centerX()
        val cy = area.centerY()
        canvas.drawCircle(cx, cy, area.width() / 2f, grid)
        canvas.drawLine(area.left, cy, area.right, cy, grid)
        canvas.drawLine(cx, area.top, cx, area.bottom, grid)
        // Skin tone line: from the centre through a typical skin colour.
        val (sx, sy) = ColorScopes.vectorPoint(0.87f, 0.67f, 0.55f, VECTOR_SIZE)
        val dx = sx - (VECTOR_SIZE - 1) / 2f
        val dy = sy - (VECTOR_SIZE - 1) / 2f
        val len = kotlin.math.hypot(dx, dy).coerceAtLeast(0.001f)
        canvas.drawLine(cx, cy, cx + dx / len * area.width() / 2f, cy + dy / len * area.height() / 2f, grid)
    }

    /** 75% colour bar targets: red, magenta, blue, cyan, green, yellow. */
    private fun drawTargets(canvas: Canvas, area: RectF) {
        val scale = area.width() / (VECTOR_SIZE - 1)
        val half = dp(4).toFloat()
        TARGETS.forEach { (rgb, colour) ->
            val (x, y) = ColorScopes.vectorPoint(rgb[0] * 0.75f, rgb[1] * 0.75f, rgb[2] * 0.75f, VECTOR_SIZE)
            target.color = colour
            val px = area.left + x * scale
            val py = area.top + y * scale
            canvas.drawRect(px - half, py - half, px + half, py + half, target)
        }
    }

    private companion object {
        /** Luma and vectorscope traces: the theme's near-white. */
        const val TRACE = 0xE8E8E4
        const val VECTOR_SIZE = 128
        const val HISTOGRAM_BINS = 128
        const val HISTOGRAM_ROWS = 96
        val TARGETS = listOf(
            floatArrayOf(1f, 0f, 0f) to 0xCCFF5050.toInt(),
            floatArrayOf(1f, 0f, 1f) to 0xCCFF50FF.toInt(),
            floatArrayOf(0f, 0f, 1f) to 0xCC5A96FF.toInt(),
            floatArrayOf(0f, 1f, 1f) to 0xCC50FFFF.toInt(),
            floatArrayOf(0f, 1f, 0f) to 0xCC50FF6C.toInt(),
            floatArrayOf(1f, 1f, 0f) to 0xCCFFFF50.toInt(),
        )
    }
}
