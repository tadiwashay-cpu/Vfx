package com.vvfx.home

import android.content.Context
import android.view.LayoutInflater
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.vvfx.R
import com.vvfx.core.model.Canvas
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale

/** Name and frame-size picker shown before a project is created. */
class NewProjectSheet(
    context: Context,
    defaultName: String,
    private val onCreate: (name: String, canvas: Canvas) -> Unit,
) : BottomSheetDialog(context) {

    private var selected = Canvas.PORTRAIT_9_16
    private val tiles = LinkedHashMap<Canvas, AspectTileView>()

    init {
        val view = LayoutInflater.from(context).inflate(R.layout.sheet_new_project, null, false)
        setContentView(view)
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true

        val nameInput = view.findViewById<TextInputEditText>(R.id.nameInput)
        nameInput.hint = defaultName
        val hint = view.findViewById<TextView>(R.id.aspectHint)
        val row = view.findViewById<LinearLayout>(R.id.aspectRow)
        Canvas.entries.forEachIndexed { index, canvas ->
            val tile = AspectTileView(context, canvas.ratioW, canvas.ratioH, canvas.label)
            tile.pressScale()
            tile.setOnClickListener {
                selected = canvas
                refresh(hint)
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (index > 0) lp.marginStart = context.dp(4)
            row.addView(tile, lp)
            tiles[canvas] = tile
        }
        refresh(hint)

        val create = view.findViewById<MaterialButton>(R.id.createButton)
        create.pressScale()
        val submit = {
            onCreate(nameInput.text?.toString().orEmpty(), selected)
            dismiss()
        }
        create.setOnClickListener { submit() }
        nameInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
    }

    private fun refresh(hint: TextView) {
        tiles.forEach { (canvas, tile) -> tile.isSelected = canvas == selected }
        val (w, h) = selected.sizeForShortSide(1080)
        hint.text = "${describe(selected)} · ${w}×$h at 1080p"
    }

    private fun describe(canvas: Canvas): String = when (canvas) {
        Canvas.PORTRAIT_9_16 -> "Reels, Shorts, TikTok"
        Canvas.LANDSCAPE_16_9 -> "YouTube, TV"
        Canvas.SQUARE_1_1 -> "Square feed post"
        Canvas.PORTRAIT_4_5 -> "Portrait feed post"
        Canvas.CINEMA_21_9 -> "Cinema widescreen"
    }
}
