package com.vvfx.feature.preview

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.SilenceMediaSource
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.FrameRecipe
import com.vvfx.core.model.FrameRecipes
import com.vvfx.core.model.MainItem
import com.vvfx.core.model.MainPlaylist
import com.vvfx.core.model.PlaySegment
import com.vvfx.core.model.PlaybackMap
import com.vvfx.core.model.Project
import com.vvfx.core.model.Sound
import com.vvfx.core.model.SoundItem
import com.vvfx.core.model.SoundTrack
import com.vvfx.core.model.fadeGain
import com.vvfx.feature.audio.GainPan
import com.vvfx.feature.audio.GainPanAudioProcessor
import com.vvfx.feature.effects.FrameRecipeProvider
import com.vvfx.feature.effects.VvfxGlEffect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Real-time preview of a [Project].
 *
 * - The main layer plays in one [ExoPlayer] as a gapless concatenation of trimmed clips, so the
 *   player position is the timeline position. The whole VVFX pipeline (transform, grade, LUT, node
 *   chain, adjustment layers, titles) runs as a single GL effect on its frames.
 * - Where the picture is drawn by the renderer instead (compound clips, and a composition's time
 *   past its main layer) the main player plays a bundled silent black clock video, so its clock
 *   keeps running and the renderer gets frames to draw on.
 * - Each sound track (a layer's sound, or a layer's sound inside compositions) has its own player
 *   (clips separated by silence) slaved to the main clock.
 * - Volume, fades, mute/solo and pan are applied by [GainPanAudioProcessor]s that read the live
 *   project, so mixer moves are heard immediately without rebuilding anything.
 *
 * Effects find the timeline time of each frame from the last seek target plus the time since the
 * first frame after the seek (Media3 flushes the effect chain on every seek), which keeps keyframes
 * and cuts frame-accurate during playback. Parameter edits while paused are shown by re-seeking to
 * the current position, throttled so slider drags stay smooth.
 *
 * Clips can play at a changed speed. Each player then counts position in media time, and a
 * [PlaybackMap] converts to and from timeline time; the player's speed (and pitch, unless the clip
 * keeps it) is switched at every clip boundary. While playing, frame blending is skipped to keep the
 * preview light; paused frames and the export are blended.
 *
 * All methods must be called on the main thread.
 */
@OptIn(UnstableApi::class)
class VvfxPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    // State shared with the GL and audio threads.
    @Volatile private var project: Project? = null
    @Volatile private var livePositionUs = 0L
    /** Main player position (media time) of the last seek. */
    @Volatile private var seekTargetMediaUs = 0L
    @Volatile private var seekGeneration = 0
    @Volatile private var videoAnchorMediaUs = 0L
    @Volatile private var playing = false
    @Volatile private var mainMap = PlaybackMap.EMPTY
    private val mainSpeedMessages = mutableListOf<PlayerMessage>()

    private val _positionUs = MutableStateFlow(0L)
    val positionUs: StateFlow<Long> = _positionUs.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val durationUs: Long get() = project?.durationUs ?: 0L

    private val mainEstimator = AudioTimeEstimator({ seekTargetMediaUs }, { mainMap.toMedia(livePositionUs) })
    private val mainPlayer: ExoPlayer
    private val layerPlayers = LinkedHashMap<String, LayerPlayer>()
    private var mainSignature: String? = null
    private var canvas: Canvas? = null
    private var surfaceView: SurfaceView? = null
    private var released = false

    private class LayerPlayer(val player: ExoPlayer, @Volatile var track: SoundTrack) {
        lateinit var estimator: AudioTimeEstimator
        var signature: String? = null
        var lastDriftCheckMs = 0L
        @Volatile var map: PlaybackMap = PlaybackMap.EMPTY
        @Volatile var seekTargetMediaUs = 0L
        val speedMessages = mutableListOf<PlayerMessage>()
    }

    init {
        mainPlayer = ExoPlayer.Builder(appContext, renderersFactory { mainGainPan(it) })
            .setSeekParameters(SeekParameters.EXACT)
            .build()
        mainPlayer.playWhenReady = false
        mainPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && playing) {
                    pause()
                    _positionUs.value = durationUs
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (playing) _isPlaying.value = isPlaying || mainPlayer.playWhenReady
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Preview playback failed", error)
                _error.value = error.errorCodeName + (error.message?.let { ": $it" } ?: "")
                pause()
            }
        })
    }

    // region Public API ---------------------------------------------------------------------------

    fun attach(view: SurfaceView) {
        if (surfaceView === view) return
        surfaceView?.let { detach(it) }
        surfaceView = view
        mainPlayer.setVideoSurfaceView(view)
        view.holder.addCallback(surfaceResize)
        refreshFrame()
    }

    fun detach(view: SurfaceView) {
        if (surfaceView !== view) return
        view.holder.removeCallback(surfaceResize)
        mainPlayer.clearVideoSurfaceView(view)
        surfaceView = null
    }

    /** A paused frame is drawn again at the new size when the preview resizes (a panel opens). */
    private val surfaceResize = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            // Posted so the player has the new size before the frame is drawn again; once more
            // when the resizing stops, as a frame still in flight is drawn at the old size.
            handler.post { refreshFrame() }
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, SETTLE_MS)
        }
    }

    /** Applies a new project state. Media is reloaded only when clips or trims change. */
    fun setProject(p: Project) {
        if (released) return
        val old = project
        project = p
        var redraw = false
        if (canvas != p.canvas) {
            canvas = p.canvas
            val (w, h) = p.canvas.sizeForShortSide(PREVIEW_SHORT_SIDE)
            mainPlayer.setVideoEffects(listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT), VvfxGlEffect(videoProvider, scopes = true)))
            redraw = true
        }
        if (livePositionUs > p.durationUs) {
            livePositionUs = p.durationUs
            _positionUs.value = p.durationUs
        }
        mainMap = PlaybackMap.mainLayer(p)
        val sig = mainSignatureOf(p)
        if (sig != mainSignature) {
            mainSignature = sig
            rebuildMain(p)
            redraw = false
        }
        syncLayerPlayers(p)
        if (!redraw && old != null && !playing) {
            val pos = livePositionUs
            redraw = FrameRecipes.build(old, pos) != FrameRecipes.build(p, pos)
        }
        if (redraw && !playing) {
            refreshFrame()
            // A burst of edits (a slider drag) can outrun the decoder and leave an older frame on
            // screen: draw once more when the edits stop.
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, SETTLE_MS)
        }
    }

    private val settleRunnable = Runnable { refreshFrame() }

    fun play() {
        val p = project ?: return
        if (released || mainPlayer.mediaItemCount == 0 || p.durationUs <= 0) return
        if (livePositionUs >= p.durationUs - END_TOLERANCE_US) seekTo(0)
        playing = true
        _isPlaying.value = true
        mainPlayer.play()
        val live = mainMap.toTimeline(mainPlayer.currentPosition * 1000)
        layerPlayers.values.forEach { lp ->
            seekLayer(lp, live)
            lp.player.play()
        }
        Choreographer.getInstance().postFrameCallback(ticker)
    }

    fun pause() {
        if (!playing) return
        playing = false
        _isPlaying.value = false
        mainPlayer.pause()
        layerPlayers.values.forEach { it.player.pause() }
        Choreographer.getInstance().removeFrameCallback(ticker)
        val pos = mainMap.toTimeline(mainPlayer.currentPosition * 1000).coerceIn(0, maxOf(0, durationUs))
        livePositionUs = pos
        _positionUs.value = pos
        // Playback shows retimed clips unblended; redraw the paused frame with the full blend.
        if (project?.let { FrameRecipes.build(it, pos).hasFrameBlend } == true) refreshFrame()
    }

    fun togglePlay() = if (playing) pause() else play()

    /** Seeks every player. Rapid calls (scrubbing) are coalesced. */
    fun seekTo(us: Long) {
        val target = us.coerceIn(0, maxOf(0, durationUs))
        livePositionUs = target
        _positionUs.value = target
        val now = SystemClock.uptimeMillis()
        val wait = SEEK_INTERVAL_MS - (now - lastSeekAtMs)
        if (wait <= 0) {
            handler.removeCallbacks(seekRunnable)
            seekPending = false
            performSeek()
        } else if (!seekPending) {
            seekPending = true
            handler.postDelayed(seekRunnable, wait)
        }
    }

    /** Optimizes decoding for many quick seeks while the user drags the timeline. */
    fun setScrubbing(scrubbing: Boolean) {
        if (released) return
        mainPlayer.setScrubbingModeEnabled(scrubbing)
        if (!scrubbing) refreshFrame()
    }

    /** Re-renders the current frame (used after parameter edits while paused). */
    fun refreshFrame() {
        if (playing || released) return
        seekTo(livePositionUs)
    }

    fun clearError() {
        _error.value = null
    }

    fun release() {
        if (released) return
        released = true
        playing = false
        handler.removeCallbacksAndMessages(null)
        Choreographer.getInstance().removeFrameCallback(ticker)
        mainPlayer.release()
        layerPlayers.values.forEach { it.player.release() }
        layerPlayers.clear()
    }

    // endregion

    // region Seeking and clock ----------------------------------------------------------------------

    private var lastSeekAtMs = 0L
    private var seekPending = false
    private val seekRunnable = Runnable {
        seekPending = false
        performSeek()
    }

    private fun performSeek() {
        if (released) return
        lastSeekAtMs = SystemClock.uptimeMillis()
        val live = livePositionUs
        val ms = mainMap.toMedia(live) / 1000
        seekTargetMediaUs = ms * 1000
        seekGeneration++
        if (mainPlayer.mediaItemCount > 0) {
            applySpeed(mainPlayer, mainMap, mainMap.segmentAtTimeline(live))
            // ExoPlayer ignores a seek to the millisecond it is already at, so a paused redraw (an
            // edit, a resize) would show nothing new. A seek 1 ms away first makes the real one
            // count; both are queued before any decoding, so only the frame at [ms] is drawn.
            if (!playing && mainPlayer.currentPosition == ms) mainPlayer.seekTo(if (ms > 0) ms - 1 else ms + 1)
            mainPlayer.seekTo(ms)
        }
        layerPlayers.values.forEach { seekLayer(it, live) }
    }

    /** Seeks a sound layer's player to timeline time [timelineUs] and sets the speed there. */
    private fun seekLayer(lp: LayerPlayer, timelineUs: Long) {
        val ms = lp.map.toMedia(timelineUs) / 1000
        lp.seekTargetMediaUs = ms * 1000
        applySpeed(lp.player, lp.map, lp.map.segmentAtTimeline(timelineUs))
        lp.player.seekTo(ms)
    }

    /** Plays [player] at the speed (and pitch) of segment [index] of [map]. */
    private fun applySpeed(player: ExoPlayer, map: PlaybackMap, index: Int) {
        val seg = map.segments.getOrNull(index)
        val params = if (seg == null || seg.speed == 1f) PlaybackParameters.DEFAULT else PlaybackParameters(seg.speed, if (seg.keepPitch) 1f else seg.speed)
        if (player.playbackParameters != params) player.playbackParameters = params
    }

    /**
     * Switches the player's speed as playback crosses each segment start. Messages stay after
     * delivery so they fire again after seeking back; on a seek the speed is set directly.
     */
    private fun scheduleSpeedChanges(player: ExoPlayer, map: PlaybackMap, messages: MutableList<PlayerMessage>) {
        messages.forEach { it.cancel() }
        messages.clear()
        if (map.isIdentity) {
            applySpeed(player, map, -1)
            return
        }
        map.segments.forEachIndexed { i, seg: PlaySegment ->
            messages += player.createMessage { _, _ -> if (!released) applySpeed(player, map, i) }
                .setLooper(Looper.getMainLooper())
                .setPosition(0, seg.mediaStartUs / 1000)
                .setDeleteAfterDelivery(false)
                .send()
        }
    }

    private val ticker = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!playing || released) return
            val live = mainMap.toTimeline(mainPlayer.currentPosition * 1000).coerceIn(0, maxOf(0, durationUs))
            livePositionUs = live
            _positionUs.value = live
            val now = SystemClock.uptimeMillis()
            layerPlayers.values.forEach { lp ->
                if (now - lp.lastDriftCheckMs > DRIFT_CHECK_MS && lp.player.isPlaying) {
                    lp.lastDriftCheckMs = now
                    val layerTime = lp.map.toTimeline(lp.player.currentPosition * 1000)
                    if (abs(layerTime - live) > MAX_DRIFT_MS * 1000) seekLayer(lp, live)
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /**
     * Maps an audio processor's "time since flush" to its player's media time ([seekTarget] and
     * [liveMedia] are in the same units). A flush caused by a seek re-anchors to the seek target; a
     * flush from a format change mid-playback keeps continuity. Large disagreements with the playback
     * clock are corrected.
     */
    private inner class AudioTimeEstimator(private val seekTarget: () -> Long, private val liveMedia: () -> Long) {
        private var lastProcessedUs = -1L
        private var anchorUs = 0L
        private var generation = -1
        @Volatile var forcedAnchorUs: Long = -1L

        fun mediaUs(processedUs: Long): Long {
            if (lastProcessedUs < 0 || processedUs < lastProcessedUs) {
                val forced = forcedAnchorUs
                val gen = seekGeneration
                anchorUs = when {
                    forced >= 0 -> forced.also { forcedAnchorUs = -1 }
                    gen != generation -> seekTarget()
                    else -> anchorUs + maxOf(0, lastProcessedUs)
                }
                generation = gen
            }
            lastProcessedUs = processedUs
            var est = anchorUs + processedUs
            val live = liveMedia()
            if (est < live - 50_000 || est > live + 2_000_000) {
                anchorUs = live - processedUs
                est = live
            }
            return est
        }
    }

    // endregion

    // region GL + audio providers ------------------------------------------------------------------

    private val videoProvider = FrameRecipeProvider { _, sinceFirstFrameUs ->
        val p = project ?: return@FrameRecipeProvider FrameRecipe.EMPTY
        val map = mainMap
        if (sinceFirstFrameUs == 0L) videoAnchorMediaUs = seekTargetMediaUs
        var media = videoAnchorMediaUs + sinceFirstFrameUs
        if (playing) {
            val live = map.toMedia(livePositionUs)
            if (abs(media - live) > 600_000) {
                videoAnchorMediaUs = live - sinceFirstFrameUs
                media = live
            }
        }
        val recipe = FrameRecipes.build(p, map.toTimeline(media.coerceAtLeast(0)))
        // Frame blending decodes extra frames; while playing, show the decoded frame as it is.
        if (playing) recipe.withoutFrameBlend() else recipe
    }

    private fun mainGainPan(processedUs: Long): GainPan {
        val p = project ?: return SILENT
        val t = mainMap.toTimeline(mainEstimator.mediaUs(processedUs))
        val main = p.mainLayer
        val clip = p.mainClipAt(t) ?: return GainPan(0f, main.pan)
        if (clip.muted) return GainPan(0f, main.pan)
        val local = clip.localTime(t)
        val gain = clip.volume * fadeGain(local, clip.durationUs, clip.fadeInUs, clip.fadeOutUs) * p.layerGain(main)
        return GainPan(gain, main.pan)
    }

    private fun layerGainPan(lp: LayerPlayer, processedUs: Long): GainPan {
        val p = project ?: return SILENT
        val track = lp.track
        val t = lp.map.toTimeline(lp.estimator.mediaUs(processedUs))
        val sound = track.clipAt(t) ?: return SILENT
        val (gain, pan) = Sound.gainPan(p, track, sound, t)
        return GainPan(gain, pan)
    }

    private fun renderersFactory(gainPan: (Long) -> GainPan) = object : DefaultRenderersFactory(appContext) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink =
            DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(GainPanAudioProcessor(gainPan)))
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .build()
    }

    // endregion

    // region Sources ------------------------------------------------------------------------------

    private fun clippedItem(uri: String, startUs: Long, endUs: Long): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionUs(startUs)
                    .setEndPositionUs(endUs)
                    .build(),
            )
            .build()

    private fun mainSignatureOf(p: Project): String = buildString {
        MainPlaylist.items(p).forEach { item ->
            when (item) {
                is MainItem.Video -> item.clip.let { c ->
                    append(c.uri).append('|').append(c.trimInUs).append('|').append(c.trimOutUs)
                    append('|').append(c.speed).append('|').append(c.keepPitch).append(';')
                }
                is MainItem.Clock -> append("clock|").append(item.durationUs).append(';')
            }
        }
    }

    private fun rebuildMain(p: Project) {
        val items = MainPlaylist.items(p)
        if (items.isEmpty()) {
            pause()
            mainPlayer.stop()
            mainPlayer.clearMediaItems()
            return
        }
        val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(appContext)
        items.forEach { item ->
            when (item) {
                is MainItem.Video -> item.clip.let { c ->
                    builder.add(clippedItem(c.uri, c.trimInUs, c.trimOutUs), maxOf(1L, (c.trimOutUs - c.trimInUs) / 1000))
                }
                is MainItem.Clock -> builder.add(clippedItem(CLOCK_URI, 0, item.durationUs), maxOf(1L, item.durationUs / 1000))
            }
        }
        val live = livePositionUs.coerceIn(0, p.durationUs)
        val ms = mainMap.toMedia(live) / 1000
        seekTargetMediaUs = ms * 1000
        seekGeneration++
        mainPlayer.setMediaSource(builder.build(), ms)
        mainPlayer.prepare()
        scheduleSpeedChanges(mainPlayer, mainMap, mainSpeedMessages)
        applySpeed(mainPlayer, mainMap, mainMap.segmentAtTimeline(live))
        if (playing) mainPlayer.play()
    }

    /**
     * One sound-only player per sound track: each layer with sound outside the main layer (audio
     * and overlay videos), and each layer with sound inside the compositions compound clips show.
     */
    private fun syncLayerPlayers(p: Project) {
        val tracks = Sound.tracks(p)
        val ids = tracks.map { it.id }.toSet()
        val stale = layerPlayers.keys.filter { it !in ids }
        stale.forEach { id -> layerPlayers.remove(id)?.player?.release() }
        for (track in tracks) {
            val sig = Sound.signature(track)
            val existing = layerPlayers[track.id]
            existing?.track = track
            if (existing != null && existing.signature == sig) continue
            val lp = existing ?: createLayerPlayer(track).also { layerPlayers[track.id] = it }
            lp.signature = sig
            val playlist = Sound.playlist(track)
            val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(appContext)
            playlist.forEach { item ->
                when (item) {
                    is SoundItem.Silence -> builder.add(SilenceMediaSource(item.durationUs), maxOf(1L, item.durationUs / 1000))
                    is SoundItem.Play -> builder.add(
                        clippedItem(item.source.uri, item.source.trimInUs, item.source.trimOutUs),
                        maxOf(1L, (item.source.trimOutUs - item.source.trimInUs) / 1000),
                    )
                }
            }
            lp.map = PlaybackMap.sound(playlist)
            val live = livePositionUs
            val ms = lp.map.toMedia(live) / 1000
            lp.seekTargetMediaUs = ms * 1000
            lp.estimator.forcedAnchorUs = ms * 1000
            lp.player.setMediaSource(builder.build(), ms)
            lp.player.prepare()
            scheduleSpeedChanges(lp.player, lp.map, lp.speedMessages)
            applySpeed(lp.player, lp.map, lp.map.segmentAtTimeline(live))
            if (playing) lp.player.play()
        }
    }

    private fun createLayerPlayer(track: SoundTrack): LayerPlayer {
        var holder: LayerPlayer? = null
        val player = ExoPlayer.Builder(appContext, renderersFactory { processed -> holder?.let { layerGainPan(it, processed) } ?: SILENT })
            .setSeekParameters(SeekParameters.EXACT)
            .build()
        player.playWhenReady = false
        // Overlay videos and audio extracted from videos point at video files: never decode the
        // picture here (the FX renderer decodes overlay frames itself).
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Audio layer playback failed", error)
                _error.value = "Audio: " + error.errorCodeName
            }
        })
        val lp = LayerPlayer(player, track)
        lp.estimator = AudioTimeEstimator({ lp.seekTargetMediaUs }, { lp.map.toMedia(livePositionUs) })
        holder = lp
        return lp
    }

    // endregion

    companion object {
        private const val TAG = "VvfxPlayer"
        const val PREVIEW_SHORT_SIDE = 720
        /** Silent black video (bundled asset, 10 s) played under pictures the renderer draws. */
        private const val CLOCK_URI = "asset:///vvfx_clock.mp4"
        private const val SEEK_INTERVAL_MS = 45L
        /** Quiet time after the last edit before the settling redraw. */
        private const val SETTLE_MS = 300L
        private const val DRIFT_CHECK_MS = 1000L
        private const val MAX_DRIFT_MS = 120L
        private const val END_TOLERANCE_US = 40_000L
        private val SILENT = GainPan(0f, 0f)
    }
}
