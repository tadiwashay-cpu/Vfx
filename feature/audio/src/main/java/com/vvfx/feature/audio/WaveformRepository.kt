package com.vvfx.feature.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Peak envelopes for drawing audio waveforms, at [PEAKS_PER_SECOND] values per second of source
 * audio in 0..1. Decoding runs on a background dispatcher, two files at a time; results are cached
 * in memory and on disk so a project re-opens instantly.
 */
class WaveformRepository private constructor(private val context: Context) {
    private val memory = LruCache<String, FloatArray>(32)
    private val inFlight = HashSet<String>()
    private val listeners = mutableListOf<() -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = Semaphore(2)
    private val diskDir = File(context.cacheDir, "waveforms").apply { mkdirs() }

    /** Called on the main thread whenever a new waveform becomes available. */
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    /** Returns the cached peaks or starts loading them and returns null. */
    fun peaks(uri: String): FloatArray? {
        memory.get(uri)?.let { return it }
        synchronized(inFlight) { if (!inFlight.add(uri)) return null }
        scope.launch {
            val result = gate.withPermit { loadOrDecode(uri) }
            synchronized(inFlight) { inFlight.remove(uri) }
            if (result != null) {
                memory.put(uri, result)
                withContext(Dispatchers.Main) { listeners.toList().forEach { it() } }
            }
        }
        return null
    }

    private fun cacheFile(uri: String) = File(diskDir, uri.hashCode().toUInt().toString(16) + "_" + uri.length + ".wf")

    private fun loadOrDecode(uri: String): FloatArray? {
        val file = cacheFile(uri)
        if (file.exists()) {
            runCatching {
                DataInputStream(file.inputStream().buffered()).use { s -> FloatArray(s.readInt()) { s.readFloat() } }
            }.getOrNull()?.let { return it }
        }
        val peaks = runCatching { decode(Uri.parse(uri)) }.onFailure { Log.w(TAG, "Waveform decode failed for $uri", it) }.getOrNull() ?: return null
        runCatching {
            DataOutputStream(file.outputStream().buffered()).use { s -> s.writeInt(peaks.size); peaks.forEach(s::writeFloat) }
        }
        return peaks
    }

    private fun decode(uri: Uri): FloatArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val totalBuckets = max(1, (durationUs * PEAKS_PER_SECOND / 1_000_000L).toInt() + 1)
            val peaks = FloatArray(totalBuckets)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmFloat = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var frameIndex = 0L
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        pcmFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val bytesPerFrame = (if (pcmFloat) 4 else 2) * channels
                        val frames = info.size / bytesPerFrame
                        for (f in 0 until frames) {
                            var peak = 0f
                            for (c in 0 until channels) {
                                val v = if (pcmFloat) abs(buf.float) else abs(buf.short.toFloat()) / 32768f
                                if (v > peak) peak = v
                            }
                            val bucket = ((frameIndex + f) * PEAKS_PER_SECOND / sampleRate).toInt()
                            if (bucket in peaks.indices && peak > peaks[bucket]) peaks[bucket] = peak
                        }
                        frameIndex += frames
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            // Normalise so quiet recordings are still visible.
            val maxPeak = peaks.maxOrNull()?.takeIf { it > 0f } ?: 1f
            for (i in peaks.indices) peaks[i] = (peaks[i] / maxPeak).coerceIn(0f, 1f)
            return peaks
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    companion object {
        const val PEAKS_PER_SECOND = 50
        private const val TAG = "WaveformRepository"

        @Volatile private var instance: WaveformRepository? = null

        fun get(context: Context): WaveformRepository =
            instance ?: synchronized(this) { instance ?: WaveformRepository(context.applicationContext).also { instance = it } }
    }
}
