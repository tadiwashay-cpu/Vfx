package com.vvfx.feature.preview

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.SilenceMediaSource
import com.vvfx.core.model.AudioClip
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.FrameRecipe
import com.vvfx.core.model.FrameRecipes
import com.vvfx.core.model.Layer
import com.vvfx.core.model.LayerType
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.Project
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
 * - Each audio layer has its own player (clips separated by silence) slaved to the main clock.
 * - Volume, fades, mute/solo and pan are applied by [GainPanAudioProcessor]s that read the live
 *   project, so mixer moves are heard immediately without rebuilding anything.
 *
 * Effects find the timeline time of each frame from the last seek target plus the time since the
 * first frame after the seek (Media3 flushes the effect chain on every seek), which keeps keyframes
 * and cuts frame-accurate during playback. Parameter edits while paused are shown by re-seeking to
 * the current position, throttled so slider drags stay smooth.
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
    @Volatile private var seekTargetUs = 0L
    @Volatile private var seekGeneration = 0
    @Volatile private var videoAnchorUs = 0L
    @Volatile private var playing = false

    private val _positionUs = MutableStateFlow(0L)
    val positionUs: StateFlow<Long> = _positionUs.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    val durationUs: Long get() = project?.durationUs ?: 0L

    private val mainEstimator = AudioTimeEstimator()
    private val mainPlayer: ExoPlayer
    private val layerPlayers = LinkedHashMap<String, LayerPlayer>()
    private var mainSignature: String? = null
    private var canvas: Canvas? = null
    private var surfaceView: SurfaceView? = null
    private var released = false

    private class LayerPlayer(val player: ExoPlayer, val estimator: AudioTimeEstimator) {
        var signature: String? = null
        var lastDriftCheckMs = 0L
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
        surfaceView?.let { mainPlayer.clearVideoSurfaceView(it) }
        surfaceView = view
        mainPlayer.setVideoSurfaceView(view)
        refreshFrame()
    }

    fun detach(view: SurfaceView) {
        if (surfaceView !== view) return
        mainPlayer.clearVideoSurfaceView(view)
        surfaceView = null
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
            mainPlayer.setVideoEffects(listOf(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT), VvfxGlEffect(videoProvider)))
            redraw = true
        }
        if (livePositionUs > p.durationUs) {
            livePositionUs = p.durationUs
            _positionUs.value = p.durationUs
        }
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
        if (redraw && !playing) refreshFrame()
    }

    fun play() {
        val p = project ?: return
        if (p.mainLayer.clips.isEmpty() || released) return
        if (livePositionUs >= p.durationUs - END_TOLERANCE_US) seekTo(0)
        playing = true
        _isPlaying.value = true
        mainPlayer.play()
        layerPlayers.values.forEach { lp ->
            lp.player.seekTo(mainPlayer.currentPosition)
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
        val pos = mainPlayer.currentPosition * 1000
        livePositionUs = pos
        _positionUs.value = pos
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
        val ms = livePositionUs / 1000
        seekTargetUs = ms * 1000
        seekGeneration++
        if (mainPlayer.mediaItemCount > 0) mainPlayer.seekTo(ms)
        layerPlayers.values.forEach { it.player.seekTo(ms) }
    }

    private val ticker = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!playing || released) return
            val ms = mainPlayer.currentPosition
            livePositionUs = ms * 1000
            _positionUs.value = ms * 1000
            val now = SystemClock.uptimeMillis()
            layerPlayers.values.forEach { lp ->
                if (now - lp.lastDriftCheckMs > DRIFT_CHECK_MS && lp.player.isPlaying) {
                    lp.lastDriftCheckMs = now
                    if (abs(lp.player.currentPosition - ms) > MAX_DRIFT_MS) lp.player.seekTo(ms)
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /**
     * Maps an audio processor's "time since flush" to timeline time. A flush caused by a seek
     * re-anchors to the seek target; a flush from a format change mid-playback keeps continuity.
     * Large disagreements with the playback clock are corrected.
     */
    private inner class AudioTimeEstimator {
        private var lastProcessedUs = -1L
        private var anchorUs = 0L
        private var generation = -1
        @Volatile var forcedAnchorUs: Long = -1L

        fun timelineUs(processedUs: Long): Long {
            if (lastProcessedUs < 0 || processedUs < lastProcessedUs) {
                val forced = forcedAnchorUs
                val gen = seekGeneration
                anchorUs = when {
                    forced >= 0 -> forced.also { forcedAnchorUs = -1 }
                    gen != generation -> seekTargetUs
                    else -> anchorUs + maxOf(0, lastProcessedUs)
                }
                generation = gen
            }
            lastProcessedUs = processedUs
            var est = anchorUs + processedUs
            val live = livePositionUs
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
        if (sinceFirstFrameUs == 0L) videoAnchorUs = seekTargetUs
        var t = videoAnchorUs + sinceFirstFrameUs
        if (playing) {
            val live = livePositionUs
            if (abs(t - live) > 600_000) {
                videoAnchorUs = live - sinceFirstFrameUs
                t = live
            }
        }
        FrameRecipes.build(p, t.coerceAtLeast(0))
    }

    private fun mainGainPan(processedUs: Long): GainPan {
        val p = project ?: return SILENT
        val t = mainEstimator.timelineUs(processedUs)
        val main = p.mainLayer
        val clip = p.mainClipAt(t) ?: return GainPan(0f, main.pan)
        if (clip.muted) return GainPan(0f, main.pan)
        val local = clip.localTime(t)
        val gain = clip.volume * fadeGain(local, clip.durationUs, clip.fadeInUs, clip.fadeOutUs) * p.layerGain(main)
        return GainPan(gain, main.pan)
    }

    private fun layerGainPan(layerId: String, estimator: AudioTimeEstimator, processedUs: Long): GainPan {
        val p = project ?: return SILENT
        val layer = p.layer(layerId) ?: return SILENT
        val t = estimator.timelineUs(processedUs)
        val clip = layer.clipAt(t) as? AudioClip ?: return GainPan(0f, layer.pan)
        val local = clip.localTime(t)
        val gain = clip.volume * fadeGain(local, clip.durationUs, clip.fadeInUs, clip.fadeOutUs) * p.layerGain(layer)
        return GainPan(gain, layer.pan)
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
        p.mainLayer.clips.sortedBy { it.startUs }.forEach { c ->
            if (c is MediaClip) append(c.uri).append('|').append(c.trimInUs).append('|').append(c.trimOutUs).append(';')
        }
    }

    private fun layerSignatureOf(layer: Layer): String = buildString {
        layer.clips.sortedBy { it.startUs }.forEach { c ->
            if (c is AudioClip) append(c.uri).append('|').append(c.startUs).append('|').append(c.trimInUs).append('|').append(c.trimOutUs).append(';')
        }
    }

    private fun rebuildMain(p: Project) {
        val clips = p.mainLayer.clips.filterIsInstance<MediaClip>().sortedBy { it.startUs }
        if (clips.isEmpty()) {
            pause()
            mainPlayer.stop()
            mainPlayer.clearMediaItems()
            return
        }
        val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(appContext)
        clips.forEach { c -> builder.add(clippedItem(c.uri, c.trimInUs, c.trimOutUs), maxOf(1L, c.durationUs / 1000)) }
        val ms = livePositionUs.coerceIn(0, p.durationUs) / 1000
        seekTargetUs = ms * 1000
        seekGeneration++
        mainPlayer.setMediaSource(builder.build(), ms)
        mainPlayer.prepare()
        if (playing) mainPlayer.play()
    }

    private fun syncLayerPlayers(p: Project) {
        val audioLayers = p.layers.filter { it.type == LayerType.AUDIO && it.clips.any { c -> c is AudioClip } }
        val ids = audioLayers.map { it.id }.toSet()
        val stale = layerPlayers.keys.filter { it !in ids }
        stale.forEach { id -> layerPlayers.remove(id)?.player?.release() }
        for (layer in audioLayers) {
            val sig = layerSignatureOf(layer)
            val existing = layerPlayers[layer.id]
            if (existing != null && existing.signature == sig) continue
            val lp = existing ?: createLayerPlayer(layer.id).also { layerPlayers[layer.id] = it }
            lp.signature = sig
            val builder = ConcatenatingMediaSource2.Builder().useDefaultMediaSourceFactory(appContext)
            var cursor = 0L
            layer.clips.filterIsInstance<AudioClip>().sortedBy { it.startUs }.forEach { c ->
                val gap = c.startUs - cursor
                if (gap >= 1_000) builder.add(SilenceMediaSource(gap), maxOf(1L, gap / 1000))
                builder.add(clippedItem(c.uri, c.trimInUs, c.trimOutUs), maxOf(1L, c.durationUs / 1000))
                cursor = c.endUs
            }
            val ms = livePositionUs / 1000
            lp.estimator.forcedAnchorUs = ms * 1000
            lp.player.setMediaSource(builder.build(), ms)
            lp.player.prepare()
            if (playing) lp.player.play()
        }
    }

    private fun createLayerPlayer(layerId: String): LayerPlayer {
        val estimator = AudioTimeEstimator()
        val player = ExoPlayer.Builder(appContext, renderersFactory { layerGainPan(layerId, estimator, it) })
            .setSeekParameters(SeekParameters.EXACT)
            .build()
        player.playWhenReady = false
        // Audio clips extracted from videos point at the video file: never decode its picture here.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Audio layer playback failed", error)
                _error.value = "Audio: " + error.errorCodeName
            }
        })
        return LayerPlayer(player, estimator)
    }

    // endregion

    companion object {
        private const val TAG = "VvfxPlayer"
        const val PREVIEW_SHORT_SIDE = 720
        private const val SEEK_INTERVAL_MS = 45L
        private const val DRIFT_CHECK_MS = 1000L
        private const val MAX_DRIFT_MS = 120L
        private const val END_TOLERANCE_US = 40_000L
        private val SILENT = GainPan(0f, 0f)
    }
}
