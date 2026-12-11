package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.vvfx.core.model.AnimatedProperty
import com.vvfx.core.model.Clip
import com.vvfx.core.model.ClipProperties
import com.vvfx.core.model.Easing
import com.vvfx.core.model.KeyframeEase
import com.vvfx.core.model.PropertyRef
import com.vvfx.core.model.TemporalEase
import com.vvfx.core.model.TransformProperty
import com.vvfx.core.model.effectsOrNull
import com.vvfx.core.model.keyframeTimes
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.selectIndex
import com.vvfx.core.ui.setChoices
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel
import com.vvfx.feature.editor.graph.GraphEditorView
import kotlin.math.abs

/**
 * The graph editor for the selected clip: pick one of its animated properties, then shape its
 * value graph or speed graph. Keyframes and bezier handles are dragged on the graph; the bottom
 * bar has one-tap eases for the selected keyframe (Easy ease, Ease in, Ease out, Linear, Hold).
 */
class GraphPanel(context: Context, private val vm: EditorViewModel) : EditorPanel(context) {

    private val root = context.vertical()
    private val empty = context.bodyText().apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
    }
    private val propertyGroup = ChipGroup(context).apply {
        isSingleLine = true
        isSingleSelection = true
        chipSpacingHorizontal = dp(6)
    }
    private val modeGroup = ChipGroup(context).apply {
        isSingleLine = true
        chipSpacingHorizontal = dp(4)
        setChoices(listOf("Value", "Speed"), 0) { i ->
            graph.mode = if (i == 0) GraphEditorView.Mode.VALUE else GraphEditorView.Mode.SPEED
        }
    }
    private val graph = GraphEditorView(context)
    private val readout = context.monoText().apply {
        setSingleLine()
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val easeButtons = mutableListOf<View>()
    private val deleteButton = context.iconButton(UiR.drawable.ic_delete, "Delete keyframe") { deleteSelected() }

    private var clip: Clip? = null
    private var properties: List<AnimatedProperty> = emptyList()
    private var propertyKey: String? = null
    private var ref: PropertyRef? = null
    private var positionUs = 0L

    init {
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        root.setPadding(dp(10), dp(2), dp(10), dp(4))

        val top = context.horizontal()
        val propertyScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(propertyGroup)
        }
        top.addView(propertyScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(modeGroup, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        root.addView(top)

        root.addView(readout, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })

        graph.contentDescription = "Graph editor"
        root.addView(graph, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val bar = context.horizontal()
        bar.addView(context.iconButton(UiR.drawable.ic_keyframe_prev, "Previous keyframe") { stepKeyframe(-1) })
        bar.addView(context.iconButton(UiR.drawable.ic_keyframe_next, "Next keyframe") { stepKeyframe(1) })
        val easeRow = context.horizontal()
        KeyframeEase.entries.forEach { kind ->
            val chip = Chip(context).apply {
                text = kind.label
                isCheckable = false
                pressScale()
                setOnClickListener { applyEase(kind) }
            }
            easeButtons += chip
            easeRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        val easeScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(easeRow)
        }
        bar.addView(easeScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(deleteButton)
        root.addView(bar)

        graph.listener = object : GraphEditorView.Listener {
            override fun onKeyframeDragged(index: Int, timeUs: Long, value: Float, final: Boolean) {
                val c = clip ?: return
                val r = ref ?: return
                vm.moveGraphKeyframe(c.id, r, index, timeUs, value, final)
            }

            override fun onEaseDragged(index: Int, side: GraphEditorView.Side, ease: TemporalEase, final: Boolean) {
                val c = clip ?: return
                val r = ref ?: return
                vm.setGraphEase(c.id, r, index, outgoing = side == GraphEditorView.Side.OUT, ease = ease, final = final)
            }

            override fun onKeyframeSelected(index: Int?) = updateReadout()

            override fun onSeek(localUs: Long) {
                val c = clip ?: return
                vm.pause()
                vm.seekTo(c.startUs + localUs)
            }

            override fun onDragActive(active: Boolean) {
                if (active) vm.pause()
            }
        }
    }

    override fun bind(state: EditorState, positionUs: Long) {
        this.positionUs = positionUs
        val p = state.project
        val c = state.selectedClip
        clip = c
        properties = c?.let(ClipProperties::animated).orEmpty()
        if (c == null || properties.isEmpty()) {
            empty.text = when {
                c == null -> "Select a clip, or tap the graph switch on a layer, to edit its animation curves."
                c.effectsOrNull.isNullOrEmpty() && c.keyframeTimes().isEmpty() ->
                    "${c.displayName} has no keyframes yet. Tap ◇ next to a transform property or an effect setting to animate it, then shape it here."
                else -> "${c.displayName} has no keyframes yet. Tap ◇ next to a property to animate it."
            }
            empty.visibility = View.VISIBLE
            root.visibility = View.GONE
            ref = null
            propertyKey = null
            graph.setData(null, c?.durationUs ?: 1L, 0L, p?.fps ?: 30, VvfxColors.ACCENT, { "%.2f".format(it) }, null)
            return
        }
        empty.visibility = View.GONE
        root.visibility = View.VISIBLE

        // Rebuild the property chips when the set of animated properties changes.
        val key = c.id + "|" + properties.joinToString(",") { it.ref.toString() }
        if (key != propertyKey) {
            propertyKey = key
            if (ref == null || properties.none { it.ref == ref }) {
                ref = properties.first().ref
                graph.selectedIndex = null
            }
            propertyGroup.setChoices(properties.map { it.label }, properties.indexOfFirst { it.ref == ref }) { i ->
                val next = properties.getOrNull(i)?.ref ?: return@setChoices
                if (next != ref) {
                    ref = next
                    graph.selectedIndex = null
                    refresh()
                }
            }
        } else {
            propertyGroup.selectIndex(properties.indexOfFirst { it.ref == ref })
        }
        refresh()
    }

    private fun current(): AnimatedProperty? = properties.firstOrNull { it.ref == ref }

    private fun refresh() {
        val c = clip ?: return
        val prop = current() ?: return
        val local = (positionUs - c.startUs).coerceIn(0, c.durationUs)
        graph.setData(
            property = prop.property,
            durationUs = c.durationUs,
            playheadLocalUs = local,
            fps = vm.project?.fps ?: 30,
            color = colorFor(prop.ref),
            format = formatFor(prop.ref),
            identity = c.id to prop.ref,
        )
        updateReadout()
    }

    private fun updateReadout() {
        val prop = current()
        val c = clip
        if (prop == null || c == null) return
        val kfs = prop.property.keyframes
        val sel = graph.selectedIndex?.takeIf { it in kfs.indices }
        val fmt = formatFor(prop.ref)
        val local = (positionUs - c.startUs).coerceIn(0, c.durationUs)
        readout.text = if (sel == null) {
            "${prop.label} · ${fmt(prop.property.valueAt(local))} at playhead · tap a keyframe to edit its ease"
        } else {
            val k = kfs[sel]
            val parts = mutableListOf("Key ${sel + 1}/${kfs.size}", "%.2fs".format(k.timeUs / 1e6), fmt(k.value))
            if (sel > 0 && kfs[sel - 1].easing != Easing.HOLD) {
                val e = prop.property.segmentHandles(sel - 1).second
                parts += "in ${fmt(e.speed)}/s ${"%.0f".format(e.influence * 100)}%"
            }
            if (k.easing == Easing.HOLD) {
                parts += "hold"
            } else if (sel < kfs.lastIndex) {
                val e = prop.property.segmentHandles(sel).first
                parts += "out ${fmt(e.speed)}/s ${"%.0f".format(e.influence * 100)}%"
            }
            parts.joinToString(" · ")
        }
        val hasSel = sel != null
        easeButtons.forEach { it.isEnabled = hasSel; it.alpha = if (hasSel) 1f else 0.4f }
        deleteButton.isEnabled = hasSel
        deleteButton.alpha = if (hasSel) 1f else 0.4f
    }

    /** Selects the previous/next keyframe and moves the playhead to it. */
    private fun stepKeyframe(dir: Int) {
        val c = clip ?: return
        val kfs = current()?.property?.keyframes ?: return
        if (kfs.isEmpty()) return
        val local = (positionUs - c.startUs).coerceIn(0, c.durationUs)
        val idx = graph.selectedIndex
        val next = when {
            idx != null -> (idx + dir).coerceIn(0, kfs.lastIndex)
            dir > 0 -> kfs.indexOfFirst { it.timeUs > local + 1_000 }.takeIf { it >= 0 } ?: kfs.lastIndex
            else -> kfs.indexOfLast { it.timeUs < local - 1_000 }.takeIf { it >= 0 } ?: 0
        }
        graph.selectedIndex = next
        vm.pause()
        vm.seekTo(c.startUs + kfs[next].timeUs)
        updateReadout()
    }

    private fun applyEase(kind: KeyframeEase) {
        val c = clip ?: return
        val r = ref ?: return
        val i = graph.selectedIndex ?: return
        vm.applyGraphEase(c.id, r, i, kind)
    }

    private fun deleteSelected() {
        val c = clip ?: return
        val r = ref ?: return
        val i = graph.selectedIndex ?: return
        graph.selectedIndex = null
        vm.deleteGraphKeyframe(c.id, r, i)
    }

    private fun colorFor(ref: PropertyRef): Int = when (ref) {
        is PropertyRef.TransformProp -> when (ref.property) {
            TransformProperty.POSITION_X -> VvfxColors.RED
            TransformProperty.POSITION_Y -> VvfxColors.CLIP_AUDIO_EDGE
            TransformProperty.SCALE -> VvfxColors.ACCENT
            TransformProperty.ROTATION -> VvfxColors.AMBER
            TransformProperty.OPACITY -> VvfxColors.CLIP_TEXT_EDGE
        }
        is PropertyRef.EffectParam -> VvfxColors.ACCENT
    }

    private fun formatFor(ref: PropertyRef): (Float) -> String = when (ref) {
        is PropertyRef.TransformProp -> when (ref.property) {
            TransformProperty.POSITION_X, TransformProperty.POSITION_Y -> { v -> "%.0f%%".format(v * 100) }
            TransformProperty.SCALE -> { v -> "%.2f×".format(v) }
            TransformProperty.ROTATION -> { v -> "%.0f°".format(v) }
            TransformProperty.OPACITY -> { v -> "%.0f%%".format(v * 100) }
        }
        is PropertyRef.EffectParam -> {
            val spec = clip?.effectsOrNull?.firstOrNull { it.id == ref.effectId }?.type?.params?.firstOrNull { it.key == ref.key }
            when {
                ref.key == "hue" -> { v -> "%.0f°".format(v) }
                spec != null && spec.max - spec.min <= 2f -> { v -> "%.2f".format(v) }
                else -> { v -> if (abs(v) < 10f) "%.1f".format(v) else "%.0f".format(v) }
            }
        }
    }
}
