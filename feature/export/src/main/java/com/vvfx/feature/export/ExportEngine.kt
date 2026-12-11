package com.vvfx.feature.export

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.vvfx.core.model.Clip
import com.vvfx.core.model.CompClip
import com.vvfx.core.model.ExportPreset
import com.vvfx.core.model.ExportProgress
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.Retime
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.Project
import com.vvfx.core.model.Retimed
import com.vvfx.core.model.Sound
import com.vvfx.core.model.Speed
import com.vvfx.core.model.VideoCodec
import com.vvfx.core.model.fadeGain
import com.vvfx.feature.audio.GainPan
import com.vvfx.feature.audio.GainPanAudioProcessor
import com.vvfx.feature.effects.ClipRecipeProvider
import com.vvfx.feature.effects.VvfxGlEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders a [Project] to an MP4 with Media3 Transformer (MediaCodec decoders and encoders, GL
 * effects in between, MediaMuxer output) and saves it to `Movies/VVFX`.
 *
 * The main layer becomes one audio+video sequence, one item per clip, each carrying the same
 * [VvfxGlEffect] pipeline the preview uses so the export matches what was on screen, overlay videos
 * included (the effect decodes and composites them). Audio layers and the sound of overlay videos
 * become audio-only sequences with gaps that the Transformer mixes in. HDR sources are tone-mapped
 * to SDR.
 *
 * Retimed clips play through Media3's per-item speed, which keeps pitch; a pitch shifter is added
 * when the clip's Keep pitch is off. A retimed main clip with frame blending can't use the decoded
 * video as its clock, since slow motion would only deliver a frame per source frame, so a still
 * image of the clip's length at the export frame rate stands in and the GL effect decodes and
 * blends the clip's frames itself; that clip's sound goes in its own audio-only sequence.
 * Compound clips on the main layer work the same way: a still image is the clock, the GL effect
 * draws the composition, and the sound inside it comes in through the audio-only sequences.
 */
@OptIn(UnstableApi::class)
class ExportEngine(context: Context) {

    private val appContext = context.applicationContext

    /**
     * Starts an export when collected; cancelling the collector cancels the export. Emits
     * [ExportProgress.Running] updates and ends with [ExportProgress.Saved] or
     * [ExportProgress.Failed].
     */
    fun export(project: Project, preset: ExportPreset): Flow<ExportProgress> = callbackFlow {
        val (width, height) = preset.outputSize(project.canvas)
        val codec = if (preset.codec == VideoCodec.HEVC && !isEncoderSupported(VideoCodec.HEVC, width, height)) VideoCodec.H264 else preset.codec
        val composition = runCatching { buildComposition(project, preset, width, height) }.getOrElse {
            trySend(ExportProgress.Failed(it.message ?: "Nothing to export"))
            close()
            awaitClose { }
            return@callbackFlow
        }
        val outDir = File(appContext.cacheDir, "export").apply { mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val displayName = fileName(project)
        val outFile = File(outDir, displayName)
        val handler = Handler(Looper.getMainLooper())
        var finished = false

        val encoderFactory = DefaultEncoderFactory.Builder(appContext)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(preset.bitrateBps).build())
            .setEnableFallback(true)
            .build()

        val transformer = Transformer.Builder(appContext)
            .setVideoMimeType(codec.mimeType)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    trySend(ExportProgress.Running(1f))
                    val bytes = exportResult.fileSizeBytes.takeIf { it > 0 } ?: outFile.length()
                    launch {
                        val result = runCatching { withContext(Dispatchers.IO) { saveToGallery(outFile, displayName) } }
                        outFile.delete()
                        result.onSuccess { (uri, path) ->
                            trySend(ExportProgress.Saved(uri.toString(), path, bytes))
                        }.onFailure {
                            Log.e(TAG, "Saving export failed", it)
                            trySend(ExportProgress.Failed("Couldn't save the video: ${it.message}"))
                        }
                        close()
                    }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    finished = true
                    handler.removeCallbacksAndMessages(null)
                    Log.e(TAG, "Export failed", exportException)
                    outFile.delete()
                    trySend(ExportProgress.Failed(describe(exportException)))
                    close()
                }
            })
            .build()

        val progressHolder = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (finished) return
                if (transformer.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    trySend(ExportProgress.Running((progressHolder.progress / 100f).coerceIn(0f, 0.99f)))
                }
                handler.postDelayed(this, PROGRESS_INTERVAL_MS)
            }
        }

        trySend(ExportProgress.Running(0f))
        transformer.start(composition, outFile.absolutePath)
        handler.postDelayed(poll, PROGRESS_INTERVAL_MS)

        awaitClose {
            handler.removeCallbacks(poll)
            if (!finished) {
                transformer.cancel()
                outFile.delete()
            }
        }
    }.flowOn(Dispatchers.Main)

    private fun buildComposition(project: Project, preset: ExportPreset, width: Int, height: Int): Composition {
        val mainClips = project.mainLayer.clips.filter { it is MediaClip || it is CompClip }.sortedBy { it.startUs }
        require(mainClips.isNotEmpty()) { "Add a video to the timeline first" }
        val programUs = project.durationUs
        val mainLayer = project.mainLayer

        // Images carry no sound: declaring audio makes the Transformer fill those items with silence.
        val mainSequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO))
        val blendedSound = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        var blendedCursor = 0L
        var hasBlendedSound = false
        for (any in mainClips) {
            if (any is CompClip) {
                // A composition's frames are drawn by the GL effect over a still clock image;
                // its sound comes from the tracks below.
                mainSequence.addItem(
                    EditedMediaItem.Builder(clockItem(any.durationUs))
                        .setDurationUs(any.durationUs)
                        .setFrameRate(preset.fps)
                        .setEffects(Effects(emptyList(), videoEffectsFor(project, any, preset, width, height)))
                        .build(),
                )
                continue
            }
            val clip = any as MediaClip
            val gainPan = GainPanAudioProcessor { localUs ->
                val gain = if (clip.muted) {
                    0f
                } else {
                    clip.volume * fadeGain(localUs, clip.durationUs, clip.fadeInUs, clip.fadeOutUs) * project.layerGain(mainLayer)
                }
                GainPan(gain, mainLayer.pan)
            }
            val videoEffects = videoEffectsFor(project, clip, preset, width, height)
            // v_Retime picks source frames itself, so it needs the still-image clock too.
            val blended = (clip.isRetimed && mainLayer.frameBlend != FrameBlend.OFF) || Retime.effectOf(clip) != null
            if (!blended) {
                mainSequence.addItem(
                    EditedMediaItem.Builder(clippedItem(clip.uri, clip.trimInUs, clip.trimOutUs))
                        .withSpeed(clip)
                        .setEffects(Effects(audioChain(clip, gainPan), videoEffects))
                        .build(),
                )
                continue
            }
            mainSequence.addItem(
                EditedMediaItem.Builder(clockItem(clip.durationUs))
                    .setDurationUs(clip.durationUs)
                    .setFrameRate(preset.fps)
                    .setEffects(Effects(emptyList(), videoEffects))
                    .build(),
            )
            if (clip.hasAudio && !clip.muted) {
                val gap = clip.startUs - blendedCursor
                if (gap > 1_000) blendedSound.addGap(gap)
                blendedSound.addItem(
                    EditedMediaItem.Builder(clippedItem(clip.uri, clip.trimInUs, clip.trimOutUs))
                        .setRemoveVideo(true)
                        .withSpeed(clip)
                        .setEffects(Effects(audioChain(clip, gainPan), emptyList()))
                        .build(),
                )
                blendedCursor = clip.endUs
                hasBlendedSound = true
            }
        }

        val sequences = mutableListOf(mainSequence.build())
        if (hasBlendedSound) sequences += blendedSound.build()
        // Audio layers, overlay videos with sound and the sound inside compositions become
        // audio-only sequences, one per track (pictures are composited by the GL effect on the
        // main sequence).
        Sound.tracks(project).forEach { track ->
            val topLayer = project.layer(track.layerIds.first()) ?: return@forEach
            if (project.layerGain(topLayer) <= 0f) return@forEach
            val sounds = track.clips.filter { it.startUs < programUs }
            if (sounds.isEmpty()) return@forEach
            val seq = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            var cursor = 0L
            for (sound in sounds) {
                val gap = sound.startUs - cursor
                if (gap > 1_000) seq.addGap(gap)
                // Cut audio that runs past the end of the program.
                val keepUs = minOf(sound.durationUs, programUs - sound.startUs)
                val src = sound.source
                val srcEndUs = (src.trimInUs + Speed.sourceSpan(keepUs, src.speed)).coerceAtMost(src.trimOutUs)
                val gainPan = GainPanAudioProcessor { localUs ->
                    val (gain, pan) = Sound.gainPan(project, track, sound, sound.startUs + localUs)
                    GainPan(gain, pan)
                }
                val retimed = sound.clip as? Retimed
                seq.addItem(
                    EditedMediaItem.Builder(clippedItem(src.uri, src.trimInUs, srcEndUs))
                        .setRemoveVideo(true)
                        .apply { if (retimed != null) withSpeed(retimed) }
                        .setEffects(Effects(if (retimed != null) audioChain(retimed, gainPan) else listOf(gainPan), emptyList()))
                        .build(),
                )
                cursor = sound.startUs + keepUs
            }
            sequences += seq.build()
        }

        return Composition.Builder(sequences)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    private fun videoEffectsFor(project: Project, clip: Clip, preset: ExportPreset, width: Int, height: Int) = listOf(
        FrameDropEffect.createDefaultFrameDropEffect(preset.fps.toFloat()),
        Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT),
        VvfxGlEffect(ClipRecipeProvider(project, clip)),
    )

    /** Plays the item at [clip]'s speed (pitch kept; see [audioChain]). */
    private fun EditedMediaItem.Builder.withSpeed(clip: Retimed): EditedMediaItem.Builder =
        if (clip.isRetimed) setSpeed(ConstantSpeed(clip.speed)) else this

    /**
     * Audio processors after the speed change: a pitch shift by the speed when the clip doesn't
     * keep its pitch (so it sounds like a tape played faster or slower), then gain and pan.
     */
    private fun audioChain(clip: Retimed, gainPan: AudioProcessor): List<AudioProcessor> =
        if (clip.isRetimed && !clip.keepPitch) {
            listOf(SonicAudioProcessor().apply { setPitch(clip.speed) }, gainPan)
        } else {
            listOf(gainPan)
        }

    private class ConstantSpeed(private val speed: Float) : SpeedProvider {
        override fun getSpeed(timeUs: Long): Float = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
    }

    /**
     * A still black image lasting [durationUs], the frame clock for a blended clip. Its pixels are
     * never shown: the GL effect draws the blended frames over them.
     */
    private fun clockItem(durationUs: Long): MediaItem {
        val file = File(File(appContext.cacheDir, "export-clock").apply { mkdirs() }, "clock.png")
        if (!file.exists()) {
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(android.graphics.Color.BLACK)
            file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        return MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setImageDurationMs((durationUs + 999) / 1000)
            .build()
    }

    private fun clippedItem(uri: String, startUs: Long, endUs: Long): MediaItem =
        MediaItem.Builder()
            .setUri(uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionUs(startUs)
                    .setEndPositionUs(endUs)
                    .build(),
            )
            .build()

    private fun fileName(project: Project): String {
        val safe = project.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().replace(' ', '_').ifBlank { "VVFX" }.take(40)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "${safe}_$stamp.mp4"
    }

    private fun saveToGallery(file: File, displayName: String): Pair<Uri, String> {
        val resolver = appContext.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, MimeTypes.VIDEO_MP4)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$ALBUM")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore refused the new video")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Can't open $uri")
                out.use { o -> file.inputStream().use { it.copyTo(o) } }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return uri to "Movies/$ALBUM/$displayName"
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), ALBUM).apply { mkdirs() }
        val dest = File(dir, displayName)
        file.copyTo(dest, overwrite = true)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, MimeTypes.VIDEO_MP4)
            @Suppress("DEPRECATION")
            put(MediaStore.Video.Media.DATA, dest.absolutePath)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: Uri.fromFile(dest)
        return uri to dest.absolutePath
    }

    private fun describe(e: ExportException): String = when (e.errorCode) {
        ExportException.ERROR_CODE_ENCODER_INIT_FAILED,
        ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED -> "This device can't encode at these settings. Try 1080p or H.264."
        ExportException.ERROR_CODE_DECODER_INIT_FAILED,
        ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "One of the clips uses a format this device can't decode."
        ExportException.ERROR_CODE_IO_FILE_NOT_FOUND,
        ExportException.ERROR_CODE_IO_NO_PERMISSION -> "A source file is no longer available. Re-import it and try again."
        else -> "Export failed (${e.errorCodeName})"
    }

    companion object {
        private const val TAG = "ExportEngine"
        private const val ALBUM = "VVFX"
        private const val PROGRESS_INTERVAL_MS = 250L

        /** Whether a hardware/software encoder can produce [codec] at [width]x[height]. */
        fun isEncoderSupported(codec: VideoCodec, width: Int, height: Int): Boolean =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) } &&
                    runCatching {
                        val caps = info.getCapabilitiesForType(codec.mimeType).videoCapabilities
                        caps.isSizeSupported(width, height) || caps.isSizeSupported(height, width)
                    }.getOrDefault(false)
            }

        /** Below Android 10, saving to the shared Movies folder needs the storage permission. */
        fun needsStoragePermission(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
    }
}
