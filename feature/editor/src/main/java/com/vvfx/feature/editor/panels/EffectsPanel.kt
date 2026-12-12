package com.vvfx.feature.editor.panels

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.core.widget.TextViewCompat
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
import com.vvfx.core.model.Looks
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.ParamSpec
import com.vvfx.core.model.effectsOrNull
import com.vvfx.core.model.keyframeTimes
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.selectIndex
import com.vvfx.core.ui.setChoices
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel
import com.vvfx.feature.editor.SavedPreset
import com.vvfx.feature.effects.FxThumbnailer
import com.vvfx.core.model.EffectStack
import com.vvfx.core.model.PresetImport
import android.widget.HorizontalScrollView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * The effect stack of the selected video or adjustment clip (or the video under the playhead):
 * a list of effect cards that run top to bottom, plus a palette to add more.
 *
 * Every continuous setting has a keyframe diamond, like the stopwatch in a compositor's effect
 * controls: tap it to set a keyframe at the playhead (or remove the one there), long-press it to
 * stop animating. Once a setting is animated, moving its slider sets a keyframe at the playhead.
 * Tapping a card selects it (highlighted).
 */
@OptIn(UnstableApi::class)
class EffectsPanel(
    context: Context,
    private val vm: EditorViewModel,
    private val onImportPreset: () -> Unit,
    private val onShowPresetLog: () -> Unit,
    private val onOpenSavedPreset: (SavedPreset) -> Unit,
    private val onSavedPresetMenu: (SavedPreset, View) -> Unit,
) : EditorPanel(context) {

    private val thumbs = FxThumbnailer.get(context)
    private val scope = MainScope()
    private val savedRow = context.horizontal()
    private val savedScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(savedRow)
    }
    private val savedTiles = HashMap<String, FxTile>()

    private val scroll = NestedScrollView(context)
    private val content = context.vertical().apply { setPadding(dp(14), dp(4), dp(14), dp(16)) }
    private val empty = context.vertical().apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
        addView(
            context.bodyText("Select a clip").apply { gravity = Gravity.CENTER },
        )
        addView(
            presetActions(context).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12) },
        )
    }
    private val title = context.titleText()
    private val subtitle = context.monoText()
    private val stackBox = context.vertical()
    private val stackEmpty = context.bodyText("No effects").apply { setPadding(0, dp(6), 0, dp(6)) }
    private val keyframeBar = context.horizontal()
    private val keyframeInfo = context.monoText()

    private var targetId: String? = null
    /** Card structure key (ids, types, enabled flags); cards are rebuilt only when it changes. */
    private var stackKey: String? = null
    private val paramRows = HashMap<String, PropertyRowView>()
    private val mirrorGroups = HashMap<String, ChipGroup>()
    private val curveViews = HashMap<String, CurveView>()
    private val cards = HashMap<String, LinearLayout>()
    private val cardTitles = HashMap<String, android.widget.TextView>()
    private var selectedEffectId: String? = null

    init {
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        content.addView(title)
        content.addView(subtitle)
        content.addView(context.sectionLabel("Stack"))
        keyframeBar.addView(context.iconButton(UiR.drawable.ic_keyframe_prev, "Previous keyframe") { targetId?.let { vm.jumpKeyframe(it, forward = false) } })
        keyframeBar.addView(keyframeInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        keyframeBar.addView(context.iconButton(UiR.drawable.ic_keyframe_next, "Next keyframe") { targetId?.let { vm.jumpKeyframe(it, forward = true) } })
        keyframeBar.addView(context.iconButton(UiR.drawable.ic_graph, "Graph editor") { targetId?.let { vm.openGraphForClip(it) } })
        keyframeInfo.gravity = Gravity.CENTER
        content.addView(keyframeBar)
        content.addView(stackEmpty)
        content.addView(stackBox)
        content.addView(context.sectionLabel("My presets"))
        content.addView(presetActions(context))
        content.addView(savedScroll.withMargins(top = dp(6)))
        content.addView(context.sectionLabel("v_ effects"))
        content.addView(palette(EffectType.vEffects))
        content.addView(context.sectionLabel("Built-in effects"))
        content.addView(palette(EffectType.entries - EffectType.vEffects.toSet()))
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
    }

    /** Shows the presets kept in the app, each pictured at its strongest moment. */
    fun setSavedPresets(presets: List<SavedPreset>) {
        savedRow.removeAllViews()
        savedScroll.visibility = if (presets.isEmpty()) View.GONE else View.VISIBLE
        presets.forEach { saved ->
            val tile = savedTiles.getOrPut(saved.id) { FxTile(context, saved.name).also { loadPresetThumb(saved, it) } }
            tile.setLabel(saved.name)
            tile.setOnClickListener { onOpenSavedPreset(saved) }
            tile.setOnLongClickListener { onSavedPresetMenu(saved, it); true }
            (tile.parent as? ViewGroup)?.removeView(tile)
            savedRow.addView(tile, tileParams())
        }
    }

    private fun loadPresetThumb(saved: SavedPreset, tile: FxTile) {
        tile.show(thumbs.sample)
        scope.launch {
            val preset = vm.readSavedPreset(saved.id).getOrNull() ?: return@launch
            val effects = PresetImport.convert(preset).effects
            tile.show(thumbs.render(effects, EffectStack.liveliestTime(effects)))
        }
    }

    private fun tileParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginEnd = dp(8)
        gravity = Gravity.TOP // pictures line up when a name takes two lines
    }

    /** Import an .ffx, and the log of effects presets asked for that VVFX doesn't have yet. */
    private fun presetActions(context: Context): ChipGroup = ChipGroup(context).apply {
        chipSpacingHorizontal = dp(6)
        addView(actionChip(context, "Import .ffx preset", UiR.drawable.ic_add, onImportPreset))
        addView(actionChip(context, "Import log", null, onShowPresetLog))
    }

    private fun actionChip(context: Context, label: String, icon: Int?, onClick: () -> Unit) = Chip(context).apply {
        text = label
        isCheckable = false
        icon?.let { setChipIconResource(it); chipIconSize = dp(14f).toFloat() }
        pressScale()
        setOnClickListener { onClick() }
    }

    /** A scrolling row of effects, each pictured on the sample with its default settings. */
    private fun palette(types: List<EffectType>): View {
        val row = context.horizontal()
        types.forEach { type ->
            val tile = FxTile(context, type.label)
            tile.setOnClickListener { targetId?.let { vm.addEffect(it, type) } }
            row.addView(tile, tileParams())
            val effects = EffectStack.add(emptyList(), type, "thumb").map { it.copy(params = it.params + EffectType.thumbnailParams(type)) }
            val cached = thumbs.cached(effects, THUMB_TIME_US)
            if (cached != null) {
                tile.show(cached)
            } else {
                tile.show(thumbs.sample)
                scope.launch { tile.show(thumbs.render(effects, THUMB_TIME_US)) }
            }
        }
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }.withMargins(top = dp(6))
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
            is CompClip -> if (state.selectedClipId == target.id) "Compound clip" else "Compound clip at the playhead"
            else -> ""
        }
        val key = effects.joinToString(";") { "${it.id}:${it.type}:${it.enabled}" } + "#" + effects.size
        if (key != stackKey) {
            stackKey = key
            rebuildCards(target.id, effects)
        }
        stackEmpty.visibility = if (effects.isEmpty()) View.VISIBLE else View.GONE
        val local = (positionUs - target.startUs).coerceIn(0, target.durationUs)
        val inside = positionUs >= target.startUs && positionUs <= target.endUs
        val kfCount = target.keyframeTimes().size
        keyframeBar.visibility = if (effects.isEmpty()) View.GONE else View.VISIBLE
        keyframeInfo.text = when {
            !inside -> "Playhead is outside this clip"
            kfCount == 0 -> "Tap ◇ next to a setting to keyframe it"
            else -> "$kfCount keyframe time${if (kfCount == 1) "" else "s"} · ◀ ▶ to jump"
        }
        effects.forEach { e ->
            curveViews[e.id]?.takeIf { !it.isEditing }?.let { v -> Looks.curveChannels.forEach { v.set(it, Looks.curvePoints(e, it)) } }
            e.type.params.forEach { spec ->
                paramRows["${e.id}/${spec.key}"]?.let { row ->
                    val property = e.property(spec.key)
                    val v = property.valueAt(local)
                    row.setValue(v)
                    row.setHighlighted(v != spec.default || property.isAnimated)
                    row.setKeyframeState(
                        when {
                            !spec.animatable -> PropertyRowView.KeyframeState.HIDDEN
                            property.keyframeNear(local) != null -> PropertyRowView.KeyframeState.ON_KEYFRAME
                            property.isAnimated -> PropertyRowView.KeyframeState.ANIMATED
                            else -> PropertyRowView.KeyframeState.STATIC
                        },
                    )
                }
                mirrorGroups["${e.id}/${spec.key}"]?.selectIndex((e.param(spec.key) - spec.min).toInt())
            }
        }
        styleCards(effects)
    }

    private fun selectEffect(effectId: String) {
        selectedEffectId = effectId
        targetId?.let { id -> vm.project?.clip(id)?.effectsOrNull?.let(::styleCards) }
    }

    /**
     * Selected effect: a white bar down its left edge and a white title. Animated effects get the
     * amber keyframe diamond after their name (shape plus colour, so it reads without hue too).
     */
    private fun styleCards(effects: List<Effect>) {
        effects.forEach { e ->
            val card = cards[e.id] ?: return@forEach
            val selected = e.id == selectedEffectId
            (card.background as? SectionBackground)?.selected = selected
            cardTitles[e.id]?.apply {
                setTextColor(if (selected) VvfxColors.ACCENT else VvfxColors.TEXT_PRIMARY)
                val diamond = if (e.isAnimated) {
                    androidx.core.content.ContextCompat.getDrawable(context, UiR.drawable.ic_keyframe_filled)?.mutate()?.apply {
                        setTint(VvfxColors.KEYFRAME)
                        setBounds(0, 0, dp(12), dp(12))
                    }
                } else {
                    null
                }
                setCompoundDrawablesRelative(null, null, diamond, null)
                compoundDrawablePadding = dp(6)
            }
        }
    }

    /** Flat effect section: a hairline above (except the first) and a selection bar on the left. */
    private class SectionBackground(private val first: Boolean, private val px: (Float) -> Float) : android.graphics.drawable.Drawable() {
        var selected = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidateSelf()
                }
            }
        private val paint = android.graphics.Paint()

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (!first) {
                paint.color = VvfxColors.BORDER
                canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + px(1f), paint)
            }
            if (selected) {
                paint.color = VvfxColors.ACCENT
                canvas.drawRect(b.left.toFloat(), b.top + px(10f), b.left + px(3f), b.bottom - px(10f), paint)
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun rebuildCards(clipId: String, effects: List<Effect>) {
        stackBox.removeAllViews()
        paramRows.clear()
        mirrorGroups.clear()
        curveViews.clear()
        cards.clear()
        cardTitles.clear()
        if (effects.none { it.id == selectedEffectId }) selectedEffectId = effects.lastOrNull()?.id
        effects.forEachIndexed { index, effect -> stackBox.addView(card(clipId, effect, index, effects.size)) }
    }

    private fun card(clipId: String, effect: Effect, index: Int, count: Int): View {
        val card = context.vertical().apply {
            background = SectionBackground(index == 0) { dp(it) }
            setPadding(dp(12), dp(8), 0, dp(12))
            alpha = if (effect.enabled) 1f else 0.6f
            isClickable = true
            setOnClickListener { selectEffect(effect.id) }
        }
        cards[effect.id] = card
        val head = context.horizontal()
        val name = context.bodyText("${index + 1}  ${effect.type.label}", VvfxColors.TEXT_PRIMARY).apply {
            TextViewCompat.setTextAppearance(this, UiR.style.TextAppearance_Vvfx_Title)
        }
        cardTitles[effect.id] = name
        name.setOnClickListener { selectEffect(effect.id) }
        head.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(
            MaterialSwitch(context).apply {
                isChecked = effect.enabled
                contentDescription = "${effect.type.label} on"
                setOnCheckedChangeListener { _, _ -> vm.toggleEffect(clipId, effect.id) }
            },
        )
        val up = context.iconButton(UiR.drawable.ic_chevron_up, "Move ${effect.type.label} up") { vm.moveEffect(clipId, effect.id, -1) }
            .apply { isEnabled = index > 0; alpha = if (index > 0) 1f else 0.3f }
        val down = context.iconButton(UiR.drawable.ic_chevron_down, "Move ${effect.type.label} down") { vm.moveEffect(clipId, effect.id, 1) }
            .apply { isEnabled = index < count - 1; alpha = if (index < count - 1) 1f else 0.3f }
        head.addView(up)
        head.addView(down)
        head.addView(context.iconButton(UiR.drawable.ic_reset, "Reset ${effect.type.label}") { vm.resetEffect(clipId, effect.id) })
        head.addView(context.iconButton(UiR.drawable.ic_delete, "Remove ${effect.type.label}") { vm.removeEffect(clipId, effect.id) })
        card.addView(head)

        effect.type.params.filterNot { it.hidden }.forEach { spec -> card.addView(paramControl(clipId, effect, spec)) }
        if (effect.type == EffectType.V_LOOKS) card.addView(curvesEditor(clipId, effect))
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return card
    }

    /** v_Looks' curves: a channel switch and the curve itself. */
    private fun curvesEditor(clipId: String, effect: Effect): View {
        val box = context.vertical().apply { setPadding(0, dp(8), dp(12), 0) }
        box.addView(context.sectionLabel("Curves"))
        val curve = CurveView(context).apply {
            Looks.curveChannels.forEach { set(it, Looks.curvePoints(effect, it)) }
            onChange = { ch, pts, final ->
                selectedEffectId = effect.id
                vm.setEffectParams(clipId, effect.id, Looks.curveParams(ch, pts), final)
            }
        }
        val names = listOf("Master", "Red", "Green", "Blue")
        box.addView(
            ChipGroup(context).apply {
                isSingleLine = true
                chipSpacingHorizontal = dp(6)
                setChoices(names, 0) { i -> curve.channel = Looks.curveChannels[i] }
            },
        )
        box.addView(curve, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        curveViews[effect.id] = curve
        return box
    }

    private fun paramControl(clipId: String, effect: Effect, spec: ParamSpec): View {
        val choices = EffectType.choices(effect.type, spec.key)
        if (choices != null && choices.size <= 4 && choices.first() != "Off") {
            val group = ChipGroup(context).apply {
                isSingleLine = false
                chipSpacingHorizontal = dp(6)
                setChoices(choices, (effect.param(spec.key) - spec.min).toInt()) { i ->
                    selectedEffectId = effect.id
                    vm.setEffectParam(clipId, effect.id, spec.key, spec.min + i, true)
                }
            }
            mirrorGroups["${effect.id}/${spec.key}"] = group
            return group
        }
        val row = context.propertyRow(spec.label, spec.min, spec.max, spec.default, spec.steps, format = { formatParam(effect.type, spec, it) }) { v, f ->
            selectedEffectId = effect.id
            vm.setEffectParam(clipId, effect.id, spec.key, v, f)
        }
        if (spec.animatable) {
            row.setKeyframeState(PropertyRowView.KeyframeState.STATIC)
            row.onKeyframeClick = {
                selectEffect(effect.id)
                vm.toggleEffectKeyframe(clipId, effect.id, spec.key)
            }
            row.onKeyframeLongClick = { vm.clearEffectKeyframes(clipId, effect.id, spec.key) }
        } else {
            row.setKeyframeState(PropertyRowView.KeyframeState.HIDDEN)
        }
        paramRows["${effect.id}/${spec.key}"] = row
        return row
    }

    private fun formatParam(type: EffectType, spec: ParamSpec, v: Float): String = when {
        EffectType.choices(type, spec.key) != null -> EffectType.choices(type, spec.key)!!.getOrElse((v - spec.min).toInt()) { "%.0f".format(v) }
        spec.key == "hue" || spec.key.endsWith("Direction") || spec.key == "rotation" || spec.key == "rotate" -> "%.0f°".format(v)
        spec.max <= 2f -> "%.2f".format(v)
        else -> "%.0f".format(v)
    }

    private companion object {
        /** Animated built-ins (shake, flicker) are pictured a little way in, not at their first frame. */
        const val THUMB_TIME_US = 400_000L
    }
}
