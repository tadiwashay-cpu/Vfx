package com.vvfx.core.model

enum class VideoCodec(val label: String, val mimeType: String) {
    H264("H.264", "video/avc"),
    HEVC("HEVC", "video/hevc"),
}

data class ExportPreset(
    val label: String,
    /** Short side of the output frame in pixels. */
    val shortSide: Int,
    val fps: Int,
    val bitrateMbps: Float,
    val codec: VideoCodec = VideoCodec.H264,
) {
    val bitrateBps: Int get() = (bitrateMbps * 1_000_000).toInt()

    /** This preset at [projectFps], with the bitrate scaled so fast frame rates keep their detail. */
    fun forFps(projectFps: Int): ExportPreset {
        val f = projectFps.coerceIn(Project.MIN_FPS, Project.MAX_FPS)
        val scale = Math.pow(f / fps.toDouble(), 0.75).toFloat().coerceAtLeast(0.5f)
        return copy(fps = f, bitrateMbps = bitrateMbps * scale)
    }

    fun outputSize(canvas: Canvas): Pair<Int, Int> = canvas.sizeForShortSide(shortSide)

    /** Rough output size for the UI. */
    fun estimatedBytes(durationUs: Long): Long = ((bitrateMbps + 0.192f) * 1_000_000 / 8 * (durationUs / 1_000_000.0)).toLong()

    companion object {
        val HD_720 = ExportPreset("720p", 720, 30, 6f)
        val FHD_1080 = ExportPreset("1080p", 1080, 30, 12f)
        val FHD_1080_60 = ExportPreset("1080p60", 1080, 60, 20f)
        val UHD_4K = ExportPreset("4K", 2160, 30, 40f)
        val all = listOf(HD_720, FHD_1080, FHD_1080_60, UHD_4K)
    }
}

sealed interface ExportProgress {
    data class Running(val fraction: Float) : ExportProgress
    data class Saved(val uri: String, val displayPath: String, val bytes: Long) : ExportProgress
    data class Failed(val message: String) : ExportProgress
    data object Cancelled : ExportProgress
}
