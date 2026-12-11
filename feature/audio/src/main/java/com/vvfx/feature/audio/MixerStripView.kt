package com.vvfx.feature.audio

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.sp
import kotlin.math.log10
import kotlin.math.max

/**
 * One channel strip of the audio mixer: pan control, vertical fader with dB scale, and mute/solo
 * buttons, all drawn on a single canvas.
 *
 * Volume is linear gain 0..[MAX_GAIN] (unity = 1). Double-tap the fader or pan to reset.
 */
class MixerStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onVolume(volume: Float, final: Boolean)
        fun onPan(pan: Float, final: Boolean)
        fun onMute()
        fun onSolo()
    }

    var listener: Listener? = null
    var label: String = ""
        set(value) { field = value; invalidate() }
    var accent: Int = VvfxColors.ACCENT
        set(value) { field = value; invalidate() }
    /** Strips without pan (the master bus) hide the pan control and the S button. */
    var isMaster: Boolean = false
        set(value) { field = value; invalidate() }

    var volume = 1f
        private set
    var pan = 0f
        private set
    var muted = false
        private set
    var solo = false
        private set

    private enum class Target { NONE, FADER, PAN }
    private var target = Target.NONE
    private var lastY = 0f
    private var lastX = 0f

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.BORDER }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = VvfxColors.TEXT_PRIMARY }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(11f)
        color = VvfxColors.TEXT_SECONDARY
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.sp(10f)
        color = VvfxColors.TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }
    private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = VvfxColors.BORDER
    }
    private val rect = RectF()

    // Layout (computed in onSizeChanged).
    private val panArea = RectF()
    private val faderArea = RectF()
    private val muteArea = RectF()
    private val soloArea = RectF()
    private val labelY get() = height - dp(6f)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            when {
                faderArea.contains(e.x, e.y) -> { volume = 1f; listener?.onVolume(1f, true) }
                panArea.contains(e.x, e.y) && !isMaster -> { pan = 0f; listener?.onPan(0f, true) }
            }
            invalidate()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            when {
                muteArea.contains(e.x, e.y) -> listener?.onMute()
                soloArea.contains(e.x, e.y) && !isMaster -> listener?.onSolo()
            }
            return true
        }
    })

    fun bind(volume: Float, pan: Float, muted: Boolean, solo: Boolean) {
        if (target == Target.NONE) {
            this.volume = volume
            this.pan = pan
        }
        this.muted = muted
        this.solo = solo
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(dp(64), widthMeasureSpec)
        val h = resolveSize(dp(220), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = dp(6f)
        panArea.set(pad, pad, w - pad, pad + dp(26f))
        val buttonsTop = h - dp(22f) - dp(30f)
        faderArea.set(pad, panArea.bottom + dp(8f), w - pad, buttonsTop - dp(8f))
        val bw = (w - pad * 3) / 2f
        muteArea.set(pad, buttonsTop, pad + bw, buttonsTop + dp(26f))
        soloArea.set(pad * 2 + bw, buttonsTop, w - pad, buttonsTop + dp(26f))
    }

    private fun gainToFraction(g: Float): Float {
        // Map dB (-60..+6) to 0..1 with a perceptual curve; 0 gain sits at the bottom.
        if (g <= 0.001f) return 0f
        val db = 20f * log10(g)
        return ((db + 60f) / 66f).coerceIn(0f, 1f)
    }

    private fun fractionToGain(f: Float): Float {
        if (f <= 0.005f) return 0f
        val db = f * 66f - 60f
        return Math.pow(10.0, db / 20.0).toFloat().coerceIn(0f, MAX_GAIN)
    }

    override fun onDraw(canvas: Canvas) {
        val dim = muted
        // Pan.
        if (!isMaster) {
            rect.set(panArea)
            canvas.drawRoundRect(rect, dp(6f), dp(6f), strokePaint)
            val cx = panArea.centerX()
            val px = cx + pan * (panArea.width() / 2f - dp(6f))
            fillPaint.color = if (dim) VvfxColors.TEXT_DISABLED else accent
            canvas.drawRect(minOf(cx, px), panArea.centerY() - dp(2f), max(cx, px), panArea.centerY() + dp(2f), fillPaint)
            canvas.drawCircle(px, panArea.centerY(), dp(5f), thumbPaint)
            val panText = when {
                kotlin.math.abs(pan) < 0.02f -> "C"
                pan < 0 -> "L${(-pan * 100).toInt()}"
                else -> "R${(pan * 100).toInt()}"
            }
            monoPaint.color = VvfxColors.TEXT_SECONDARY
            canvas.drawText(panText, cx, panArea.top - dp(1f) + monoPaint.textSize, monoPaint)
        } else {
            canvas.drawText("MASTER", panArea.centerX(), panArea.centerY() + textPaint.textSize / 3, textPaint)
        }

        // Fader track and fill.
        val trackX = faderArea.centerX()
        val trackW = dp(4f)
        canvas.drawRoundRect(trackX - trackW / 2, faderArea.top, trackX + trackW / 2, faderArea.bottom, trackW, trackW, trackPaint)
        val f = gainToFraction(volume)
        val thumbY = faderArea.bottom - f * faderArea.height()
        fillPaint.color = if (dim) VvfxColors.TEXT_DISABLED else accent
        canvas.drawRoundRect(trackX - trackW / 2, thumbY, trackX + trackW / 2, faderArea.bottom, trackW, trackW, fillPaint)
        // Unity mark.
        val unityY = faderArea.bottom - gainToFraction(1f) * faderArea.height()
        canvas.drawLine(faderArea.left + dp(4f), unityY, trackX - dp(6f), unityY, strokePaint)
        // Thumb.
        rect.set(trackX - dp(14f), thumbY - dp(5f), trackX + dp(14f), thumbY + dp(5f))
        canvas.drawRoundRect(rect, dp(3f), dp(3f), thumbPaint)
        // dB readout.
        val db = if (volume <= 0.001f) "-∞" else "%+.1f".format(20f * log10(volume))
        monoPaint.color = VvfxColors.TEXT_PRIMARY
        canvas.drawText(db, trackX, faderArea.bottom + dp(1f) + monoPaint.textSize * 0.2f, monoPaint.also { it.textSize = context.sp(9.5f) })
        monoPaint.textSize = context.sp(10f)

        // Buttons.
        drawButton(canvas, muteArea, "M", muted, VvfxColors.RED)
        if (!isMaster) drawButton(canvas, soloArea, "S", solo, VvfxColors.AMBER)

        textPaint.color = VvfxColors.TEXT_SECONDARY
        canvas.drawText(ellipsize(label), width / 2f, labelY, textPaint)
    }

    private fun drawButton(canvas: Canvas, area: RectF, text: String, on: Boolean, onColor: Int) {
        buttonPaint.color = if (on) onColor else VvfxColors.BG_ELEVATED
        canvas.drawRoundRect(area, dp(4f), dp(4f), buttonPaint)
        canvas.drawRoundRect(area, dp(4f), dp(4f), strokePaint)
        textPaint.color = if (on) VvfxColors.BG_PRIMARY else VvfxColors.TEXT_PRIMARY
        canvas.drawText(text, area.centerX(), area.centerY() + textPaint.textSize / 3, textPaint)
    }

    private fun ellipsize(s: String): String {
        val max = width - dp(8f)
        if (textPaint.measureText(s) <= max) return s
        var end = s.length
        while (end > 1 && textPaint.measureText(s.substring(0, end) + "…") > max) end--
        return s.substring(0, end) + "…"
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                target = when {
                    faderArea.contains(event.x, event.y) -> Target.FADER
                    panArea.contains(event.x, event.y) && !isMaster -> Target.PAN
                    else -> Target.NONE
                }
                if (target != Target.NONE) parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                when (target) {
                    Target.FADER -> {
                        val f = (gainToFraction(volume) - (event.y - lastY) / faderArea.height()).coerceIn(0f, 1f)
                        volume = fractionToGain(f)
                        listener?.onVolume(volume, false)
                    }
                    Target.PAN -> {
                        pan = (pan + (event.x - lastX) / (panArea.width() / 2f)).coerceIn(-1f, 1f)
                        listener?.onPan(pan, false)
                    }
                    Target.NONE -> Unit
                }
                lastX = event.x
                lastY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (target) {
                    Target.FADER -> listener?.onVolume(volume, true)
                    Target.PAN -> listener?.onPan(pan, true)
                    Target.NONE -> Unit
                }
                target = Target.NONE
            }
        }
        return true
    }

    companion object {
        /** +6 dB. */
        const val MAX_GAIN = 1.995f
    }
}
