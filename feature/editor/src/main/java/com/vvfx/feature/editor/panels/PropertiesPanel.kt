package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Clip
import com.vvfx.core.model.Easing
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.FontStyle
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.TextAlign
import com.vvfx.core.model.TextAnimation
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.Transform
import com.vvfx.core.model.TransformProperty
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.selectIndex
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel

/**
 * Timeline-mode panel: properties of the selected clip (transform with keyframes, audio, fades,
 * text styling), or project settings when nothing is selected.
 */
class PropertiesPanel(
    context: Context,
    private val vm: EditorViewModel,
    private val onEditText: (clipId: String) -> Unit,
) : EditorPanel(context) {

    private val scroll = NestedScrollView(context).apply { isFillViewport = true }
    private val content = context.vertical().apply { setPadding(dp(14), dp(6), dp(14), dp(16)) }

    /** Rebuild the controls only when the selected clip or its kind changes. */
    private var builtFor: String? = null
    private var updaters = mutableListOf<(EditorState, Clip?, Long) -> Unit>()

    init {
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun bind(state: EditorState, positionUs: Long) {
        val clip = state.selectedClip
        val key = clip?.let { it.id + ":" + it::class.simpleName } ?: "project"
        if (key != builtFor) {
            builtFor = key
            content.removeAllViews()
            updaters.clear()
            when (clip) {
                null -> buildProject()
                is MediaClip -> buildMedia(clip)
                is TextClip -> buildText(clip)
                is AudioClip -> buildAudio(clip)
                is EffectClip -> buildEffect(clip)
            }
            scroll.scrollTo(0, 0)
        }
        updaters.forEach { it(state, clip, positionUs) }
    }

    // region Sections -------------------------------------------------------------------------------

    private fun header(title: String, subtitle: (EditorState, Clip?) -> String) {
        val t = context.titleText(title)
        val sub = context.monoText()
        content.addView(t)
        content.addView(sub)
        updaters += { s, c, _ ->
            t.text = c?.displayName ?: s.project?.name ?: title
            sub.text = subtitle(s, c)
        }
    }

    private fun buildProject() {
        header("Project") { s, _ ->
            val p = s.project
            if (p == null) "" else "${p.canvas.label} · ${p.fps} fps · ${TimeFormat.short(p.durationUs)}"
        }
        content.addView(context.sectionLabel("Canvas"))
        val canvases = Canvas.entries
        val (row, group) = context.chipRow(canvases.map { it.label }, 0) { vm.setCanvas(canvases[it]) }
        content.addView(row)
        updaters += { s, _, _ -> s.project?.let { group.selectIndex(canvases.indexOf(it.canvas)) } }
        content.addView(
            context.bodyText("Tap a clip on the timeline to edit it. Long-press a clip to move it, drag its handles to trim, pinch the timeline to zoom.")
                .withMargins(top = dp(14)),
        )
    }

    private fun buildMedia(clip: MediaClip) {
        header(clip.displayName) { _, c -> (c as? MediaClip)?.let { "Video · ${TimeFormat.short(it.durationUs)} · ${it.width}×${it.height}" }.orEmpty() }
        transformSection(clip.id)
        if (clip.hasAudio) {
            content.addView(context.sectionLabel("Audio"))
            val volume = context.propertyRow("Volume", 0f, 2f, 1f, format = ::formatPercent) { v, f -> vm.setClipVolume(clip.id, v, f) }
            content.addView(volume)
            val (muteRow, muteGroup) = context.chipRow(listOf("Sound on", "Muted"), 0) { vm.setClipMuted(clip.id, it == 1) }
            content.addView(muteRow)
            updaters += { _, c, _ ->
                (c as? MediaClip)?.let {
                    volume.setValue(it.volume)
                    volume.setHighlighted(it.volume != 1f)
                    muteGroup.selectIndex(if (it.muted) 1 else 0)
                }
            }
        }
        fadeSection(clip.id, clip.durationUs)
    }

    private fun buildAudio(clip: AudioClip) {
        header(clip.displayName) { _, c -> (c as? AudioClip)?.let { "Audio · ${TimeFormat.short(it.durationUs)}" }.orEmpty() }
        content.addView(context.sectionLabel("Audio"))
        val volume = context.propertyRow("Volume", 0f, 2f, 1f, format = ::formatPercent) { v, f -> vm.setClipVolume(clip.id, v, f) }
        content.addView(volume)
        updaters += { _, c, _ -> (c as? AudioClip)?.let { volume.setValue(it.volume); volume.setHighlighted(it.volume != 1f) } }
        fadeSection(clip.id, clip.durationUs)
        content.addView(context.bodyText("Layer volume, pan, mute and solo are in the Audio tab.").withMargins(top = dp(10)))
    }

    private fun buildEffect(clip: EffectClip) {
        header(clip.displayName) { _, c -> c?.let { "Adjustment · ${TimeFormat.short(it.durationUs)}" }.orEmpty() }
        content.addView(
            context.bodyText(
                "Everything under this clip on the main layer gets its grade and effects. " +
                    "Open the Color tab to grade it and the Node Graph tab to add blur, glow, grain and more.",
            ).withMargins(top = dp(10)),
        )
    }

    private fun buildText(clip: TextClip) {
        header(clip.displayName) { _, c -> c?.let { "Text · ${TimeFormat.short(it.durationUs)}" }.orEmpty() }
        val edit = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Edit text"
            setIconResource(UiR.drawable.ic_edit)
            setOnClickListener { onEditText(clip.id) }
        }
        content.addView(edit.withMargins(top = dp(8)))

        content.addView(context.sectionLabel("Font"))
        val fonts = FontStyle.entries
        val (fontRow, fontGroup) = context.chipRow(fonts.map { it.label }, 0) { i -> vm.setTextStyle(clip.id) { it.copy(font = fonts[i]) } }
        content.addView(fontRow)

        val size = context.propertyRow("Size", 0.02f, 0.2f, 0.055f, format = { "%.1f".format(it * 100) }) { v, f ->
            vm.setTextStyle(clip.id, f) { it.copy(size = v) }
        }
        content.addView(size)

        content.addView(context.sectionLabel("Color"))
        val swatches = SwatchRow(context, TEXT_COLORS) { color -> vm.setTextStyle(clip.id) { it.copy(color = color) } }
        content.addView(swatches)

        content.addView(context.sectionLabel("Style"))
        val (bgRow, bgGroup) = context.chipRow(listOf("Plain", "Box", "Outline", "Box + outline"), 0) { i ->
            vm.setTextStyle(clip.id) {
                it.copy(
                    backgroundColor = if (i == 1 || i == 3) BOX_COLOR else 0,
                    strokeWidth = if (i >= 2) maxOf(it.strokeWidth, 0.08f) else 0f,
                )
            }
        }
        content.addView(bgRow)
        val aligns = TextAlign.entries
        val (alignRow, alignGroup) = context.chipRow(listOf("Left", "Center", "Right"), 1) { i -> vm.setTextStyle(clip.id) { it.copy(align = aligns[i]) } }
        content.addView(alignRow.withMargins(top = dp(6)))
        val spacing = context.propertyRow("Spacing", -0.05f, 0.4f, 0f, format = { "%.2f".format(it) }) { v, f ->
            vm.setTextStyle(clip.id, f) { it.copy(letterSpacing = v) }
        }
        content.addView(spacing)

        val anims = TextAnimation.entries
        content.addView(context.sectionLabel("Animation in"))
        val (inRow, inGroup) = context.chipRow(anims.map { it.label }, 0) { vm.setTextAnimation(clip.id, true, anims[it]) }
        content.addView(inRow)
        content.addView(context.sectionLabel("Animation out"))
        val (outRow, outGroup) = context.chipRow(anims.map { it.label }, 0) { vm.setTextAnimation(clip.id, false, anims[it]) }
        content.addView(outRow)

        updaters += { _, c, _ ->
            (c as? TextClip)?.let { t ->
                fontGroup.selectIndex(fonts.indexOf(t.style.font))
                size.setValue(t.style.size)
                swatches.select(t.style.color)
                val box = t.style.backgroundColor != 0
                val outline = t.style.strokeWidth > 0f
                bgGroup.selectIndex(if (box && outline) 3 else if (outline) 2 else if (box) 1 else 0)
                alignGroup.selectIndex(aligns.indexOf(t.style.align))
                spacing.setValue(t.style.letterSpacing)
                inGroup.selectIndex(anims.indexOf(t.animationIn))
                outGroup.selectIndex(anims.indexOf(t.animationOut))
            }
        }
        transformSection(clip.id)
    }

    private fun transformSection(clipId: String) {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Transform"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_keyframe_prev, "Previous keyframe") { vm.jumpKeyframe(clipId, forward = false) })
        val allKf = context.iconButton(UiR.drawable.ic_keyframe, "Keyframe all properties") { vm.toggleAllKeyframes(clipId) }
        head.addView(allKf)
        head.addView(context.iconButton(UiR.drawable.ic_keyframe_next, "Next keyframe") { vm.jumpKeyframe(clipId, forward = true) })
        head.addView(context.iconButton(UiR.drawable.ic_reset, "Reset transform") { vm.resetTransform(clipId) })
        content.addView(head)

        val rows = TransformProperty.entries.associateWith { prop ->
            context.propertyRow(prop.label, prop.min, prop.max, prop.default, format = formatFor(prop)) { v, f ->
                vm.setTransformProperty(clipId, prop, v, f)
            }.also { row ->
                row.onKeyframeClick = { vm.toggleKeyframe(clipId, prop) }
                content.addView(row)
            }
        }

        val easingLabel = context.sectionLabel("Easing (keyframe at playhead)")
        val easings = Easing.entries
        val (easingRow, easingGroup) = context.chipRow(easings.map { it.label }, 0) { vm.setEasing(clipId, easings[it]) }
        content.addView(easingLabel)
        content.addView(easingRow)

        updaters += { _, c, pos ->
            val t: Transform? = when (c) {
                is MediaClip -> c.transform
                is TextClip -> c.transform
                else -> null
            }
            if (c != null && t != null) {
                val local = (pos - c.startUs).coerceIn(0, c.durationUs)
                var onAny = false
                var easing: Easing? = null
                rows.forEach { (prop, row) ->
                    val ap = t[prop]
                    val value = ap.valueAt(local)
                    row.setValue(value)
                    row.setHighlighted(ap.isAnimated || value != prop.default)
                    val kf = ap.keyframeNear(local)
                    if (kf != null) {
                        onAny = true
                        easing = easing ?: kf.easing
                    }
                    row.setKeyframeState(
                        when {
                            kf != null -> PropertyRowView.KeyframeState.ON_KEYFRAME
                            ap.isAnimated -> PropertyRowView.KeyframeState.ANIMATED
                            else -> PropertyRowView.KeyframeState.STATIC
                        },
                    )
                }
                allKf.setImageResource(if (onAny) UiR.drawable.ic_keyframe_filled else UiR.drawable.ic_keyframe)
                allKf.imageTintList = android.content.res.ColorStateList.valueOf(if (onAny || t.isAnimated) VvfxColors.KEYFRAME else VvfxColors.TEXT_SECONDARY)
                val vis = if (onAny) View.VISIBLE else View.GONE
                easingLabel.visibility = vis
                easingRow.visibility = vis
                easing?.let { easingGroup.selectIndex(easings.indexOf(it)) }
            }
        }
    }

    private fun fadeSection(clipId: String, durationUs: Long) {
        content.addView(context.sectionLabel("Fades"))
        val maxS = (minOf(MAX_FADE_US, durationUs / 2) / 1_000_000f).coerceAtLeast(0.05f)
        val fadeIn = context.propertyRow("Fade in", 0f, maxS, 0f, format = ::formatSeconds) { v, f ->
            vm.setFade(clipId, true, (v * 1_000_000).toLong(), f)
        }
        val fadeOut = context.propertyRow("Fade out", 0f, maxS, 0f, format = ::formatSeconds) { v, f ->
            vm.setFade(clipId, false, (v * 1_000_000).toLong(), f)
        }
        content.addView(fadeIn)
        content.addView(fadeOut)
        updaters += { _, c, _ ->
            val (i, o) = when (c) {
                is MediaClip -> c.fadeInUs to c.fadeOutUs
                is AudioClip -> c.fadeInUs to c.fadeOutUs
                else -> 0L to 0L
            }
            fadeIn.setValue(i / 1_000_000f)
            fadeOut.setValue(o / 1_000_000f)
            fadeIn.setHighlighted(i > 0)
            fadeOut.setHighlighted(o > 0)
        }
    }

    private fun formatFor(prop: TransformProperty): (Float) -> String = when (prop) {
        TransformProperty.POSITION_X, TransformProperty.POSITION_Y -> { v -> "%.0f%%".format(v * 100) }
        TransformProperty.SCALE -> { v -> "%.2f×".format(v) }
        TransformProperty.ROTATION -> { v -> "%.0f°".format(v) }
        TransformProperty.OPACITY -> ::formatPercent
    }

    // endregion

    private companion object {
        const val MAX_FADE_US = 3_000_000L
        const val BOX_COLOR = 0x99000000.toInt()
        val TEXT_COLORS = listOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF00E5FF.toInt(), 0xFFFFB300.toInt(),
            0xFFFF3B5C.toInt(), 0xFF4CD964.toInt(), 0xFFB388FF.toInt(), 0xFFFFEB3B.toInt(),
        )
    }
}
