package com.vvfx.feature.editor.panels

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.TextViewCompat
import com.google.android.material.chip.ChipGroup
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.setChoices
import com.vvfx.feature.editor.EditorState

/** A context-sensitive view shown in the smart panel. */
abstract class EditorPanel(context: Context) : FrameLayout(context) {
    /** Called for every state change and, throttled, as the playhead moves. */
    abstract fun bind(state: EditorState, positionUs: Long)
}

internal fun Context.vertical(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

internal fun Context.horizontal(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun Context.sectionLabel(text: String): TextView = TextView(this).apply {
    TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_Vvfx_Label)
    setTextColor(VvfxColors.TEXT_SECONDARY)
    this.text = text
    setPadding(0, dp(16), 0, dp(4))
}

internal fun Context.titleText(text: String = ""): TextView = TextView(this).apply {
    TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_Vvfx_Title)
    setSingleLine()
    ellipsize = android.text.TextUtils.TruncateAt.END
    this.text = text
}

internal fun Context.bodyText(text: String = "", color: Int = VvfxColors.TEXT_SECONDARY): TextView = TextView(this).apply {
    TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_Vvfx_Body)
    setTextColor(color)
    this.text = text
}

internal fun Context.monoText(text: String = ""): TextView = TextView(this).apply {
    TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_Vvfx_Mono)
    setTextColor(VvfxColors.TEXT_SECONDARY)
    this.text = text
}

internal fun Context.iconButton(icon: Int, description: String, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
    setImageResource(icon)
    background = null
    contentDescription = description
    imageTintList = ContextCompat2.iconTint(this@iconButton)
    setPadding(dp(12), dp(12), dp(12), dp(12))
    pressScale()
    setOnClickListener { onClick() }
    layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
}

internal object ContextCompat2 {
    fun iconTint(context: Context): ColorStateList? = androidx.core.content.ContextCompat.getColorStateList(context, UiR.color.vvfx_icon_tint)
}

internal fun Context.propertyRow(
    label: String,
    min: Float,
    max: Float,
    default: Float,
    steps: Int = 0,
    format: (Float) -> String,
    onChange: (Float, Boolean) -> Unit,
): PropertyRowView = PropertyRowView(this).apply {
    configure(label, min, max, default, steps, format)
    this.onChange = onChange
}

/** A single-select chip row that scrolls horizontally. */
internal fun Context.chipRow(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): Pair<HorizontalScrollView, ChipGroup> {
    val group = ChipGroup(this).apply {
        isSingleLine = true
        chipSpacingHorizontal = dp(6)
        setChoices(labels, selected, onSelect)
    }
    val scroll = HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(group)
    }
    return scroll to group
}

/** Row of round color swatches. */
internal class SwatchRow(context: Context, private val colors: List<Int>, private val onPick: (Int) -> Unit) : LinearLayout(context) {
    private var selected: Int? = null

    init {
        orientation = HORIZONTAL
        colors.forEach { color ->
            val v = View(context).apply {
                layoutParams = LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(10) }
                contentDescription = "Color"
                pressScale(0.9f)
                setOnClickListener { onPick(color) }
            }
            addView(v)
        }
        select(null)
    }

    fun select(color: Int?) {
        selected = color
        for (i in 0 until childCount) {
            val c = colors[i]
            getChildAt(i).background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke(dp(if (c == color) 3 else 1), if (c == color) VvfxColors.ACCENT else VvfxColors.BORDER)
            }
        }
    }
}

internal fun ViewGroup.addAll(vararg views: View) = views.forEach { addView(it) }

internal fun View.withMargins(top: Int = 0, bottom: Int = 0): View {
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = top
        bottomMargin = bottom
    }
    return this
}

internal fun formatSeconds(v: Float): String = "%.1fs".format(v)
internal fun formatPercent(v: Float): String = "%.0f%%".format(v * 100)
