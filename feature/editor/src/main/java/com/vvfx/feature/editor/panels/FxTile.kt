package com.vvfx.feature.editor.panels

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale

/** An effect or preset shown as the sample picture with it applied, and its name under it. */
class FxTile(context: Context, label: String) : LinearLayout(context) {

    val image = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(VvfxColors.BG_ELEVATED)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, context.dp(8).toFloat())
            }
        }
        clipToOutline = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val name = TextView(context).apply {
        text = breakable(label)
        textSize = 12f
        setTextColor(VvfxColors.TEXT_PRIMARY)
        gravity = Gravity.CENTER_HORIZONTAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, context.dp(4), 0, 0)
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        contentDescription = label
        isClickable = true
        isFocusable = true
        addView(image, LayoutParams(context.dp(TILE_DP), context.dp(TILE_DP)))
        addView(name, LayoutParams(context.dp(TILE_DP + 8), LayoutParams.WRAP_CONTENT))
        pressScale()
    }

    fun setLabel(label: String) {
        name.text = breakable(label)
        contentDescription = label
    }

    /** Tiles in a row line up by their pictures, whatever the length of their names. */
    override fun getBaseline(): Int = -1

    fun show(bitmap: Bitmap?) {
        if (bitmap != null) image.setImageBitmap(bitmap)
    }

    companion object {
        const val TILE_DP = 72

        /** Lets a long name wrap between its words ("v_Edge|Softness") instead of mid-word. */
        private fun breakable(label: String) = label.replace(Regex("(?<=[a-z])(?=[A-Z])"), "\u200B")
    }
}
