package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.BlendMode
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Clip
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.Easing
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.FontStyle
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.Mask
import com.vvfx.core.model.MaskMode
import com.vvfx.core.model.masksOrNull
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.MotionBlurSettings
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Parenting
import com.vvfx.core.model.Retimed
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.Speed
import com.vvfx.core.model.fades
import com.vvfx.core.model.parentIdOrNull
import com.vvfx.core.model.transformOrNull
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
import com.vvfx.feature.editor.PanelKind
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import android.content.res.ColorStateList
import kotlin.math.pow

/**
 * Properties of the selected clip (transform with keyframes, parent, audio, fades, text styling),
 * or project settings and bookmarks when nothing is selected (composition settings inside one).
 */
class PropertiesPanel(
    context: Context,
    private val vm: EditorViewModel,
    private val onEditText: (clipId: String) -> Unit,
    private val onRenameClip: (clipId: String) -> Unit,
    private val onEditBookmark: (bookmarkId: String) -> Unit,
    private val onRenameComp: () -> Unit,
) : EditorPanel(context) {

    private val scroll = NestedScrollView(context).apply { isFillViewport = true }
    private val content = context.vertical().apply { setPadding(dp(14), dp(6), dp(14), dp(16)) }

    /** Rebuild the controls only when the selected clip or its kind changes. */
    private var builtFor: String? = null
    private var updaters = mutableListOf<(EditorState, Clip?, Long) -> Unit>()
    private val contents = ContentsSections(context, vm)

    init {
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun bind(state: EditorState, positionUs: Long) {
        val clip = state.selectedClip
        val key = clip?.let { it.id + ":" + it::class.simpleName + ":" + vm.isOverlay(it.id, state.project) }
            ?: if (state.inComp) "comp:" + state.project?.id else "project"
        if (key != builtFor) {
            builtFor = key
            content.removeAllViews()
            updaters.clear()
            when (clip) {
                null -> if (state.inComp) buildComp(state) else buildProject()
                is CompClip -> buildCompClip(clip)
                is MediaClip -> buildMedia(clip)
                is TextClip -> buildText(clip)
                is AudioClip -> buildAudio(clip)
                is EffectClip -> buildEffect(clip)
                is NullClip -> buildNull(clip)
                is ShapeClip -> buildShape(clip)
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
        motionBlurSection()
        bookmarkSection()
        content.addView(
            context.bodyText("Tap a clip on the timeline to edit it. Long-press a clip to move it, drag its handles to trim, pinch the timeline to zoom.")
                .withMargins(top = dp(14)),
        )
    }

    /** The open composition's settings: name, length, its own shutter and bookmarks. */
    private fun buildComp(state: EditorState) {
        header("Composition") { s, _ ->
            val p = s.project
            if (p == null) "" else "Composition · ${p.canvas.label} · ${p.fps} fps · ${TimeFormat.short(p.durationUs)}"
        }
        val row = context.horizontal()
        fun add(label: String, icon: Int, action: () -> Unit) {
            row.addView(
                MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    setIconResource(icon)
                    iconSize = dp(16)
                    insetTop = 0
                    insetBottom = 0
                    setOnClickListener { action() }
                },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) },
            )
        }
        val parentName = state.pathNames.getOrNull(state.pathNames.size - 2) ?: "Project"
        add("Back to $parentName", UiR.drawable.ic_back) { vm.closeComp() }
        add("Rename", UiR.drawable.ic_edit) { onRenameComp() }
        content.addView(row.withMargins(top = dp(8)))

        content.addView(context.sectionLabel("Length"))
        val current = (state.project?.durationUs ?: 0L) / 1_000_000f
        val maxS = maxOf(30f, current * 2f)
        val length = context.propertyRow("Length", 0.1f, maxS, current, format = ::formatSeconds) { v, final ->
            if (final) vm.setCompDuration((v * 1_000_000).toLong())
        }
        content.addView(length)
        content.addView(
            context.bodyText("A composition is at least as long as its main track and grows with it. Compound clips showing it can then be trimmed out to the new length.")
                .withMargins(top = dp(2)),
        )
        updaters += { s, _, _ -> s.project?.let { length.setValue(it.durationUs / 1_000_000f) } }
        motionBlurSection()
        bookmarkSection()
        content.addView(
            context.bodyText("Everything here is drawn inside the compound clips that show this composition, with their transform, effects and colour on top.")
                .withMargins(top = dp(14)),
        )
    }

    private fun buildCompClip(clip: CompClip) {
        val overlay = vm.isOverlay(clip.id)
        header(clip.displayName) { _, c ->
            (c as? CompClip)?.let { "Compound clip · ${TimeFormat.short(it.durationUs)} of ${TimeFormat.short(it.sourceDurationUs)}" }.orEmpty()
        }
        content.addView(
            MaterialButton(context).apply {
                text = "Open composition"
                setIconResource(UiR.drawable.ic_precomp)
                setOnClickListener { vm.openComp(clip.id) }
            }.withMargins(top = dp(8)),
        )
        shortcuts(clip.id)
        if (overlay) blendSection(clip.id)
        transformSection(clip.id)
        parentSection(clip.id)
        masksSection(clip.id)
        content.addView(context.sectionLabel("Audio"))
        val volume = context.propertyRow("Volume", 0f, 2f, 1f, format = ::formatPercent) { v, f -> vm.setClipVolume(clip.id, v, f) }
        content.addView(volume)
        val (muteRow, muteGroup) = context.chipRow(listOf("Sound on", "Muted"), 0) { vm.setClipMuted(clip.id, it == 1) }
        content.addView(muteRow)
        updaters += { _, c, _ ->
            (c as? CompClip)?.let {
                volume.setValue(it.volume)
                volume.setHighlighted(it.volume != 1f)
                muteGroup.selectIndex(if (it.muted) 1 else 0)
            }
        }
        fadeSection(clip.id, clip.durationUs)
        content.addView(
            context.bodyText("Double-tap it on the timeline to open it too. Trim its ends to show part of the composition.")
                .withMargins(top = dp(10)),
        )
    }

    /** Shutter settings shared by every layer whose motion blur switch is on. */
    private fun motionBlurSection() {
        content.addView(context.sectionLabel("Motion blur"))
        val angle = context.propertyRow("Shutter angle", 0f, MotionBlurSettings.MAX_ANGLE, 180f, format = { "%.0f°".format(it) }) { v, f ->
            vm.setMotionBlur(f) { it.copy(shutterAngle = v) }
        }
        val phase = context.propertyRow("Shutter phase", MotionBlurSettings.MIN_PHASE, MotionBlurSettings.MAX_PHASE, -90f, format = { "%.0f°".format(it) }) { v, f ->
            vm.setMotionBlur(f) { it.copy(shutterPhase = v) }
        }
        val samplesSteps = MotionBlurSettings.MAX_SAMPLES - MotionBlurSettings.MIN_SAMPLES + 1
        val samples = context.propertyRow(
            "Samples",
            MotionBlurSettings.MIN_SAMPLES.toFloat(),
            MotionBlurSettings.MAX_SAMPLES.toFloat(),
            8f,
            steps = samplesSteps,
            format = { "%.0f".format(it) },
        ) { v, f -> vm.setMotionBlur(f) { it.copy(samples = v.toInt()) } }
        content.addView(angle)
        content.addView(phase)
        content.addView(samples)
        content.addView(context.bodyText("Turn motion blur on per layer with the blur switch next to its eye. Moving layers are drawn across the shutter and averaged."))
        updaters += { s, _, _ ->
            s.project?.motionBlur?.let { mb ->
                angle.setValue(mb.shutterAngle)
                phase.setValue(mb.shutterPhase)
                samples.setValue(mb.samples.toFloat())
            }
        }
    }

    private fun bookmarkSection() {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Bookmarks"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_skip_start, "Previous bookmark") { vm.jumpBookmark(forward = false) })
        head.addView(context.iconButton(UiR.drawable.ic_skip_end, "Next bookmark") { vm.jumpBookmark(forward = true) })
        content.addView(head)
        val hint = context.bodyText("Tap Bookmark in the bar to drop one at the playhead. Tap a flag on the ruler to rename or recolour it; drag it to move it.")
        val group = ChipGroup(context).apply { chipSpacingHorizontal = dp(6) }
        content.addView(group)
        content.addView(hint)
        var key: List<Any>? = null
        updaters += { s, _, _ ->
            val marks = s.project?.bookmarks.orEmpty()
            val k = marks.map { listOf(it.id, it.name, it.color, it.timeUs) }
            if (k != key) {
                key = k
                group.removeAllViews()
                marks.forEachIndexed { i, b ->
                    group.addView(
                        Chip(context).apply {
                            text = b.name.ifBlank { "Bookmark ${i + 1}" } + "  " + TimeFormat.short(b.timeUs)
                            isCheckable = false
                            chipIcon = androidx.core.content.ContextCompat.getDrawable(context, UiR.drawable.ic_bookmark)
                            chipIconTint = ColorStateList.valueOf(b.color)
                            chipIconSize = dp(16).toFloat()
                            setOnClickListener { vm.seekTo(b.timeUs) }
                            setOnLongClickListener { onEditBookmark(b.id); true }
                        },
                    )
                }
                group.visibility = if (marks.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    /** Chooses the null this clip follows. */
    private fun parentSection(clipId: String) {
        content.addView(context.sectionLabel("Parent"))
        val group = ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = dp(6)
        }
        content.addView(group)
        val hint = context.bodyText("").withMargins(top = dp(2)) as android.widget.TextView
        content.addView(hint)
        var key: List<Any?>? = null
        updaters += { s, c, _ ->
            val p = s.project
            if (p != null && c != null) {
                val candidates = Parenting.candidates(p, clipId)
                val current = c.parentIdOrNull?.takeIf { id -> candidates.any { it.id == id } }
                val k = candidates.map { it.id to it.name } + listOf(current)
                if (k != key) {
                    key = k
                    group.removeAllViews()
                    val options = listOf<NullClip?>(null) + candidates
                    options.forEach { n ->
                        group.addView(
                            Chip(context).apply {
                                text = n?.name ?: "None"
                                isCheckable = true
                                isChecked = n?.id == current
                                id = View.generateViewId()
                                setOnClickListener { vm.setParent(clipId, n?.id) }
                            },
                        )
                    }
                    hint.text = if (candidates.isEmpty()) "No nulls yet" else ""
                    hint.visibility = if (candidates.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun buildMedia(clip: MediaClip) {
        val overlay = vm.isOverlay(clip.id)
        val kind = if (overlay) "Overlay video" else "Video"
        header(clip.displayName) { _, c -> (c as? MediaClip)?.let { "$kind · ${TimeFormat.short(it.durationUs)} · ${it.width}×${it.height}" }.orEmpty() }
        shortcuts(clip.id)
        if (overlay) blendSection(clip.id)
        transformSection(clip.id)
        parentSection(clip.id)
        masksSection(clip.id)
        speedSection(clip.id, video = true, hasAudio = clip.hasAudio)
        if (clip.hasAudio) {
            content.addView(context.sectionLabel("Audio"))
            val volume = context.propertyRow("Volume", 0f, 2f, 1f, format = ::formatPercent) { v, f -> vm.setClipVolume(clip.id, v, f) }
            content.addView(volume)
            val (muteRow, muteGroup) = context.chipRow(listOf("Sound on", "Muted"), 0) { vm.setClipMuted(clip.id, it == 1) }
            content.addView(muteRow)
            val extract = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Extract audio to its own track"
                setIconResource(UiR.drawable.ic_extract_audio)
                setOnClickListener { vm.extractAudio(clip.id) }
            }
            content.addView(extract.withMargins(top = dp(6)))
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
        speedSection(clip.id, video = false, hasAudio = true)
        fadeSection(clip.id, clip.durationUs)
        content.addView(context.bodyText("Layer volume, pan, mute and solo are in the Audio tab.").withMargins(top = dp(10)))
    }

    private fun buildEffect(clip: EffectClip) {
        header(clip.displayName) { _, c -> c?.let { "Adjustment layer · ${TimeFormat.short(it.durationUs)}" }.orEmpty() }
        shortcuts(clip.id)
        content.addView(
            context.bodyText(
                "Everything below this layer gets its colour grade and effects while it plays. " +
                    "Trim it on the timeline to choose where it starts and stops.",
            ).withMargins(top = dp(10)),
        )
        masksSection(clip.id)
    }

    /**
     * The clip's masks: add a rectangle, ellipse or pen shape; per mask its mode, invert, feather,
     * opacity and expansion (each with a keyframe diamond) and a path diamond for rotoscoping.
     * Tapping a mask's name shows its path on the preview for editing.
     */
    private fun masksSection(clipId: String) {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Masks"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_mask_rect, "Add rectangle mask") { vm.addMask(clipId, EditorViewModel.MaskShape.RECTANGLE) })
        head.addView(context.iconButton(UiR.drawable.ic_mask_ellipse, "Add ellipse mask") { vm.addMask(clipId, EditorViewModel.MaskShape.ELLIPSE) })
        head.addView(context.iconButton(UiR.drawable.ic_pen, "Draw a mask with the pen") { vm.addMask(clipId, EditorViewModel.MaskShape.PEN) })
        content.addView(head)
        val hint = context.bodyText("") as android.widget.TextView
        content.addView(hint)
        val list = context.vertical()
        content.addView(list)
        var key: List<String>? = null
        val rowUpdaters = mutableListOf<(EditorState, List<Mask>, Long) -> Unit>()
        updaters += { s, c, pos ->
            val masks = c?.masksOrNull.orEmpty()
            val k = masks.map { it.id }
            if (k != key) {
                key = k
                list.removeAllViews()
                rowUpdaters.clear()
                masks.forEachIndexed { i, m -> maskBlock(list, clipId, m.id, i, masks.size, rowUpdaters) }
            }
            val local = c?.let { (pos - it.startUs).coerceIn(0, it.durationUs) } ?: 0L
            rowUpdaters.forEach { it(s, masks, local) }
            val editing = s.maskId != null && masks.any { it.id == s.maskId }
            hint.text = when {
                s.maskPen && editing -> "Tap the preview to add points; drag as you tap to round them. Tap the first point to close."
                editing -> "Drag points to reshape, or inside to move. Tap an edge to add a point, double-tap a point to round it, long-press to remove it."
                masks.isEmpty() -> "Cut out part of the clip with a shape."
                else -> ""
            }
            hint.visibility = if (hint.text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun maskBlock(
        list: LinearLayout,
        clipId: String,
        maskId: String,
        index: Int,
        count: Int,
        rowUpdaters: MutableList<(EditorState, List<Mask>, Long) -> Unit>,
    ) {
        val block = context.vertical().apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(VvfxColors.BG_ELEVATED)
                setStroke(dp(1), VvfxColors.BORDER)
            }
            setPadding(dp(10), dp(2), dp(4), dp(8))
        }
        list.addView(block, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        val top = context.horizontal()
        val name = context.titleText().apply {
            textSize = 15f
            setOnClickListener { vm.editMask(if (vm.state.value.maskId == maskId) null else maskId) }
        }
        top.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val edit = context.iconButton(UiR.drawable.ic_edit, "Edit the shape on the preview") {
            vm.editMask(if (vm.state.value.maskId == maskId) null else maskId)
        }
        val pathKey = context.iconButton(UiR.drawable.ic_keyframe, "Path keyframe") { vm.toggleMaskPathKey(clipId, maskId) }
        val invert = context.iconButton(UiR.drawable.ic_invert, "Invert") { vm.toggleMaskInverted(clipId, maskId) }
        top.addView(edit)
        top.addView(pathKey)
        top.addView(invert)
        if (index > 0) top.addView(context.iconButton(UiR.drawable.ic_chevron_up, "Move up") { vm.moveMask(clipId, maskId, -1) })
        if (index < count - 1) top.addView(context.iconButton(UiR.drawable.ic_chevron_down, "Move down") { vm.moveMask(clipId, maskId, 1) })
        top.addView(context.iconButton(UiR.drawable.ic_delete, "Delete mask") { vm.deleteMask(clipId, maskId) })
        // Smaller buttons here so the name keeps room next to them on a phone.
        for (i in 1 until top.childCount) {
            top.getChildAt(i).apply {
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(40))
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
        }
        block.addView(top)

        val modes = MaskMode.entries.filter { it != MaskMode.NONE } + MaskMode.NONE
        val (modeRow, modeGroup) = context.chipRow(modes.map { it.label }, 0) { vm.setMaskMode(clipId, maskId, modes[it]) }
        block.addView(modeRow)

        val keys = listOf(Mask.FEATHER, Mask.OPACITY, Mask.EXPANSION)
        val rows = keys.associateWith { k ->
            val (lo, hi) = Mask.ranges.getValue(k)
            val format: (Float) -> String = if (k == Mask.OPACITY) { v -> "%.0f%%".format(v) } else { v -> "%.0f px".format(v) }
            context.propertyRow(Mask.labels.getValue(k), lo, hi, if (k == Mask.OPACITY) 100f else 0f, format = format) { v, f ->
                vm.setMaskProperty(clipId, maskId, k, v, f)
            }.also { row ->
                row.onKeyframeClick = { vm.toggleMaskPropertyKey(clipId, maskId, k) }
                block.addView(row)
            }
        }

        rowUpdaters += { s, masks, local ->
            masks.firstOrNull { it.id == maskId }?.let { m ->
                val editing = s.maskId == maskId
                name.text = m.name
                name.setTextColor(if (editing) VvfxColors.KEYFRAME else VvfxColors.TEXT_PRIMARY)
                edit.setImageResource(if (editing) UiR.drawable.ic_check else UiR.drawable.ic_edit)
                edit.contentDescription = if (editing) "Done editing the shape" else "Edit the shape on the preview"
                val onKey = m.pathKeyNear(local) != null
                pathKey.setImageResource(if (onKey) UiR.drawable.ic_keyframe_filled else UiR.drawable.ic_keyframe)
                pathKey.imageTintList = ColorStateList.valueOf(if (m.isPathAnimated) VvfxColors.KEYFRAME else VvfxColors.TEXT_SECONDARY)
                invert.imageTintList = ColorStateList.valueOf(if (m.inverted) VvfxColors.ACCENT else VvfxColors.TEXT_SECONDARY)
                modeGroup.selectIndex(modes.indexOf(m.mode))
                rows.forEach { (k, row) ->
                    val ap = m.property(k)
                    val value = ap.valueAt(local)
                    row.setValue(value)
                    row.setHighlighted(ap.isAnimated || value != (if (k == Mask.OPACITY) 100f else 0f))
                    row.setKeyframeState(
                        when {
                            ap.keyframeNear(local) != null -> PropertyRowView.KeyframeState.ON_KEYFRAME
                            ap.isAnimated -> PropertyRowView.KeyframeState.ANIMATED
                            else -> PropertyRowView.KeyframeState.STATIC
                        },
                    )
                }
            }
        }
    }

    /** Blend mode chips for an overlay video. */
    private fun blendSection(clipId: String) {
        content.addView(context.sectionLabel("Blend"))
        val modes = BlendMode.entries
        val (row, group) = context.chipRow(modes.map { it.label }, 0) { vm.setBlendMode(clipId, modes[it]) }
        content.addView(row)
        updaters += { _, c, _ ->
            val mode = when (c) {
                is MediaClip -> c.blendMode
                is CompClip -> c.blendMode
                is ShapeClip -> c.blendMode
                else -> null
            }
            mode?.let { group.selectIndex(modes.indexOf(it)) }
        }
    }

    /** Buttons that jump to this clip's colour and effect editors (and rename, where it has a name). */
    private fun shortcuts(clipId: String) {
        val row = context.horizontal()
        fun add(label: String, icon: Int, action: () -> Unit) {
            row.addView(
                MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = label
                    setIconResource(icon)
                    iconSize = dp(16)
                    iconPadding = dp(6)
                    maxLines = 1
                    setPaddingRelative(dp(10), 0, dp(10), 0)
                    insetTop = 0
                    insetBottom = 0
                    setOnClickListener { action() }
                },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(6) },
            )
        }
        add("Effects", UiR.drawable.ic_effect) { vm.select(clipId); vm.openPanel(PanelKind.EFFECTS) }
        add("Color", UiR.drawable.ic_color) { vm.select(clipId); vm.openPanel(PanelKind.COLOR) }
        val kind = vm.project?.clip(clipId)
        if (kind is EffectClip || kind is CompClip || kind is ShapeClip) add("Rename", UiR.drawable.ic_edit) { onRenameClip(clipId) }
        content.addView(row.withMargins(top = dp(8)))
    }

    private fun buildShape(clip: ShapeClip) {
        header(clip.displayName) { _, c ->
            (c as? ShapeClip)?.let {
                val n = it.items.size
                "Shape layer · $n ${if (n == 1) "shape" else "shapes"} · ${TimeFormat.short(it.durationUs)}"
            }.orEmpty()
        }
        shortcuts(clip.id)
        contents.shapeContents(content, updaters, clip.id)
        blendSection(clip.id)
        transformSection(clip.id)
        parentSection(clip.id)
        masksSection(clip.id)
    }

    private fun buildNull(clip: NullClip) {
        header(clip.displayName) { s, c ->
            val p = s.project
            val n = if (p != null && c != null) Parenting.children(p, c.id).size else 0
            "Null · ${if (n == 1) "1 clip follows it" else "$n clips follow it"}"
        }
        content.addView(
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Rename"
                setIconResource(UiR.drawable.ic_edit)
                setOnClickListener { onRenameClip(clip.id) }
            }.withMargins(top = dp(8)),
        )
        val link = MaterialButton(context).apply {
            text = "Link clips"
            setIconResource(UiR.drawable.ic_select)
            setOnClickListener { vm.startLinking(clip.id) }
        }.withMargins(top = dp(8)) as MaterialButton
        content.addView(link)
        updaters += { s, _, _ ->
            link.text = if (s.linkParentId == clip.id) "Done linking" else "Link clips"
        }
        transformSection(clip.id, showOpacity = false)
        parentSection(clip.id)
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
        contents.textAnimators(content, updaters, clip.id)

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
        parentSection(clip.id)
    }

    private fun transformSection(clipId: String, showOpacity: Boolean = true) {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Transform"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_keyframe_prev, "Previous keyframe") { vm.jumpKeyframe(clipId, forward = false) })
        val allKf = context.iconButton(UiR.drawable.ic_keyframe, "Keyframe all properties") { vm.toggleAllKeyframes(clipId) }
        head.addView(allKf)
        head.addView(context.iconButton(UiR.drawable.ic_keyframe_next, "Next keyframe") { vm.jumpKeyframe(clipId, forward = true) })
        head.addView(context.iconButton(UiR.drawable.ic_graph, "Graph editor") { vm.openGraphForClip(clipId) })
        head.addView(context.iconButton(UiR.drawable.ic_reset, "Reset transform") { vm.resetTransform(clipId) })
        content.addView(head)

        val props = TransformProperty.entries.filter { showOpacity || it != TransformProperty.OPACITY }
        val rows = props.associateWith { prop ->
            context.propertyRow(prop.label, prop.min, prop.max, prop.default, format = formatFor(prop)) { v, f ->
                vm.setTransformProperty(clipId, prop, v, f)
            }.also { row ->
                row.onKeyframeClick = { vm.toggleKeyframe(clipId, prop) }
                content.addView(row)
            }
        }

        val easingLabel = context.sectionLabel("Easing (keyframe at playhead)")
        val easings = Easing.presets
        val (easingRow, easingGroup) = context.chipRow(easings.map { it.label }, 0) { vm.setEasing(clipId, easings[it]) }
        content.addView(easingLabel)
        content.addView(easingRow)

        updaters += { _, c, pos ->
            val t: Transform? = c?.transformOrNull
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

    /**
     * Clip speed: quick presets, a fine slider (log scale, 0.1× to 10×, applied on release because
     * it reloads the clip), whether the sound keeps its pitch and, for video, the layer's frame
     * blending, which fills in the frames between source frames.
     */
    private fun speedSection(clipId: String, video: Boolean, hasAudio: Boolean) {
        content.addView(context.sectionLabel("Speed"))
        val presets = Speed.presets
        val (presetRow, presetGroup) = context.chipRow(presets.map(Speed::label), -1) { vm.setClipSpeed(clipId, presets[it]) }
        content.addView(presetRow)
        val slider = context.propertyRow("Speed", -1f, 1f, 0f, format = { Speed.label(speedFromSlider(it)) }) { v, final ->
            if (final) vm.setClipSpeed(clipId, speedFromSlider(v))
        }
        content.addView(slider)
        val pitch = if (hasAudio) {
            val (row, group) = context.chipRow(listOf("Keep pitch", "Pitch follows speed"), 0) { vm.setKeepPitch(clipId, it == 0) }
            content.addView(row)
            group
        } else {
            null
        }
        val blendModes = FrameBlend.entries
        val blend = if (video) {
            content.addView(context.bodyText("Frame blending").withMargins(top = dp(6)))
            val (row, group) = context.chipRow(blendModes.map { it.label }, 0) { i ->
                vm.project?.layerOf(clipId)?.let { vm.setFrameBlend(it.id, blendModes[i]) }
            }
            content.addView(row)
            group
        } else {
            null
        }
        val hint = context.bodyText(
            if (video) {
                "Frame mix cross-fades neighbouring frames; Pixel motion tracks movement and draws new in-between frames. " +
                    "It applies to every clip on this layer with a changed speed. While playing, the preview shows plain frames; pause to see the blend."
            } else {
                "The clip's length on the timeline follows its speed."
            },
        )
        content.addView(hint)
        updaters += { s, c, _ ->
            val r = c as? Retimed
            val speed = r?.speed ?: 1f
            val preset = presets.indexOf(speed)
            if (preset >= 0) presetGroup.selectIndex(preset) else presetGroup.clearCheck()
            slider.setValue(kotlin.math.log10(speed))
            slider.setHighlighted(speed != 1f)
            pitch?.selectIndex(if (r?.keepPitch != false) 0 else 1)
            blend?.selectIndex(blendModes.indexOf(s.project?.layerOf(clipId)?.frameBlend ?: FrameBlend.OFF))
        }
    }

    /** Slider position (-1..1, log10 of the speed) to a speed in 0.05 steps. */
    private fun speedFromSlider(v: Float): Float =
        Speed.clamp((Math.round(10.0.pow(v.toDouble()) * 20) / 20.0).toFloat())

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
            val (i, o) = c?.fades ?: (0L to 0L)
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
