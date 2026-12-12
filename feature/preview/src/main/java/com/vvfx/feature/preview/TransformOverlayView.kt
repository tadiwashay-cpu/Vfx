package com.vvfx.feature.preview

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.vvfx.core.model.Clip
import com.vvfx.core.model.FrameRecipes
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.MaskPath
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.ShapeKind
import com.vvfx.core.model.Shapes
import com.vvfx.core.model.masksOrNull
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Parenting
import com.vvfx.core.model.Project
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TransformProperty
import com.vvfx.core.model.TransformValues
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp
import com.vvfx.feature.effects.text.TextEngine
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Draws the selection box of the selected visual clip over the preview and, in transform mode,
 * turns gestures into transform edits: one finger moves, two fingers scale and rotate. Position
 * snaps to the canvas centre lines and rotation to right angles, with haptic ticks. With transform
 * mode off, touches only select (so the picture never slides by accident) and the box is drawn
 * without handles.
 *
 * Values are in canvas (world) space, so a clip parented to a null is shown and dragged where it
 * actually appears; the editor converts them back into the clip's own space. Nulls draw as a
 * crosshair, and a selected child shows a dashed link to its parent.
 *
 * While a mask is being edited ([MaskEditing]) the preview shows its path instead and touches
 * edit it (see [MaskOverlay]); transform gestures and selection taps are off.
 *
 * The view's bounds must be the displayed canvas (the preview surface).
 */
class TransformOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onTransformChanged(clipId: String, values: TransformValues, final: Boolean)
        fun onTapClip(clipId: String?)
        fun onDoubleTapClip(clipId: String)
        fun onMaskPathChanged(clipId: String, maskId: String, path: MaskPath, final: Boolean) {}
        fun onMaskVertexInserted(clipId: String, maskId: String, segment: Int, t: Float) {}
        fun onMaskVertexDeleted(clipId: String, maskId: String, index: Int) {}
        /** A tap away from the mask being edited: editing ends. */
        fun onMaskTapOutside() {}
    }

    /** The mask whose path is edited on the preview; [pen] while a new shape is drawn point by point. */
    /** A mask being edited, or with [shapeItem] the drawn path of a shape layer's item [maskId]. */
    data class MaskEditing(val clipId: String, val maskId: String, val pen: Boolean, val shapeItem: Boolean = false)

    var listener: Listener? = null

    private var maskEditing: MaskEditing? = null
    private val maskOverlay = MaskOverlay(this).apply {
        callbacks = object : MaskOverlay.Callbacks {
            override fun onPathChanged(path: MaskPath, final: Boolean) {
                val m = maskEditing ?: return
                listener?.onMaskPathChanged(m.clipId, m.maskId, path, final)
            }

            override fun onVertexInserted(segment: Int, t: Float) {
                val m = maskEditing ?: return
                listener?.onMaskVertexInserted(m.clipId, m.maskId, segment, t)
            }

            override fun onVertexDeleted(index: Int) {
                val m = maskEditing ?: return
                listener?.onMaskVertexDeleted(m.clipId, m.maskId, index)
            }

            override fun onTapOutside() {
                listener?.onMaskTapOutside()
            }
        }
    }

    /** When false, the preview only selects: drags and pinches do not change the clip. */
    var transformMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var project: Project? = null
    private var positionUs = 0L
    private var selectedClipId: String? = null
    private val textEngine = TextEngine()

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = VvfxColors.ACCENT
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.ACCENT }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.BG_PRIMARY
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.withAlpha(VvfxColors.ACCENT, 0.8f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }
    private val rect = RectF()
    private val linkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.withAlpha(VvfxColors.TEXT_PRIMARY, 0.6f)
        pathEffect = DashPathEffect(floatArrayOf(dp(3f), dp(3f)), 0f)
    }

    fun bind(project: Project?, positionUs: Long, selectedClipId: String?, maskEditing: MaskEditing? = null) {
        this.maskEditing = maskEditing
        if (gestureActive) {
            // Keep the box under the fingers; the editor echoes the same values back anyway.
            this.project = project
            return
        }
        this.project = project
        this.positionUs = positionUs
        this.selectedClipId = selectedClipId
        invalidate()
    }

    /**
     * Updates [maskOverlay] for the mask being edited and returns true, or false when no mask is
     * being edited or its clip is not on screen at the playhead.
     */
    private fun prepareMask(): Boolean {
        val m = maskEditing ?: return false
        val p = project ?: return false
        val clip = p.clip(m.clipId) ?: return false
        if (!clip.contains(positionUs)) return false
        val local = (positionUs - clip.startUs).coerceIn(0, clip.durationUs)
        val box = when (clip) {
            // An adjustment layer's masks are in the frame itself.
            is EffectClip -> floatArrayOf(width / 2f, height / 2f, width.toFloat(), height.toFloat(), 0f)
            // A shape layer's masks and paths are in its own frame, the size of the canvas.
            is ShapeClip -> frameBox(Parenting.world(p, clip, positionUs))
            else -> boxOf(clip, Parenting.world(p, clip, positionUs))
        } ?: return false
        maskOverlay.box = box
        maskOverlay.pen = m.pen
        if (m.shapeItem) {
            val items = (clip as? ShapeClip)?.items ?: return false
            val item = items.firstOrNull { it.id == m.maskId } ?: return false
            maskOverlay.others = items.filter { it.id != m.maskId && it.kind == ShapeKind.PATH }.mapNotNull { it.pathAt(local) }
            maskOverlay.setPath(m.clipId + "/" + m.maskId, item.pathAt(local) ?: MaskPath(emptyList(), closed = false))
            return true
        }
        val masks = clip.masksOrNull ?: return false
        val mask = masks.firstOrNull { it.id == m.maskId } ?: return false
        maskOverlay.others = masks.filter { it.id != m.maskId }.map { it.pathAt(local) }
        maskOverlay.setPath(m.clipId + "/" + m.maskId, mask.pathAt(local))
        return true
    }

    private data class Target(val clip: Clip, val values: TransformValues)

    /** The selected clip if it is visible at the playhead and has a transform. */
    private fun target(): Target? {
        val p = project ?: return null
        val clip = selectedClipId?.let(p::clip) ?: return null
        if (!clip.contains(positionUs)) return null
        return when (clip) {
            is MediaClip, is TextClip, is NullClip, is CompClip, is ShapeClip -> Target(clip, Parenting.world(p, clip, positionUs))
            else -> null
        }
    }

    /** Box (centre, unrotated size, rotation) of [clip] drawn with [values], in view pixels. */
    private fun boxOf(clip: Clip, values: TransformValues): FloatArray? {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return null
        return when (clip) {
            is MediaClip -> {
                val canvasAspect = w / h
                val srcAspect = if (clip.width > 0 && clip.height > 0) clip.width.toFloat() / clip.height else canvasAspect
                val (cw, ch) = if (srcAspect > canvasAspect) w to w / srcAspect else h * srcAspect to h
                floatArrayOf(w / 2 + values.x * w, h / 2 + values.y * h, cw * values.scale, ch * values.scale, values.rotationDeg)
            }
            is TextClip -> {
                val draw = FrameRecipes.build(project ?: return null, positionUs).texts.firstOrNull { it.clip.id == clip.id }
                    ?.copy(transform = values) ?: return null
                val pl = textEngine.placement(draw, width, height)
                floatArrayOf(pl.centerX, pl.centerY, pl.width * pl.scale, pl.height * pl.scale, pl.rotationDeg)
            }
            is NullClip -> {
                val size = minOf(w, h) * NULL_BOX_FRACTION * values.scale
                floatArrayOf(w / 2 + values.x * w, h / 2 + values.y * h, size, size, values.rotationDeg)
            }
            // A composition fills the canvas.
            is CompClip -> frameBox(values)
            is ShapeClip -> shapeBox(clip, values) ?: frameBox(values)
            else -> null
        }
    }

    /** The box of a layer whose frame is the canvas (a composition, or a shape layer's frame). */
    private fun frameBox(values: TransformValues): FloatArray {
        val w = width.toFloat()
        val h = height.toFloat()
        return floatArrayOf(w / 2 + values.x * w, h / 2 + values.y * h, w * values.scale, h * values.scale, values.rotationDeg)
    }

    /** The box around what a shape layer draws at the playhead, placed by [values]; null when it draws nothing. */
    private fun shapeBox(clip: ShapeClip, values: TransformValues): FloatArray? {
        val p = project ?: return null
        val (refW, refH) = p.canvas.sizeForShortSide(1080)
        val local = (positionUs - clip.startUs).coerceIn(0, clip.durationUs)
        val draw = Shapes.resolve(clip, local, refW.toFloat(), refH.toFloat())
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        draw.items.forEach { item ->
            val pad = (item.stroke?.let { item.strokeWidth / 2f } ?: 0f)
            item.polys.forEach { poly ->
                for (i in 0 until poly.size) {
                    minX = minOf(minX, poly.points[i * 2] - pad); maxX = maxOf(maxX, poly.points[i * 2] + pad)
                    minY = minOf(minY, poly.points[i * 2 + 1] - pad); maxY = maxOf(maxY, poly.points[i * 2 + 1] + pad)
                }
            }
        }
        if (minX > maxX) return null
        val k = minOf(width, height) / 1080f * values.scale
        val cx = (minX + maxX) / 2f * k
        val cy = (minY + maxY) / 2f * k
        val a = Math.toRadians(values.rotationDeg.toDouble())
        val w = width.toFloat()
        val h = height.toFloat()
        return floatArrayOf(
            w / 2 + values.x * w + (cx * kotlin.math.cos(a) - cy * kotlin.math.sin(a)).toFloat(),
            h / 2 + values.y * h + (cx * kotlin.math.sin(a) + cy * kotlin.math.cos(a)).toFloat(),
            (maxX - minX) * k,
            (maxY - minY) * k,
            values.rotationDeg,
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (prepareMask()) {
            val box = maskOverlay.box
            canvas.save()
            canvas.translate(box[0], box[1])
            canvas.rotate(box[4])
            rect.set(-box[2] / 2, -box[3] / 2, box[2] / 2, box[3] / 2)
            boxPaint.strokeWidth = dp(1f)
            canvas.drawRect(rect, boxPaint)
            canvas.restore()
            maskOverlay.draw(canvas)
            return
        }
        val t = target() ?: return
        val values = if (gestureActive) liveValues else t.values
        val box = boxOf(t.clip, values) ?: return
        if (snappedX) canvas.drawLine(width / 2f, 0f, width / 2f, height.toFloat(), guidePaint)
        if (snappedY) canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, guidePaint)
        canvas.save()
        canvas.translate(box[0], box[1])
        canvas.rotate(box[4])
        rect.set(-box[2] / 2, -box[3] / 2, box[2] / 2, box[3] / 2)
        boxPaint.strokeWidth = if (transformMode) dp(1.5f) else dp(2f)
        canvas.drawRect(rect, boxPaint)
        if (t.clip is NullClip) {
            val arm = rect.width() / 2 + dp(8f)
            canvas.drawLine(-arm, 0f, arm, 0f, boxPaint)
            canvas.drawLine(0f, -arm, 0f, arm, boxPaint)
        }
        if (transformMode) {
            val r = dp(4.5f)
            for ((x, y) in listOf(rect.left to rect.top, rect.right to rect.top, rect.left to rect.bottom, rect.right to rect.bottom)) {
                canvas.drawCircle(x, y, r, handlePaint)
                canvas.drawCircle(x, y, r, handleStroke)
            }
        }
        canvas.restore()
        drawParentLink(canvas, t.clip, box)
        if (gestureActive && rotating) {
            val label = "${values.rotationDeg.roundToInt()}°  ×${"%.2f".format(values.scale)}"
            handlePaint.textSize = context.sp(11f)
            canvas.drawText(label, dp(8f), height - dp(10f), handlePaint)
        }
    }

    /** Dashed line from a parented clip to its null, so the hierarchy is visible while editing. */
    private fun drawParentLink(c: Canvas, clip: Clip, box: FloatArray) {
        val p = project ?: return
        val parent = Parenting.parentOf(p, clip) ?: return
        val pv = Parenting.world(p, parent, positionUs)
        val x = width / 2 + pv.x * width
        val y = height / 2 + pv.y * height
        c.drawLine(box[0], box[1], x, y, linkPaint)
        c.drawCircle(x, y, dp(3f), linkPaint)
    }

    // region Gestures -------------------------------------------------------------------------------

    private var gestureActive = false
    private var rotating = false
    private var gestureClipId: String? = null
    private var startValues = TransformValues.IDENTITY
    private var liveValues = TransformValues.IDENTITY
    private var downX = 0f
    private var downY = 0f
    private var startSpan = 0f
    private var startAngle = 0f
    private var startFocusX = 0f
    private var startFocusY = 0f
    private var pinchBaseValues = TransformValues.IDENTITY
    private var moved = false
    private var snappedX = false
    private var snappedY = false
    private var snappedRot = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            listener?.onTapClip(hitTest(e.x, e.y))
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val id = hitTest(e.x, e.y) ?: return false
            val clip = project?.clip(id)
            if (clip is TextClip || clip is CompClip) listener?.onDoubleTapClip(id)
            return true
        }
    })

    /** Topmost text under the finger, else the topmost overlay video, else the main clip at the playhead. */
    private fun hitTest(x: Float, y: Float): String? {
        val p = project ?: return null
        val recipe = FrameRecipes.build(p, positionUs)
        for (draw in recipe.texts.asReversed()) {
            if (textEngine.placement(draw, width, height).contains(x, y)) return draw.clip.id
        }
        for (draw in recipe.overlays.asReversed()) {
            val clip = p.clip(draw.clipId) ?: continue
            val box = boxOf(clip, draw.transform) ?: continue
            if (boxContains(box, x, y)) return clip.id
        }
        return p.mainVisualAt(positionUs)?.id
    }

    /** Whether ([x], [y]) is inside a [boxOf] box (centre, size, clockwise rotation). */
    private fun boxContains(box: FloatArray, x: Float, y: Float): Boolean {
        val a = Math.toRadians(box[4].toDouble())
        val dx = x - box[0]
        val dy = y - box[1]
        val lx = dx * kotlin.math.cos(a) + dy * kotlin.math.sin(a)
        val ly = -dx * kotlin.math.sin(a) + dy * kotlin.math.cos(a)
        return abs(lx) <= box[2] / 2 && abs(ly) <= box[3] / 2
    }

    private val maskDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean = maskOverlay.onDoubleTap(e.x, e.y)

        override fun onLongPress(e: MotionEvent) = maskOverlay.onLongPress(e.x, e.y)
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (maskEditing != null) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
            if (prepareMask()) {
                maskDetector.onTouchEvent(e)
                maskOverlay.onTouch(e)
            } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                // The clip is not on screen here: a tap ends editing.
                listener?.onMaskTapOutside()
            }
            return true
        }
        tapDetector.onTouchEvent(e)
        val target = target()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                downY = e.y
                moved = false
                rotating = false
                gestureClipId = if (transformMode) target?.clip?.id else null
                if (target != null) {
                    startValues = target.values
                    liveValues = target.values
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (gestureClipId != null && e.pointerCount == 2) {
                startPinch(e)
                rotating = true
                moved = true
                gestureActive = true
            }
            MotionEvent.ACTION_POINTER_UP -> if (gestureClipId != null && e.pointerCount == 2) {
                // Continue as a one-finger move from the remaining finger.
                val remaining = if (e.actionIndex == 0) 1 else 0
                startValues = liveValues
                downX = e.getX(remaining)
                downY = e.getY(remaining)
                rotating = false
            }
            MotionEvent.ACTION_MOVE -> {
                val id = gestureClipId ?: return true
                if (e.pointerCount >= 2 && rotating) {
                    updatePinch(e)
                } else if (!rotating) {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    if (!moved && hypot(dx, dy) < touchSlop) return true
                    moved = true
                    gestureActive = true
                    liveValues = snapPosition(startValues.copy(x = startValues.x + dx / width, y = startValues.y + dy / height))
                }
                listener?.onTransformChanged(id, liveValues, final = false)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val id = gestureClipId
                if (id != null && gestureActive) listener?.onTransformChanged(id, liveValues, final = true)
                gestureActive = false
                gestureClipId = null
                rotating = false
                snappedX = false
                snappedY = false
                snappedRot = false
                invalidate()
            }
        }
        return true
    }

    private fun startPinch(e: MotionEvent) {
        pinchBaseValues = liveValues
        startSpan = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)).coerceAtLeast(1f)
        startAngle = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
        startFocusX = (e.getX(0) + e.getX(1)) / 2
        startFocusY = (e.getY(0) + e.getY(1)) / 2
    }

    private fun updatePinch(e: MotionEvent) {
        val span = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)).coerceAtLeast(1f)
        val angle = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
        val fx = (e.getX(0) + e.getX(1)) / 2
        val fy = (e.getY(0) + e.getY(1)) / 2
        val scale = (pinchBaseValues.scale * span / startSpan).coerceIn(TransformProperty.SCALE.min, TransformProperty.SCALE.max)
        var rotation = normalizeDegrees(pinchBaseValues.rotationDeg + (angle - startAngle))
        val nearest = (rotation / 90f).roundToInt() * 90f
        val snapRot = abs(rotation - nearest) < 3f
        if (snapRot) rotation = nearest
        if (snapRot && !snappedRot) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        snappedRot = snapRot
        liveValues = snapPosition(
            pinchBaseValues.copy(
                x = pinchBaseValues.x + (fx - startFocusX) / width,
                y = pinchBaseValues.y + (fy - startFocusY) / height,
                scale = scale,
                rotationDeg = normalizeDegrees(rotation).coerceIn(TransformProperty.ROTATION.min, TransformProperty.ROTATION.max),
            ),
        )
    }

    private fun normalizeDegrees(d: Float): Float {
        var v = d % 360f
        if (v > 180f) v -= 360f
        if (v < -180f) v += 360f
        return v
    }

    private fun snapPosition(v: TransformValues): TransformValues {
        val tol = SNAP_FRACTION
        val sx = abs(v.x) < tol
        val sy = abs(v.y) < tol
        if ((sx && !snappedX) || (sy && !snappedY)) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        snappedX = sx
        snappedY = sy
        // No range clamp here: parented clips can legitimately sit outside -1..1 in canvas space.
        return v.copy(x = if (sx) 0f else v.x, y = if (sy) 0f else v.y)
    }

    // endregion

    companion object {
        private const val SNAP_FRACTION = 0.015f
        private const val NULL_BOX_FRACTION = 0.16f
    }
}
