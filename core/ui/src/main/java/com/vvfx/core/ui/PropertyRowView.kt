package com.vvfx.core.ui

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.TextViewCompat
import com.google.android.material.slider.Slider

/**
 * One editable property: label, slider, value readout and an optional keyframe diamond.
 * Double-tapping the label resets to the default value.
 */
class PropertyRowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    enum class KeyframeState { HIDDEN, STATIC, ANIMATED, ON_KEYFRAME }

    /** Called while dragging (`final = false`) and once when the gesture ends (`final = true`). */
    var onChange: ((value: Float, final: Boolean) -> Unit)? = null
    var onKeyframeClick: (() -> Unit)? = null
    /** Long-press on the diamond; used to remove all keyframes of the property. */
    var onKeyframeLongClick: (() -> Unit)? = null

    private val label = TextView(context)
    private val slider = Slider(context)
    private val valueText = TextView(context)
    private val keyframeButton = ImageButton(context)
    private var format: (Float) -> String = { "%.2f".format(it) }
    private var defaultValue = 0f
    private var tracking = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)

        TextViewCompat.setTextAppearance(label, R.style.TextAppearance_Vvfx_Label)
        // Two lines rather than clipping when the phone's text size is large.
        label.maxLines = 2
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(label, LayoutParams(dp(92), LayoutParams.WRAP_CONTENT))

        addView(slider, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        TextViewCompat.setTextAppearance(valueText, R.style.TextAppearance_Vvfx_Mono)
        valueText.gravity = Gravity.END
        valueText.setTextColor(VvfxColors.TEXT_PRIMARY)
        valueText.minWidth = dp(52)
        addView(valueText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        keyframeButton.background = null
        keyframeButton.setImageResource(R.drawable.ic_keyframe)
        keyframeButton.contentDescription = "Toggle keyframe"
        keyframeButton.setPadding(dp(14), dp(14), dp(14), dp(14))
        keyframeButton.setOnClickListener { onKeyframeClick?.invoke() }
        keyframeButton.setOnLongClickListener {
            val handler = onKeyframeLongClick ?: return@setOnLongClickListener false
            handler()
            true
        }
        keyframeButton.pressScale()
        addView(keyframeButton, LayoutParams(dp(48), dp(48)))
        setKeyframeState(KeyframeState.HIDDEN)

        slider.addOnChangeListener { _, value, fromUser ->
            valueText.text = format(value)
            if (fromUser) onChange?.invoke(value, false)
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) { tracking = true }
            override fun onStopTrackingTouch(s: Slider) {
                tracking = false
                onChange?.invoke(s.value, true)
            }
        })

        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                setValue(defaultValue)
                onChange?.invoke(defaultValue, true)
                return true
            }
        })
        label.setOnTouchListener { v, e -> detector.onTouchEvent(e).also { if (e.action == MotionEvent.ACTION_UP) v.performClick() } }
    }

    fun configure(
        label: String,
        min: Float,
        max: Float,
        defaultValue: Float,
        steps: Int = 0,
        format: (Float) -> String = { "%.2f".format(it) },
    ) {
        this.label.text = label
        this.format = format
        this.defaultValue = defaultValue
        slider.valueFrom = min
        slider.valueTo = max
        slider.stepSize = if (steps > 1) (max - min) / (steps - 1) else 0f
        slider.contentDescription = label
        setValue(defaultValue)
    }

    /** Updates the displayed value without notifying. Ignored while the user is dragging. */
    fun setValue(value: Float) {
        if (tracking) return
        var v = value.coerceIn(slider.valueFrom, slider.valueTo)
        if (slider.stepSize > 0f) {
            val steps = Math.round((v - slider.valueFrom) / slider.stepSize)
            v = slider.valueFrom + steps * slider.stepSize
        }
        if (slider.value != v) slider.value = v
        valueText.text = format(v)
    }

    fun setKeyframeState(state: KeyframeState) {
        keyframeButton.visibility = if (state == KeyframeState.HIDDEN) GONE else VISIBLE
        keyframeButton.setImageResource(if (state == KeyframeState.ON_KEYFRAME) R.drawable.ic_keyframe_filled else R.drawable.ic_keyframe)
        val tint = when (state) {
            KeyframeState.ON_KEYFRAME, KeyframeState.ANIMATED -> VvfxColors.KEYFRAME
            else -> VvfxColors.TEXT_DISABLED
        }
        keyframeButton.imageTintList = android.content.res.ColorStateList.valueOf(tint)
        keyframeButton.contentDescription = when (state) {
            KeyframeState.ON_KEYFRAME -> "Remove keyframe"
            KeyframeState.ANIMATED -> "Add keyframe (animated)"
            else -> "Add keyframe"
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        slider.isEnabled = enabled
        keyframeButton.isEnabled = enabled
        label.setTextColor(if (enabled) VvfxColors.TEXT_SECONDARY else VvfxColors.TEXT_DISABLED)
    }

    /** Brightens the label (used when the value differs from default). */
    fun setHighlighted(highlighted: Boolean) {
        label.setTextColor(if (highlighted) ContextCompat.getColor(context, R.color.vvfx_accent) else VvfxColors.TEXT_SECONDARY)
    }
}
