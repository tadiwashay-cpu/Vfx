package com.vvfx.feature.effects.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Decodes one video file into a `GL_TEXTURE_EXTERNAL_OES` texture, frame-accurately, on the GL
 * thread that created it. Used for overlay layers, which the FX renderer composites itself so that
 * preview and export see exactly the same frame for a given timeline time.
 *
 * [frameAt] leaves the texture holding the frame on screen at a source time: the newest frame whose
 * timestamp is at or before it (within half a frame). Decoding runs forward from where it is, so
 * playback costs one decode per frame; it seeks to the previous sync frame only when asked to go
 * backwards or to skip far ahead. Frames that are passed over are dropped without being drawn.
 *
 * MediaCodec applies the track's rotation when it renders to a surface, and [transform] (the
 * SurfaceTexture matrix) carries it, so sampling through it gives an upright picture.
 */
internal class VideoFrameDecoder(context: Context, val uri: String) {

    val textureId: Int
    /** SurfaceTexture transform for the current frame, column-major 4x4. */
    val transform = FloatArray(16)

    /** Timestamp of the frame in the texture, or -1 when none is showing yet. */
    var shownUs = -1L
        private set

    /** Renderer frame counter at last use, for evicting idle decoders. */
    var lastUsed = 0L

    private val surfaceTexture: SurfaceTexture
    private val surface: Surface
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val callbackThread = HandlerThread("vvfx-overlay-decoder").apply { start() }
    private val frameReady = Semaphore(0)
    private val info = MediaCodec.BufferInfo()
    private val frameIntervalUs: Long

    private var inputDone = false
    private var outputDone = false
    /** A decoded frame held back (not yet drawn), so we know what comes after the shown one. */
    private var pendingIndex = -1
    private var pendingUs = 0L
    private var lastGoalUs = Long.MIN_VALUE

    init {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setOnFrameAvailableListener({ frameReady.release() }, Handler(callbackThread.looper))
        surface = Surface(surfaceTexture)
        android.opengl.Matrix.setIdentityM(transform, 0)

        var created: MediaCodec? = null
        try {
            extractor.setDataSource(context, Uri.parse(uri), null)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalArgumentException("No video track in $uri")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            frameIntervalUs = 1_000_000L / frameRate(format).coerceIn(1f, 240f).toLong().coerceAtLeast(1)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            created = MediaCodec.createDecoderByType(mime)
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
        } catch (e: Exception) {
            runCatching { created?.release() }
            releaseNonCodec()
            throw e
        }
    }

    /**
     * Makes the texture show the frame for [sourceUs]. Returns false if no frame could be shown
     * (the caller then skips the overlay for this output frame).
     */
    fun frameAt(sourceUs: Long): Boolean = show(sourceUs + frameIntervalUs / 2)

    /**
     * Makes the texture show the newest frame at or before [sourceUs] (not the nearest one): frame
     * A of a blended pair. A millisecond of slack absorbs rounding in retimed source times.
     */
    fun frameAtOrBefore(sourceUs: Long): Boolean = show(sourceUs + FLOOR_SLACK_US)

    /**
     * Draws the frame that follows the one showing: frame B of a blended pair. False at the end of
     * the stream, or if nothing is showing yet.
     */
    fun advance(): Boolean {
        if (shownUs < 0) return false
        if (pendingIndex < 0 && !fetchNext()) return false
        draw(pendingIndex, pendingUs)
        pendingIndex = -1
        lastGoalUs = shownUs
        return true
    }

    /** Shows the newest frame whose timestamp is at or before [goal]. */
    private fun show(goal: Long): Boolean {
        if (goal == lastGoalUs && shownUs >= 0) return true
        val behind = shownUs >= 0 && goal < shownUs
        val farAhead = shownUs >= 0 && goal > shownUs + SEEK_AHEAD_US && (pendingIndex < 0 || goal > pendingUs + SEEK_AHEAD_US)
        if (behind || farAhead || (shownUs < 0 && lastGoalUs == Long.MIN_VALUE && goal > SEEK_AHEAD_US)) seek(goal)
        lastGoalUs = goal

        // Walk forward, keeping the newest frame that is due; draw only that one.
        var dueIndex = -1
        var dueUs = 0L
        while (true) {
            if (pendingIndex < 0 && !fetchNext()) break
            if (pendingUs > goal) break
            if (dueIndex >= 0) codec.releaseOutputBuffer(dueIndex, false)
            dueIndex = pendingIndex
            dueUs = pendingUs
            pendingIndex = -1
        }
        when {
            dueIndex >= 0 -> draw(dueIndex, dueUs)
            // Asked for a time before the first frame: show the first frame.
            shownUs < 0 && pendingIndex >= 0 -> {
                draw(pendingIndex, pendingUs)
                pendingIndex = -1
            }
        }
        return shownUs >= 0
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        releaseNonCodec()
    }

    private fun releaseNonCodec() {
        runCatching { extractor.release() }
        surface.release()
        surfaceTexture.release()
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        callbackThread.quitSafely()
    }

    private fun seek(us: Long) {
        codec.flush()
        pendingIndex = -1
        extractor.seekTo(us.coerceAtLeast(0), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        inputDone = false
        outputDone = false
        shownUs = -1
    }

    /** Decodes until one more frame is available in [pendingIndex]. False at end of stream or on timeout. */
    private fun fetchNext(): Boolean {
        val deadline = SystemClock.uptimeMillis() + DECODE_TIMEOUT_MS
        while (!outputDone) {
            if (!inputDone) feedInput()
            val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            if (index >= 0) {
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (eos) outputDone = true
                if (info.size != 0) {
                    pendingIndex = index
                    pendingUs = info.presentationTimeUs
                    return true
                }
                codec.releaseOutputBuffer(index, false)
            } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER && SystemClock.uptimeMillis() > deadline) {
                Log.w(TAG, "Overlay decode timed out for $uri")
                return false
            }
        }
        return false
    }

    private fun feedInput() {
        while (true) {
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) return
            val buffer = codec.getInputBuffer(index) ?: return
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
                return
            }
            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
            extractor.advance()
        }
    }

    /** Sends a decoded buffer to the surface and latches it into the texture. */
    private fun draw(index: Int, us: Long) {
        frameReady.drainPermits()
        codec.releaseOutputBuffer(index, true)
        if (!frameReady.tryAcquire(FRAME_WAIT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "Overlay frame at ${us}us did not arrive in time")
        }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(transform)
        shownUs = us
    }

    private fun frameRate(format: MediaFormat): Float {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return DEFAULT_FPS
        return runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
            .recoverCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
            .getOrDefault(DEFAULT_FPS)
            .takeIf { it > 0f } ?: DEFAULT_FPS
    }

    private companion object {
        const val TAG = "VideoFrameDecoder"
        const val DEFAULT_FPS = 30f
        /** Further than this ahead, seeking to a sync frame beats decoding every frame in between. */
        const val SEEK_AHEAD_US = 1_500_000L
        const val DECODE_TIMEOUT_MS = 600L
        const val DEQUEUE_TIMEOUT_US = 5_000L
        const val FRAME_WAIT_MS = 250L
        const val FLOOR_SLACK_US = 1_000L
    }
}
