package com.vvfx.core.model

/** The part of a file a clip plays, and how fast, for the audio players and the exporter. */
data class SoundSource(val uri: String, val trimInUs: Long, val trimOutUs: Long, val speed: Float = 1f, val keepPitch: Boolean = true)

/**
 * Sound outside the main layer: audio clips, and overlay videos that carry sound. The main layer's
 * sound plays with its picture; everything here gets a player (preview) or an audio-only sequence
 * (export) per layer.
 */
object Sound {
    fun isAudible(clip: Clip): Boolean = clip is AudioClip || (clip is MediaClip && clip.hasAudio)

    /** Non-main layers that have something to hear, in project order. */
    fun extraLayers(project: Project): List<Layer> =
        project.layers.filter { l -> !l.isMain && (l.type == LayerType.AUDIO || l.type == LayerType.VIDEO) && l.clips.any(::isAudible) }

    /** The audible clips of [layer], earliest first. */
    fun clips(layer: Layer): List<Clip> = layer.clips.filter(::isAudible).sortedBy { it.startUs }

    fun source(clip: Clip): SoundSource? = when (clip) {
        is AudioClip -> SoundSource(clip.uri, clip.trimInUs, clip.trimOutUs, clip.speed, clip.keepPitch)
        is MediaClip -> if (clip.hasAudio) SoundSource(clip.uri, clip.trimInUs, clip.trimOutUs, clip.speed, clip.keepPitch) else null
        else -> null
    }

    /** Clip gain at clip-local time [localUs]: volume, mute and fades (layer gain not included). */
    fun gain(clip: Clip, localUs: Long): Float = when (clip) {
        is AudioClip -> clip.volume * fadeGain(localUs, clip.durationUs, clip.fadeInUs, clip.fadeOutUs)
        is MediaClip -> if (clip.muted || !clip.hasAudio) 0f else clip.volume * fadeGain(localUs, clip.durationUs, clip.fadeInUs, clip.fadeOutUs)
        else -> 0f
    }

    /** Signature of what a layer plays, so a player is rebuilt only when it changes. */
    fun signature(layer: Layer): String = buildString {
        clips(layer).forEach { c ->
            val s = source(c) ?: return@forEach
            append(s.uri).append('|').append(c.startUs).append('|').append(s.trimInUs).append('|').append(s.trimOutUs)
                .append('|').append(s.speed).append('|').append(s.keepPitch).append(';')
        }
    }

    /**
     * What a layer's sound player plays, in order: silences for the gaps (only those of at least
     * [MIN_GAP_US]) and each audible clip's source. The player and its [PlaybackMap] are built from
     * this one list, so they always agree.
     */
    fun playlist(layer: Layer): List<SoundItem> {
        val out = mutableListOf<SoundItem>()
        var cursor = 0L
        clips(layer).forEach { c ->
            val src = source(c) ?: return@forEach
            val gap = c.startUs - cursor
            if (gap >= MIN_GAP_US) out += SoundItem.Silence(cursor, gap)
            out += SoundItem.Play(c, src)
            cursor = c.endUs
        }
        return out
    }

    const val MIN_GAP_US = 1_000L
}

/** One entry of a sound player's playlist. */
sealed interface SoundItem {
    val timelineStartUs: Long

    data class Silence(override val timelineStartUs: Long, val durationUs: Long) : SoundItem

    data class Play(val clip: Clip, val source: SoundSource) : SoundItem {
        override val timelineStartUs: Long get() = clip.startUs
    }
}
