package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.UUID

object Ids {
    fun new(): String = UUID.randomUUID().toString()
}

@Serializable
enum class LayerType(val label: String) {
    VIDEO("Video"),
    TEXT("Text"),
    EFFECT("FX"),
    AUDIO("Audio"),
    NULL("Null"),
    SHAPE("Shape"),
}

/** A named, coloured marker on the timeline ruler. */
@Serializable
data class Bookmark(
    val id: String,
    val timeUs: Long,
    val name: String = "",
    /** ARGB colour, normally one of [BookmarkColors.palette]. */
    val color: Int = BookmarkColors.palette.first(),
)

object BookmarkColors {
    /** Swatches offered in the bookmark editor: cyan, amber, red, green, violet, blue, orange, white. */
    val palette: List<Int> = listOf(
        0xFF00E5FF, 0xFFFFB300, 0xFFFF3B5C, 0xFF4CAF50, 0xFFB060B0, 0xFF3F8FB0, 0xFFFF7A1A, 0xFFFFFFFF,
    ).map { it.toInt() }

    val names: List<String> = listOf("Cyan", "Amber", "Red", "Green", "Violet", "Blue", "Orange", "White")
}

@Serializable
data class Layer(
    val id: String,
    val name: String,
    val type: LayerType,
    val clips: List<Clip> = emptyList(),
    /** The main video layer is magnetic: its clips always sit back to back from time zero. */
    val isMain: Boolean = false,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val locked: Boolean = false,
    val hidden: Boolean = false,
    val volume: Float = 1f,
    /** Stereo pan, -1 (left) .. 1 (right). */
    val pan: Float = 0f,
    val expanded: Boolean = false,
    /** Layer switch: blur clips on this layer along their animated movement. */
    val motionBlur: Boolean = false,
    /** Layer switch: how frames are made when a clip's speed differs from its source. */
    val frameBlend: FrameBlend = FrameBlend.OFF,
) {
    /** True for layers that may be heard: audio layers, and video layers with sound or compound clips (which may hold sound). */
    val hasAudio: Boolean get() = type == LayerType.AUDIO || (type == LayerType.VIDEO && clips.any { (it as? MediaClip)?.hasAudio == true || it is CompClip })

    fun clipAt(timelineUs: Long): Clip? = clips.firstOrNull { it.contains(timelineUs) }

    /** True if [startUs, endUs) is free of clips other than [ignoreId]. */
    fun isFree(startUs: Long, endUs: Long, ignoreId: String? = null): Boolean =
        clips.none { it.id != ignoreId && it.startUs < endUs && startUs < it.endUs }
}

/** Output frame shape. */
@Serializable
enum class Canvas(val ratioW: Int, val ratioH: Int, val label: String) {
    PORTRAIT_9_16(9, 16, "9:16"),
    LANDSCAPE_16_9(16, 9, "16:9"),
    SQUARE_1_1(1, 1, "1:1"),
    PORTRAIT_4_5(4, 5, "4:5"),
    CINEMA_21_9(21, 9, "21:9");

    val aspect: Float get() = ratioW.toFloat() / ratioH

    /** Even-sized frame dimensions whose short side is [shortSide] pixels. */
    fun sizeForShortSide(shortSide: Int): Pair<Int, Int> {
        fun even(v: Float) = (v.toInt() / 2) * 2
        return if (ratioW <= ratioH) {
            shortSide to even(shortSide * ratioH.toFloat() / ratioW)
        } else {
            even(shortSide * ratioW.toFloat() / ratioH) to shortSide
        }
    }
}

@Serializable
data class Project(
    val id: String,
    val name: String,
    val canvas: Canvas = Canvas.PORTRAIT_9_16,
    val fps: Int = 30,
    val layers: List<Layer>,
    val masterVolume: Float = 1f,
    val bookmarks: List<Bookmark> = emptyList(),
    /** Shutter settings for layers with motion blur on. */
    val motionBlur: MotionBlurSettings = MotionBlurSettings(),
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    /** Every composition made by precomposing, flat, like a compositor's project panel. */
    val compositions: List<Composition> = emptyList(),
    /**
     * Set only on a composition opened for editing ([Compositions.view]): its fixed length. A
     * project's own length follows its main layer.
     */
    @Transient val viewDurationUs: Long = 0,
) {
    val mainLayer: Layer get() = layers.first { it.isMain }

    /** True for a composition opened for editing, false for the project itself. */
    val isCompView: Boolean get() = viewDurationUs > 0

    /** The program length is defined by the main layer, like a primary storyline; a composition has its own. */
    val durationUs: Long get() = if (viewDurationUs > 0) viewDurationUs else mainEndUs

    /** Where the main layer's last clip ends. */
    val mainEndUs: Long get() = mainLayer.clips.maxOfOrNull { it.endUs } ?: 0L

    fun composition(id: String): Composition? = compositions.firstOrNull { it.id == id }

    val allClips: Sequence<Clip> get() = layers.asSequence().flatMap { it.clips.asSequence() }

    fun layer(id: String): Layer? = layers.firstOrNull { it.id == id }

    fun layerOf(clipId: String): Layer? = layers.firstOrNull { l -> l.clips.any { it.id == clipId } }

    fun clip(id: String): Clip? = allClips.firstOrNull { it.id == id }

    fun bookmark(id: String): Bookmark? = bookmarks.firstOrNull { it.id == id }

    fun mainClipAt(timelineUs: Long): MediaClip? = mainVisualAt(timelineUs) as? MediaClip

    /** The video or compound clip on the main layer at [timelineUs] (the last one just past the end). */
    fun mainVisualAt(timelineUs: Long): Clip? = mainLayer.clipAt(timelineUs)
        ?: mainLayer.clips.maxByOrNull { it.endUs }?.takeIf { !isCompView && timelineUs >= it.endUs && timelineUs - it.endUs < 50_000 }

    /** Effective gain of a layer after mute/solo/master. */
    fun layerGain(layer: Layer): Float {
        val anySolo = layers.any { it.solo && it.hasAudio }
        return when {
            layer.muted -> 0f
            anySolo && !layer.solo -> 0f
            else -> layer.volume * masterVolume
        }
    }

    /** Signature of everything that affects which media the player must load. */
    fun mediaSignature(): String = buildString {
        mainLayer.clips.forEach { c -> if (c is MediaClip) append(c.uri).append('|').append(c.trimInUs).append('|').append(c.trimOutUs).append('|').append(c.speed).append(';') }
        layers.filter { it.type == LayerType.AUDIO }.forEach { l ->
            append('#').append(l.id)
            l.clips.sortedBy { it.startUs }.forEach { c ->
                if (c is AudioClip) append(c.uri).append('|').append(c.startUs).append('|').append(c.trimInUs).append('|').append(c.trimOutUs).append('|').append(c.speed).append(';')
            }
        }
    }

    companion object {
        const val MIN_FPS = 1
        const val MAX_FPS = 120

        fun create(name: String, canvas: Canvas, now: Long, fps: Int = 30): Project = Project(
            id = Ids.new(),
            name = name,
            canvas = canvas,
            fps = fps.coerceIn(MIN_FPS, MAX_FPS),
            layers = listOf(
                Layer(Ids.new(), "Main", LayerType.VIDEO, isMain = true),
            ),
            createdAt = now,
            updatedAt = now,
        )
    }
}

/** Metadata gathered when importing a file. */
data class MediaInfo(
    val uri: String,
    val name: String,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
)

/** Lightweight project row for the home screen. */
data class ProjectSummary(
    val id: String,
    val name: String,
    val canvas: Canvas,
    val durationUs: Long,
    val updatedAt: Long,
    val thumbnailUri: String?,
)
