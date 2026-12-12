package com.vvfx.feature.editor

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vvfx.core.model.parentIdOrNull
import com.vvfx.core.model.moveKeyframes
import com.vvfx.core.model.AnimatableProperty
import com.vvfx.core.model.TextAnimators
import com.vvfx.core.model.TextAnimatorDef
import com.vvfx.core.model.Shapes
import com.vvfx.core.model.ShapeOpType
import com.vvfx.core.model.ShapeOp
import com.vvfx.core.model.ShapeKind
import com.vvfx.core.model.ShapeItem
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.ClipProperties
import com.vvfx.core.model.KeyframeEase
import com.vvfx.core.model.PropertyRef
import com.vvfx.core.model.TemporalEase
import com.vvfx.core.model.BlendMode
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Clip
import com.vvfx.core.model.ColorGrade
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.Compositions
import com.vvfx.core.model.Precompose
import com.vvfx.core.model.Easing
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.ExportProgress
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.History
import com.vvfx.core.model.Ids
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.Mask
import com.vvfx.core.model.MaskMode
import com.vvfx.core.model.MaskPath
import com.vvfx.core.model.Masks
import com.vvfx.core.model.masksOrNull
import com.vvfx.core.model.withMasks
import com.vvfx.core.model.MIN_CLIP_US
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.MotionBlurSettings
import com.vvfx.core.model.BookmarkColors
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectStack
import com.vvfx.core.model.EffectType
import com.vvfx.core.model.Ffx
import com.vvfx.core.model.FfxPreset
import com.vvfx.core.model.ImportNote
import com.vvfx.core.model.PresetImport
import com.vvfx.core.model.PresetTarget
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Parenting
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.effectsOrNull
import com.vvfx.core.model.keyframeTimes
import com.vvfx.core.model.transformOrNull
import com.vvfx.core.model.withEffects
import com.vvfx.core.model.withGrade
import com.vvfx.core.model.withTransform
import com.vvfx.core.model.gradeOrNull
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.TextAnimation
import com.vvfx.core.model.TextClip
import com.vvfx.core.model.TextStyle
import com.vvfx.core.model.TimelineEditor
import com.vvfx.core.model.Transform
import com.vvfx.core.model.TransformProperty
import com.vvfx.core.model.TransformValues
import com.vvfx.core.model.TrimEdge
import com.vvfx.feature.effects.lut.LutStore
import com.vvfx.feature.export.ExportEngine
import com.vvfx.feature.preview.VvfxPlayer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.math.abs

/** Editors that open in the bottom half of the screen. */
enum class PanelKind(val title: String) {
    PROPERTIES("Properties"),
    EFFECTS("Effects"),
    COLOR("Color"),
    AUDIO("Audio"),
    GRAPH("Graph editor"),
}

data class EditorState(
    /** What the editor shows and edits: the whole project, or the composition open at the end of [compPath]. */
    val project: Project? = null,
    /** The whole project (what is saved and exported). */
    val root: Project? = null,
    /** Compound clip ids leading to the open composition, outermost first; empty at the top. */
    val compPath: List<String> = emptyList(),
    /** Names along the path bar: the project, then each open composition. */
    val pathNames: List<String> = emptyList(),
    val selectedClipId: String? = null,
    /** Select mode: taps pick several clips and whole layers, for precomposing. */
    val selectMode: Boolean = false,
    val pickedClipIds: Set<String> = emptySet(),
    val pickedLayerIds: Set<String> = emptySet(),
    /** Link mode: taps on clips attach them to (or detach them from) this null. Uses select mode's picks. */
    val linkParentId: String? = null,
    /** The open bottom-half panel, or null when the tool bar is showing. */
    val panel: PanelKind? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val notFound: Boolean = false,
    val busy: Boolean = false,
    /** Transform mode: dragging on the preview moves, scales and rotates the selected clip. Off, touches only select. */
    val transformMode: Boolean = false,
    /** The layer whose graph switch is lit while the graph editor is open. */
    val graphLayerId: String? = null,
    /** The mask of the selected clip whose path is shown and edited on the preview. */
    val maskId: String? = null,
    /** True while [maskId] is a new shape being drawn point by point with the pen. */
    val maskPen: Boolean = false,
    /** True when [maskId] is not a mask but a drawn path item of the selected shape layer. */
    val maskShapeItem: Boolean = false,
) {
    val selectedClip: Clip? get() = selectedClipId?.let { project?.clip(it) }

    /** True while a composition is open. */
    val inComp: Boolean get() = compPath.isNotEmpty()
}

/**
 * Editor state holder. Every edit is a pure function of the project (see [TimelineEditor]) so undo
 * is a history of immutable snapshots.
 *
 * Continuous gestures (slider drags, trims, transform drags) send live, non-final edits that are
 * computed from the project as it was when the gesture started and shown without touching the
 * history; the final edit of the gesture becomes one undo step.
 *
 * The [VvfxPlayer] lives here so playback survives configuration changes; it only holds the
 * application context.
 */
@HiltViewModel
class EditorViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    private val repository: ProjectRepository,
    private val probe: MediaProbe,
) : ViewModel() {

    private val projectId: String = savedStateHandle.get<String>(EXTRA_PROJECT_ID).orEmpty()
    private val handle = savedStateHandle

    val player = VvfxPlayer(context)
    private val exportEngine = ExportEngine(context)

    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _export = MutableStateFlow<ExportProgress?>(null)
    val exportState: StateFlow<ExportProgress?> = _export.asStateFlow()

    private var history: History<Project>? = null
    private var liveBase: Project? = null
    private var saveJob: Job? = null
    private var exportJob: Job? = null

    val positionUs: Long get() = player.positionUs.value
    val project: Project? get() = _state.value.project

    init {
        viewModelScope.launch {
            val p = runCatching { repository.load(projectId) }.getOrNull()
            if (p == null) {
                _state.update { it.copy(notFound = true) }
                return@launch
            }
            history = History(present = p)
            publish(p, selected = null)
            // Videos shared to VVFX: imported once, when the editor first opens the new project.
            val shared = handle.get<ArrayList<Uri>>(EXTRA_IMPORT)
            if (!shared.isNullOrEmpty() && handle.get<Boolean>(KEY_IMPORT_DONE) != true) {
                handle[KEY_IMPORT_DONE] = true
                importMedia(shared)
            }
        }
    }

    // region Core edit plumbing ---------------------------------------------------------------------

    /**
     * Shows [root]: the composition at the end of the open path (cut where it no longer
     * resolves, after an undo for example) becomes the edited project.
     */
    private fun publish(root: Project, selected: String? = _state.value.selectedClipId, path: List<String> = _state.value.compPath) {
        val h = history
        val views = Compositions.views(root, path)
        val valid = path.take(views.size - 1)
        val view = views.last()
        val sel = selected?.takeIf { view.clip(it) != null }
        _state.update { st ->
            val mask = st.maskId?.takeIf { id ->
                val c = sel?.let(view::clip)
                if (st.maskShapeItem) (c as? ShapeClip)?.items?.any { it.id == id } == true else c?.masksOrNull?.any { it.id == id } == true
            }
            st.copy(
                project = view,
                root = root,
                compPath = valid,
                pathNames = views.map { it.name },
                selectedClipId = sel,
                maskId = mask,
                maskPen = st.maskPen && mask != null,
                maskShapeItem = st.maskShapeItem && mask != null,
                pickedClipIds = st.pickedClipIds.filterTo(HashSet()) { view.clip(it) != null },
                pickedLayerIds = st.pickedLayerIds.filterTo(HashSet()) { view.layer(it) != null },
                canUndo = h?.canUndo == true,
                canRedo = h?.canRedo == true,
            )
        }
        player.setProject(view)
    }

    /**
     * Applies [block] to the project (the open composition, inside one). Returning null rejects
     * the edit (the UI snaps back). Non-final edits are live previews computed from the
     * gesture's starting project.
     */
    fun edit(final: Boolean = true, select: String? = _state.value.selectedClipId, block: (Project) -> Project?) {
        val path = _state.value.compPath
        editRoot(final, select) { root -> Compositions.edit(root, path, block) }
    }

    /**
     * Applies [block] to the whole project, whatever composition is open. Compositions nothing
     * shows any more are dropped on final edits (undo brings them back).
     */
    private fun editRoot(final: Boolean = true, select: String? = _state.value.selectedClipId, block: (Project) -> Project?) {
        val h = history ?: return
        val base = liveBase ?: h.present
        val next = block(base)?.let { if (final) Compositions.prune(it) else it }
        if (next == null) {
            liveBase = null
            publish(base)
            return
        }
        if (!final) {
            liveBase = base
            publish(next, select)
            return
        }
        liveBase = null
        if (next != base) {
            history = h.push(next)
            scheduleSave()
        }
        publish(next, select)
    }

    private fun editClip(clipId: String, final: Boolean = true, block: (Clip) -> Clip) =
        edit(final) { p -> TimelineEditor.updateClip(p, clipId, block) }

    fun undo() {
        val h = history ?: return
        if (!h.canUndo) return
        liveBase = null
        history = h.undo()
        publish(history!!.present)
        scheduleSave()
    }

    fun redo() {
        val h = history ?: return
        if (!h.canRedo) return
        liveBase = null
        history = h.redo()
        publish(history!!.present)
        scheduleSave()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(SAVE_DEBOUNCE_MS)
            save()
        }
    }

    /** Writes pending changes now (called when the editor goes to the background). */
    fun saveNow() {
        if (saveJob?.isActive != true) return
        saveJob?.cancel()
        viewModelScope.launch(NonCancellable) { save() }
    }

    private suspend fun save() {
        val p = history?.present ?: return
        val thumb = firstVideoUri(p)
        runCatching {
            withContext(Dispatchers.IO) { repository.save(p.copy(updatedAt = System.currentTimeMillis()), thumb) }
        }.onFailure { _messages.tryEmit("Couldn't save the project: ${it.message}") }
    }

    /** The first video the project shows, looking into compound clips, for the project's thumbnail. */
    private fun firstVideoUri(p: Project, depth: Int = 0): String? {
        val first = p.mainLayer.clips.minByOrNull { it.startUs } ?: return null
        return when (first) {
            is MediaClip -> first.uri
            is CompClip -> if (depth < Compositions.MAX_DEPTH) Compositions.view(p, first.compId)?.let { firstVideoUri(it, depth + 1) } else null
            else -> null
        }
    }

    // endregion

    // region Compositions -------------------------------------------------------------------------

    /** Opens compound clip [clipId]'s composition as the edited timeline, keeping the playhead on the same frame. */
    fun openComp(clipId: String) {
        val view = project ?: return
        val clip = view.clip(clipId) as? CompClip ?: return
        val path = _state.value.compPath
        if (path.size + 1 >= Compositions.MAX_DEPTH) {
            _messages.tryEmit("Compositions can nest ${Compositions.MAX_DEPTH - 1} deep")
            return
        }
        val root = history?.present ?: return
        val inner = Compositions.view(view, clip.compId) ?: return
        val t = Compositions.toCompTime(clip, positionUs.coerceIn(clip.startUs, clip.endUs - 1)).coerceIn(0, inner.durationUs)
        player.pause()
        liveBase = null
        exitSelectMode()
        _state.update { it.copy(panel = null, graphLayerId = null) }
        publish(root, selected = null, path = path + clipId)
        player.seekTo(t)
    }

    /** Goes up [levels] compositions (to the project with [levels] = the path length), selecting the compound clip left. */
    fun closeComp(levels: Int = 1) {
        val path = _state.value.compPath
        if (path.isEmpty() || levels <= 0) return
        val root = history?.present ?: return
        val views = Compositions.views(root, path)
        var t = positionUs
        val keep = (path.size - levels).coerceAtLeast(0)
        for (i in path.size - 1 downTo keep) {
            val clip = views[i].clip(path[i]) as? CompClip ?: break
            t = Compositions.toParentTime(clip, t).coerceIn(clip.startUs, maxOf(clip.startUs, clip.endUs - 1))
        }
        player.pause()
        liveBase = null
        exitSelectMode()
        _state.update { it.copy(panel = null, graphLayerId = null) }
        publish(root, selected = path[keep], path = path.take(keep))
        player.seekTo(t)
    }

    /** Opens the path bar's entry [index] (0 is the project). */
    fun goToPathLevel(index: Int) = closeComp(_state.value.compPath.size - index)

    /** Renames the open composition (and the compound clips still showing its old name). */
    fun renameComp(name: String) {
        val n = name.trim().ifBlank { return }
        val path = _state.value.compPath
        val view = project ?: return
        if (path.isEmpty()) return
        val oldName = view.name
        val compId = view.id
        editRoot { root ->
            val renamed = Compositions.edit(root, path) { it.copy(name = n) } ?: return@editRoot null
            Compositions.renameClips(renamed, compId, oldName, n)
        }
    }

    /** Sets the open composition's length; it can't be shorter than its main layer. */
    fun setCompDuration(us: Long) {
        val view = project ?: return
        if (!view.isCompView) return
        if (us < view.mainEndUs) _messages.tryEmit("A composition is at least as long as its main track")
        edit { TimelineEditor.setCompDuration(it, maxOf(us, view.mainEndUs, MIN_CLIP_US)) }
    }

    fun toggleSelectMode() {
        if (_state.value.selectMode) {
            exitSelectMode()
            return
        }
        val sel = _state.value.selectedClipId
        _state.update { it.copy(selectMode = true, pickedClipIds = setOfNotNull(sel), pickedLayerIds = emptySet(), panel = null, graphLayerId = null) }
        _messages.tryEmit("Select: tap clips, or layer names for whole layers, then Precompose")
    }

    fun exitSelectMode() {
        if (!_state.value.selectMode) return
        _state.update { it.copy(selectMode = false, pickedClipIds = emptySet(), pickedLayerIds = emptySet(), linkParentId = null) }
    }

    /** Starts link mode for [nullId]: the clips that follow it show as picked; taps add or remove them. */
    fun startLinking(nullId: String) {
        val p = project ?: return
        val n = p.clip(nullId) as? NullClip ?: return
        if (_state.value.linkParentId == nullId) {
            exitSelectMode()
            return
        }
        _state.update {
            it.copy(
                selectMode = true,
                linkParentId = nullId,
                pickedClipIds = Parenting.children(p, nullId).map { c -> c.id }.toSet(),
                pickedLayerIds = emptySet(),
                graphLayerId = null,
            )
        }
        _messages.tryEmit("Tap clips to link them to ${n.displayName}")
    }

    fun togglePickedClip(clipId: String) {
        val link = _state.value.linkParentId
        if (link != null) {
            toggleLink(link, clipId)
            return
        }
        _state.update { st ->
            st.copy(pickedClipIds = if (clipId in st.pickedClipIds) st.pickedClipIds - clipId else st.pickedClipIds + clipId)
        }
    }

    private fun toggleLink(nullId: String, clipId: String) {
        val p = project ?: return
        val clip = p.clip(clipId) ?: return
        if (clipId == nullId) return
        when {
            clip.parentIdOrNull == nullId -> setParent(clipId, null)
            Parenting.canParent(p, clipId, nullId) -> setParent(clipId, nullId)
            else -> {
                _messages.tryEmit("That would link the null to itself")
                return
            }
        }
        val after = project ?: return
        _state.update { it.copy(pickedClipIds = Parenting.children(after, nullId).map { c -> c.id }.toSet()) }
    }

    fun togglePickedLayer(layerId: String) {
        if (_state.value.linkParentId != null) return
        _state.update { st ->
        st.copy(pickedLayerIds = if (layerId in st.pickedLayerIds) st.pickedLayerIds - layerId else st.pickedLayerIds + layerId)
        }
    }

    /** What Precompose would take: the picks in select mode, else the selected clip. */
    fun precomposeTargets(): Pair<Set<String>, Set<String>> {
        val st = _state.value
        return if (st.selectMode && st.linkParentId == null) st.pickedClipIds to st.pickedLayerIds else setOfNotNull(st.selectedClipId) to emptySet()
    }

    fun canLeaveAttributes(clipIds: Set<String>, layerIds: Set<String>): Boolean =
        project?.let { Precompose.canLeaveAttributes(it, clipIds, layerIds) } ?: false

    fun nextCompName(): String = project?.let(Compositions::nextName) ?: "Precomp 1"

    /** Moves [clipIds] and the whole layers [layerIds] into a new composition. */
    fun precompose(clipIds: Set<String>, layerIds: Set<String>, name: String, leaveAttributes: Boolean) {
        if (clipIds.isEmpty() && layerIds.isEmpty()) {
            _messages.tryEmit("Select clips, or tap Select to pick several clips or whole layers")
            return
        }
        var made: String? = null
        val n = name.trim().ifBlank { nextCompName() }
        edit { view ->
            when (val r = Precompose.precompose(view, clipIds, layerIds, n, leaveAttributes)) {
                is Precompose.Result.Done -> r.project.also { made = r.clipId }
                is Precompose.Result.Refused -> {
                    _messages.tryEmit(r.reason)
                    null
                }
            }
        }
        made?.let { id ->
            exitSelectMode()
            select(id)
            _messages.tryEmit("Precomposed into $n. Double-tap it to open.")
        }
    }

    // endregion

    // region Selection, mode and transport -----------------------------------------------------------

    fun select(clipId: String?) {
        if (_state.value.selectedClipId == clipId) return
        if (_state.value.maskId != null) finishMaskEditing()
        _state.update { it.copy(selectedClipId = clipId, maskId = null, maskPen = false, maskShapeItem = false) }
    }

    /**
     * Opens a bottom-half panel. The Effects and Color panels edit the selection or the video under
     * the playhead; that video is selected so it is clear what is being edited.
     */
    fun openPanel(kind: PanelKind) {
        if ((kind == PanelKind.EFFECTS || kind == PanelKind.COLOR) && _state.value.selectedClipId == null) {
            gradeTarget()?.let { select(it.id) }
        }
        _state.update { it.copy(panel = kind, graphLayerId = if (kind == PanelKind.GRAPH) it.graphLayerId else null) }
    }

    fun toggleTransformMode() {
        val on = !_state.value.transformMode
        _state.update { it.copy(transformMode = on) }
        _messages.tryEmit(if (on) "Transform on: drag the selected clip in the preview to move it, pinch to scale and rotate" else "Transform off: the preview only selects")
    }

    fun closePanel() = _state.update { it.copy(panel = null, graphLayerId = null) }

    /**
     * Opens the graph editor for a layer (the graph switch in its header). It shows the selected
     * clip if it is on that layer, else the clip under the playhead, else the first clip with
     * keyframes, else the first clip.
     */
    fun openGraph(layerId: String) {
        val p = project ?: return
        val layer = p.layer(layerId) ?: return
        if (_state.value.panel == PanelKind.GRAPH && _state.value.graphLayerId == layerId) {
            closePanel()
            return
        }
        val clips = layer.clips.sortedBy { it.startUs }
        val clip = clips.firstOrNull { it.id == _state.value.selectedClipId }
            ?: clips.firstOrNull { positionUs in it.startUs until it.endUs }
            ?: clips.firstOrNull { ClipProperties.animated(it).isNotEmpty() }
            ?: clips.firstOrNull()
        if (clip == null) {
            _messages.tryEmit("This layer has no clips to graph")
            return
        }
        _state.update { it.copy(selectedClipId = clip.id, panel = PanelKind.GRAPH, graphLayerId = layerId) }
    }

    /** Opens the graph editor for a clip (the graph button in its properties). */
    fun openGraphForClip(clipId: String) {
        val layer = project?.layerOf(clipId) ?: return
        _state.update { it.copy(selectedClipId = clipId, panel = PanelKind.GRAPH, graphLayerId = layer.id) }
    }

    fun seekTo(us: Long) = player.seekTo(us)

    fun togglePlay() = player.togglePlay()

    fun pause() = player.pause()

    private fun localTime(c: Clip): Long = (positionUs - c.startUs).coerceIn(0, c.durationUs)

    // endregion

    // region Import -----------------------------------------------------------------------------------

    /**
     * A reference to [uri] that stays readable after this session: the picker's own uri when the
     * app can keep access to it, otherwise (a video shared from another app) a copy in app storage.
     */
    private suspend fun keepReadable(uri: Uri): Uri {
        if (uri.scheme == "file") return uri
        val kept = runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess
        if (kept) return uri
        return withContext(Dispatchers.IO) {
            runCatching {
                // Each copy in its own folder, under the file's own name, so the clip keeps its name.
                val dir = java.io.File(context.filesDir, "imports/${Ids.new()}").apply { mkdirs() }
                val type = context.contentResolver.getType(uri).orEmpty()
                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "mp4"
                val shown = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                val name = shown?.replace(Regex("[/\\\\:*?\"<>|]"), "_")?.takeIf { it.isNotBlank() } ?: "video.$ext"
                val file = java.io.File(dir, name)
                context.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it, 1 shl 16) } }
                Uri.fromFile(file)
            }.getOrDefault(uri)
        }
    }

    fun importMedia(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val readable = uris.map { keepReadable(it) }
            val infos = readable.mapNotNull { probe.probe(it) }.filter { it.hasVideo && it.durationUs >= MIN_CLIP_US }
            _state.update { it.copy(busy = false) }
            if (infos.size < uris.size) _messages.tryEmit("${uris.size - infos.size} file(s) couldn't be read as video")
            if (infos.isEmpty()) return@launch
            val wasEmpty = project?.mainLayer?.clips?.isEmpty() == true
            var inserted: List<String> = emptyList()
            edit { p ->
                val (np, ids) = TimelineEditor.insertMedia(p, infos, if (p.mainLayer.clips.isEmpty()) null else positionUs)
                inserted = ids
                np
            }
            inserted.firstOrNull()?.let { id ->
                select(id)
                if (!wasEmpty) project?.clip(id)?.let { seekTo(it.startUs) }
            }
        }
    }

    /**
     * Adds videos as overlays at the playhead, picture-in-picture, above the main layer. With an
     * empty main layer they go on the main layer instead, since overlays play over the main video.
     */
    fun importOverlay(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (project?.mainLayer?.clips.isNullOrEmpty()) {
            _messages.tryEmit("Overlays play on top of the main video, so this one starts the main track")
            importMedia(uris)
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            val readable = uris.map { keepReadable(it) }
            val infos = readable.mapNotNull { probe.probe(it) }.filter { it.hasVideo && it.durationUs >= MIN_CLIP_US }
            _state.update { it.copy(busy = false) }
            if (infos.size < uris.size) _messages.tryEmit("${uris.size - infos.size} file(s) couldn't be read as video")
            if (infos.isEmpty()) return@launch
            var inserted: List<String> = emptyList()
            edit { p ->
                val (np, ids) = TimelineEditor.insertOverlays(p, infos, positionUs)
                inserted = ids
                np
            }
            inserted.firstOrNull()?.let(::select)
            val p = project ?: return@launch
            if (inserted.any { id -> (p.clip(id)?.endUs ?: 0) > p.durationUs }) {
                _messages.tryEmit("Overlays show only while the main track plays; trim or extend to fit")
            }
        }
    }

    /** True if [clipId] is a video on an overlay layer (not the main one). */
    fun isOverlay(clipId: String, p: Project? = project): Boolean =
        p?.layerOf(clipId)?.let { it.type == LayerType.VIDEO && !it.isMain } == true

    fun setBlendMode(clipId: String, mode: BlendMode) = editClip(clipId) { c ->
        when (c) {
            is MediaClip -> c.copy(blendMode = mode)
            is CompClip -> c.copy(blendMode = mode)
            is ShapeClip -> c.copy(blendMode = mode)
            else -> c
        }
    }

    fun importAudio(uri: Uri) {
        viewModelScope.launch {
            val info = probe.probe(keepReadable(uri))
            if (info == null || !info.hasAudio) {
                _messages.tryEmit("That file has no audio track")
                return@launch
            }
            val clip = AudioClip(Ids.new(), info.uri, info.name, startUs = positionUs, sourceDurationUs = info.durationUs)
            edit(select = clip.id) { p -> TimelineEditor.addClip(p, LayerType.AUDIO, clip) }
        }
    }

    fun importLut(uri: Uri, displayName: String, targetClipId: String?) {
        viewModelScope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { LutStore.get(context).import(context, uri, displayName) } }
            result.onSuccess { lut ->
                if (targetClipId != null) editGrade(targetClipId) { it.copy(lutId = lut.ref, lutIntensity = 1f) }
                _messages.tryEmit("Imported ${lut.name}")
            }.onFailure { _messages.tryEmit("Couldn't import LUT: ${it.message}") }
        }
    }

    // endregion

    // region After Effects presets ---------------------------------------------------------------------

    /** Where an imported preset goes; see [applyPreset]. */
    enum class PresetPlacement { CLIP, ADJUSTMENT_OVER_CLIP, ADJUSTMENT_AT_PLAYHEAD }

    val presetLog: PresetLog by lazy { PresetLog(context) }

    private val presetLibrary by lazy { PresetLibrary(context) }
    private val _savedPresets = MutableStateFlow<List<SavedPreset>>(emptyList())
    /** Presets the user imported, newest first. */
    val savedPresets: StateFlow<List<SavedPreset>> = _savedPresets

    fun loadSavedPresets() {
        viewModelScope.launch { _savedPresets.value = withContext(Dispatchers.IO) { presetLibrary.list() } }
    }

    /** Reads an After Effects .ffx preset and keeps it in the library under [name]. */
    suspend fun readPreset(uri: Uri, name: String): Result<FfxPreset> = runCatching {
        val bytes = withContext(Dispatchers.IO) {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Couldn't open the file")
        }
        val preset = Ffx.read(bytes)
        withContext(Dispatchers.IO) { presetLibrary.add(name, bytes) }
        loadSavedPresets()
        preset
    }

    suspend fun readSavedPreset(id: String): Result<FfxPreset> = runCatching {
        Ffx.read(withContext(Dispatchers.IO) { presetLibrary.bytes(id) })
    }

    fun renameSavedPreset(id: String, name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { presetLibrary.rename(id, name) }
            loadSavedPresets()
        }
    }

    fun deleteSavedPreset(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { presetLibrary.delete(id) }
            loadSavedPresets()
        }
    }

    /**
     * Applies [preset]. With [stretch] its animation is stretched to the target clip's length;
     * otherwise it keeps the preset's timing and starts at the playhead. An adjustment layer can't
     * change a clip's timing or opacity, so v_Retime and layer opacity go to the video under it.
     */
    fun applyPreset(preset: FfxPreset, name: String, placement: PresetPlacement, stretch: Boolean) {
        val p = project ?: return
        val pos = positionUs
        val clip = gradeTarget(p)
        val spanUs = (preset.animatedSpanSec * 1_000_000).toLong()
        val (start, dur) = when (placement) {
            PresetPlacement.ADJUSTMENT_AT_PLAYHEAD -> pos to (if (spanUs > 0) spanUs else DEFAULT_CLIP_US)
            else -> (clip ?: run { _messages.tryEmit("Select a clip first"); return }).let { it.startUs to it.durationUs }
        }
        val scale = if (stretch && spanUs > 0 && placement != PresetPlacement.ADJUSTMENT_AT_PLAYHEAD) dur.toDouble() / spanUs else 1.0
        val at = if (stretch && placement != PresetPlacement.ADJUSTMENT_AT_PLAYHEAD) start else pos
        val full = PresetImport.convert(preset, timeScale = scale)
        val retime = full.effects.filter { it.type == EffectType.V_RETIME }
        val extra = ArrayList<ImportNote>()
        var selected: String? = null
        edit { view ->
            val video = (clip as? MediaClip) ?: (view.mainVisualAt(pos) as? MediaClip)
            if (placement == PresetPlacement.CLIP) {
                val target = clip ?: return@edit null
                val conv = if (target is MediaClip || retime.isEmpty()) full else {
                    extra += ImportNote("Twixtor", "Retiming works on video clips; it was left out for ${target.displayName}", missing = false)
                    full.copy(effects = full.effects - retime.toSet())
                }
                PresetImport.apply(view, conv, PresetTarget.OnClip(target.id), at).let { (next, id) -> selected = id; next }
            } else {
                val effects = full.effects - retime.toSet()
                var next = view
                if (effects.isNotEmpty()) {
                    val (withAdj, id) = PresetImport.apply(view, full.copy(effects = effects, opacity = null), PresetTarget.NewAdjustment(start, dur), at)
                    next = withAdj
                    selected = id
                }
                if (retime.isNotEmpty() || full.opacity != null) {
                    if (video != null) {
                        next = PresetImport.apply(next, full.copy(effects = retime), PresetTarget.OnClip(video.id), at).first
                        if (selected == null) selected = video.id
                        extra += ImportNote("Layer", "Timing and opacity changes went to ${video.displayName}, the video under the adjustment layer", missing = false)
                    } else {
                        extra += ImportNote("Layer", "Timing and opacity changes need a video under the playhead; none was there", missing = false)
                    }
                }
                next
            }
        }
        selected?.let { select(it) }
        val conv = full.copy(notes = full.notes + extra)
        presetLog.record(name, conv)
        val missing = conv.missingEffects.size
        _messages.tryEmit(
            buildString {
                append("Applied $name")
                if (conv.mapped.isNotEmpty()) append(" · ${conv.mapped.size} effect${if (conv.mapped.size == 1) "" else "s"}")
                if (missing > 0) append(" · $missing missing, see the import log")
            },
        )
    }

    // endregion

    // region Adding and arranging clips ------------------------------------------------------------------

    private fun defaultSpan(p: Project): Pair<Long, Long> {
        val pos = positionUs
        val program = p.durationUs
        val start = if (program > 0 && pos >= program - MIN_CLIP_US) maxOf(0, program - DEFAULT_CLIP_US) else pos
        val dur = if (program > 0) (program - start).coerceIn(MIN_CLIP_US, DEFAULT_CLIP_US) else DEFAULT_CLIP_US
        return start to dur
    }

    fun addText(): String? {
        val p = project ?: return null
        val (start, dur) = defaultSpan(p)
        val clip = TextClip(Ids.new(), start, dur, text = "Your title")
        edit(select = clip.id) { TimelineEditor.addClip(it, LayerType.TEXT, clip) }
        return clip.id
    }

    fun addAdjustment() {
        val p = project ?: return
        val (start, dur) = defaultSpan(p)
        val clip = EffectClip(Ids.new(), start, dur)
        edit(select = clip.id) { TimelineEditor.addClip(it, LayerType.EFFECT, clip) }
        openPanel(PanelKind.EFFECTS)
    }

    /** Adds a null spanning the whole program, so clips parented to it follow it throughout. */
    fun addNull() {
        val p = project ?: return
        val count = p.allClips.count { it is NullClip } + 1
        val clip = NullClip(Ids.new(), 0, maxOf(p.durationUs, DEFAULT_CLIP_US), name = "Null $count")
        edit(select = clip.id) { TimelineEditor.addClip(it, LayerType.NULL, clip) }
        openPanel(PanelKind.PROPERTIES)
    }

    /** Moves the sound of [clipId] (or the selected video) onto its own audio layer. */
    fun extractAudio(clipId: String? = audioSourceClip()?.id) {
        val id = clipId ?: run {
            _messages.tryEmit("Select a video with sound, or move the playhead over one")
            return
        }
        val clip = project?.clip(id) as? MediaClip
        if (clip == null || !clip.hasAudio) {
            _messages.tryEmit("That clip has no sound to extract")
            return
        }
        var audioId: String? = null
        edit { p ->
            val (np, aid) = TimelineEditor.extractAudio(p, id)
            audioId = aid
            np
        }
        audioId?.let { aid ->
            select(aid)
            val layer = project?.layerOf(aid)?.name ?: "an audio layer"
            _messages.tryEmit("Audio moved to $layer. The video's own sound is muted.")
        }
    }

    /** The video whose sound "Extract audio" would use: the selection, else the clip at the playhead. */
    fun audioSourceClip(p: Project? = project): MediaClip? {
        p ?: return null
        val sel = _state.value.selectedClipId?.let(p::clip) as? MediaClip
        return (sel ?: p.mainClipAt(positionUs))?.takeIf { it.hasAudio }
    }

    /** Splits the selected clip at the playhead, or the main clip under it. */
    fun split() {
        val p = project ?: return
        val pos = positionUs
        val target = _state.value.selectedClip?.takeIf { it.contains(pos) } ?: p.mainLayer.clipAt(pos)
        if (target == null) {
            _messages.tryEmit("Move the playhead over a clip to split it")
            return
        }
        var ok = false
        edit(select = target.id) { pr ->
            val (np, right) = TimelineEditor.splitClip(pr, target.id, pos)
            ok = right != null
            np
        }
        if (!ok) _messages.tryEmit("Too close to the edge of the clip")
    }

    fun deleteSelected() {
        val id = _state.value.selectedClipId ?: return
        edit(select = null) { TimelineEditor.deleteClip(it, id) }
    }

    fun duplicateSelected() {
        val id = _state.value.selectedClipId ?: return
        var newId: String? = null
        edit(select = null) { p ->
            val (np, nid) = TimelineEditor.duplicateClip(p, id)
            newId = nid
            np
        }
        newId?.let(::select)
    }

    fun moveClip(clipId: String, newStartUs: Long, targetLayerId: String) {
        edit(select = clipId) { TimelineEditor.moveClip(it, clipId, newStartUs, targetLayerId) }
    }

    fun trimClip(clipId: String, edge: TrimEdge, edgeUs: Long, final: Boolean) {
        edit(final, select = clipId) { TimelineEditor.trimClip(it, clipId, edge, edgeUs) }
    }

    // endregion

    // region Layers and mixer ------------------------------------------------------------------------------

    fun toggleLayer(layerId: String) = edit { p ->
        TimelineEditor.updateLayer(p, layerId) { l -> if (l.type == LayerType.AUDIO) l.copy(muted = !l.muted) else l.copy(hidden = !l.hidden) }
    }

    fun toggleMotionBlur(layerId: String) {
        val on = project?.layer(layerId)?.motionBlur?.not() ?: return
        edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(motionBlur = on) } }
        _messages.tryEmit(if (on) "Motion blur on: moving clips on this layer blur along their path" else "Motion blur off")
    }

    fun setMotionBlur(final: Boolean, block: (MotionBlurSettings) -> MotionBlurSettings) =
        edit(final) { it.copy(motionBlur = block(it.motionBlur)) }

    /** Cycles the layer's frame blending: Off, Frame mix, Pixel motion. */
    fun cycleFrameBlend(layerId: String) {
        val current = project?.layer(layerId)?.frameBlend ?: return
        val next = FrameBlend.entries[(current.ordinal + 1) % FrameBlend.entries.size]
        edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(frameBlend = next) } }
        _messages.tryEmit(frameBlendMessage(next))
    }

    fun setFrameBlend(layerId: String, mode: FrameBlend) {
        if (project?.layer(layerId)?.frameBlend == mode) return
        edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(frameBlend = mode) } }
        _messages.tryEmit(frameBlendMessage(mode))
    }

    private fun frameBlendMessage(mode: FrameBlend) =
        if (mode == FrameBlend.OFF) "Frame blending off" else "Frame blending: ${mode.label}, for clips on this layer played at a changed speed"

    /** Plays the clip at [speed] (0.1 to 10); its length on the timeline changes to match. */
    fun setClipSpeed(clipId: String, speed: Float) {
        val p = project ?: return
        if (p.layerOf(clipId)?.locked == true) {
            _messages.tryEmit("Unlock the layer to change its speed")
            return
        }
        edit { TimelineEditor.setSpeed(it, clipId, speed) }
    }

    fun setKeepPitch(clipId: String, keep: Boolean) = edit { TimelineEditor.setKeepPitch(it, clipId, keep) }

    fun setLayerExpanded(layerId: String, expanded: Boolean) = edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(expanded = expanded) } }

    fun setLayerLocked(layerId: String, locked: Boolean) = edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(locked = locked) } }

    fun deleteLayer(layerId: String) = edit(select = null) { TimelineEditor.deleteLayer(it, layerId) }

    fun setLayerVolume(layerId: String, volume: Float, final: Boolean) =
        edit(final) { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(volume = volume) } }

    fun setLayerPan(layerId: String, pan: Float, final: Boolean) =
        edit(final) { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(pan = pan) } }

    fun toggleLayerMute(layerId: String) = edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(muted = !it.muted) } }

    fun toggleLayerSolo(layerId: String) = edit { p -> TimelineEditor.updateLayer(p, layerId) { it.copy(solo = !it.solo) } }

    fun setMasterVolume(volume: Float, final: Boolean) = editRoot(final) { it.copy(masterVolume = volume) }

    /** The canvas belongs to the whole project; compositions use it too. */
    fun setCanvas(canvas: Canvas) = editRoot { it.copy(canvas = canvas) }

    /** Renames the project. */
    fun rename(name: String) {
        val n = name.trim().ifBlank { return }
        editRoot { it.copy(name = n) }
    }

    // endregion

    // region Clip properties ------------------------------------------------------------------------------

    private fun mapTransform(c: Clip, block: (Transform) -> Transform): Clip =
        c.transformOrNull?.let { c.withTransform(block(it)) } ?: c

    fun setTransformProperty(clipId: String, property: TransformProperty, value: Float, final: Boolean) =
        editClip(clipId, final) { c ->
            val local = localTime(c)
            mapTransform(c) { t -> t.with(property, t[property].withValueAt(local, value)) }
        }

    /**
     * From the preview overlay, which works in canvas space: the values are converted into the
     * clip's own space (undoing its parents) and only the properties that changed are written.
     */
    fun setTransformValues(clipId: String, worldValues: TransformValues, final: Boolean) =
        edit(final) { p ->
            val clip = p.clip(clipId) ?: return@edit p
            val parent = Parenting.parentWorld(p, clip, positionUs)
            val values = if (parent == null) worldValues else Parenting.decompose(parent, worldValues, p.canvas.aspect)
            TimelineEditor.updateClip(p, clipId) { c -> applyTransformValues(c, values) }
        }

    private fun applyTransformValues(c: Clip, values: TransformValues): Clip {
            val local = localTime(c)
            return mapTransform(c) { t ->
                val now = t.evaluate(local)
                var r = t
                fun set(prop: TransformProperty, old: Float, new: Float) {
                    if (abs(old - new) > 1e-4f) r = r.with(prop, r[prop].withValueAt(local, new))
                }
                set(TransformProperty.POSITION_X, now.x, values.x)
                set(TransformProperty.POSITION_Y, now.y, values.y)
                set(TransformProperty.SCALE, now.scale, values.scale)
                set(TransformProperty.ROTATION, now.rotationDeg, values.rotationDeg)
                r
            }
    }

    fun toggleKeyframe(clipId: String, property: TransformProperty) = editClip(clipId) { c ->
        val local = localTime(c)
        mapTransform(c) { t -> t.with(property, t[property].toggleKeyframe(local)) }
    }

    /** Adds keyframes for every transform property at the playhead, or removes them if present. */
    fun toggleAllKeyframes(clipId: String) = editClip(clipId) { c ->
        val local = localTime(c)
        mapTransform(c) { t ->
            val anyHere = TransformProperty.entries.any { t[it].keyframeNear(local) != null }
            t.map { if (anyHere) it.removeKeyframe(local) else it.addKeyframe(local) }
        }
    }

    fun setEasing(clipId: String, easing: Easing) = editClip(clipId) { c ->
        val local = localTime(c)
        val withTransform = mapTransform(c) { t -> t.map { if (it.keyframeNear(local) != null) it.setEasing(local, easing) else it } }
        when (withTransform) {
            is MediaClip -> withTransform.copy(effects = EffectStack.setEasing(withTransform.effects, local, easing))
            is EffectClip -> withTransform.copy(effects = EffectStack.setEasing(withTransform.effects, local, easing))
            else -> withTransform
        }
    }

    fun resetTransform(clipId: String) = editClip(clipId) { c -> mapTransform(c) { Transform() } }

    /**
     * The Keyframe tool: adds (or removes) a keyframe on every transform property of the selected
     * clip at the playhead. With nothing selected it uses the video under the playhead.
     */
    fun keyframeAtPlayhead() {
        val p = project ?: return
        val pos = positionUs
        val sel = _state.value.selectedClipId?.let(p::clip)?.takeIf { it.transformOrNull != null }
        val target = sel ?: p.mainClipAt(pos)
        if (target == null) {
            _messages.tryEmit("Select a video, text or null to keyframe it")
            return
        }
        if (pos < target.startUs || pos > target.endUs) {
            _messages.tryEmit("Move the playhead over ${target.displayName} to keyframe it")
            return
        }
        if (sel == null) select(target.id)
        toggleAllKeyframes(target.id)
    }

    // region Graph editor ----------------------------------------------------------------------------

    /** Edits one animated property of a clip (graph editor drags are live until [final]). */
    private fun editProperty(clipId: String, ref: PropertyRef, final: Boolean, block: (AnimatableProperty) -> AnimatableProperty) =
        editClip(clipId, final) { c ->
            val prop = ClipProperties.get(c, ref) ?: return@editClip c
            ClipProperties.set(c, ref, block(prop))
        }

    /** Moves keyframe [index] in time and value; it stays between its neighbours. */
    fun moveGraphKeyframe(clipId: String, ref: PropertyRef, index: Int, timeUs: Long, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val t = timeUs.coerceIn(0L, c.durationUs)
        editProperty(clipId, ref, final) { it.moveKeyframe(index, t, value) }
    }

    /** Sets the incoming or outgoing speed and influence of keyframe [index]. */
    fun setGraphEase(clipId: String, ref: PropertyRef, index: Int, outgoing: Boolean, ease: TemporalEase, final: Boolean) =
        editProperty(clipId, ref, final) { if (outgoing) it.withOutEase(index, ease.clamped()) else it.withInEase(index, ease.clamped()) }

    /** Applies an ease preset (Easy ease, Ease in, Linear, Hold...) to keyframe [index]. */
    fun applyGraphEase(clipId: String, ref: PropertyRef, index: Int, kind: KeyframeEase) =
        editProperty(clipId, ref, final = true) { it.applyEase(index, kind) }

    /** Deletes keyframe [index]; the property keeps that keyframe's value if it was the last one. */
    fun deleteGraphKeyframe(clipId: String, ref: PropertyRef, index: Int) =
        editProperty(clipId, ref, final = true) { p ->
            val k = p.keyframes.getOrNull(index) ?: return@editProperty p
            if (p.keyframes.size == 1) p.copy(value = k.value, keyframes = emptyList()) else p.copy(keyframes = p.keyframes.filterIndexed { i, _ -> i != index })
        }

    // endregion

    /** Moves the playhead to the previous/next keyframe of the clip. */
    fun jumpKeyframe(clipId: String, forward: Boolean) {
        val c = project?.clip(clipId) ?: return
        val times = c.keyframeTimes()
        val local = localTime(c)
        val t = if (forward) times.firstOrNull { it > local + 20_000 } else times.lastOrNull { it < local - 20_000 }
        t?.let { seekTo(c.startUs + it) }
    }

    fun setClipVolume(clipId: String, volume: Float, final: Boolean) = editClip(clipId, final) { c ->
        when (c) {
            is MediaClip -> c.copy(volume = volume)
            is AudioClip -> c.copy(volume = volume)
            is CompClip -> c.copy(volume = volume)
            else -> c
        }
    }

    fun setClipMuted(clipId: String, muted: Boolean) = editClip(clipId) { c ->
        when (c) {
            is MediaClip -> c.copy(muted = muted)
            is CompClip -> c.copy(muted = muted)
            else -> c
        }
    }

    fun setFade(clipId: String, fadeIn: Boolean, us: Long, final: Boolean) = editClip(clipId, final) { c ->
        when (c) {
            is MediaClip -> if (fadeIn) c.copy(fadeInUs = us) else c.copy(fadeOutUs = us)
            is AudioClip -> if (fadeIn) c.copy(fadeInUs = us) else c.copy(fadeOutUs = us)
            is CompClip -> if (fadeIn) c.copy(fadeInUs = us) else c.copy(fadeOutUs = us)
            else -> c
        }
    }

    fun updateText(clipId: String, final: Boolean = true, block: (TextClip) -> TextClip) =
        editClip(clipId, final) { c -> if (c is TextClip) block(c) else c }

    fun setTextStyle(clipId: String, final: Boolean = true, block: (TextStyle) -> TextStyle) =
        updateText(clipId, final) { it.copy(style = block(it.style)) }

    fun setTextAnimation(clipId: String, isIn: Boolean, animation: TextAnimation) =
        updateText(clipId) { if (isIn) it.copy(animationIn = animation) else it.copy(animationOut = animation) }

    fun renameClip(clipId: String, name: String) {
        val n = name.trim().ifBlank { return }
        editClip(clipId) { c ->
            when (c) {
                is EffectClip -> c.copy(name = n)
                is NullClip -> c.copy(name = n)
                is CompClip -> c.copy(name = n)
                is ShapeClip -> c.copy(name = n)
                else -> c
            }
        }
    }

    /** Parents [clipId] to the null [parentId], or unparents it when null. */
    fun setParent(clipId: String, parentId: String?) {
        val pos = positionUs
        edit { p -> TimelineEditor.setParent(p, clipId, parentId, pos) }
    }

    // endregion

    // region Grade and effects --------------------------------------------------------------------------

    /** The clip the Color and Effects panels edit: the selection if it has a grade, else the main clip at the playhead. */
    fun gradeTarget(p: Project? = project): Clip? {
        p ?: return null
        val sel = _state.value.selectedClipId?.let(p::clip)
        if (sel is MediaClip || sel is EffectClip || sel is CompClip) return sel
        return p.mainVisualAt(positionUs)
    }

    fun editGrade(clipId: String, final: Boolean = true, block: (ColorGrade) -> ColorGrade) = editClip(clipId, final) { c ->
        c.gradeOrNull?.let { c.withGrade(block(it)) } ?: c
    }

    fun editEffects(clipId: String, final: Boolean = true, block: (List<Effect>) -> List<Effect>) = editClip(clipId, final) { c ->
        c.effectsOrNull?.let { c.withEffects(block(it)) } ?: c
    }

    fun addEffect(clipId: String, type: EffectType) = editEffects(clipId) { EffectStack.add(it, type, Ids.new()) }

    fun removeEffect(clipId: String, effectId: String) = editEffects(clipId) { EffectStack.remove(it, effectId) }

    fun toggleEffect(clipId: String, effectId: String) = editEffects(clipId) { s -> EffectStack.update(s, effectId) { it.copy(enabled = !it.enabled) } }

    fun moveEffect(clipId: String, effectId: String, delta: Int) = editEffects(clipId) { EffectStack.move(it, effectId, delta) }

    /** Sets an effect parameter at the playhead: keyframed parameters get a keyframe there. */
    fun setEffectParam(clipId: String, effectId: String, key: String, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        editEffects(clipId, final) { EffectStack.setParamAt(it, effectId, key, value, local) }
    }

    /** Sets several static settings of one effect as one edit (v_Looks curve points). */
    fun setEffectParams(clipId: String, effectId: String, values: Map<String, Float>, final: Boolean) {
        editEffects(clipId, final) { stack -> EffectStack.update(stack, effectId) { e -> e.copy(params = e.params + values) } }
    }

    /** The diamond next to an effect parameter: adds a keyframe at the playhead or removes the one there. */
    fun toggleEffectKeyframe(clipId: String, effectId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        if (positionUs < c.startUs || positionUs > c.endUs) {
            _messages.tryEmit("Move the playhead over ${c.displayName} to keyframe it")
            return
        }
        pause()
        val local = localTime(c)
        editEffects(clipId) { EffectStack.toggleKeyframe(it, effectId, key, local) }
    }

    /** Stops animating a parameter: removes all its keyframes, keeping the value at the playhead. */
    fun clearEffectKeyframes(clipId: String, effectId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        editEffects(clipId) { EffectStack.clearKeyframes(it, effectId, key, local) }
        _messages.tryEmit("Keyframes removed")
    }

    fun resetEffect(clipId: String, effectId: String) = editEffects(clipId) { EffectStack.reset(it, effectId) }

    // endregion


    // region Shape layers ------------------------------------------------------------------------------

    /** Adds a shape layer holding one [kind] at the playhead. A path is drawn point by point on the preview. */
    fun addShape(kind: ShapeKind) {
        val p = project ?: return
        val (start, dur) = defaultSpan(p)
        val count = p.allClips.count { it is ShapeClip } + 1
        val item = newShapeItem(kind, emptyList())
        val clip = ShapeClip(Ids.new(), start, dur, name = "Shape $count", items = listOf(item))
        pause()
        edit(select = clip.id) { TimelineEditor.addClip(it, LayerType.SHAPE, clip) }
        openPanel(PanelKind.PROPERTIES)
        if (kind == ShapeKind.PATH) startShapePen(item.id)
    }

    private fun newShapeItem(kind: ShapeKind, existing: List<ShapeItem>): ShapeItem {
        val item = Shapes.newItem(Ids.new(), kind, existing, color = SHAPE_COLORS[existing.size % SHAPE_COLORS.size])
        // A drawn path starts empty and open; rectangles and the rest start filled.
        return if (kind == ShapeKind.PATH) item.copy(path = MaskPath(emptyList(), closed = false), fill = false, stroke = true) else item
    }

    private fun startShapePen(itemId: String) {
        _state.update { it.copy(maskId = itemId, maskPen = true, maskShapeItem = true) }
        _messages.tryEmit("Tap the preview to add points. Tap the first point to close the shape, or the tick next to its name to leave it open.")
    }

    /** Adds [kind] on top of a shape layer's contents. */
    fun addShapeItem(clipId: String, kind: ShapeKind) {
        val c = project?.clip(clipId) as? ShapeClip ?: return
        if (_state.value.maskId != null) finishMaskEditing()
        val item = newShapeItem(kind, c.items)
        pause()
        editClip(clipId) { clip -> if (clip is ShapeClip) clip.copy(items = listOf(item) + clip.items) else clip }
        if (kind == ShapeKind.PATH) startShapePen(item.id)
    }

    /** Shows a drawn path on the preview for editing (null stops). */
    fun editShapePath(itemId: String?) {
        val s = _state.value
        if (s.maskId == itemId && s.maskShapeItem) return
        if (s.maskId != null) finishMaskEditing()
        if (itemId != null) pause()
        _state.update { it.copy(maskId = itemId, maskPen = false, maskShapeItem = itemId != null) }
    }

    /** Opens or closes a drawn path, at every keyframe. */
    fun setShapePathClosed(clipId: String, itemId: String, closed: Boolean) = updateShapeItem(clipId, itemId) { item ->
        val n = item.path?.vertices?.size ?: 0
        if (closed && n < 3) {
            _messages.tryEmit("A closed path needs at least 3 points")
            item
        } else {
            item.copy(
                path = item.path?.copy(closed = closed),
                pathKeys = item.pathKeys.map { it.copy(path = it.path.copy(closed = closed)) },
            )
        }
    }

    fun updateShapeItem(clipId: String, itemId: String, final: Boolean = true, block: (ShapeItem) -> ShapeItem) =
        editClip(clipId, final) { c -> if (c is ShapeClip) c.copy(items = c.items.map { if (it.id == itemId) block(it) else it }) else c }

    /** Edits a drawn path through the mask tools, which keep path keyframes the same way. */
    private fun updateShapePath(clipId: String, itemId: String, final: Boolean = true, block: (Mask) -> Mask) =
        updateShapeItem(clipId, itemId, final) { item ->
            val m = block(Mask(item.id, item.name, item.path ?: MaskPath(emptyList(), closed = false), item.pathKeys))
            item.copy(path = m.path, pathKeys = m.pathKeys)
        }

    fun setShapeParam(clipId: String, itemId: String, key: String, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        updateShapeItem(clipId, itemId, final) { it.withProperty(key, it.property(key).withValueAt(local, value)) }
    }

    fun toggleShapeParamKey(clipId: String, itemId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateShapeItem(clipId, itemId) { it.withProperty(key, it.property(key).toggleKeyframe(local)) }
    }

    fun toggleShapePathKey(clipId: String, itemId: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateShapePath(clipId, itemId) { Masks.togglePathKey(it, local) }
    }

    fun deleteShapeItem(clipId: String, itemId: String) {
        if (_state.value.maskId == itemId) _state.update { it.copy(maskId = null, maskPen = false, maskShapeItem = false) }
        editClip(clipId) { c -> if (c is ShapeClip) c.copy(items = c.items.filter { it.id != itemId }) else c }
    }

    /** Puts a copy of an item just above it. */
    fun duplicateShapeItem(clipId: String, itemId: String) = editClip(clipId) { c ->
        if (c !is ShapeClip) return@editClip c
        val i = c.items.indexOfFirst { it.id == itemId }
        if (i < 0) return@editClip c
        val src = c.items[i]
        val copy = Shapes.withFreshIds(listOf(src), Ids::new).first().copy(name = Shapes.nextName(c.items, src.kind))
        c.copy(items = c.items.toMutableList().apply { add(i, copy) })
    }

    /** Moves an item up (-1, drawn over more) or down (+1). */
    fun moveShapeItem(clipId: String, itemId: String, delta: Int) = editClip(clipId) { c ->
        if (c !is ShapeClip) return@editClip c
        val list = c.items.toMutableList()
        val i = list.indexOfFirst { it.id == itemId }
        val j = i + delta
        if (i < 0 || j !in list.indices) c else c.copy(items = list.apply { add(j, removeAt(i)) })
    }

    fun addShapeOp(clipId: String, itemId: String, type: ShapeOpType) =
        updateShapeItem(clipId, itemId) { it.copy(ops = it.ops + Shapes.newOp(Ids.new(), type)) }

    fun updateShapeOp(clipId: String, itemId: String, opId: String, final: Boolean = true, block: (ShapeOp) -> ShapeOp) =
        updateShapeItem(clipId, itemId, final) { item -> item.copy(ops = item.ops.map { if (it.id == opId) block(it) else it }) }

    fun setShapeOpParam(clipId: String, itemId: String, opId: String, key: String, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        updateShapeOp(clipId, itemId, opId, final) { it.withProperty(key, it.property(key).withValueAt(local, value)) }
    }

    fun toggleShapeOpKey(clipId: String, itemId: String, opId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateShapeOp(clipId, itemId, opId) { it.withProperty(key, it.property(key).toggleKeyframe(local)) }
    }

    fun deleteShapeOp(clipId: String, itemId: String, opId: String) =
        updateShapeItem(clipId, itemId) { item -> item.copy(ops = item.ops.filter { it.id != opId }) }

    fun moveShapeOp(clipId: String, itemId: String, opId: String, delta: Int) = updateShapeItem(clipId, itemId) { item ->
        val list = item.ops.toMutableList()
        val i = list.indexOfFirst { it.id == opId }
        val j = i + delta
        if (i < 0 || j !in list.indices) item else item.copy(ops = list.apply { add(j, removeAt(i)) })
    }

    // endregion

    // region Text animators ----------------------------------------------------------------------------

    /** Adds an animator to a text clip: a preset, or an empty one to build up property by property. */
    fun addTextAnimator(clipId: String, preset: TextAnimators.Preset?) {
        val c = project?.clip(clipId) as? TextClip ?: return
        val name = TextAnimators.nextName(c.animators)
        val a = preset?.let { TextAnimators.preset(it, Ids.new(), name, c.durationUs, seed = c.animators.size + 1) }
            ?: TextAnimatorDef(Ids.new(), name, props = listOf("opacity"), seed = c.animators.size + 1)
        pause()
        updateText(clipId) { it.copy(animators = it.animators + a) }
    }

    fun updateTextAnimator(clipId: String, animatorId: String, final: Boolean = true, block: (TextAnimatorDef) -> TextAnimatorDef) =
        updateText(clipId, final) { t -> t.copy(animators = t.animators.map { if (it.id == animatorId) block(it) else it }) }

    fun setTextAnimatorParam(clipId: String, animatorId: String, key: String, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        updateTextAnimator(clipId, animatorId, final) { it.withProperty(key, it.property(key).withValueAt(local, value)) }
    }

    fun toggleTextAnimatorKey(clipId: String, animatorId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateTextAnimator(clipId, animatorId) { it.withProperty(key, it.property(key).toggleKeyframe(local)) }
    }

    /** Adds or removes one animated property (position, scale, ...) of an animator. */
    fun toggleTextAnimatorProp(clipId: String, animatorId: String, key: String) = updateTextAnimator(clipId, animatorId) { a ->
        if (key == TextAnimators.FILL) a.copy(fillColor = if (a.fillColor == null) 0xFFFFB020.toInt() else null)
        else if (key in a.props) a.copy(props = a.props - key, params = a.params.copy(values = a.params.values - key, keys = a.params.keys - key))
        else a.copy(props = a.props + key)
    }

    fun deleteTextAnimator(clipId: String, animatorId: String) =
        updateText(clipId) { t -> t.copy(animators = t.animators.filter { it.id != animatorId }) }

    fun moveTextAnimator(clipId: String, animatorId: String, delta: Int) = updateText(clipId) { t ->
        val list = t.animators.toMutableList()
        val i = list.indexOfFirst { it.id == animatorId }
        val j = i + delta
        if (i < 0 || j !in list.indices) t else t.copy(animators = list.apply { add(j, removeAt(i)) })
    }

    // endregion

    // region Masks -------------------------------------------------------------------------------------

    enum class MaskShape { RECTANGLE, ELLIPSE, PEN }

    /** Width over height of the frame [c]'s masks are drawn in: the video's own, else the canvas. */
    private fun maskAspect(p: Project, c: Clip): Float {
        val canvas = p.canvas.aspect
        return if (c is MediaClip && c.width > 0 && c.height > 0) c.width.toFloat() / c.height else canvas
    }

    /** Adds a mask to [clipId] and edits it on the preview; the pen starts an empty shape drawn point by point. */
    fun addMask(clipId: String, shape: MaskShape) {
        val p = project ?: return
        val c = p.clip(clipId) ?: return
        if (c.masksOrNull == null) return
        if (_state.value.maskId != null) finishMaskEditing()
        val box = Masks.defaultBox(if (c is ShapeClip) p.canvas.aspect else maskAspect(p, c))
        val path = when (shape) {
            MaskShape.RECTANGLE -> Masks.rectangle(box[0], box[1], box[2], box[3])
            MaskShape.ELLIPSE -> Masks.ellipse(box[0], box[1], box[2], box[3])
            MaskShape.PEN -> MaskPath(emptyList(), closed = false)
        }
        val id = Ids.new()
        pause()
        editClip(clipId) { clip ->
            val masks = clip.masksOrNull.orEmpty()
            clip.withMasks(masks + Mask(id, Masks.nextName(masks), path))
        }
        _state.update { it.copy(maskId = id, maskPen = shape == MaskShape.PEN, maskShapeItem = false) }
        if (shape == MaskShape.PEN) _messages.tryEmit("Tap the preview to add points. Tap the first point to close the shape.")
    }

    /** Shows [maskId]'s path on the preview for editing (null stops). */
    fun editMask(maskId: String?) {
        if (_state.value.maskId == maskId) return
        if (_state.value.maskId != null) finishMaskEditing()
        if (maskId != null) pause()
        _state.update { it.copy(maskId = maskId, maskPen = false, maskShapeItem = false) }
    }

    /** Stops editing on the preview. A pen shape is closed if it has enough points, else dropped. */
    fun finishMaskEditing() {
        val s = _state.value
        val clipId = s.selectedClipId
        val maskId = s.maskId
        if (s.maskShapeItem) {
            if (s.maskPen && clipId != null && maskId != null) {
                val item = (project?.clip(clipId) as? ShapeClip)?.items?.firstOrNull { it.id == maskId }
                // Tapping the first point closed it already; finishing here leaves it open.
                if (item != null && (item.path?.vertices?.size ?: 0) < 2) deleteShapeItem(clipId, maskId)
            }
            _state.update { it.copy(maskId = null, maskPen = false, maskShapeItem = false) }
            return
        }
        if (s.maskPen && clipId != null && maskId != null) {
            val mask = project?.clip(clipId)?.masksOrNull?.firstOrNull { it.id == maskId }
            if (mask != null) {
                if (mask.path.vertices.size >= 3) {
                    updateMask(clipId, maskId) { it.copy(path = it.path.copy(closed = true)) }
                } else {
                    editClip(clipId) { c -> c.withMasks(c.masksOrNull.orEmpty().filter { it.id != maskId }) }
                }
            }
        }
        _state.update { it.copy(maskId = null, maskPen = false) }
    }

    private fun updateMask(clipId: String, maskId: String, final: Boolean = true, block: (Mask) -> Mask) =
        editClip(clipId, final) { c -> c.withMasks(c.masksOrNull.orEmpty().map { if (it.id == maskId) block(it) else it }) }

    /** The shape at the playhead: a path keyframe there is set (or added) once the path is animated. */
    fun setMaskPath(clipId: String, maskId: String, path: MaskPath, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        if (_state.value.maskShapeItem) updateShapePath(clipId, maskId, final) { Masks.setPath(it, local, path) }
        else updateMask(clipId, maskId, final) { Masks.setPath(it, local, path) }
        if (final && path.closed && _state.value.maskPen) _state.update { it.copy(maskPen = false) }
    }

    fun insertMaskVertex(clipId: String, maskId: String, segment: Int, t: Float) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        if (_state.value.maskShapeItem) updateShapePath(clipId, maskId) { Masks.insertVertex(it, local, segment, t) }
        else updateMask(clipId, maskId) { Masks.insertVertex(it, local, segment, t) }
    }

    fun deleteMaskVertex(clipId: String, maskId: String, index: Int) {
        if (_state.value.maskShapeItem) {
            val item = (project?.clip(clipId) as? ShapeClip)?.items?.firstOrNull { it.id == maskId } ?: return
            val path = item.path ?: return
            // An open path can go down to two points; a closed one keeps three.
            if (path.vertices.size <= (if (path.closed) 3 else 2)) {
                _messages.tryEmit("A path keeps at least ${if (path.closed) 3 else 2} points")
                return
            }
            updateShapePath(clipId, maskId) { m ->
                val keep = { mp: MaskPath -> mp.withoutVertex(index) }
                m.copy(path = keep(m.path), pathKeys = m.pathKeys.map { it.copy(path = keep(it.path)) })
            }
            return
        }
        val before = project?.clip(clipId)?.masksOrNull?.firstOrNull { it.id == maskId } ?: return
        updateMask(clipId, maskId) { Masks.deleteVertex(it, index) }
        val after = project?.clip(clipId)?.masksOrNull?.firstOrNull { it.id == maskId }
        if (after == before) _messages.tryEmit("A shape keeps at least three points")
    }

    fun setMaskMode(clipId: String, maskId: String, mode: MaskMode) = updateMask(clipId, maskId) { it.copy(mode = mode) }

    fun toggleMaskInverted(clipId: String, maskId: String) = updateMask(clipId, maskId) { it.copy(inverted = !it.inverted) }

    /** Feather, opacity or expansion at the playhead: animated settings get a keyframe there. */
    fun setMaskProperty(clipId: String, maskId: String, key: String, value: Float, final: Boolean) {
        val c = project?.clip(clipId) ?: return
        val local = localTime(c)
        updateMask(clipId, maskId, final) { it.withProperty(key, it.property(key).withValueAt(local, value)) }
    }

    private fun playheadOver(c: Clip): Boolean {
        if (positionUs < c.startUs || positionUs > c.endUs) {
            _messages.tryEmit("Move the playhead over ${c.displayName} to keyframe it")
            return false
        }
        return true
    }

    fun toggleMaskPropertyKey(clipId: String, maskId: String, key: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateMask(clipId, maskId) { it.withProperty(key, it.property(key).toggleKeyframe(local)) }
    }

    /** The path diamond: animates the shape from here (rotoscoping), or removes the path keyframe at the playhead. */
    fun toggleMaskPathKey(clipId: String, maskId: String) {
        val c = project?.clip(clipId) ?: return
        if (!playheadOver(c)) return
        pause()
        val local = localTime(c)
        updateMask(clipId, maskId) { Masks.togglePathKey(it, local) }
    }

    fun deleteMask(clipId: String, maskId: String) {
        if (_state.value.maskId == maskId) _state.update { it.copy(maskId = null, maskPen = false) }
        editClip(clipId) { c -> c.withMasks(c.masksOrNull.orEmpty().filter { it.id != maskId }) }
    }

    /** Moves a mask up (-1) or down (+1) in the list; masks combine top to bottom. */
    fun moveMask(clipId: String, maskId: String, delta: Int) = editClip(clipId) { c ->
        val list = c.masksOrNull.orEmpty().toMutableList()
        val i = list.indexOfFirst { it.id == maskId }
        val j = i + delta
        if (i < 0 || j !in list.indices) c else c.withMasks(list.apply { add(j, removeAt(i)) })
    }

    // endregion

    // region Bookmarks ----------------------------------------------------------------------------------------

    /**
     * Adds a bookmark at the playhead, cycling through the colour palette, and returns its id.
     * If one already sits on this frame, returns that one instead so the caller can edit it.
     */
    fun addBookmark(): String? {
        val p = project ?: return null
        val pos = positionUs
        TimelineEditor.bookmarkNear(p, pos, TimeFormat.frameUs(p.fps))?.let { return it.id }
        val id = Ids.new()
        val color = BookmarkColors.palette[p.bookmarks.size % BookmarkColors.palette.size]
        edit { TimelineEditor.addBookmark(it, pos, id, color = color) }
        return id
    }

    fun updateBookmark(id: String, name: String, color: Int) =
        edit { p -> TimelineEditor.updateBookmark(p, id) { it.copy(name = name.trim(), color = color) } }

    /**
     * Drags every keyframe that sat at clip-local [fromUs] (before the drag) on [clipId] to [toUs].
     * When something is in the way they stay at [lastUs] and this returns false.
     */
    fun moveKeyframes(clipId: String, fromUs: Long, toUs: Long, lastUs: Long, final: Boolean): Boolean {
        var ok = true
        editClip(clipId, final) { c ->
            c.moveKeyframes(fromUs, toUs) ?: run {
                ok = false
                c.moveKeyframes(fromUs, lastUs) ?: c
            }
        }
        return ok
    }

    fun moveBookmark(id: String, timeUs: Long, final: Boolean) =
        edit(final) { p -> TimelineEditor.moveBookmark(p, id, timeUs) }

    fun deleteBookmark(id: String) = edit { p -> TimelineEditor.deleteBookmark(p, id) }

    /** Moves the playhead to the previous/next bookmark. */
    fun jumpBookmark(forward: Boolean) {
        val p = project ?: return
        val pos = positionUs
        val b = if (forward) p.bookmarks.firstOrNull { it.timeUs > pos + 20_000 } else p.bookmarks.lastOrNull { it.timeUs < pos - 20_000 }
        if (b == null) {
            _messages.tryEmit(if (p.bookmarks.isEmpty()) "No bookmarks yet" else "No more bookmarks that way")
            return
        }
        seekTo(b.timeUs)
    }

    // endregion

    // region Export -----------------------------------------------------------------------------------------

    fun startExport(preset: ExportPreset) {
        val p = history?.present ?: return
        player.pause()
        exportJob?.cancel()
        exportJob = viewModelScope.launch {
            exportEngine.export(p, preset)
                .catch { e -> emit(ExportProgress.Failed(e.message ?: "Export failed")) }
                .collect { _export.value = it }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
        _export.value = null
    }

    /** Called when the export sheet closes. */
    fun clearExport() {
        if (_export.value !is ExportProgress.Running) _export.value = null
    }

    // endregion

    override fun onCleared() {
        exportJob?.cancel()
        player.release()
    }

    companion object {
        const val EXTRA_PROJECT_ID = "projectId"

        /** Videos (an ArrayList of Uri) to import into the project when the editor opens it. */
        const val EXTRA_IMPORT = "import"
        private const val KEY_IMPORT_DONE = "importDone"
        private const val SAVE_DEBOUNCE_MS = 700L
        private const val DEFAULT_CLIP_US = 3_000_000L
        /** Fills new shapes cycle through: white, amber, coral, sky, mint. */
        private val SHAPE_COLORS = intArrayOf(0xFFFFFFFF.toInt(), 0xFFFFB020.toInt(), 0xFFFF6B5A.toInt(), 0xFF5AB4FF.toInt(), 0xFF5AE0A8.toInt())
    }
}
