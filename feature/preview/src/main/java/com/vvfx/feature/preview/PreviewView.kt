package com.vvfx.feature.preview

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Gravity
import android.graphics.drawable.GradientDrawable
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import com.vvfx.core.model.Project
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale

/**
 * Preview canvas: a [SurfaceView] sized to the project's aspect ratio and centred in the
 * available space, with a [TransformOverlayView] on top, an empty-state hint and the transform
 * mode toggle in the top-right corner.
 */
class PreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    val surfaceView = SurfaceView(context)
    val overlay = TransformOverlayView(context)
    private val emptyLabel = TextView(context).apply {
        text = "Add media to start editing"
        setTextAppearance(UiR.style.TextAppearance_Vvfx_Body)
        setTextColor(VvfxColors.TEXT_SECONDARY)
        gravity = Gravity.CENTER
    }

    /** Transform mode toggle; the editor sets its click listener. */
    val transformButton = ImageButton(context).apply {
        setImageResource(UiR.drawable.ic_transform)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        pressScale()
    }

    private var aspect = 9f / 16f
    private val frameRect = RectF()
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.BORDER
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(VvfxColors.BG_PRIMARY)
        addView(surfaceView, LayoutParams(0, 0))
        addView(overlay, LayoutParams(0, 0))
        addView(emptyLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(transformButton, LayoutParams(dp(34), dp(34)))
        setTransformMode(false)
        contentDescription = "Preview"
    }

    /** Shows transform mode on the toggle (filled cyan when on) and in the overlay. */
    fun setTransformMode(on: Boolean) {
        overlay.transformMode = on
        transformButton.background = GradientDrawable().apply {
            cornerRadius = dp(10f).toFloat()
            setColor(if (on) VvfxColors.ACCENT else VvfxColors.withAlpha(VvfxColors.BG_ELEVATED, 0.85f))
            setStroke(dp(1), if (on) VvfxColors.ACCENT else VvfxColors.BORDER)
        }
        transformButton.imageTintList = android.content.res.ColorStateList.valueOf(if (on) VvfxColors.BG_PRIMARY else VvfxColors.TEXT_PRIMARY)
        transformButton.contentDescription = if (on) "Transform mode on" else "Transform mode off"
    }

    fun bind(project: Project?, positionUs: Long, selectedClipId: String?, maskEditing: TransformOverlayView.MaskEditing? = null) {
        val newAspect = project?.canvas?.aspect ?: aspect
        if (newAspect != aspect) {
            aspect = newAspect
            requestLayout()
        }
        emptyLabel.visibility = if (project == null || project.mainLayer.clips.isEmpty()) VISIBLE else GONE
        overlay.bind(project, positionUs, selectedClipId, maskEditing)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val pad = dp(8f)
        val availW = (w - 2 * pad).coerceAtLeast(1f)
        val availH = (h - 2 * pad).coerceAtLeast(1f)
        val (fw, fh) = if (availW / availH > aspect) availH * aspect to availH else availW to availW / aspect
        val left = (w - fw) / 2f
        val top = (h - fh) / 2f
        frameRect.set(left, top, left + fw, top + fh)
        val exactW = MeasureSpec.makeMeasureSpec(fw.toInt(), MeasureSpec.EXACTLY)
        val exactH = MeasureSpec.makeMeasureSpec(fh.toInt(), MeasureSpec.EXACTLY)
        surfaceView.measure(exactW, exactH)
        overlay.measure(exactW, exactH)
        measureChild(emptyLabel, widthMeasureSpec, heightMeasureSpec)
        val b = MeasureSpec.makeMeasureSpec(dp(34), MeasureSpec.EXACTLY)
        transformButton.measure(b, b)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left = frameRect.left.toInt()
        val top = frameRect.top.toInt()
        surfaceView.layout(left, top, left + surfaceView.measuredWidth, top + surfaceView.measuredHeight)
        overlay.layout(left, top, left + overlay.measuredWidth, top + overlay.measuredHeight)
        val lw = emptyLabel.measuredWidth
        val lh = emptyLabel.measuredHeight
        val cx = (r - l) / 2
        val cy = (b - t) / 2
        emptyLabel.layout(cx - lw / 2, cy - lh / 2, cx + lw / 2 + lw % 2, cy + lh / 2 + lh % 2)
        val bw = transformButton.measuredWidth
        val m = dp(8)
        transformButton.layout(r - l - m - bw, m, r - l - m, m + bw)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        canvas.drawRect(frameRect, borderPaint)
    }
}
