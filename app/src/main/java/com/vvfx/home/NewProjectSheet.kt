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
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import com.vvfx.R
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Project
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale

/** Name and frame-size picker shown before a project is created. */
class NewProjectSheet(
    context: Context,
    defaultName: String,
    private val onCreate: (name: String, canvas: Canvas, fps: Int) -> Unit,
) : BottomSheetDialog(context) {

    private var selected = Canvas.PORTRAIT_9_16
    private var fps = 30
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
        setupFps(view)

        val create = view.findViewById<MaterialButton>(R.id.createButton)
        create.pressScale()
        val submit = {
            onCreate(nameInput.text?.toString().orEmpty(), selected, fps)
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

    /** Common rates as chips; the slider reaches any whole rate from 1 to 120. */
    private fun setupFps(view: android.view.View) {
        val value = view.findViewById<TextView>(R.id.fpsValue)
        val chips = view.findViewById<ChipGroup>(R.id.fpsChips)
        val slider = view.findViewById<Slider>(R.id.fpsSlider)
        val common = listOf(24, 25, 30, 50, 60, 120)
        val ids = common.associateWith { rate ->
            val chip = Chip(context).apply {
                text = "$rate"
                isCheckable = true
                id = android.view.View.generateViewId()
            }
            chips.addView(chip)
            chip.id
        }
        var syncing = false
        fun show(rate: Int, fromSlider: Boolean) {
            fps = rate.coerceIn(Project.MIN_FPS, Project.MAX_FPS)
            value.text = "$fps fps"
            syncing = true
            if (!fromSlider) slider.value = fps.toFloat()
            val id = ids[fps]
            if (id != null) chips.check(id) else chips.clearCheck()
            syncing = false
        }
        chips.setOnCheckedStateChangeListener { _, checked ->
            if (syncing) return@setOnCheckedStateChangeListener
            val rate = ids.entries.firstOrNull { it.value == checked.firstOrNull() }?.key ?: return@setOnCheckedStateChangeListener
            show(rate, fromSlider = false)
        }
        slider.addOnChangeListener { _, v, fromUser -> if (fromUser) show(v.toInt(), fromSlider = true) }
        show(fps, fromSlider = false)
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
