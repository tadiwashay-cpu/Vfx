package com.vvfx.feature.editor

import android.content.Context
import android.graphics.Bitmap
import com.vvfx.feature.audio.WaveformRepository
import com.vvfx.feature.timeline.ThumbnailCache
import com.vvfx.feature.timeline.TimelineVisuals

/** Feeds the timeline with frame thumbnails and audio waveforms, both decoded off the main thread. */
class EditorVisuals(context: Context, private val onChanged: () -> Unit) : TimelineVisuals {

    private val thumbnails = ThumbnailCache(context, onChanged)
    private val waveforms = WaveformRepository.get(context)
    private val waveformListener: () -> Unit = { onChanged() }

    init {
        waveforms.addListener(waveformListener)
    }

    override fun thumbnail(uri: String, sourceUs: Long, heightPx: Int): Bitmap? = thumbnails.get(uri, sourceUs, heightPx)

    override fun waveform(uri: String): FloatArray? = waveforms.peaks(uri)

    override val waveformRate: Int = WaveformRepository.PEAKS_PER_SECOND

    fun release() {
        waveforms.removeListener(waveformListener)
        thumbnails.release()
    }
}
