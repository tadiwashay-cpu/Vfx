package com.vvfx.feature.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Linear gain and stereo pan (-1 left .. 1 right) to apply at a point in time. */
data class GainPan(val gain: Float, val pan: Float)

/**
 * Applies time-varying gain (volume, fades, mute/solo) and pan, always producing stereo output.
 * Used by the preview players (live values) and the exporter (per-clip envelopes).
 *
 * Gain is ramped linearly across each buffer to avoid zipper noise when it changes.
 */
@UnstableApi
class GainPanAudioProcessor(
    private val provider: (positionUs: Long) -> GainPan,
) : BaseAudioProcessor() {

    private var framesProcessed = 0L
    private var lastLeft = Float.NaN
    private var lastRight = Float.NaN

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..2) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, 2, encoding)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val input = inputAudioFormat
        val float = input.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (float) 4 else 2
        val inChannels = input.channelCount
        val frames = inputBuffer.remaining() / (bytesPerSample * inChannels)
        if (frames == 0) return
        val output = replaceOutputBuffer(frames * 2 * bytesPerSample).order(ByteOrder.nativeOrder())
        inputBuffer.order(ByteOrder.nativeOrder())

        val positionUs = framesProcessed * C.MICROS_PER_SECOND / input.sampleRate
        val gp = provider(positionUs)
        val (targetL, targetR) = channelGains(gp, mono = inChannels == 1)
        val startL = if (lastLeft.isNaN()) targetL else lastLeft
        val startR = if (lastRight.isNaN()) targetR else lastRight

        for (i in 0 until frames) {
            val t = if (frames > 1) i.toFloat() / (frames - 1) else 1f
            val gl = startL + (targetL - startL) * t
            val gr = startR + (targetR - startR) * t
            val l: Float
            val r: Float
            if (float) {
                l = inputBuffer.float
                r = if (inChannels == 2) inputBuffer.float else l
                output.putFloat((l * gl).coerceIn(-1f, 1f))
                output.putFloat((r * gr).coerceIn(-1f, 1f))
            } else {
                l = inputBuffer.short.toFloat()
                r = if (inChannels == 2) inputBuffer.short.toFloat() else l
                output.putShort((l * gl).coerceIn(-32768f, 32767f).toInt().toShort())
                output.putShort((r * gr).coerceIn(-32768f, 32767f).toInt().toShort())
            }
        }
        lastLeft = targetL
        lastRight = targetR
        framesProcessed += frames
        output.flip()
    }

    override fun onFlush() {
        framesProcessed = 0
        lastLeft = Float.NaN
        lastRight = Float.NaN
    }

    override fun onReset() = onFlush()

    companion object {
        /**
         * Per-channel gains. Mono sources use an equal-power pan law (unity at centre); stereo
         * sources use a balance control that only attenuates the opposite side.
         */
        fun channelGains(gp: GainPan, mono: Boolean): Pair<Float, Float> {
            val pan = gp.pan.coerceIn(-1f, 1f)
            val gain = gp.gain.coerceAtLeast(0f)
            return if (mono) {
                val theta = (pan + 1f) * (PI / 4).toFloat()
                gain * cos(theta) * SQRT2 to gain * sin(theta) * SQRT2
            } else {
                gain * (1f - pan).coerceAtMost(1f) to gain * (1f + pan).coerceAtMost(1f)
            }
        }

        private val SQRT2 = sqrt(2f)
    }
}
