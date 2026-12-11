package com.vvfx.core.model

/** The part of a file a clip plays, and how fast, for the audio players and the exporter. */
data class SoundSource(val uri: String, val trimInUs: Long, val trimOutUs: Long, val speed: Float = 1f, val keepPitch: Boolean = true)

/**
 * A sound placed on the top-level timeline: an audible clip, perhaps inside compositions, cut to
 * the part its compound clips show.
 */
data class SoundClip(
    /** The compound clip ids leading to [clip], then its own id, joined by '/'. Unique per instance. */
    val id: String,
    val clip: Clip,
    /** Compound clip ids from the top level down to the composition holding [clip]; empty at the top. */
    val path: List<String>,
    /** Where it is heard on the top-level timeline. */
    val startUs: Long,
    val durationUs: Long,
    /** The part of the file heard over [startUs, startUs + durationUs). */
    val source: SoundSource,
) {
    val endUs: Long get() = startUs + durationUs
}

/**
 * Sounds that never overlap, played by one player: one layer's sounds, or one layer inside the
 * compositions that compound clips on a top-level layer show.
 */
data class SoundTrack(
    /** The top-level layer id, then the layer ids inside compositions, joined by '>'. */
    val id: String,
    /** Layer ids from the top level down to the layer holding the clips. */
    val layerIds: List<String>,
    /** Earliest first. */
    val clips: List<SoundClip>,
) {
    fun clipAt(topUs: Long): SoundClip? = clips.firstOrNull { topUs >= it.startUs && topUs < it.endUs }
}

/**
 * Sound outside the main layer's own picture: audio clips, overlay videos that carry sound, and
 * everything audible inside compositions. The main layer's video sound plays with its picture;
 * every track here gets a player (preview) or an audio-only sequence (export).
 */
object Sound {
    fun isAudible(clip: Clip): Boolean = clip is AudioClip || (clip is MediaClip && clip.hasAudio)

    /** Non-main layers that have something to hear directly, in project order. */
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
        is CompClip -> if (clip.muted) 0f else clip.volume * fadeGain(localUs, clip.durationUs, clip.fadeInUs, clip.fadeOutUs)
        else -> 0f
    }

    /**
     * Every track to play besides the main layer's video sound: each non-main layer's own audible
     * clips, and each layer inside the compositions shown by compound clips, cut to what they show.
     */
    fun tracks(project: Project): List<SoundTrack> {
        val found = LinkedHashMap<String, Pair<List<String>, MutableList<SoundClip>>>()
        fun add(layerIds: List<String>, sound: SoundClip) {
            found.getOrPut(layerIds.joinToString(">")) { layerIds to mutableListOf() }.second += sound
        }
        fun cut(c: Clip, path: List<String>, windowStart: Long, windowEnd: Long, offset: Long): SoundClip? {
            val src = source(c) ?: return null
            val from = maxOf(c.startUs, windowStart)
            val to = minOf(c.endUs, windowEnd)
            if (to - from < MIN_SOUND_US) return null
            val whole = from == c.startUs && to == c.endUs
            val inUs = if (whole) src.trimInUs else src.trimInUs + Speed.sourceSpan(from - c.startUs, src.speed)
            val outUs = if (whole) src.trimOutUs else minOf(src.trimOutUs, inUs + Speed.sourceSpan(to - from, src.speed))
            val id = (path + c.id).joinToString("/")
            return SoundClip(id, c, path, from + offset, to - from, src.copy(trimInUs = inUs, trimOutUs = outUs))
        }
        // [offset] turns a time in [view] into top-level time; only [windowStart, windowEnd) of the view is shown.
        fun visit(view: Project, chain: List<String>, path: List<String>, windowStart: Long, windowEnd: Long, offset: Long, depth: Int) {
            for (layer in view.layers) {
                if (layer.type != LayerType.AUDIO && layer.type != LayerType.VIDEO) continue
                val layerChain = chain + layer.id
                val topLevelMain = path.isEmpty() && layer.isMain
                for (c in layer.clips.sortedBy { it.startUs }) {
                    if (c is CompClip) {
                        if (depth + 1 >= Compositions.MAX_DEPTH) continue
                        val inner = Compositions.view(view, c.compId) ?: continue
                        val from = maxOf(c.startUs, windowStart)
                        val to = minOf(c.endUs, windowEnd)
                        if (to <= from) continue
                        val shift = c.startUs - c.trimInUs
                        visit(inner, layerChain, path + c.id, from - shift, to - shift, offset + shift, depth + 1)
                    } else if (!topLevelMain && isAudible(c)) {
                        cut(c, path, windowStart, windowEnd, offset)?.let { add(layerChain, it) }
                    }
                }
            }
        }
        visit(project, emptyList(), emptyList(), Long.MIN_VALUE / 4, Long.MAX_VALUE / 4, 0, 0)
        return found.map { (id, v) -> SoundTrack(id, v.first, v.second.sortedBy { it.startUs }) }
    }

    /**
     * The gain and pan of [sound] (from [track]) at top-level time [topUs], from the live
     * [root]: every compound clip and layer on its way multiplies in, as do its own volume and fades.
     */
    fun gainPan(root: Project, track: SoundTrack, sound: SoundClip, topUs: Long): Pair<Float, Float> {
        var view = root
        var t = topUs
        var g = 1f
        var pan = 0f
        for (i in sound.path.indices) {
            val layer = view.layer(track.layerIds.getOrNull(i) ?: return 0f to 0f) ?: return 0f to 0f
            val cc = layer.clips.firstOrNull { it.id == sound.path[i] } as? CompClip ?: return 0f to 0f
            g *= view.layerGain(layer) * gain(cc, cc.localTime(t))
            pan += layer.pan
            t = Compositions.toCompTime(cc, t)
            view = Compositions.view(view, cc.compId) ?: return 0f to 0f
        }
        val layer = view.layer(track.layerIds.last()) ?: return 0f to 0f
        val clip = layer.clips.firstOrNull { it.id == sound.clip.id } ?: return 0f to 0f
        g *= view.layerGain(layer) * gain(clip, clip.localTime(t))
        pan += layer.pan
        return g to pan.coerceIn(-1f, 1f)
    }

    /** Signature of what a layer plays, so a player is rebuilt only when it changes. */
    fun signature(layer: Layer): String = signature(trackOf(layer))

    /** Signature of what a track plays, so a player is rebuilt only when it changes. */
    fun signature(track: SoundTrack): String = buildString {
        track.clips.forEach { s ->
            append(s.source.uri).append('|').append(s.startUs).append('|').append(s.source.trimInUs).append('|').append(s.source.trimOutUs)
                .append('|').append(s.source.speed).append('|').append(s.source.keepPitch).append(';')
        }
    }

    /** A top-level layer's own audible clips as a track. */
    fun trackOf(layer: Layer): SoundTrack =
        SoundTrack(layer.id, listOf(layer.id), clips(layer).mapNotNull { c -> source(c)?.let { SoundClip(c.id, c, emptyList(), c.startUs, c.durationUs, it) } })

    fun playlist(layer: Layer): List<SoundItem> = playlist(trackOf(layer))

    /**
     * What a track's sound player plays, in order: silences for the gaps (only those of at least
     * [MIN_GAP_US]) and each sound's source. The player and its [PlaybackMap] are built from
     * this one list, so they always agree.
     */
    fun playlist(track: SoundTrack): List<SoundItem> {
        val out = mutableListOf<SoundItem>()
        var cursor = 0L
        track.clips.forEach { s ->
            val gap = s.startUs - cursor
            if (gap >= MIN_GAP_US) out += SoundItem.Silence(cursor, gap)
            out += SoundItem.Play(s)
            cursor = s.endUs
        }
        return out
    }

    const val MIN_GAP_US = 1_000L

    /** Sounds shorter than this after cutting are dropped. */
    const val MIN_SOUND_US = 1_000L
}

/** One entry of a sound player's playlist. */
sealed interface SoundItem {
    val timelineStartUs: Long

    data class Silence(override val timelineStartUs: Long, val durationUs: Long) : SoundItem

    data class Play(val sound: SoundClip) : SoundItem {
        override val timelineStartUs: Long get() = sound.startUs
        val source: SoundSource get() = sound.source
    }
}
