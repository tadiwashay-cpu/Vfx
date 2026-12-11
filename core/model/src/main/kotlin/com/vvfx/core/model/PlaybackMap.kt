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

        /** The main layer's player: its video clips back to back. */
        fun mainLayer(project: Project): PlaybackMap {
            var media = 0L
            val segs = project.mainLayer.clips.filterIsInstance<MediaClip>().sortedBy { it.startUs }.map { c ->
                val span = c.trimOutUs - c.trimInUs
                PlaySegment(c.startUs, c.durationUs, media, span, c.speed, c.keepPitch).also { media += span }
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
                        PlaySegment(item.clip.startUs, item.clip.durationUs, media, span, item.source.speed, item.source.keepPitch)
                    }
                }.also { media += it.mediaDurationUs }
            }
            return PlaybackMap(segs)
        }
    }
}
