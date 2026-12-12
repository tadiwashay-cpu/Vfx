package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import com.vvfx.core.model.ColorGrade
import com.vvfx.core.model.ColorWheel
import com.vvfx.core.model.GradeSlider
import com.vvfx.core.model.LutRef
import com.vvfx.core.model.gradeOrNull
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.setChoices
import com.vvfx.core.ui.selectIndex
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel
import com.vvfx.feature.effects.lut.LutStore
import com.vvfx.feature.effects.ui.ColorWheelView

/**
 * Color panel: lift/gamma/gain wheels with master rings, primary sliders and LUTs for the selected
 * video or adjustment clip (or the clip under the playhead).
 */
class ColorPanel(
    context: Context,
    private val vm: EditorViewModel,
    private val onImportLut: (targetClipId: String) -> Unit,
) : EditorPanel(context) {

    private enum class Wheel(val label: String) { LIFT("Lift"), GAMMA("Gamma"), GAIN("Gain") }

    private val lutStore = LutStore.get(context)
    private val scroll = NestedScrollView(context)
    private val content = context.vertical().apply { setPadding(dp(14), dp(6), dp(14), dp(16)) }
    private val empty = context.bodyText("Select a video or adjustment clip, or move the playhead over a clip, to grade it.").apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
    }
    private val title = context.titleText()
    private val wheels = HashMap<Wheel, ColorWheelView>()
    private val masters = HashMap<Wheel, Slider>()
    private val sliderRows = HashMap<GradeSlider, com.vvfx.core.ui.PropertyRowView>()
    private val lutGroup = ChipGroup(context).apply {
        isSingleLine = true
        chipSpacingHorizontal = dp(6)
    }
    private var lutRefs: List<String?> = emptyList()
    private var targetId: String? = null

    private val scopeView = ScopeView(context).apply {
        mode = scopeMode
        onStartListening = { vm.player.refreshFrame() }
    }
    private val scopeSection = context.vertical().apply { visibility = View.GONE }
    private lateinit var scopeButton: ImageButton

    init {
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        buildControls()
    }

    private fun buildControls() {
        val head = context.horizontal()
        head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        scopeButton = context.iconButton(UiR.drawable.ic_scope, "Scopes") { setScopes(!scopesOn) }
        head.addView(scopeButton)
        head.addView(context.iconButton(UiR.drawable.ic_reset, "Reset grade") { targetId?.let { id -> vm.editGrade(id) { ColorGrade() } } })
        content.addView(head)

        val modes = ScopeView.Mode.entries
        val (modeRow, _) = context.chipRow(modes.map { it.label }, scopeMode.ordinal) { i ->
            scopeMode = modes[i]
            scopeView.mode = modes[i]
        }
        scopeSection.addView(modeRow)
        scopeSection.addView(
            scopeView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(150)).apply { topMargin = dp(8) },
        )
        content.addView(scopeSection)
        setScopes(scopesOn)

        val wheelRow = context.horizontal().apply { gravity = Gravity.TOP }
        Wheel.entries.forEach { w ->
            val col = context.vertical().apply { gravity = Gravity.CENTER_HORIZONTAL }
            col.addView(context.sectionLabel(w.label).apply { gravity = Gravity.CENTER })
            val wheel = ColorWheelView(context).apply {
                contentDescription = "${w.label} wheel"
                onChange = { x, y, final -> edit(final) { g -> setWheel(g, w, wheelOf(g, w).copy(x = x, y = y)) } }
            }
            col.addView(wheel, LinearLayout.LayoutParams(dp(92), dp(92)))
            val master = Slider(context).apply {
                valueFrom = -1f
                valueTo = 1f
                value = 0f
                contentDescription = "${w.label} master"
                addOnChangeListener { _, v, fromUser -> if (fromUser) edit(false) { g -> setWheel(g, w, wheelOf(g, w).copy(master = v)) } }
                addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                    override fun onStartTrackingTouch(slider: Slider) = Unit
                    override fun onStopTrackingTouch(slider: Slider) {
                        edit(true) { g -> setWheel(g, w, wheelOf(g, w).copy(master = slider.value)) }
                    }
                })
            }
            col.addView(master, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            wheels[w] = wheel
            masters[w] = master
            wheelRow.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        content.addView(wheelRow)

        content.addView(context.sectionLabel("LUT"))
        content.addView(
            android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(lutGroup)
            },
        )
        val lutMix = context.propertyRow(GradeSlider.LUT_INTENSITY.label, 0f, 1f, 1f, format = ::formatPercent) { v, f ->
            edit(f) { GradeSlider.LUT_INTENSITY.set(it, v) }
        }
        sliderRows[GradeSlider.LUT_INTENSITY] = lutMix
        content.addView(lutMix)

        content.addView(context.sectionLabel("Primaries"))
        GradeSlider.entries.filter { it != GradeSlider.LUT_INTENSITY }.forEach { s ->
            val row = context.propertyRow(s.label, s.min, s.max, s.default, format = formatFor(s)) { v, f -> edit(f) { g -> s.set(g, v) } }
            sliderRows[s] = row
            content.addView(row)
        }
    }

    private fun setScopes(on: Boolean) {
        scopesOn = on
        scopeButton.isSelected = on
        scopeSection.visibility = if (on) View.VISIBLE else View.GONE
        scopeView.live = on
    }

    private fun formatFor(s: GradeSlider): (Float) -> String = when (s) {
        GradeSlider.EXPOSURE -> { v -> "%+.2f".format(v) }
        GradeSlider.HUE -> { v -> "%.0f°".format(v) }
        GradeSlider.TEMPERATURE, GradeSlider.TINT -> { v -> "%+.0f".format(v * 100) }
        else -> ::formatPercent
    }

    private fun wheelOf(g: ColorGrade, w: Wheel): ColorWheel = when (w) {
        Wheel.LIFT -> g.lift
        Wheel.GAMMA -> g.gamma
        Wheel.GAIN -> g.gain
    }

    private fun setWheel(g: ColorGrade, w: Wheel, v: ColorWheel): ColorGrade = when (w) {
        Wheel.LIFT -> g.copy(lift = v)
        Wheel.GAMMA -> g.copy(gamma = v)
        Wheel.GAIN -> g.copy(gain = v)
    }

    private fun edit(final: Boolean, block: (ColorGrade) -> ColorGrade) {
        val id = targetId ?: return
        vm.editGrade(id, final, block)
    }

    private fun rebuildLuts(selected: String?) {
        val imported = lutStore.imported()
        val refs: List<String?> = listOf<String?>(null) + LutStore.builtins.map { LutRef.builtin(it) } + imported.map { it.ref }
        val labels = listOf("None") + LutStore.builtins.map { it.label } + imported.map { it.name } + "+ Import .cube"
        if (refs != lutRefs) {
            lutRefs = refs
            lutGroup.setChoices(labels, refs.indexOf(selected).coerceAtLeast(0)) { i ->
                if (i == refs.size) {
                    targetId?.let(onImportLut)
                    lutGroup.selectIndex(lutRefs.indexOf(currentLut).coerceAtLeast(0))
                } else {
                    edit(true) { it.copy(lutId = refs[i]) }
                }
            }
        } else {
            lutGroup.selectIndex(refs.indexOf(selected).coerceAtLeast(0))
        }
    }

    private var currentLut: String? = null

    override fun bind(state: EditorState, positionUs: Long) {
        val target = vm.gradeTarget(state.project)
        val grade = target?.gradeOrNull
        targetId = target?.id
        if (target == null || grade == null) {
            empty.visibility = View.VISIBLE
            scroll.visibility = View.GONE
            return
        }
        empty.visibility = View.GONE
        scroll.visibility = View.VISIBLE
        title.text = target.displayName
        Wheel.entries.forEach { w ->
            val v = wheelOf(grade, w)
            wheels[w]?.setPuck(v.x, v.y)
            masters[w]?.let { if (!it.isPressed) it.value = v.master.coerceIn(-1f, 1f) }
        }
        sliderRows.forEach { (s, row) ->
            val v = s.get(grade)
            row.setValue(v)
            row.setHighlighted(v != s.default)
        }
        currentLut = grade.lutId
        rebuildLuts(grade.lutId)
        sliderRows[GradeSlider.LUT_INTENSITY]?.isEnabled = grade.lutId != null
    }

    private companion object {
        // Remembered while the app runs, so the scopes stay as they were when the panel reopens.
        var scopesOn = false
        var scopeMode = ScopeView.Mode.WAVEFORM
    }
}
