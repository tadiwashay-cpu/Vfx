package com.vvfx.feature.editor

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.ExportProgress
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.TransformValues
import com.vvfx.core.model.TrimEdge
import com.vvfx.core.ui.DragHandleView
import com.vvfx.core.ui.ModeSwitcherView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.VvfxEase
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.feature.editor.panels.ColorPanel
import com.vvfx.feature.editor.panels.EditorPanel
import com.vvfx.feature.editor.panels.MixerPanel
import com.vvfx.feature.editor.panels.NodePanel
import com.vvfx.feature.editor.panels.PropertiesPanel
import com.vvfx.feature.export.ExportEngine
import com.vvfx.feature.export.ExportSheet
import com.vvfx.feature.preview.PreviewView
import com.vvfx.feature.preview.TransformOverlayView
import com.vvfx.feature.timeline.PlayheadView
import com.vvfx.feature.timeline.TimelineView
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/**
 * The editor: top bar, preview, mode switcher, smart panel and timeline stacked in portrait.
 * All editing goes through [EditorViewModel]; this class wires views to it.
 */
@AndroidEntryPoint
class EditorActivity : AppCompatActivity() {

    private val vm: EditorViewModel by viewModels()

    private lateinit var root: LinearLayout
    private lateinit var previewZone: View
    private lateinit var preview: PreviewView
    private lateinit var timeline: TimelineView
    private lateinit var playhead: PlayheadView
    private lateinit var panelContainer: FrameLayout
    private lateinit var modeSwitcher: ModeSwitcherView
    private lateinit var handle: DragHandleView
    private lateinit var playButton: ImageButton
    private lateinit var timecode: TextView
    private lateinit var durationText: TextView
    private lateinit var projectName: TextView
    private lateinit var undoButton: ImageButton
    private lateinit var redoButton: ImageButton
    private lateinit var busy: ProgressBar
    private lateinit var visuals: EditorVisuals
    private lateinit var panels: Map<EditorMode, EditorPanel>
    private val selectionTools = mutableListOf<View>()
    private var keyframeTool: View? = null

    private var panelHeight = -1
    private var panelDefault = 0
    private var panelAnimator: ValueAnimator? = null
    private var exportSheet: ExportSheet? = null
    private var pendingExport: ExportPreset? = null
    private var lutTarget: String? = null
    private var lastMainClipCount = -1
    private var lastPanelBindMs = 0L

    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMPORT)) { uris ->
        vm.importMedia(uris)
    }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importAudio)
    }
    private val pickLut = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importLut(it, displayName(it), lutTarget) }
    }
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val preset = pendingExport
        pendingExport = null
        if (granted && preset != null) vm.startExport(preset) else if (!granted) message("Storage permission is needed to save the video")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.vvfx_activity_editor)
        bindViews()
        visuals = EditorVisuals(this) { timeline.invalidate() }
        timeline.visuals = visuals
        timeline.playheadView = playhead
        setupTopBar()
        setupTransport()
        setupModes()
        setupTools()
        setupTimeline()
        setupPreview()
        root.doOnLayout { layoutZones() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.state.collect(::render) }
                launch { vm.player.positionUs.collect(::onPosition) }
                launch {
                    vm.player.isPlaying.collect { playing ->
                        playButton.setImageResource(if (playing) UiR.drawable.ic_pause else UiR.drawable.ic_play)
                        playButton.contentDescription = if (playing) "Pause" else "Play"
                    }
                }
                launch { vm.messages.collect(::message) }
                launch {
                    vm.player.error.collect { e ->
                        if (e != null) {
                            message("Playback problem: $e")
                            vm.player.clearError()
                        }
                    }
                }
                launch {
                    vm.exportState.collect { s ->
                        if (s != null && exportSheet == null) showExportSheet()
                        exportSheet?.render(s)
                    }
                }
            }
        }
    }

    private fun bindViews() {
        root = findViewById(R.id.editorRoot)
        previewZone = findViewById(R.id.previewZone)
        preview = findViewById(R.id.preview)
        timeline = findViewById(R.id.timeline)
        playhead = findViewById(R.id.playhead)
        panelContainer = findViewById(R.id.panelContainer)
        modeSwitcher = findViewById(R.id.modeSwitcher)
        handle = findViewById(R.id.panelHandle)
        playButton = findViewById(R.id.playButton)
        timecode = findViewById(R.id.timecode)
        durationText = findViewById(R.id.duration)
        projectName = findViewById(R.id.projectName)
        undoButton = findViewById(R.id.undoButton)
        redoButton = findViewById(R.id.redoButton)
        busy = findViewById(R.id.busy)
        panelContainer.clipToOutline = true
    }

    override fun onStart() {
        super.onStart()
        vm.player.attach(preview.surfaceView)
    }

    override fun onStop() {
        vm.pause()
        vm.saveNow()
        super.onStop()
    }

    override fun onDestroy() {
        vm.player.detach(preview.surfaceView)
        visuals.release()
        panelAnimator?.cancel()
        exportSheet?.setOnDismissListener(null)
        exportSheet?.dismiss()
        super.onDestroy()
    }

    // region Setup -----------------------------------------------------------------------------------

    private fun setupTopBar() {
        findViewById<ImageButton>(R.id.backButton).apply {
            pressScale()
            setOnClickListener { finish() }
        }
        undoButton.pressScale()
        redoButton.pressScale()
        undoButton.setOnClickListener { vm.undo() }
        redoButton.setOnClickListener { vm.redo() }
        projectName.setOnClickListener { showRenameDialog() }
        findViewById<MaterialButton>(R.id.exportButton).apply {
            pressScale()
            setOnClickListener {
                val p = vm.project
                if (p == null || p.mainLayer.clips.isEmpty()) message("Add a video before exporting") else showExportSheet()
            }
        }
    }

    private fun setupTransport() {
        playButton.pressScale()
        playButton.setOnClickListener { vm.togglePlay() }
        findViewById<ImageButton>(R.id.skipStartButton).setOnClickListener {
            vm.pause()
            vm.seekTo(0)
        }
        findViewById<ImageButton>(R.id.skipEndButton).setOnClickListener {
            vm.pause()
            vm.seekTo(vm.project?.durationUs ?: 0)
        }
    }

    private fun setupModes() {
        modeSwitcher.items = listOf(
            ModeSwitcherView.Item("Timeline", UiR.drawable.ic_timeline),
            ModeSwitcherView.Item("Nodes", UiR.drawable.ic_nodes),
            ModeSwitcherView.Item("Color", UiR.drawable.ic_color),
            ModeSwitcherView.Item("Audio", UiR.drawable.ic_mixer),
        )
        modeSwitcher.onSelected = { index ->
            vm.setMode(EditorMode.entries[index])
            if (panelHeight == 0) animatePanelTo(panelDefault)
        }
        panels = mapOf(
            EditorMode.TIMELINE to PropertiesPanel(this, vm, ::showTextEditor),
            EditorMode.NODES to NodePanel(this, vm),
            EditorMode.COLOR to ColorPanel(this, vm) { clipId ->
                lutTarget = clipId
                pickLut.launch(arrayOf("*/*"))
            },
            EditorMode.AUDIO to MixerPanel(this, vm),
        )
        panels.values.forEach { panel ->
            panel.visibility = View.GONE
            panelContainer.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        handle.listener = object : DragHandleView.Listener {
            override fun onHandleDrag(dy: Float) {
                panelAnimator?.cancel()
                setPanelHeight((panelHeight - dy).toInt())
            }

            override fun onHandleRelease(velocityY: Float) {
                val target = when {
                    velocityY > FLING_VELOCITY || panelHeight < dp(64) -> 0
                    velocityY < -FLING_VELOCITY && panelHeight < panelDefault -> panelDefault
                    else -> panelHeight
                }
                animatePanelTo(target)
            }

            override fun onHandleTap() = animatePanelTo(if (panelHeight == 0) panelDefault else 0)
        }
    }

    private fun setupTools() {
        val row = findViewById<LinearLayout>(R.id.toolsRow)
        fun tool(icon: Int, label: String, needsSelection: Boolean = false, action: () -> Unit): View {
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = label
                isClickable = true
                isFocusable = true
                addView(
                    ImageView(context).apply {
                        setImageResource(icon)
                        imageTintList = ContextCompat.getColorStateList(context, UiR.color.vvfx_icon_tint)
                        setDuplicateParentStateEnabled(true)
                    },
                    LinearLayout.LayoutParams(dp(22), dp(22)),
                )
                addView(
                    TextView(context).apply {
                        text = label
                        textSize = 10f
                        setTextColor(ContextCompat.getColorStateList(context, UiR.color.vvfx_chip_text))
                        setDuplicateParentStateEnabled(true)
                        setPadding(0, dp(3), 0, 0)
                    },
                )
                pressScale()
                setOnClickListener { action() }
            }
            row.addView(v, LinearLayout.LayoutParams(dp(62), ViewGroup.LayoutParams.MATCH_PARENT))
            if (needsSelection) selectionTools += v
            return v
        }
        tool(UiR.drawable.ic_film, "Media") { launchMediaPicker() }
        tool(UiR.drawable.ic_audio, "Audio") { pickAudio.launch(arrayOf("audio/*")) }
        tool(UiR.drawable.ic_text, "Text") { vm.addText()?.let(::showTextEditor) }
        tool(UiR.drawable.ic_effect, "Adjust") { vm.addAdjustment() }
        row.addView(View(this).apply { setBackgroundColor(VvfxColors.BORDER) }, LinearLayout.LayoutParams(dp(1), dp(28)).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginStart = dp(4)
            marginEnd = dp(4)
        })
        tool(UiR.drawable.ic_split, "Split") { vm.split() }
        tool(UiR.drawable.ic_duplicate, "Duplicate", needsSelection = true) { vm.duplicateSelected() }
        tool(UiR.drawable.ic_delete, "Delete", needsSelection = true) { vm.deleteSelected() }
        keyframeTool = tool(UiR.drawable.ic_keyframe, "Keyframe", needsSelection = true) {
            vm.state.value.selectedClipId?.let(vm::toggleAllKeyframes)
        }
        tool(UiR.drawable.ic_timeline, "Fit") { timeline.zoomToFit() }
    }

    private fun setupTimeline() {
        timeline.listener = object : TimelineView.Listener {
            override fun onScrub(positionUs: Long) = vm.seekTo(positionUs)

            override fun onInteractionChanged(active: Boolean) {
                if (active) vm.pause()
                vm.player.setScrubbing(active)
            }

            override fun onClipSelected(clipId: String?) {
                vm.select(clipId)
                if (clipId != null && panelHeight == 0) animatePanelTo(panelDefault)
            }

            override fun onClipMoved(clipId: String, newStartUs: Long, targetLayerId: String) =
                vm.moveClip(clipId, newStartUs, targetLayerId)

            override fun onClipTrimmed(clipId: String, edge: TrimEdge, edgeUs: Long, final: Boolean) =
                vm.trimClip(clipId, edge, edgeUs, final)

            override fun onLayerHeaderTap(layerId: String) = showLayerMenu(layerId)

            override fun onLayerToggle(layerId: String) = vm.toggleLayer(layerId)

            override fun onKeyframeTap(clipId: String, timelineUs: Long) {
                vm.pause()
                vm.select(clipId)
                vm.seekTo(timelineUs)
            }

            override fun onAddMedia() = launchMediaPicker()
        }
    }

    private fun setupPreview() {
        preview.overlay.listener = object : TransformOverlayView.Listener {
            override fun onTransformChanged(clipId: String, values: TransformValues, final: Boolean) =
                vm.setTransformValues(clipId, values, final)

            override fun onTapClip(clipId: String?) {
                vm.select(clipId)
                if (clipId != null && panelHeight == 0) animatePanelTo(panelDefault)
            }

            override fun onDoubleTapClip(clipId: String) = showTextEditor(clipId)
        }
    }

    /** Splits the height between the zones: preview ~35%, panel ~22%, timeline the rest. */
    private fun layoutZones() {
        val h = root.height
        previewZone.layoutParams = previewZone.layoutParams.apply { height = (h * PREVIEW_FRACTION).toInt() }
        panelDefault = (h * PANEL_FRACTION).toInt()
        setPanelHeight(if (panelHeight < 0) panelDefault else panelHeight)
    }

    private fun maxPanelHeight(): Int {
        val used = findViewById<View>(R.id.topBar).height + previewZone.layoutParams.height + modeSwitcher.height +
            handle.height + findViewById<View>(R.id.toolsScroll).height + dp(MIN_TIMELINE_DP)
        return (root.height - used).coerceAtLeast(panelDefault)
    }

    private fun setPanelHeight(px: Int) {
        val v = px.coerceIn(0, maxPanelHeight())
        if (v == panelHeight && panelContainer.layoutParams.height == v) return
        panelHeight = v
        panelContainer.layoutParams = panelContainer.layoutParams.apply { height = v }
        panelContainer.visibility = if (v == 0) View.INVISIBLE else View.VISIBLE
    }

    private fun animatePanelTo(target: Int) {
        panelAnimator?.cancel()
        panelAnimator = ValueAnimator.ofInt(panelHeight.coerceAtLeast(0), target).apply {
            duration = 220
            interpolator = VvfxEase
            addUpdateListener { setPanelHeight(it.animatedValue as Int) }
            start()
        }
    }

    // endregion

    // region Rendering --------------------------------------------------------------------------------

    private fun render(s: EditorState) {
        if (s.notFound) {
            Toast.makeText(this, "This project no longer exists", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val p = s.project ?: return
        projectName.text = p.name
        undoButton.isEnabled = s.canUndo
        redoButton.isEnabled = s.canRedo
        busy.visibility = if (s.busy) View.VISIBLE else View.GONE
        if (modeSwitcher.selectedIndex != s.mode.ordinal) modeSwitcher.select(s.mode.ordinal, animate = true, notify = false)
        panels.forEach { (mode, panel) -> panel.visibility = if (mode == s.mode) View.VISIBLE else View.GONE }

        timeline.setProject(p, s.selectedClipId)
        val pos = vm.positionUs
        preview.bind(p, pos, s.selectedClipId)
        durationText.text = TimeFormat.timecode(p.durationUs, p.fps)
        val sel = s.selectedClip
        selectionTools.forEach { it.isEnabled = sel != null; it.alpha = if (sel != null) 1f else 0.4f }
        keyframeTool?.let { val ok = sel is MediaClip || sel is TextClip; it.isEnabled = ok; it.alpha = if (ok) 1f else 0.4f }
        panels[s.mode]?.bind(s, pos)

        val mainCount = p.mainLayer.clips.size
        if (lastMainClipCount == 0 && mainCount > 0) timeline.zoomToFit()
        if (lastMainClipCount == -1 && mainCount > 0) timeline.zoomToFit()
        lastMainClipCount = mainCount
    }

    private fun onPosition(us: Long) {
        val s = vm.state.value
        val p = s.project ?: return
        timeline.setPosition(us)
        timecode.text = TimeFormat.timecode(us, p.fps)
        preview.bind(p, us, s.selectedClipId)
        // Keyframe indicators and the grade target follow the playhead; refresh at ~10 Hz.
        val now = android.os.SystemClock.uptimeMillis()
        if (!vm.player.isPlaying.value || now - lastPanelBindMs > PANEL_REFRESH_MS) {
            lastPanelBindMs = now
            panels[s.mode]?.bind(s, us)
        }
    }

    // endregion

    // region Dialogs and menus ------------------------------------------------------------------------------

    private fun launchMediaPicker() {
        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    private fun showLayerMenu(layerId: String) {
        val p = vm.project ?: return
        val layer = p.layer(layerId) ?: return
        val anchor = timeline
        PopupMenu(this, anchor, Gravity.START).apply {
            menu.add(0, 0, 0, if (layer.expanded) "Collapse row" else "Expand row")
            menu.add(0, 1, 1, if (layer.locked) "Unlock layer" else "Lock layer")
            if (layer.type == LayerType.AUDIO || layer.hasAudio) menu.add(0, 2, 2, if (layer.solo) "Unsolo" else "Solo")
            if (!layer.isMain) menu.add(0, 3, 3, "Delete layer")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> vm.setLayerExpanded(layerId, !layer.expanded)
                    1 -> vm.setLayerLocked(layerId, !layer.locked)
                    2 -> vm.toggleLayerSolo(layerId)
                    3 -> MaterialAlertDialogBuilder(this@EditorActivity)
                        .setTitle("Delete ${layer.name}?")
                        .setMessage("Its ${layer.clips.size} clip(s) will be removed. You can undo this.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Delete") { _, _ -> vm.deleteLayer(layerId) }
                        .show()
                }
                true
            }
        }.show()
    }

    private fun textField(initial: String, hint: String, multiLine: Boolean): Pair<View, TextInputEditText> {
        val layout = TextInputLayout(this).apply {
            this.hint = hint
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(initial)
            inputType = if (multiLine) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            }
            if (multiLine) maxLines = 5
            setSelection(text?.length ?: 0)
        }
        layout.addView(edit)
        return layout to edit
    }

    private fun showTextEditor(clipId: String) {
        val clip = vm.project?.clip(clipId) as? TextClip ?: return
        vm.pause()
        val (view, edit) = textField(clip.text, "Text", multiLine = true)
        MaterialAlertDialogBuilder(this)
            .setTitle("Edit text")
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Done") { _, _ ->
                val text = edit.text?.toString().orEmpty().trimEnd()
                if (text.isNotBlank()) vm.updateText(clipId) { it.copy(text = text) }
            }
            .show()
            .also { edit.requestFocus() }
    }

    private fun showRenameDialog() {
        val p = vm.project ?: return
        val (view, edit) = textField(p.name, "Project name", multiLine = false)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename project")
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ -> vm.rename(edit.text?.toString().orEmpty()) }
            .show()
    }

    private fun showExportSheet() {
        val p = vm.project ?: return
        if (exportSheet != null) return
        vm.pause()
        val sheet = ExportSheet(this, p, object : ExportSheet.Listener {
            override fun onStartExport(preset: ExportPreset) {
                if (ExportEngine.needsStoragePermission(this@EditorActivity)) {
                    pendingExport = preset
                    storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                } else {
                    vm.startExport(preset)
                }
            }

            override fun onCancelExport() = vm.cancelExport()
        })
        sheet.setOnDismissListener {
            exportSheet = null
            vm.clearExport()
        }
        exportSheet = sheet
        sheet.render(vm.exportState.value)
        sheet.show()
    }

    private fun message(text: String) {
        Snackbar.make(root, text, Snackbar.LENGTH_SHORT).show()
    }

    private fun displayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.substringBeforeLast('.') ?: "LUT"

    // endregion

    companion object {
        private const val MAX_IMPORT = 20
        private const val PREVIEW_FRACTION = 0.35f
        private const val PANEL_FRACTION = 0.22f
        private const val MIN_TIMELINE_DP = 120
        private const val FLING_VELOCITY = 1500f
        private const val PANEL_REFRESH_MS = 100L

        fun intent(context: Context, projectId: String): Intent =
            Intent(context, EditorActivity::class.java).putExtra(EditorViewModel.EXTRA_PROJECT_ID, projectId)
    }
}
