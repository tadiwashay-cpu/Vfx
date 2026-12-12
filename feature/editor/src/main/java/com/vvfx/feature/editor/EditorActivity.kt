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
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.BookmarkColors
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.FfxPreset
import com.vvfx.core.model.PresetImport
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.ShapeKind
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.TransformValues
import com.vvfx.core.model.TrimEdge
import com.vvfx.core.ui.DragHandleView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.ToolButton
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.VvfxEase
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.launchOrSay
import com.vvfx.core.ui.pressScale
import com.vvfx.feature.editor.panels.AudioPanel
import com.vvfx.feature.editor.panels.ColorPanel
import com.vvfx.feature.editor.panels.EditorPanel
import com.vvfx.feature.editor.panels.GraphPanel
import com.vvfx.feature.editor.panels.EffectsPanel
import com.vvfx.feature.editor.panels.PropertiesPanel
import com.vvfx.feature.editor.panels.SwatchRow
import com.vvfx.feature.export.ExportEngine
import com.vvfx.feature.export.ExportSheet
import com.vvfx.feature.preview.PreviewView
import com.vvfx.feature.preview.TransformOverlayView
import com.vvfx.feature.timeline.LayerSwitch
import com.vvfx.feature.timeline.PlayheadView
import com.vvfx.feature.timeline.TimelineView
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The editor, stacked in portrait: top bar, preview, timeline and a bottom zone. The bottom zone
 * is either the tool bar (squircle buttons) or, when a tool or clip is opened, an editor panel
 * that fills the bottom half while a shorter timeline stays visible above it.
 * All editing goes through [EditorViewModel]; this class wires views to it.
 */
@AndroidEntryPoint
class EditorActivity : AppCompatActivity() {

    private val vm: EditorViewModel by viewModels()

    private lateinit var root: LinearLayout
    private lateinit var topBar: View
    private lateinit var previewZone: View
    private lateinit var preview: PreviewView
    private lateinit var timeline: TimelineView
    private lateinit var playhead: PlayheadView
    private lateinit var panelSheet: LinearLayout
    private lateinit var panelContainer: FrameLayout
    private lateinit var panelTitle: TextView
    private lateinit var panelActions: List<ImageButton>
    private lateinit var handle: DragHandleView
    private lateinit var toolBar: View
    private lateinit var playButton: ImageButton
    private lateinit var timecode: TextView
    private lateinit var durationText: TextView
    private lateinit var projectName: TextView
    private lateinit var undoButton: ImageButton
    private lateinit var redoButton: ImageButton
    private lateinit var busy: ProgressBar
    private lateinit var compBar: View
    private lateinit var compPathRow: LinearLayout
    private lateinit var compPathScroll: HorizontalScrollView
    private lateinit var selectTool: ToolButton
    private var shownPath: List<String>? = null
    private lateinit var visuals: EditorVisuals
    /** Panels built so far; each is built the first time it opens, which keeps opening the editor quick. */
    private val panels = LinkedHashMap<PanelKind, EditorPanel>()

    /** Tool buttons that light up while their panel is open. */
    private val panelTools = mutableMapOf<PanelKind, ToolButton>()
    private val selectionTools = mutableListOf<ToolButton>()

    /** 0 = tool bar showing, 1 = panel fully open. Animated between the two. */
    private var openFraction = 0f
    private var targetFraction = 0f
    private var shownPanel: PanelKind? = null
    private var panelAnimator: ValueAnimator? = null
    private var laidOutHeight = 0

    private var exportSheet: ExportSheet? = null
    private var pendingExport: ExportPreset? = null
    private var lutTarget: String? = null
    private var lastMainClipCount = -1
    private var lastPanelBindMs = 0L

    private val closePanelOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = vm.closePanel()
    }

    /** Back leaves select mode first. */
    private val exitSelectOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = vm.exitSelectMode()
    }

    /** Inside a composition, Back goes up one level instead of leaving the editor. */
    private val closeCompOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = vm.closeComp()
    }

    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMPORT)) { uris ->
        vm.importMedia(uris)
    }
    private val pickOverlay = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMPORT)) { uris ->
        vm.importOverlay(uris)
    }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(vm::importAudio)
    }
    private val pickLut = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importLut(it, displayName(it), lutTarget) }
    }
    private val pickPreset = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        val name = displayName(uri, "Preset")
        lifecycleScope.launch {
            vm.readPreset(uri, name)
                .onSuccess { showPresetDialog(it, name) }
                .onFailure { message("$name isn't an After Effects preset (.ffx): ${it.message}") }
        }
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
        setupPanels()
        vm.loadSavedPresets()
        setupTools()
        setupTimeline()
        setupPreview()
        // The last added callback runs first: panel, then select mode, then composition.
        onBackPressedDispatcher.addCallback(this, closeCompOnBack)
        onBackPressedDispatcher.addCallback(this, exitSelectOnBack)
        onBackPressedDispatcher.addCallback(this, closePanelOnBack)
        root.doOnLayout { applyLayout() }
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (bottom - top != laidOutHeight) root.post { applyLayout() }
        }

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
                launch { vm.savedPresets.collect { (panels[PanelKind.EFFECTS] as? EffectsPanel)?.setSavedPresets(it) } }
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
        topBar = findViewById(R.id.topBar)
        previewZone = findViewById(R.id.previewZone)
        preview = findViewById(R.id.preview)
        timeline = findViewById(R.id.timeline)
        playhead = findViewById(R.id.playhead)
        panelSheet = findViewById(R.id.panelSheet)
        panelContainer = findViewById(R.id.panelContainer)
        panelTitle = findViewById(R.id.panelTitle)
        handle = findViewById(R.id.panelHandle)
        toolBar = findViewById(R.id.toolBar)
        playButton = findViewById(R.id.playButton)
        timecode = findViewById(R.id.timecode)
        durationText = findViewById(R.id.duration)
        projectName = findViewById(R.id.projectName)
        undoButton = findViewById(R.id.undoButton)
        redoButton = findViewById(R.id.redoButton)
        busy = findViewById(R.id.busy)
        compBar = findViewById(R.id.compBar)
        compPathRow = findViewById(R.id.compPath)
        compPathScroll = findViewById(R.id.compPathScroll)
        findViewById<ImageButton>(R.id.compBack).apply {
            pressScale()
            setOnClickListener { vm.closeComp() }
        }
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
                val p = vm.state.value.root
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
        findViewById<ImageButton>(R.id.previewSizeButton).let { b ->
            b.setOnClickListener {
                bigPreview = !bigPreview
                b.setImageResource(if (bigPreview) UiR.drawable.ic_collapse else UiR.drawable.ic_expand)
                b.contentDescription = if (bigPreview) "Smaller preview" else "Bigger preview"
                animatePreviewSize()
            }
        }
    }

    private fun setupPanels() {
        findViewById<ImageButton>(R.id.panelClose).apply {
            pressScale()
            setOnClickListener { vm.closePanel() }
        }
        val split = findViewById<ImageButton>(R.id.panelSplit)
        val duplicate = findViewById<ImageButton>(R.id.panelDuplicate)
        val delete = findViewById<ImageButton>(R.id.panelDelete)
        split.setOnClickListener { vm.split() }
        duplicate.setOnClickListener { vm.duplicateSelected() }
        delete.setOnClickListener { vm.deleteSelected() }
        delete.imageTintList = android.content.res.ColorStateList.valueOf(VvfxColors.RED)
        panelActions = listOf(split, duplicate, delete)
        panelActions.forEach { it.pressScale() }

        handle.listener = object : DragHandleView.Listener {
            override fun onHandleDrag(dy: Float) {
                panelAnimator?.cancel()
                val open = panelOpenHeight().coerceAtLeast(1)
                openFraction = (openFraction - dy / open).coerceIn(0f, 1f)
                applyLayout()
            }

            override fun onHandleRelease(velocityY: Float) {
                if (velocityY > FLING_VELOCITY || openFraction < CLOSE_THRESHOLD) {
                    vm.closePanel()
                    animateTo(0f)
                } else {
                    animateTo(1f)
                }
            }

            override fun onHandleTap() = vm.closePanel()
        }
    }

    private fun setupTools() {
        val row = findViewById<LinearLayout>(R.id.toolsRow)
        val pinned = findViewById<LinearLayout>(R.id.pinnedTools)
        fun tool(icon: Int, label: String, tint: Int = VvfxColors.ICON, into: LinearLayout = row, action: () -> Unit): ToolButton {
            val b = ToolButton(this, icon, label, tint)
            b.setOnClickListener { action() }
            into.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return b
        }
        // A gap groups the tools; no rule lines.
        fun gap() = row.addView(View(this), LinearLayout.LayoutParams(dp(12), 1))

        tool(UiR.drawable.ic_timeline, "Timeline") {
            vm.select(null)
            timeline.zoomToFit()
            vm.openPanel(PanelKind.PROPERTIES)
        }
        tool(UiR.drawable.ic_film, "Media") { launchMediaPicker() }
        tool(UiR.drawable.ic_overlay, "Overlay") {
            pickOverlay.launchOrSay(this, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        panelTools[PanelKind.AUDIO] = tool(UiR.drawable.ic_audio, "Audio") { vm.openPanel(PanelKind.AUDIO) }
        tool(UiR.drawable.ic_text, "Text") {
            vm.addText()?.let { id ->
                vm.openPanel(PanelKind.PROPERTIES)
                showTextEditor(id)
            }
        }
        lateinit var shapeTool: View
        shapeTool = tool(UiR.drawable.ic_shape, "Shape") { showShapeMenu(shapeTool) }
        gap()
        panelTools[PanelKind.EFFECTS] = tool(UiR.drawable.ic_effect, "Effects") { vm.openPanel(PanelKind.EFFECTS) }
        panelTools[PanelKind.COLOR] = tool(UiR.drawable.ic_color, "Color") { vm.openPanel(PanelKind.COLOR) }
        tool(UiR.drawable.ic_adjust, "Adjust") { vm.addAdjustment() }
        tool(UiR.drawable.ic_null, "Null") { vm.addNull() }
        gap()
        selectTool = tool(UiR.drawable.ic_select, "Select") { vm.toggleSelectMode() }
        tool(UiR.drawable.ic_precomp, "Precompose") {
            val (clips, layers) = vm.precomposeTargets()
            showPrecomposeDialog(clips, layers)
        }
        tool(UiR.drawable.ic_bookmark, "Bookmark") { addBookmarkAtPlayhead() }

        // Pinned: the editing tools used over and over while cutting.
        tool(UiR.drawable.ic_keyframe, "Keyframe", tint = VvfxColors.KEYFRAME, into = pinned) {
            vm.pause()
            vm.keyframeAtPlayhead()
        }
        tool(UiR.drawable.ic_split, "Split", into = pinned) { vm.split() }
        selectionTools += tool(UiR.drawable.ic_duplicate, "Duplicate", into = pinned) { vm.duplicateSelected() }
        selectionTools += tool(UiR.drawable.ic_delete, "Delete", tint = VvfxColors.RED, into = pinned) { vm.deleteSelected() }
    }

    private fun setupTimeline() {
        timeline.listener = object : TimelineView.Listener {
            override fun onScrub(positionUs: Long) = vm.seekTo(positionUs)

            override fun onInteractionChanged(active: Boolean) {
                if (active) vm.pause()
                vm.player.setScrubbing(active)
            }

            override fun onClipSelected(clipId: String?) = selectAndOpen(clipId)

            override fun onClipMoved(clipId: String, newStartUs: Long, targetLayerId: String) =
                vm.moveClip(clipId, newStartUs, targetLayerId)

            override fun onClipTrimmed(clipId: String, edge: TrimEdge, edgeUs: Long, final: Boolean) =
                vm.trimClip(clipId, edge, edgeUs, final)

            override fun onLayerHeaderTap(layerId: String) = showLayerMenu(layerId)

            override fun onLayerSwitch(layerId: String, switch: LayerSwitch) = onLayerSwitchTap(layerId, switch)

            override fun onKeyframeTap(clipId: String, timelineUs: Long) {
                vm.pause()
                vm.select(clipId)
                vm.seekTo(timelineUs)
            }

            override fun onKeyframesMoved(clipId: String, fromUs: Long, toUs: Long, lastUs: Long, final: Boolean): Boolean {
                vm.pause()
                return vm.moveKeyframes(clipId, fromUs, toUs, lastUs, final)
            }

            override fun onAddMedia() = launchMediaPicker()

            override fun onBookmarkTap(bookmarkId: String) {
                vm.pause()
                vm.project?.bookmark(bookmarkId)?.let { vm.seekTo(it.timeUs) }
                showBookmarkEditor(bookmarkId)
            }

            override fun onBookmarkMoved(bookmarkId: String, timeUs: Long, final: Boolean) =
                vm.moveBookmark(bookmarkId, timeUs, final)

            override fun onOpenComp(clipId: String) = vm.openComp(clipId)

            override fun onClipToggled(clipId: String) = vm.togglePickedClip(clipId)

            override fun onLayerToggled(layerId: String) = vm.togglePickedLayer(layerId)
        }
    }

    private fun setupPreview() {
        preview.transformButton.setOnClickListener { vm.toggleTransformMode() }
        preview.overlay.listener = object : TransformOverlayView.Listener {
            override fun onTransformChanged(clipId: String, values: TransformValues, final: Boolean) =
                vm.setTransformValues(clipId, values, final)

            override fun onTapClip(clipId: String?) = selectAndOpen(clipId)

            override fun onDoubleTapClip(clipId: String) {
                if (vm.project?.clip(clipId) is CompClip) vm.openComp(clipId) else showTextEditor(clipId)
            }

            override fun onMaskPathChanged(clipId: String, maskId: String, path: com.vvfx.core.model.MaskPath, final: Boolean) =
                vm.setMaskPath(clipId, maskId, path, final)

            override fun onMaskVertexInserted(clipId: String, maskId: String, segment: Int, t: Float) =
                vm.insertMaskVertex(clipId, maskId, segment, t)

            override fun onMaskVertexDeleted(clipId: String, maskId: String, index: Int) =
                vm.deleteMaskVertex(clipId, maskId, index)

            override fun onMaskTapOutside() = vm.finishMaskEditing()
        }
    }

    private fun onLayerSwitchTap(layerId: String, switch: LayerSwitch) {
        when (switch) {
            LayerSwitch.VISIBILITY -> vm.toggleLayer(layerId)
            LayerSwitch.MOTION_BLUR -> vm.toggleMotionBlur(layerId)
            LayerSwitch.FRAME_BLEND -> vm.cycleFrameBlend(layerId)
            LayerSwitch.GRAPH -> vm.openGraph(layerId)
        }
    }

    /** Tapping a clip selects it and, if no editor is open, opens its properties. */
    private fun selectAndOpen(clipId: String?) {
        vm.select(clipId)
        if (clipId != null && vm.state.value.panel == null) vm.openPanel(PanelKind.PROPERTIES)
    }

    // endregion

    // region Layout: tool bar <-> bottom-half panel ------------------------------------------------------

    private fun panelOpenHeight(): Int = (root.height * PANEL_FRACTION).roundToInt()

    /** Sizes the zones for [openFraction], interpolating between the closed and open layouts. */
    private fun applyLayout() {
        val h = root.height
        if (h == 0) return
        laidOutHeight = h
        val t = openFraction
        // Taller than the default when the phone's text size is large, so labels never clip.
        val toolFull = maxOf(resources.getDimensionPixelSize(UiR.dimen.vvfx_tool_bar_height), ToolButton.naturalHeight(this))
        val panelOpen = panelOpenHeight()
        val bar = if (compBar.visibility == View.VISIBLE) dp(COMP_BAR_DP) else 0
        // Big preview leaves just enough timeline to scrub; normal leaves half the screen to it.
        val bigClosed = h - topBar.height - bar - toolFull - dp(BIG_PREVIEW_TIMELINE_DP)
        val previewClosed = lerp((h * PREVIEW_FRACTION).roundToInt(), bigClosed, bigFraction)
        val minTimeline = lerp(dp(MIN_TIMELINE_DP), dp(BIG_PREVIEW_TIMELINE_DP), bigFraction)
        val previewOpen = (h - topBar.height - bar - panelOpen - minTimeline).coerceIn(dp(MIN_PREVIEW_DP), previewClosed)
        previewZone.setHeight(lerp(previewClosed, previewOpen, t))
        panelSheet.setHeight((panelOpen * t).roundToInt())
        toolBar.setHeight((toolFull * (1f - t)).roundToInt())
        panelSheet.visibility = if (t > 0f) View.VISIBLE else View.GONE
        toolBar.visibility = if (t < 1f) View.VISIBLE else View.GONE
    }

    private var bigPreview = false
    private var bigFraction = 0f
    private var sizeAnimator: ValueAnimator? = null

    private fun animatePreviewSize() {
        sizeAnimator?.cancel()
        sizeAnimator = ValueAnimator.ofFloat(bigFraction, if (bigPreview) 1f else 0f).apply {
            duration = PANEL_ANIM_MS
            interpolator = VvfxEase
            addUpdateListener {
                bigFraction = it.animatedValue as Float
                applyLayout()
            }
            start()
        }
    }

    private fun animateTo(target: Float) {
        targetFraction = target
        panelAnimator?.cancel()
        if (root.height == 0) {
            openFraction = target
            return
        }
        panelAnimator = ValueAnimator.ofFloat(openFraction, target).apply {
            duration = (PANEL_ANIM_MS * kotlin.math.abs(target - openFraction)).toLong().coerceAtLeast(120)
            interpolator = VvfxEase
            addUpdateListener {
                openFraction = it.animatedValue as Float
                applyLayout()
            }
            start()
        }
    }

    private fun panel(kind: PanelKind): EditorPanel = panels.getOrPut(kind) {
        val panel = when (kind) {
            PanelKind.PROPERTIES -> PropertiesPanel(
                this,
                vm,
                onEditText = ::showTextEditor,
                onRenameClip = ::showRenameClipDialog,
                onEditBookmark = ::showBookmarkEditor,
                onRenameComp = ::showRenameCompDialog,
            )
            PanelKind.EFFECTS -> EffectsPanel(
                this,
                vm,
                onImportPreset = { pickPreset.launchOrSay(this, arrayOf("*/*")) },
                onShowPresetLog = ::showPresetLog,
                onOpenSavedPreset = { saved ->
                    lifecycleScope.launch {
                        vm.readSavedPreset(saved.id)
                            .onSuccess { showPresetDialog(it, saved.name) }
                            .onFailure { message("Couldn't open ${saved.name}") }
                    }
                },
                onSavedPresetMenu = ::showSavedPresetMenu,
            ).also { it.setSavedPresets(vm.savedPresets.value) }
            PanelKind.COLOR -> ColorPanel(this, vm) { clipId ->
                lutTarget = clipId
                pickLut.launchOrSay(this, arrayOf("*/*"))
            }
            PanelKind.AUDIO -> AudioPanel(this, vm) { pickAudio.launchOrSay(this, arrayOf("audio/*")) }
            PanelKind.GRAPH -> GraphPanel(this, vm)
        }
        panel.visibility = View.GONE
        panelContainer.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        panel
    }

    /** Shows the requested panel (or the tool bar) and keeps the closing panel visible while it slides away. */
    private fun syncPanel(s: EditorState) {
        val kind = s.panel
        if (kind != null && kind != shownPanel) {
            shownPanel = kind
            val showing = panel(kind)
            panels.forEach { (k, v) -> v.visibility = if (k == kind) View.VISIBLE else View.GONE }
            showing.bind(s, vm.positionUs)
        }
        panelTools.forEach { (k, b) -> b.active = k == kind }
        closePanelOnBack.isEnabled = kind != null
        val want = if (kind != null) 1f else 0f
        if (want != targetFraction) animateTo(want)
        shownPanel?.let { panelTitle.text = titleFor(it, s) }
        val showActions = kind == PanelKind.PROPERTIES && s.selectedClip != null
        panelActions.forEach { it.visibility = if (showActions) View.VISIBLE else View.GONE }
    }

    private fun titleFor(kind: PanelKind, s: EditorState): String =
        if (kind == PanelKind.GRAPH) {
            s.selectedClip?.let { "Graph · ${it.displayName}" } ?: kind.title
        } else if (kind != PanelKind.PROPERTIES) {
            kind.title
        } else {
            when (s.selectedClip) {
                null -> if (s.inComp) "Composition" else "Timeline"
                is CompClip -> "Compound clip"
                is MediaClip -> if (vm.isOverlay(s.selectedClipId.orEmpty(), s.project)) "Overlay video" else "Video"
                is TextClip -> "Text"
                is AudioClip -> "Audio clip"
                is EffectClip -> "Adjustment layer"
                is NullClip -> "Null"
                is ShapeClip -> "Shape layer"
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
        projectName.text = s.root?.name ?: p.name
        undoButton.isEnabled = s.canUndo
        redoButton.isEnabled = s.canRedo
        busy.visibility = if (s.busy) View.VISIBLE else View.GONE

        renderCompBar(s)
        selectTool.active = s.selectMode
        exitSelectOnBack.isEnabled = s.selectMode
        closeCompOnBack.isEnabled = s.inComp
        timeline.selectMode = s.selectMode
        timeline.setMultiSelection(s.pickedClipIds, s.pickedLayerIds)
        timeline.setProject(p, s.selectedClipId)
        timeline.graphLayerId = if (s.panel == PanelKind.GRAPH) s.graphLayerId else null
        val pos = vm.positionUs
        preview.setTransformMode(s.transformMode)
        preview.bind(p, pos, s.selectedClipId, maskEditing(s))
        durationText.text = TimeFormat.timecode(p.durationUs, p.fps)
        val hasSelection = s.selectedClip != null
        selectionTools.forEach { it.isEnabled = hasSelection }
        syncPanel(s)
        shownPanel?.let { panels[it]?.bind(s, pos) }

        val mainCount = p.mainLayer.clips.size
        if ((lastMainClipCount <= 0) && mainCount > 0) timeline.zoomToFit()
        lastMainClipCount = mainCount
    }

    /** The path bar: shown inside a composition, each level tappable to go back to it. */
    private fun renderCompBar(s: EditorState) {
        val show = s.inComp
        val wasShown = compBar.visibility == View.VISIBLE
        compBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show != wasShown) root.post { applyLayout() }
        if (!show) {
            shownPath = null
            return
        }
        if (s.pathNames == shownPath) return
        shownPath = s.pathNames
        compPathRow.removeAllViews()
        s.pathNames.forEachIndexed { i, name ->
            val last = i == s.pathNames.lastIndex
            if (i > 0) {
                compPathRow.addView(
                    TextView(this).apply {
                        text = "›"
                        setTextColor(VvfxColors.TEXT_DISABLED)
                        textSize = 14f
                        setPadding(dp(2), 0, dp(2), 0)
                    },
                )
            }
            compPathRow.addView(
                TextView(this).apply {
                    text = if (i == 0) "Project" else name
                    textSize = 13f
                    setTextColor(if (last) VvfxColors.ACCENT else VvfxColors.TEXT_SECONDARY)
                    if (last) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(6), 0)
                    minHeight = dp(36)
                    if (!last) {
                        contentDescription = "Go to ${text}"
                        setOnClickListener { vm.goToPathLevel(i) }
                    } else {
                        contentDescription = "$name, open"
                        setOnClickListener { showRenameCompDialog() }
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
        }
        compPathScroll.post { compPathScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun maskEditing(s: EditorState): TransformOverlayView.MaskEditing? =
        s.maskId?.let { m -> s.selectedClipId?.let { TransformOverlayView.MaskEditing(it, m, s.maskPen, shapeItem = s.maskShapeItem) } }

    private fun onPosition(us: Long) {
        val s = vm.state.value
        val p = s.project ?: return
        timeline.setPosition(us)
        timecode.text = TimeFormat.timecode(us, p.fps)
        preview.bind(p, us, s.selectedClipId, maskEditing(s))
        // Keyframe indicators and the grade target follow the playhead; refresh at ~10 Hz.
        val now = android.os.SystemClock.uptimeMillis()
        if (shownPanel != null && (!vm.player.isPlaying.value || now - lastPanelBindMs > PANEL_REFRESH_MS)) {
            lastPanelBindMs = now
            shownPanel?.let { panels[it]?.bind(s, us) }
        }
    }

    // endregion

    // region Dialogs and menus ------------------------------------------------------------------------------

    private fun launchMediaPicker() {
        pickMedia.launchOrSay(this, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    /** Picks what the new shape layer starts with; a path is drawn on the preview. */
    private fun showShapeMenu(anchor: View) {
        val kinds = listOf(ShapeKind.RECTANGLE, ShapeKind.ELLIPSE, ShapeKind.POLYGON, ShapeKind.STAR, ShapeKind.PATH)
        PopupMenu(this, anchor, Gravity.TOP).apply {
            kinds.forEachIndexed { i, k -> menu.add(0, i, i, if (k == ShapeKind.PATH) "Pen" else k.label) }
            setOnMenuItemClickListener { item ->
                vm.addShape(kinds[item.itemId])
                true
            }
        }.show()
    }

    private fun showLayerMenu(layerId: String) {
        val p = vm.project ?: return
        val layer = p.layer(layerId) ?: return
        val anchor = timeline
        PopupMenu(this, anchor, Gravity.START).apply {
            menu.add(0, 0, 0, if (layer.expanded) "Collapse row" else "Expand row")
            menu.add(0, 1, 1, if (layer.locked) "Unlock layer" else "Lock layer")
            if (layer.type == LayerType.AUDIO || layer.hasAudio) menu.add(0, 2, 2, if (layer.solo) "Unsolo" else "Solo")
            if (layer.clips.isNotEmpty()) menu.add(0, 4, 3, "Precompose layer…")
            if (!layer.isMain) menu.add(0, 3, 4, "Delete layer")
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
                    4 -> showPrecomposeDialog(emptySet(), setOf(layerId))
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

    /**
     * Precompose: names the new composition and, when a single video or text clip is the target,
     * asks whether its attributes stay outside on the compound clip or move inside with it.
     */
    private fun showPrecomposeDialog(clipIds: Set<String>, layerIds: Set<String>) {
        if (clipIds.isEmpty() && layerIds.isEmpty()) {
            message("Select a clip first, or tap Select to pick several clips or whole layers")
            return
        }
        vm.pause()
        val canLeave = vm.canLeaveAttributes(clipIds, layerIds)
        val (field, edit) = textField(vm.nextCompName(), "New composition name", multiLine = false)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
        }
        var group: RadioGroup? = null
        if (canLeave) {
            val clipName = (clipIds.firstOrNull() ?: vm.project?.layer(layerIds.first())?.clips?.firstOrNull()?.id)
                ?.let { vm.project?.clip(it)?.displayName } ?: "the clip"
            fun option(title: String, detail: String) = RadioButton(this).apply {
                id = View.generateViewId()
                text = android.text.SpannableStringBuilder(title).apply {
                    append("\n")
                    val start = length
                    append(detail)
                    setSpan(android.text.style.ForegroundColorSpan(VvfxColors.TEXT_SECONDARY), start, length, 0)
                    setSpan(android.text.style.RelativeSizeSpan(0.86f), start, length, 0)
                }
                setTextColor(VvfxColors.TEXT_PRIMARY)
                buttonTintList = android.content.res.ColorStateList.valueOf(VvfxColors.ACCENT)
                setPadding(dp(8), dp(8), 0, dp(8))
            }
            val leave = option(
                "Leave all attributes on this timeline",
                "$clipName's transform, effects, colour, fades, blend and sound level stay on the new compound clip. Only the plain clip goes inside.",
            )
            val move = option(
                "Move all attributes into the new composition",
                "$clipName goes inside exactly as it is. The compound clip starts plain.",
            )
            group = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(dp(20), dp(10), dp(20), 0)
                addView(leave)
                addView(move)
                check(leave.id)
            }
            body.addView(group)
        } else {
            body.addView(
                TextView(this).apply {
                    text = "Everything selected moves inside with its transforms, effects and fades. Timing is kept: the new compound clip sits where the clips were."
                    setTextColor(VvfxColors.TEXT_SECONDARY)
                    textSize = 13f
                    setPadding(dp(24), dp(12), dp(24), 0)
                },
            )
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Precompose")
            .setView(body)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Precompose") { _, _ ->
                val leaveChosen = group?.let { g -> g.checkedRadioButtonId == g.getChildAt(0).id } ?: false
                vm.precompose(clipIds, layerIds, edit.text?.toString().orEmpty(), leaveChosen)
            }
            .show()
    }

    private fun showRenameCompDialog() {
        val s = vm.state.value
        if (!s.inComp) return
        val name = s.project?.name ?: return
        val (view, edit) = textField(name, "Composition name", multiLine = false)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename composition")
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ -> vm.renameComp(edit.text?.toString().orEmpty()) }
            .show()
            .also { edit.requestFocus() }
    }

    private fun showRenameClipDialog(clipId: String) {
        val clip = vm.project?.clip(clipId) ?: return
        val (view, edit) = textField(clip.displayName, "Name", multiLine = false)
        MaterialAlertDialogBuilder(this)
            .setTitle(
                when (clip) {
                    is NullClip -> "Rename null"
                    is CompClip -> "Rename compound clip"
                    else -> "Rename layer"
                },
            )
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ -> vm.renameClip(clipId, edit.text?.toString().orEmpty()) }
            .show()
            .also { edit.requestFocus() }
    }

    /** Drops a bookmark at the playhead; if one is already on this frame, opens it instead. */
    private fun addBookmarkAtPlayhead() {
        val before = vm.project?.bookmarks?.size ?: return
        val id = vm.addBookmark() ?: return
        if ((vm.project?.bookmarks?.size ?: 0) > before) {
            Snackbar.make(root, "Bookmark added", Snackbar.LENGTH_SHORT)
                .setAction("Edit") { showBookmarkEditor(id) }
                .also { if (toolBar.visibility == View.VISIBLE) it.anchorView = toolBar }
                .show()
        } else {
            showBookmarkEditor(id)
        }
    }

    private fun showBookmarkEditor(bookmarkId: String) {
        val p = vm.project ?: return
        val mark = p.bookmark(bookmarkId) ?: return
        var color = mark.color
        val (field, edit) = textField(mark.name, "Name", multiLine = false)
        lateinit var swatches: SwatchRow
        swatches = SwatchRow(this, BookmarkColors.palette) { c ->
            color = c
            swatches.select(c)
        }
        swatches.select(color)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field)
            addView(
                TextView(context).apply {
                    text = "Colour"
                    setTextColor(VvfxColors.TEXT_SECONDARY)
                    textSize = 12f
                    setPadding(dp(24), dp(14), dp(24), dp(8))
                },
            )
            addView(
                HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    setPadding(dp(24), 0, dp(14), 0)
                    clipToPadding = false
                    addView(swatches)
                },
            )
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Bookmark · ${TimeFormat.timecode(mark.timeUs, p.fps)}")
            .setView(body)
            .setNeutralButton("Delete") { _, _ -> vm.deleteBookmark(bookmarkId) }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> vm.updateBookmark(bookmarkId, edit.text?.toString().orEmpty(), color) }
            .show()
    }

    private fun showRenameDialog() {
        val p = vm.state.value.root ?: return
        val (view, edit) = textField(p.name, "Project name", multiLine = false)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename project")
            .setView(view)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Rename") { _, _ -> vm.rename(edit.text?.toString().orEmpty()) }
            .show()
    }

    private fun showExportSheet() {
        val p = vm.state.value.root ?: return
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
        Snackbar.make(root, text, Snackbar.LENGTH_SHORT)
            .also { if (toolBar.visibility == View.VISIBLE) it.anchorView = toolBar }
            .show()
    }

    private fun displayName(uri: Uri, fallback: String = "LUT"): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.substringBeforeLast('.') ?: fallback

    /**
     * After an .ffx is read: shows what each of its effects becomes and what is missing, and asks
     * where it goes (the clip, an adjustment layer over it, or one at the playhead) and whether it
     * keeps its own timing or stretches to fit.
     */
    private fun showSavedPresetMenu(saved: SavedPreset, anchor: View) {
        android.widget.PopupMenu(this, anchor).apply {
            menu.add(0, 0, 0, "Rename")
            menu.add(0, 1, 1, "Delete")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> {
                        val (view, edit) = textField(saved.name, "Name", multiLine = false)
                        MaterialAlertDialogBuilder(this@EditorActivity)
                            .setTitle("Rename preset")
                            .setView(view)
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Rename") { _, _ -> vm.renameSavedPreset(saved.id, edit.text?.toString().orEmpty()) }
                            .show()
                            .also { edit.requestFocus() }
                    }
                    1 -> MaterialAlertDialogBuilder(this@EditorActivity)
                        .setTitle("Delete \"${saved.name}\"?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Delete") { _, _ -> vm.deleteSavedPreset(saved.id) }
                        .show()
                }
                true
            }
        }.show()
    }

    private fun showPresetDialog(preset: FfxPreset, name: String) {
        vm.pause()
        val conv = PresetImport.convert(preset)
        val target = vm.gradeTarget()
        val targetName = target?.displayName
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun line(text: CharSequence, color: Int = VvfxColors.TEXT_SECONDARY, size: Float = 13f, top: Int = 2) = TextView(this).apply {
            this.text = text
            setTextColor(color)
            textSize = size
            setPadding(0, dp(top), 0, 0)
        }
        fun header(text: String) = line(text, VvfxColors.TEXT_PRIMARY, 14f, top = 14)
        val seconds = preset.animatedSpanSec
        val info = "${preset.width}×${preset.height} · ${"%.3g".format(preset.fps)} fps"
        body.addView(line(if (seconds > 0) "$info · animates for ${"%.2f".format(seconds)} s" else info))
        if (conv.mapped.isNotEmpty()) {
            body.addView(header("Becomes"))
            conv.mapped.forEach { (from, to) -> body.addView(line("$from  →  $to")) }
        }
        if (conv.opacity != null) body.addView(line("Layer opacity  →  clip opacity"))
        if (conv.missingEffects.isNotEmpty()) {
            body.addView(header("Not in VVFX yet"))
            conv.missingEffects.forEach { body.addView(line("${it.effect}: ${it.message}", VvfxColors.KEYFRAME)) }
        }
        val partial = conv.notes.filterNot { it.missing }
        if (partial.isNotEmpty()) {
            body.addView(header("Partly supported"))
            partial.forEach { body.addView(line("${it.effect}: ${it.message}")) }
        }
        if (conv.mapped.isEmpty() && conv.opacity == null) {
            vm.presetLog.record(name, conv)
            body.addView(line("Nothing in this preset has a VVFX version yet. It was added to the import log.", top = 14))
            MaterialAlertDialogBuilder(this)
                .setTitle(name)
                .setView(ScrollView(this).apply { addView(body) })
                .setPositiveButton("OK", null)
                .show()
            return
        }

        fun option(title: String, detail: String) = RadioButton(this).apply {
            id = View.generateViewId()
            text = android.text.SpannableStringBuilder(title).apply {
                append("\n")
                val start = length
                append(detail)
                setSpan(android.text.style.ForegroundColorSpan(VvfxColors.TEXT_SECONDARY), start, length, 0)
                setSpan(android.text.style.RelativeSizeSpan(0.86f), start, length, 0)
            }
            setTextColor(VvfxColors.TEXT_PRIMARY)
            buttonTintList = android.content.res.ColorStateList.valueOf(VvfxColors.ACCENT)
            setPadding(dp(8), dp(6), 0, dp(6))
        }
        body.addView(header("Apply to"))
        val places = ArrayList<Pair<RadioButton, EditorViewModel.PresetPlacement>>()
        if (target != null) {
            places += option(targetName ?: "This clip", "Adds the effects to the clip's own stack") to EditorViewModel.PresetPlacement.CLIP
            if (target !is EffectClip) {
                places += option("New adjustment layer over it", "Same length as $targetName; affects everything below") to
                    EditorViewModel.PresetPlacement.ADJUSTMENT_OVER_CLIP
            }
        }
        places += option(
            "New adjustment layer at the playhead",
            if (seconds > 0) "As long as the preset's animation" else "3 seconds long",
        ) to EditorViewModel.PresetPlacement.ADJUSTMENT_AT_PLAYHEAD
        val placeGroup = RadioGroup(this).apply {
            places.forEach { addView(it.first) }
            check(places.first().first.id)
        }
        body.addView(placeGroup)

        var timingGroup: RadioGroup? = null
        if (seconds > 0) {
            body.addView(header("Timing"))
            val keep = option("Keep the preset's timing", "Starts at the playhead, like applying it in After Effects")
            val fit = option("Stretch to fit", "The animation spans the whole clip or adjustment layer")
            val group = RadioGroup(this).apply {
                addView(keep)
                addView(fit)
                check(keep.id)
            }
            timingGroup = group
            body.addView(group)
            fun sync(checkedId: Int) {
                val atPlayhead = places.firstOrNull { it.first.id == checkedId }?.second == EditorViewModel.PresetPlacement.ADJUSTMENT_AT_PLAYHEAD
                fit.isEnabled = !atPlayhead
                if (atPlayhead) group.check(keep.id)
            }
            sync(placeGroup.checkedRadioButtonId)
            placeGroup.setOnCheckedChangeListener { _, id -> sync(id) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                val place = places.firstOrNull { it.first.id == placeGroup.checkedRadioButtonId }?.second ?: return@setPositiveButton
                val stretch = timingGroup?.let { g -> g.checkedRadioButtonId == g.getChildAt(1).id } ?: false
                vm.applyPreset(preset, name, place, stretch)
            }
            .show()
    }

    /** The import log: effects presets asked for that VVFX doesn't have yet, to copy or share. */
    private fun showPresetLog() {
        val log = vm.presetLog
        val text = log.read()
        val tally = log.missingTally()
        val summary = if (tally.isEmpty()) {
            "Nothing missing so far."
        } else {
            "Missing, most asked for first:\n" + tally.joinToString("\n") { (fx, n) -> "• $fx ×$n" }
        }
        val full = if (text.isBlank()) summary else "$summary\n\n$text"
        val view = TextView(this).apply {
            this.text = full
            setTextColor(VvfxColors.TEXT_SECONDARY)
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Preset import log")
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Share") { _, _ ->
                startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "VVFX preset import log")
                            .putExtra(Intent.EXTRA_TEXT, full),
                        "Share import log",
                    ),
                )
            }
            .setNeutralButton("Clear") { _, _ ->
                log.clear()
                message("Import log cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // endregion

    companion object {
        private const val MAX_IMPORT = 20
        /** Preview share of the screen while the tool bar shows. */
        private const val PREVIEW_FRACTION = 0.48f
        /** An open panel takes a little under half, so the preview stays readable. */
        private const val PANEL_FRACTION = 0.42f
        private const val MIN_TIMELINE_DP = 96
        private const val MIN_PREVIEW_DP = 200
        /** Timeline left visible under a big preview: about two layer rows. */
        private const val BIG_PREVIEW_TIMELINE_DP = 104
        private const val COMP_BAR_DP = 36
        private const val CLOSE_THRESHOLD = 0.65f
        private const val PANEL_ANIM_MS = 260L
        private const val FLING_VELOCITY = 1500f
        private const val PANEL_REFRESH_MS = 100L

        private fun lerp(a: Int, b: Int, t: Float): Int = (a + (b - a) * t).roundToInt()

        private fun View.setHeight(px: Int) {
            val lp = layoutParams
            if (lp.height != px) {
                lp.height = px
                layoutParams = lp
            }
        }

        fun intent(context: Context, projectId: String): Intent =
            Intent(context, EditorActivity::class.java).putExtra(EditorViewModel.EXTRA_PROJECT_ID, projectId)
    }
}
