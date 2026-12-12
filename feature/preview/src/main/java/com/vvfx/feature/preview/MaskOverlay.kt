package com.vvfx.feature.preview

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.vvfx.core.model.MaskPath
import com.vvfx.core.model.MaskVertex
import com.vvfx.core.model.Masks
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws a layer's mask paths over the preview and edits the selected one with the fingers:
 * drag a point to move it, drag a round point's handles to bend the curve, tap an edge to add a
 * point, long-press a point to remove it, double-tap a point to switch it between corner and
 * round, drag inside the shape to move all of it. With the pen, each tap adds a point (drag to pull
 * out round handles) and a tap on the first point closes the shape.
 *
 * Paths are in the layer's own frame (0..1, y down); [box] places that frame on the view
 * (centre x, centre y, width, height, clockwise rotation in degrees).
 */
internal class MaskOverlay(private val view: View) {

    interface Callbacks {
        fun onPathChanged(path: MaskPath, final: Boolean)
        fun onVertexInserted(segment: Int, t: Float)
        fun onVertexDeleted(index: Int)
        fun onTapOutside()
    }

    var callbacks: Callbacks? = null

    /** Where the layer's frame sits on the view; see the class comment. */
    var box: FloatArray = floatArrayOf(0f, 0f, 1f, 1f, 0f)

    /** The path being edited, as the model has it at the playhead. */
    var path: MaskPath = MaskPath(emptyList())
        private set

    /** The layer's other masks, drawn faintly. */
    var others: List<MaskPath> = emptyList()

    var pen: Boolean = false

    /** True from the first move of a drag until the finger lifts: [path] is the live shape. */
    var dragging = false
        private set

    private var editKey: String? = null
    private var selected = -1

    /** Shows [newPath] unless a drag is changing it; [key] tells masks apart so a new one starts unselected. */
    fun setPath(key: String, newPath: MaskPath) {
        if (key != editKey) {
            editKey = key
            selected = -1
            dragging = false
            mode = Mode.NONE
        }
        if (!dragging) path = newPath
        if (selected >= path.vertices.size) selected = -1
    }

    // region Drawing ----------------------------------------------------------------------------------

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = view.dp(1.5f)
        color = VvfxColors.KEYFRAME
    }
    private val otherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = view.dp(1f)
        color = VvfxColors.withAlpha(VvfxColors.KEYFRAME, 0.45f)
    }
    private val handleLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = view.dp(1f)
        color = VvfxColors.withAlpha(VvfxColors.TEXT_PRIMARY, 0.8f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.TEXT_PRIMARY }
    private val accentFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.KEYFRAME }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = view.dp(1f)
        color = VvfxColors.BG_PRIMARY
    }
    private val drawPath = Path()

    fun draw(c: Canvas) {
        others.forEach { p -> if (p.vertices.size >= 2) c.drawPath(toAndroidPath(p), otherPaint) }
        val p = path
        if (p.vertices.size >= 2) c.drawPath(toAndroidPath(p), linePaint)
        val half = view.dp(4f)
        p.vertices.forEachIndexed { i, v ->
            val (x, y) = toView(v.x, v.y)
            val showHandles = i == selected || (pen && i == p.vertices.lastIndex)
            if (showHandles && !v.isCorner) {
                val (ix, iy) = toView(v.x + v.inX, v.y + v.inY)
                val (ox, oy) = toView(v.x + v.outX, v.y + v.outY)
                c.drawLine(ix, iy, ox, oy, handleLine)
                c.drawCircle(ix, iy, view.dp(3.5f), fill)
                c.drawCircle(ox, oy, view.dp(3.5f), fill)
            }
            val r = if (i == selected) half * 1.4f else half
            val paint = if (i == selected) accentFill else fill
            if (pen && i == 0 && p.vertices.size >= 3) {
                // The point that closes the shape.
                c.drawCircle(x, y, r * 1.8f, linePaint)
            }
            c.drawRect(x - r, y - r, x + r, y + r, paint)
            c.drawRect(x - r, y - r, x + r, y + r, outline)
        }
    }

    private fun toAndroidPath(p: MaskPath): Path {
        drawPath.reset()
        val vs = p.vertices
        val (sx, sy) = toView(vs[0].x, vs[0].y)
        drawPath.moveTo(sx, sy)
        for (i in 0 until p.segmentCount) {
            val s = p.segment(i)
            val (x1, y1) = toView(s[2], s[3])
            val (x2, y2) = toView(s[4], s[5])
            val (x3, y3) = toView(s[6], s[7])
            drawPath.cubicTo(x1, y1, x2, y2, x3, y3)
        }
        if (p.closed) drawPath.close()
        return drawPath
    }

    // endregion

    // region Mapping ----------------------------------------------------------------------------------

    private fun toView(u: Float, v: Float): Pair<Float, Float> {
        val lx = (u - 0.5f) * box[2]
        val ly = (v - 0.5f) * box[3]
        val a = Math.toRadians(box[4].toDouble())
        val ca = cos(a).toFloat()
        val sa = sin(a).toFloat()
        return (box[0] + lx * ca - ly * sa) to (box[1] + lx * sa + ly * ca)
    }

    private fun toLayer(x: Float, y: Float): Pair<Float, Float> {
        val dx = x - box[0]
        val dy = y - box[1]
        val a = Math.toRadians(box[4].toDouble())
        val ca = cos(a).toFloat()
        val sa = sin(a).toFloat()
        val lx = dx * ca + dy * sa
        val ly = -dx * sa + dy * ca
        val w = if (box[2] != 0f) box[2] else 1f
        val h = if (box[3] != 0f) box[3] else 1f
        return (lx / w + 0.5f) to (ly / h + 0.5f)
    }

    // endregion

    // region Gestures ---------------------------------------------------------------------------------

    private enum class Mode { NONE, VERTEX, HANDLE_IN, HANDLE_OUT, MOVE, SEGMENT, PEN_POINT, PEN_CLOSE, EMPTY }

    private var mode = Mode.NONE
    private var downX = 0f
    private var downY = 0f
    private var startPath = path
    private var grabDx = 0f
    private var grabDy = 0f
    private var hitSegment = -1
    private var hitT = 0f
    private var moved = false
    /** Set when a long press already handled this touch. */
    private var consumed = false
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop

    private val vertexRadius get() = view.dp(22f)
    private val handleRadius get() = view.dp(18f)
    private val edgeRadius get() = view.dp(14f)

    fun onTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(e.x, e.y)
            MotionEvent.ACTION_POINTER_DOWN -> {
                // A second finger cancels the edit.
                if (dragging) callbacks?.onPathChanged(startPath, final = true)
                mode = Mode.NONE
                dragging = false
                path = startPath
                view.invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1) move(e.x, e.y)
            MotionEvent.ACTION_UP -> up()
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) callbacks?.onPathChanged(path, final = true)
                mode = Mode.NONE
                dragging = false
            }
        }
        return true
    }

    private fun down(x: Float, y: Float) {
        downX = x
        downY = y
        moved = false
        consumed = false
        startPath = path
        val p = path
        if (pen) {
            if (p.vertices.size >= 3 && near(p.vertices[0], x, y, vertexRadius)) {
                mode = Mode.PEN_CLOSE
                return
            }
            val (u, v) = toLayer(x, y)
            path = p.copy(vertices = p.vertices + MaskVertex(u, v))
            selected = path.vertices.lastIndex
            mode = Mode.PEN_POINT
            // The new point is only here until the finger lifts: keep it through redraws.
            dragging = true
            view.invalidate()
            return
        }
        // Handles of the selected round point first, then points, then edges, then inside.
        p.vertices.getOrNull(selected)?.takeIf { !it.isCorner }?.let { v ->
            val (ox, oy) = toView(v.x + v.outX, v.y + v.outY)
            val (ix, iy) = toView(v.x + v.inX, v.y + v.inY)
            when {
                hypot(x - ox, y - oy) <= handleRadius -> { mode = Mode.HANDLE_OUT; return }
                hypot(x - ix, y - iy) <= handleRadius -> { mode = Mode.HANDLE_IN; return }
                else -> Unit
            }
        }
        val vi = nearestVertex(x, y)
        if (vi >= 0) {
            selected = vi
            val (vx, vy) = toView(p.vertices[vi].x, p.vertices[vi].y)
            grabDx = x - vx
            grabDy = y - vy
            mode = Mode.VERTEX
            view.invalidate()
            return
        }
        val (seg, t) = nearestEdge(x, y)
        if (seg >= 0) {
            hitSegment = seg
            hitT = t
            mode = Mode.SEGMENT
            return
        }
        mode = if (inside(x, y)) Mode.MOVE else Mode.EMPTY
    }

    private fun move(x: Float, y: Float) {
        if (consumed) return
        if (!moved && hypot(x - downX, y - downY) < slop) return
        moved = true
        val p = startPath
        val next: MaskPath = when (mode) {
            Mode.VERTEX -> {
                val (u, v) = toLayer(x - grabDx, y - grabDy)
                val old = p.vertices[selected]
                p.withVertex(selected, old.copy(x = u, y = v))
            }
            Mode.HANDLE_OUT, Mode.HANDLE_IN -> {
                val old = p.vertices[selected]
                val (u, v) = toLayer(x, y)
                val hx = u - old.x
                val hy = v - old.y
                // The other handle stays opposite, keeping its own length.
                val otherLen = if (mode == Mode.HANDLE_OUT) hypot(old.inX, old.inY) else hypot(old.outX, old.outY)
                val len = hypot(hx, hy).coerceAtLeast(1e-6f)
                val ox = -hx / len * otherLen
                val oy = -hy / len * otherLen
                p.withVertex(
                    selected,
                    if (mode == Mode.HANDLE_OUT) old.copy(outX = hx, outY = hy, inX = ox, inY = oy)
                    else old.copy(inX = hx, inY = hy, outX = ox, outY = oy),
                )
            }
            Mode.MOVE -> {
                val (u0, v0) = toLayer(downX, downY)
                val (u1, v1) = toLayer(x, y)
                p.translated(u1 - u0, v1 - v0)
            }
            Mode.PEN_POINT -> {
                // Pull out round handles from the new point.
                val i = path.vertices.lastIndex
                val vtx = path.vertices[i]
                val (u, v) = toLayer(x, y)
                path.withVertex(i, vtx.copy(outX = u - vtx.x, outY = v - vtx.y, inX = vtx.x - u, inY = vtx.y - v))
            }
            else -> return
        }
        path = next
        dragging = true
        callbacks?.onPathChanged(next, final = false)
        view.invalidate()
    }

    private fun up() {
        if (consumed) {
            mode = Mode.NONE
            dragging = false
            return
        }
        when (mode) {
            Mode.PEN_CLOSE -> if (!moved) callbacks?.onPathChanged(path.copy(closed = true), final = true)
            Mode.PEN_POINT -> callbacks?.onPathChanged(path, final = true)
            Mode.SEGMENT -> if (!moved) {
                callbacks?.onVertexInserted(hitSegment, hitT)
                selected = hitSegment + 1
            }
            Mode.EMPTY -> if (!moved) {
                if (selected >= 0) selected = -1 else callbacks?.onTapOutside()
            }
            Mode.MOVE -> if (moved) callbacks?.onPathChanged(path, final = true) else selected = -1
            Mode.VERTEX, Mode.HANDLE_IN, Mode.HANDLE_OUT -> if (moved) callbacks?.onPathChanged(path, final = true)
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        dragging = false
        view.invalidate()
    }

    /** Long press on a point removes it. */
    fun onLongPress(x: Float, y: Float) {
        if (pen || moved) return
        val i = nearestVertex(x, y)
        if (i < 0) return
        consumed = true
        dragging = false
        path = startPath
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        selected = -1
        callbacks?.onVertexDeleted(i)
    }

    /** Double tap on a point switches it between corner and round. */
    fun onDoubleTap(x: Float, y: Float): Boolean {
        if (pen) return false
        val i = nearestVertex(x, y)
        if (i < 0) return false
        selected = i
        callbacks?.onPathChanged(Masks.toggleSmooth(path, i), final = true)
        return true
    }

    private fun near(v: MaskVertex, x: Float, y: Float, r: Float): Boolean {
        val (vx, vy) = toView(v.x, v.y)
        return hypot(x - vx, y - vy) <= r
    }

    private fun nearestVertex(x: Float, y: Float): Int {
        var best = -1
        var bestD = vertexRadius
        path.vertices.forEachIndexed { i, v ->
            val (vx, vy) = toView(v.x, v.y)
            val d = hypot(x - vx, y - vy)
            if (d <= bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    /** The edge under ([x], [y]) and where along it, or -1. */
    private fun nearestEdge(x: Float, y: Float): Pair<Int, Float> {
        var best = -1
        var bestT = 0f
        var bestD = edgeRadius
        val p = path
        for (i in 0 until p.segmentCount) {
            for (k in 1 until EDGE_STEPS) {
                val t = k / EDGE_STEPS.toFloat()
                val (u, v) = p.pointOn(i, t)
                val (px, py) = toView(u, v)
                val d = hypot(x - px, y - py)
                if (d < bestD) {
                    bestD = d
                    best = i
                    bestT = t
                }
            }
        }
        return best to bestT
    }

    private fun inside(x: Float, y: Float): Boolean {
        if (!path.canMask) return false
        val (u, v) = toLayer(x, y)
        val s = Masks.flatten(path)
        var inside = false
        for (i in 0 until s.size / 4) {
            val ax = s[i * 4]
            val ay = s[i * 4 + 1]
            val bx = s[i * 4 + 2]
            val by = s[i * 4 + 3]
            if ((ay > v) != (by > v) && u < (bx - ax) * (v - ay) / (by - ay) + ax) inside = !inside
        }
        return inside
    }

    // endregion

    private companion object {
        const val EDGE_STEPS = 24
    }
}
