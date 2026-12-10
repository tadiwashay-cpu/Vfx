package com.vvfx.feature.effects.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.vvfx.core.model.EffectNode
import com.vvfx.core.model.NodeGraph
import com.vvfx.core.model.NodeType
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Canvas-drawn node editor on an infinite, pannable and zoomable plane.
 *
 * - Drag empty space to pan, pinch to zoom.
 * - Tap a node to select it, drag it to move it, long-press for its menu.
 * - Drag from an output port to an input port to connect; drag from a connected input port to
 *   pick the wire up and re-route it (dropping it on empty space disconnects).
 */
class NodeGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onNodeSelected(nodeId: String?)
        fun onNodeMoved(nodeId: String, x: Float, y: Float)
        fun onConnect(fromId: String, toId: String)
        fun onDisconnectInput(nodeId: String)
        fun onNodeLongPress(nodeId: String)
    }

    var listener: Listener? = null

    private var graph = NodeGraph()
    private var selectedId: String? = null
    private var activeIds: Set<String> = emptySet()
    private var fitted = false

    private val density = resources.displayMetrics.density
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    // Interaction state.
    private enum class Mode { NONE, PAN, MOVE_NODE, CONNECT }
    private var mode = Mode.NONE
    private var dragNodeId: String? = null
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var nodeOverride: Pair<Float, Float>? = null
    private var connectFromId: String? = null
    private var detachedTargetId: String? = null
    private var fingerX = 0f
    private var fingerY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.BORDER }
    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val wirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val previewWirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = VvfxColors.CYAN
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10.5f)
        typeface = Typeface.MONOSPACE
        color = VvfxColors.TEXT_SECONDARY
    }
    private val portPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val newZoom = (zoom * d.scaleFactor).coerceIn(0.4f, 2.5f)
            val f = newZoom / zoom
            panX = d.focusX - (d.focusX - panX) * f
            panY = d.focusY - (d.focusY - panY) * f
            zoom = newZoom
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val hit = nodeAt(e.x, e.y)
            selectedId = hit?.id
            listener?.onNodeSelected(hit?.id)
            invalidate()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (mode == Mode.CONNECT || moved) return
            nodeAt(e.x, e.y)?.let {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                mode = Mode.NONE
                listener?.onNodeLongPress(it.id)
            }
        }
    })

    init {
        contentDescription = "Node graph"
    }

    fun setGraph(graph: NodeGraph, selectedId: String?) {
        this.graph = graph
        this.selectedId = selectedId
        activeIds = graph.activePath()?.map { it.id }?.toSet() ?: emptySet()
        if (!fitted && width > 0) fitToContent()
        invalidate()
    }

    /** Centres and scales the view so every node is visible. */
    fun fitToContent() {
        if (graph.nodes.isEmpty() || width == 0) return
        val minX = graph.nodes.minOf { it.x }
        val maxX = graph.nodes.maxOf { it.x } + NODE_W
        val minY = graph.nodes.minOf { it.y }
        val maxY = graph.nodes.maxOf { it.y } + NODE_H
        val pad = dp(24f)
        val zx = (width - 2 * pad) / ((maxX - minX) * density)
        val zy = (height - 2 * pad) / ((maxY - minY) * density)
        zoom = minOf(zx, zy, 1.2f).coerceIn(0.4f, 2.5f)
        panX = (width - (maxX - minX) * density * zoom) / 2f - minX * density * zoom
        panY = (height - (maxY - minY) * density * zoom) / 2f - minY * density * zoom
        fitted = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!fitted) fitToContent()
    }

    // region Coordinates ---------------------------------------------------------------------------

    private fun sx(gx: Float) = gx * density * zoom + panX
    private fun sy(gy: Float) = gy * density * zoom + panY
    private fun gx(sx: Float) = (sx - panX) / (density * zoom)
    private fun gy(sy: Float) = (sy - panY) / (density * zoom)

    private fun posOf(n: EffectNode): Pair<Float, Float> =
        if (n.id == dragNodeId && nodeOverride != null) nodeOverride!! else n.x to n.y

    private fun nodeRect(n: EffectNode, out: RectF) {
        val (x, y) = posOf(n)
        out.set(sx(x), sy(y), sx(x + NODE_W), sy(y + NODE_H))
    }

    private fun inPort(n: EffectNode): Pair<Float, Float> {
        val (x, y) = posOf(n)
        return sx(x) to sy(y + NODE_H / 2)
    }

    private fun outPort(n: EffectNode): Pair<Float, Float> {
        val (x, y) = posOf(n)
        return sx(x + NODE_W) to sy(y + NODE_H / 2)
    }

    private fun nodeAt(x: Float, y: Float): EffectNode? = graph.nodes.lastOrNull { n ->
        nodeRect(n, rect); rect.contains(x, y)
    }

    private fun portHit(x: Float, y: Float, output: Boolean): EffectNode? {
        val r = dp(20f)
        return graph.nodes.lastOrNull { n ->
            val has = if (output) n.type.hasOutput else n.type.hasInput
            if (!has) return@lastOrNull false
            val (px, py) = if (output) outPort(n) else inPort(n)
            hypot(x - px, y - py) <= r
        }
    }

    // endregion

    // region Drawing ---------------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        drawGrid(canvas)
        graph.connections.forEach { c ->
            val from = graph.node(c.fromNodeId) ?: return@forEach
            val to = graph.node(c.toNodeId) ?: return@forEach
            if (c.toNodeId == detachedTargetId) return@forEach
            val active = from.id in activeIds && to.id in activeIds
            wirePaint.color = if (active) VvfxColors.CYAN else VvfxColors.TEXT_DISABLED
            wirePaint.strokeWidth = dp(if (active) 2.5f else 1.75f)
            val (x1, y1) = outPort(from)
            val (x2, y2) = inPort(to)
            drawWire(canvas, x1, y1, x2, y2, wirePaint)
        }
        if (mode == Mode.CONNECT) {
            graph.node(connectFromId ?: "")?.let { from ->
                val (x1, y1) = outPort(from)
                drawWire(canvas, x1, y1, fingerX, fingerY, previewWirePaint)
            }
        }
        graph.nodes.forEach { drawNode(canvas, it) }
    }

    private fun drawGrid(canvas: Canvas) {
        val step = dp(24f) * zoom
        if (step < dp(8f)) return
        val r = dp(1f)
        var x = panX % step
        while (x < width) {
            var y = panY % step
            while (y < height) {
                canvas.drawCircle(x, y, r, gridPaint)
                y += step
            }
            x += step
        }
    }

    private fun drawWire(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {
        val dx = max(dp(40f), abs(x2 - x1) / 2f)
        path.reset()
        path.moveTo(x1, y1)
        path.cubicTo(x1 + dx, y1, x2 - dx, y2, x2, y2)
        canvas.drawPath(path, paint)
    }

    private fun drawNode(canvas: Canvas, n: EffectNode) {
        nodeRect(n, rect)
        val active = n.id in activeIds
        val alpha = if (active || !n.type.isEffect) 255 else 110
        val radius = dp(10f) * zoom
        nodePaint.color = VvfxColors.BG_ELEVATED
        nodePaint.alpha = 255
        canvas.drawRoundRect(rect, radius, radius, nodePaint)
        strokePaint.color = when {
            n.id == selectedId -> VvfxColors.CYAN
            else -> VvfxColors.BORDER
        }
        strokePaint.strokeWidth = dp(if (n.id == selectedId) 2f else 1f)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        // Category dot.
        val dotColor = when {
            !n.type.isEffect -> VvfxColors.CYAN_DIM
            !n.enabled -> VvfxColors.TEXT_DISABLED
            else -> VvfxColors.AMBER
        }
        nodePaint.color = dotColor
        nodePaint.alpha = alpha
        val pad = dp(12f) * zoom
        canvas.drawCircle(rect.left + pad, rect.top + rect.height() * 0.36f, dp(3.5f) * zoom, nodePaint)

        titlePaint.textSize = context.sp(13f) * zoom
        titlePaint.color = if (n.enabled) VvfxColors.TEXT_PRIMARY else VvfxColors.TEXT_DISABLED
        titlePaint.alpha = alpha
        titlePaint.isStrikeThruText = !n.enabled
        canvas.drawText(n.type.label, rect.left + pad * 1.9f, rect.top + rect.height() * 0.36f + titlePaint.textSize * 0.35f, titlePaint)

        subPaint.textSize = context.sp(10.5f) * zoom
        subPaint.alpha = alpha
        canvas.drawText(subtitle(n), rect.left + pad * 1.9f, rect.top + rect.height() * 0.76f, subPaint)

        val pr = dp(6f) * zoom
        if (n.type.hasInput) {
            val (px, py) = inPort(n)
            drawPort(canvas, px, py, pr, graph.incoming(n.id) != null && n.id != detachedTargetId)
        }
        if (n.type.hasOutput) {
            val (px, py) = outPort(n)
            drawPort(canvas, px, py, pr, graph.outgoing(n.id) != null)
        }
    }

    private fun drawPort(canvas: Canvas, x: Float, y: Float, r: Float, connected: Boolean) {
        portPaint.style = Paint.Style.FILL
        portPaint.color = if (connected) VvfxColors.CYAN else VvfxColors.BG_PRIMARY
        canvas.drawCircle(x, y, r, portPaint)
        portPaint.style = Paint.Style.STROKE
        portPaint.strokeWidth = dp(1.5f)
        portPaint.color = if (connected) VvfxColors.CYAN else VvfxColors.TEXT_SECONDARY
        canvas.drawCircle(x, y, r, portPaint)
    }

    private fun subtitle(n: EffectNode): String = when (n.type) {
        NodeType.SOURCE -> "clip input"
        NodeType.OUTPUT -> "to timeline"
        NodeType.MIRROR -> NodeType.mirrorModes.getOrElse(n.param("mode").toInt()) { "" }
        else -> n.type.params.firstOrNull()?.let { "${it.label} ${"%.2f".format(n.param(it.key)).trimEnd('0').trimEnd('.')}" } ?: ""
    }

    // endregion

    // region Touch ---------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) {
            cancelInteraction()
            return true
        }
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x; downY = event.y
                lastX = event.x; lastY = event.y
                fingerX = event.x; fingerY = event.y
                moved = false
                val outHit = portHit(event.x, event.y, output = true)
                val inHit = portHit(event.x, event.y, output = false)
                when {
                    outHit != null -> {
                        mode = Mode.CONNECT
                        connectFromId = outHit.id
                    }
                    inHit != null && graph.incoming(inHit.id) != null -> {
                        mode = Mode.CONNECT
                        connectFromId = graph.incoming(inHit.id)!!.fromNodeId
                        detachedTargetId = inHit.id
                    }
                    nodeAt(event.x, event.y) != null -> {
                        val n = nodeAt(event.x, event.y)!!
                        mode = Mode.MOVE_NODE
                        dragNodeId = n.id
                        dragOffsetX = gx(event.x) - n.x
                        dragOffsetY = gy(event.y) - n.y
                    }
                    else -> mode = Mode.PAN
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && hypot(event.x - downX, event.y - downY) > touchSlop) moved = true
                fingerX = event.x; fingerY = event.y
                when (mode) {
                    Mode.PAN -> {
                        panX += event.x - lastX
                        panY += event.y - lastY
                    }
                    Mode.MOVE_NODE -> if (moved) nodeOverride = (gx(event.x) - dragOffsetX) to (gy(event.y) - dragOffsetY)
                    else -> Unit
                }
                lastX = event.x; lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                when (mode) {
                    Mode.MOVE_NODE -> {
                        val id = dragNodeId
                        val pos = nodeOverride
                        if (id != null && pos != null && moved) listener?.onNodeMoved(id, pos.first, pos.second)
                    }
                    Mode.CONNECT -> if (moved) {
                        val from = connectFromId
                        val target = portHit(event.x, event.y, output = false) ?: nodeAt(event.x, event.y)?.takeIf { it.type.hasInput }
                        when {
                            from != null && target != null && target.id != from -> listener?.onConnect(from, target.id)
                            detachedTargetId != null -> listener?.onDisconnectInput(detachedTargetId!!)
                        }
                    }
                    else -> Unit
                }
                resetInteraction()
            }
            MotionEvent.ACTION_CANCEL -> cancelInteraction()
        }
        return true
    }

    private fun cancelInteraction() {
        resetInteraction()
        invalidate()
    }

    private fun resetInteraction() {
        mode = Mode.NONE
        dragNodeId = null
        // Keep the override until the new graph arrives so the node does not jump back for a frame.
        connectFromId = null
        detachedTargetId = null
        post { nodeOverride = null; invalidate() }
    }

    // endregion

    companion object {
        const val NODE_W = 140f
        const val NODE_H = 52f
    }
}
