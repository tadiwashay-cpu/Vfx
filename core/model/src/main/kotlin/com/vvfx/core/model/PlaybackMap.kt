package com.vvfx.core.model

/**
 * One stretch of a player's playlist: [mediaDurationUs] of media starting at [mediaStartUs] in the
 * player's own (concatenated) time, shown over [timelineDurationUs] of timeline from
 * [timelineStartUs] by playing it at [speed].
 */
data class PlaySegment(
    val timelineStartUs: Long,
    val timelineDurationUs: Long,
    val mediaStartUs: Long,
    val mediaDurationUs: Long,
    val speed: Float = 1f,
    val keepPitch: Boolean = true,
)

/**
 * Converts between timeline time and a player's position when clips play at different speeds.
 * A player that concatenates trimmed clips counts position in media time; at 50% speed one second of
 * media fills two seconds of timeline. With every clip at 100% both clocks are the same.
 */
class PlaybackMap(val segments: List<PlaySegment>) {

    /** True when every segment plays at 100%, so player position equals timeline time. */
    val isIdentity: Boolean = segments.all { it.speed == 1f }

    /** Index of the segment containing player position [mediaUs] (the last one past the end). */
    fun segmentAtMedia(mediaUs: Long): Int {
        if (segments.isEmpty()) return -1
        val i = segments.indexOfLast { it.mediaStartUs <= mediaUs }
        return i.coerceAtLeast(0)
    }

    /** Index of the segment containing timeline time [timelineUs] (the last one past the end). */
    fun segmentAtTimeline(timelineUs: Long): Int {
        if (segments.isEmpty()) return -1
        val i = segments.indexOfLast { it.timelineStartUs <= timelineUs }
        return i.coerceAtLeast(0)
    }

    /** Player position and timeline time are the same everywhere. */
    private val aligned: Boolean = segments.all { it.speed == 1f && it.mediaStartUs == it.timelineStartUs }

    fun toTimeline(mediaUs: Long): Long {
        if (aligned) return mediaUs
        val s = segments[segmentAtMedia(mediaUs)]
        val into = (mediaUs - s.mediaStartUs).coerceAtLeast(0)
        return s.timelineStartUs + Speed.timelineSpan(into, s.speed)
    }

    fun toMedia(timelineUs: Long): Long {
        if (aligned) return timelineUs
        val s = segments[segmentAtTimeline(timelineUs)]
        val into = (timelineUs - s.timelineStartUs).coerceAtLeast(0)
        return s.mediaStartUs + Speed.sourceSpan(into, s.speed)
    }

    companion object {
        val EMPTY = PlaybackMap(emptyList())

        /** The main layer's player, built from the same items the player is. */
        fun mainLayer(project: Project): PlaybackMap {
            var media = 0L
            val segs = MainPlaylist.items(project).map { item ->
                when (item) {
                    is MainItem.Video -> {
                        val c = item.clip
                        val span = c.trimOutUs - c.trimInUs
                        PlaySegment(c.startUs, c.durationUs, media, span, c.speed, c.keepPitch)
                    }
                    is MainItem.Clock -> PlaySegment(item.timelineStartUs, item.durationUs, media, item.durationUs)
                }.also { media += it.mediaDurationUs }
            }
            return PlaybackMap(segs)
        }

        /** A sound layer's player, built from the same playlist the player is. */
        fun sound(playlist: List<SoundItem>): PlaybackMap {
            var media = 0L
            val segs = playlist.map { item ->
                when (item) {
                    is SoundItem.Silence -> PlaySegment(item.timelineStartUs, item.durationUs, media, item.durationUs)
                    is SoundItem.Play -> {
                        val span = item.source.trimOutUs - item.source.trimInUs
                        PlaySegment(item.sound.startUs, item.sound.durationUs, media, span, item.source.speed, item.source.keepPitch)
                    }
                }.also { media += it.mediaDurationUs }
            }
            return PlaybackMap(segs)
        }
    }
}

/** One item of the main layer's player. */
sealed interface MainItem {
    val timelineStartUs: Long

    /** A video clip, decoded and heard by the player. */
    data class Video(val clip: MediaClip) : MainItem {
        override val timelineStartUs: Long get() = clip.startUs
    }

    /**
     * A stretch of the silent clock video, played where the picture is drawn by the renderer
     * (compound clips, and the rest of a composition past its main layer): it keeps the
     * player's clock running and gives the renderer frames to draw on.
     */
    data class Clock(override val timelineStartUs: Long, val durationUs: Long) : MainItem
}

object MainPlaylist {
    /** The clock video is longer than this; longer stretches use several pieces. */
    const val CLOCK_PIECE_US = 9_000_000L

    /** Shorter stretches are not worth a piece. */
    private const val MIN_CLOCK_US = 1_000L

    /** What the main layer's player plays, in order. */
    fun items(project: Project): List<MainItem> {
        val out = mutableListOf<MainItem>()
        fun clock(fromUs: Long, toUs: Long) {
            var t = fromUs
            while (toUs - t >= MIN_CLOCK_US) {
                val d = minOf(CLOCK_PIECE_US, toUs - t)
                out += MainItem.Clock(t, d)
                t += d
            }
        }
        var cursor = 0L
        project.mainLayer.clips.sortedBy { it.startUs }.forEach { c ->
            if (c !is MediaClip && c !is CompClip) return@forEach
            if (c.startUs > cursor) clock(cursor, c.startUs)
            if (c is MediaClip) out += MainItem.Video(c) else clock(c.startUs, c.endUs)
            cursor = maxOf(cursor, c.endUs)
        }
        if (project.isCompView) clock(cursor, project.durationUs)
        return out
    }

    /** Whether the player needs the clock video at all. */
    fun usesClock(project: Project): Boolean = items(project).any { it is MainItem.Clock }
}
