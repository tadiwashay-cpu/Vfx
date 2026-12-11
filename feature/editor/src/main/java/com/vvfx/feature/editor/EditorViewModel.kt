package com.vvfx.feature.editor

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vvfx.core.model.AnimatableProperty
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.ClipProperties
import com.vvfx.core.model.KeyframeEase
import com.vvfx.core.model.PropertyRef
import com.vvfx.core.model.TemporalEase
import com.vvfx.core.model.BlendMode
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Clip
import com.vvfx.core.model.ColorGrade
import com.vvfx.core.model.Easing
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.ExportProgress
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.History
import com.vvfx.core.model.Ids
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MIN_CLIP_US
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.MotionBlurSettings
import com.vvfx.core.model.BookmarkColors
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectStack
import com.vvfx.core.model.EffectType
import com.vvfx.core.model.NullClip
import com.vvfx.core.model.Parenting
import com.vvfx.core.model.TimeFormat
import com.vvfx.core.model.effectsOrNull
import com.vvfx.core.model.keyframeTimes
import com.vvfx.core.model.transformOrNull
import com.vvfx.core.model.withTransform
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
    val project: Project? = null,
    val selectedClipId: String? = null,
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
) {
    val selectedClip: Clip? get() = selectedClipId?.let { project?.clip(it) }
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
        }
    }

    // region Core edit plumbing ---------------------------------------------------------------------

    private fun publish(p: Project, selected: String? = _state.value.selectedClipId) {
        val h = history
        val sel = selected?.takeIf { p.clip(it) != null }
        _state.update {
            it.copy(
                project = p,
                selectedClipId = sel,
                canUndo = h?.canUndo == true,
                canRedo = h?.canRedo == true,
            )
        }
        player.setProject(p)
    }

    /**
     * Applies [block] to the project. Returning null rejects the edit (the UI snaps back).
     * Non-final edits are live previews computed from the gesture's starting project.
     */
    fun edit(final: Boolean = true, select: String? = _state.value.selectedClipId, block: (Project) -> Project?) {
        val h = history ?: return
        val base = liveBase ?: h.present
        val next = block(base)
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
        val thumb = (p.mainLayer.clips.minByOrNull { it.startUs } as? MediaClip)?.uri
        runCatching {
            withContext(Dispatchers.IO) { repository.save(p.copy(updatedAt = System.currentTimeMillis()), thumb) }
        }.onFailure { _messages.tryEmit("Couldn't save the project: ${it.message}") }
    }

    // endregion

    // region Selection, mode and transport -----------------------------------------------------------

    fun select(clipId: String?) {
        if (_state.value.selectedClipId == clipId) return
        _state.update { it.copy(selectedClipId = clipId) }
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

    private fun persist(uri: Uri) {
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun importMedia(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            uris.forEach(::persist)
            val infos = uris.mapNotNull { probe.probe(it) }.filter { it.hasVideo && it.durationUs >= MIN_CLIP_US }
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
            uris.forEach(::persist)
            val infos = uris.mapNotNull { probe.probe(it) }.filter { it.hasVideo && it.durationUs >= MIN_CLIP_US }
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

    fun setBlendMode(clipId: String, mode: BlendMode) = editClip(clipId) { c -> if (c is MediaClip) c.copy(blendMode = mode) else c }

    fun importAudio(uri: Uri) {
        viewModelScope.launch {
            persist(uri)
            val info = probe.probe(uri)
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

    fun setMasterVolume(volume: Float, final: Boolean) = edit(final) { it.copy(masterVolume = volume) }

    fun setCanvas(canvas: Canvas) = edit { it.copy(canvas = canvas) }

    fun rename(name: String) {
        val n = name.trim().ifBlank { return }
        edit { it.copy(name = n) }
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
            else -> c
        }
    }

    fun setClipMuted(clipId: String, muted: Boolean) = editClip(clipId) { c -> if (c is MediaClip) c.copy(muted = muted) else c }

    fun setFade(clipId: String, fadeIn: Boolean, us: Long, final: Boolean) = editClip(clipId, final) { c ->
        when (c) {
            is MediaClip -> if (fadeIn) c.copy(fadeInUs = us) else c.copy(fadeOutUs = us)
            is AudioClip -> if (fadeIn) c.copy(fadeInUs = us) else c.copy(fadeOutUs = us)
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
        if (sel is MediaClip || sel is EffectClip) return sel
        return p.mainClipAt(positionUs)
    }

    fun editGrade(clipId: String, final: Boolean = true, block: (ColorGrade) -> ColorGrade) = editClip(clipId, final) { c ->
        when (c) {
            is MediaClip -> c.copy(grade = block(c.grade))
            is EffectClip -> c.copy(grade = block(c.grade))
            else -> c
        }
    }

    fun editEffects(clipId: String, final: Boolean = true, block: (List<Effect>) -> List<Effect>) = editClip(clipId, final) { c ->
        when (c) {
            is MediaClip -> c.copy(effects = block(c.effects))
            is EffectClip -> c.copy(effects = block(c.effects))
            else -> c
        }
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
        private const val SAVE_DEBOUNCE_MS = 700L
        private const val DEFAULT_CLIP_US = 3_000_000L
    }
}
