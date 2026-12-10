package com.vvfx.home

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Poster frames for the project grid. Frames are decoded off the main thread with
 * [MediaMetadataRetriever] and kept in a small LRU; the retriever is always released.
 */
class ProjectThumbnails(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val failed = HashSet<String>()
    private val waiting = HashMap<String, MutableList<ImageView>>()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val io = Dispatchers.IO.limitedParallelism(2)

    /** Binds the poster for [uri] to [target]; a recycled view never receives a stale frame. */
    fun bind(uri: String?, target: ImageView, widthPx: Int) {
        target.tag = uri
        if (uri == null) {
            target.setImageDrawable(null)
            return
        }
        cache.get(uri)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageDrawable(null)
        if (uri in failed) return
        val list = waiting[uri]
        if (list != null) {
            list += target
            return
        }
        waiting[uri] = mutableListOf(target)
        scope.launch {
            val bitmap = withContext(io) { decode(uri, widthPx) }
            if (bitmap != null) cache.put(uri, bitmap) else failed += uri
            waiting.remove(uri)?.forEach { view ->
                if (view.tag == uri && bitmap != null) view.setImageBitmap(bitmap)
            }
        }
    }

    private fun decode(uri: String, widthPx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, Uri.parse(uri))
            val durationUs = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            val timeUs = (durationUs / 4).coerceAtMost(1_000_000L)
            val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val frame = if (Build.VERSION.SDK_INT >= 27) {
                val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                if (w > 0 && h > 0 && w > widthPx) {
                    retriever.getScaledFrameAtTime(timeUs, option, widthPx, (widthPx.toLong() * h / w).toInt().coerceAtLeast(1))
                } else {
                    retriever.getFrameAtTime(timeUs, option)
                }
            } else {
                retriever.getFrameAtTime(timeUs, option)
            } ?: return null
            if (frame.width <= widthPx) {
                frame
            } else {
                val scaled = Bitmap.createScaledBitmap(frame, widthPx, (widthPx.toLong() * frame.height / frame.width).toInt().coerceAtLeast(1), true)
                if (scaled !== frame) frame.recycle()
                scaled
            }
        } catch (_: Exception) {
            // Missing file or revoked permission: the card falls back to its placeholder.
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
