package com.vvfx.core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/** Design tokens as ints for Canvas drawing. Mirrors `res/values/colors.xml`. */
object VvfxColors {
    val BG_PRIMARY = Color.parseColor("#050505")
    val BG_SURFACE = Color.parseColor("#0F0F0F")
    val BG_ELEVATED = Color.parseColor("#1A1A1A")
    val BG_PRESSED = Color.parseColor("#242426")
    val CYAN = Color.parseColor("#00E5FF")
    val CYAN_DIM = Color.parseColor("#0097A7")
    val RED = Color.parseColor("#FF3B5C")
    val AMBER = Color.parseColor("#FFB300")
    val TEXT_PRIMARY = Color.WHITE
    val TEXT_SECONDARY = Color.parseColor("#8A8A8E")
    val TEXT_DISABLED = Color.parseColor("#4A4A4E")
    val BORDER = Color.parseColor("#2C2C2E")
    val PLAYHEAD = CYAN
    val KEYFRAME = AMBER

    val CLIP_VIDEO = Color.parseColor("#1C3A4A")
    val CLIP_AUDIO = Color.parseColor("#1A3A1A")
    val CLIP_TEXT = Color.parseColor("#3A1A3A")
    val CLIP_EFFECT = Color.parseColor("#3A2A0A")
    val CLIP_NULL = Color.parseColor("#26262B")
    val CLIP_COMP = Color.parseColor("#232848")

    /** Brighter edge colors for the clip types, used for selection and waveform strokes. */
    val CLIP_VIDEO_EDGE = Color.parseColor("#3F8FB0")
    val CLIP_AUDIO_EDGE = Color.parseColor("#4CAF50")
    val CLIP_TEXT_EDGE = Color.parseColor("#B060B0")
    val CLIP_EFFECT_EDGE = Color.parseColor("#D9A030")
    val CLIP_NULL_EDGE = Color.parseColor("#A8A8B0")
    val CLIP_COMP_EDGE = Color.parseColor("#7C88E6")

    fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))
}

fun Context.dp(value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
fun Context.dp(value: Int): Int = dp(value.toFloat()).toInt()
fun Context.sp(value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
fun View.dp(value: Float): Float = context.dp(value)
fun View.dp(value: Int): Int = context.dp(value)

/** iOS-like ease used for panel and selection animations. */
val VvfxEase = PathInterpolator(0.2f, 0f, 0f, 1f)

/**
 * Press feedback without Material ripples: the view scales to 0.96 while pressed. The listener
 * returns false so normal click handling still runs.
 */
@SuppressLint("ClickableViewAccessibility")
fun View.pressScale(scale: Float = 0.96f) {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(scale).scaleY(scale).setDuration(90).setInterpolator(VvfxEase).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).setInterpolator(VvfxEase).start()
        }
        false
    }
}

/** Populates a single-selection [ChipGroup] with [labels]. */
fun ChipGroup.setChoices(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    removeAllViews()
    isSingleSelection = true
    isSelectionRequired = true
    labels.forEachIndexed { index, label ->
        val chip = Chip(context).apply {
            text = label
            isCheckable = true
            isChecked = index == selected
            id = View.generateViewId()
            pressScale()
            setOnClickListener { onSelect(index) }
        }
        addView(chip)
    }
}

/** Updates the checked chip without rebuilding the group. */
fun ChipGroup.selectIndex(index: Int) {
    val child = getChildAt(index) as? Chip ?: return
    if (!child.isChecked) child.isChecked = true
}
