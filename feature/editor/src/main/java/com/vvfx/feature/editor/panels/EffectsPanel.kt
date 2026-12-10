package com.vvfx.feature.editor.panels

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.vvfx.core.model.Clip
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.EffectType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.ParamSpec
import com.vvfx.core.model.effectsOrNull
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.selectIndex
import com.vvfx.core.ui.setChoices
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel

/**
 * The effect stack of the selected video or adjustment clip (or the video under the playhead):
 * a list of effect cards that run top to bottom, plus a palette to add more.
 */
class EffectsPanel(context: Context, private val vm: EditorViewModel) : EditorPanel(context) {

    private val scroll = NestedScrollView(context)
    private val content = context.vertical().apply { setPadding(dp(14), dp(4), dp(14), dp(16)) }
    private val empty = context.bodyText("Select a video or an adjustment layer, or move the playhead over a video, to add effects.").apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
    }
    private val title = context.titleText()
    private val subtitle = context.monoText()
    private val stackBox = context.vertical()
    private val stackEmpty = context.bodyText("No effects yet. Tap one below to add it.").apply { setPadding(0, dp(6), 0, dp(6)) }

    private var targetId: String? = null
    /** Card structure key (ids, types, enabled flags); cards are rebuilt only when it changes. */
    private var stackKey: String? = null
    private val paramRows = HashMap<String, PropertyRowView>()
    private val mirrorGroups = HashMap<String, ChipGroup>()

    init {
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        content.addView(title)
        content.addView(subtitle)
        content.addView(context.sectionLabel("Stack · runs top to bottom"))
        content.addView(stackEmpty)
        content.addView(stackBox)
        content.addView(context.sectionLabel("Add effect"))
        val palette = ChipGroup(context).apply { chipSpacingHorizontal = dp(6); chipSpacingVertical = dp(2) }
        EffectType.entries.forEach { type ->
            palette.addView(
                Chip(context).apply {
                    text = type.label
                    isCheckable = false
                    setChipIconResource(UiR.drawable.ic_add)
                    chipIconSize = dp(14f).toFloat()
                    pressScale()
                    setOnClickListener { targetId?.let { vm.addEffect(it, type) } }
                },
            )
        }
        content.addView(palette)
    }

    override fun bind(state: EditorState, positionUs: Long) {
        val target: Clip? = vm.gradeTarget(state.project)
        val effects = target?.effectsOrNull
        empty.visibility = if (target == null) View.VISIBLE else View.GONE
        scroll.visibility = if (target == null) View.GONE else View.VISIBLE
        if (target == null || effects == null) {
            targetId = null
            return
        }
        if (target.id != targetId) {
            targetId = target.id
            stackKey = null
            scroll.scrollTo(0, 0)
        }
        title.text = target.displayName
        subtitle.text = when (target) {
            is EffectClip -> "Adjustment layer · affects everything below it"
            is MediaClip -> if (state.selectedClipId == target.id) "Video clip" else "Video at the playhead"
            else -> ""
        }
        val key = effects.joinToString(";") { "${it.id}:${it.type}:${it.enabled}" } + "#" + effects.size
        if (key != stackKey) {
            stackKey = key
            rebuildCards(target.id, effects)
        }
        stackEmpty.visibility = if (effects.isEmpty()) View.VISIBLE else View.GONE
        effects.forEach { e ->
            e.type.params.forEach { spec ->
                paramRows["${e.id}/${spec.key}"]?.let { row ->
                    val v = e.param(spec.key)
                    row.setValue(v)
                    row.setHighlighted(v != spec.default)
                }
                mirrorGroups["${e.id}/${spec.key}"]?.selectIndex(e.param(spec.key).toInt())
            }
        }
    }

    private fun rebuildCards(clipId: String, effects: List<Effect>) {
        stackBox.removeAllViews()
        paramRows.clear()
        mirrorGroups.clear()
        effects.forEachIndexed { index, effect -> stackBox.addView(card(clipId, effect, index, effects.size)) }
    }

    private fun card(clipId: String, effect: Effect, index: Int, count: Int): View {
        val card = context.vertical().apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(VvfxColors.BG_ELEVATED)
                setStroke(dp(1), VvfxColors.BORDER)
            }
            setPadding(dp(12), dp(4), dp(4), dp(8))
            alpha = if (effect.enabled) 1f else 0.6f
        }
        val head = context.horizontal()
        val name = context.bodyText("${index + 1}. ${effect.type.label}", VvfxColors.TEXT_PRIMARY)
        head.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(
            MaterialSwitch(context).apply {
                isChecked = effect.enabled
                contentDescription = "${effect.type.label} on"
                setOnCheckedChangeListener { _, _ -> vm.toggleEffect(clipId, effect.id) }
            },
        )
        val up = context.iconButton(UiR.drawable.ic_keyframe_prev, "Move ${effect.type.label} up") { vm.moveEffect(clipId, effect.id, -1) }
            .apply { rotation = 90f; isEnabled = index > 0; alpha = if (index > 0) 1f else 0.35f }
        val down = context.iconButton(UiR.drawable.ic_keyframe_next, "Move ${effect.type.label} down") { vm.moveEffect(clipId, effect.id, 1) }
            .apply { rotation = 90f; isEnabled = index < count - 1; alpha = if (index < count - 1) 1f else 0.35f }
        head.addView(up)
        head.addView(down)
        head.addView(context.iconButton(UiR.drawable.ic_reset, "Reset ${effect.type.label}") { vm.resetEffect(clipId, effect.id) })
        head.addView(context.iconButton(UiR.drawable.ic_delete, "Remove ${effect.type.label}") { vm.removeEffect(clipId, effect.id) })
        card.addView(head)

        effect.type.params.forEach { spec -> card.addView(paramControl(clipId, effect, spec)) }
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        return card
    }

    private fun paramControl(clipId: String, effect: Effect, spec: ParamSpec): View {
        if (effect.type == EffectType.MIRROR && spec.key == "mode") {
            val group = ChipGroup(context).apply {
                isSingleLine = false
                chipSpacingHorizontal = dp(6)
                setChoices(EffectType.mirrorModes, effect.param("mode").toInt()) { i ->
                    vm.setEffectParam(clipId, effect.id, "mode", i.toFloat(), true)
                }
            }
            mirrorGroups["${effect.id}/${spec.key}"] = group
            return group
        }
        val row = context.propertyRow(spec.label, spec.min, spec.max, spec.default, spec.steps, format = { formatParam(spec, it) }) { v, f ->
            vm.setEffectParam(clipId, effect.id, spec.key, v, f)
        }
        row.setKeyframeState(PropertyRowView.KeyframeState.HIDDEN)
        paramRows["${effect.id}/${spec.key}"] = row
        return row
    }

    private fun formatParam(spec: ParamSpec, v: Float): String = when {
        spec.key == "hue" -> "%.0f°".format(v)
        spec.max <= 2f -> "%.2f".format(v)
        else -> "%.0f".format(v)
    }
}
