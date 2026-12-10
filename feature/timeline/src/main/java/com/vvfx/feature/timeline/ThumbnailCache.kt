package com.vvfx.feature.timeline

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/** Supplies timeline clip visuals. Implementations load asynchronously and return null meanwhile. */
interface TimelineVisuals {
    fun thumbnail(uri: String, sourceUs: Long, heightPx: Int): Bitmap?
    fun waveform(uri: String): FloatArray?
    /** Peaks per second in arrays returned by [waveform]. */
    val waveformRate: Int
}

/**
 * Video frame thumbnails for the timeline, decoded off the main thread with
 * [MediaMetadataRetriever] and kept in a byte-bounded LRU cache.
 *
 * Requests are de-duplicated and served newest-first so that scrolling quickly does not leave a
 * backlog of frames for positions that are no longer on screen.
 */
class ThumbnailCache(context: Context, private val onLoaded: () -> Unit) {
    private val appContext = context.applicationContext
    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "vvfx-thumbs").apply { priority = Thread.MIN_PRIORITY } }
    private val main = Handler(Looper.getMainLooper())
    private val retrievers = LinkedHashMap<String, MediaMetadataRetriever>()
    private val queue = ArrayDeque<Request>()
    private val queued = HashSet<String>()
    private var draining = false
    @Volatile private var released = false

    private data class Request(val key: String, val uri: String, val timeUs: Long, val heightPx: Int)

    fun get(uri: String, sourceUs: Long, heightPx: Int): Bitmap? {
        val bucket = (sourceUs / BUCKET_US) * BUCKET_US
        val key = "$uri@$bucket@$heightPx"
        cache.get(key)?.let { return it }
        synchronized(queue) {
            if (queued.add(key)) {
                queue.addLast(Request(key, uri, bucket, heightPx))
                while (queue.size > MAX_QUEUE) queued.remove(queue.removeFirst().key)
            }
            if (!draining) {
                draining = true
                executor.execute(::drain)
            }
        }
        // Fall back to any cached frame of the same clip so tiles are never empty while loading.
        return nearest(uri, bucket, heightPx)
    }

    private fun nearest(uri: String, bucket: Long, heightPx: Int): Bitmap? {
        for (d in 1..6) {
            cache.get("$uri@${bucket - d * BUCKET_US}@$heightPx")?.let { return it }
            cache.get("$uri@${bucket + d * BUCKET_US}@$heightPx")?.let { return it }
        }
        return null
    }

    private fun drain() {
        while (!released) {
            val req = synchronized(queue) {
                val r = queue.removeLastOrNull()
                if (r == null) draining = false else queued.remove(r.key)
                r
            } ?: return
            if (cache.get(req.key) != null) continue
            val bmp = runCatching { decode(req) }.getOrNull() ?: continue
            cache.put(req.key, bmp)
            main.post { if (!released) onLoaded() }
        }
    }

    private fun decode(req: Request): Bitmap? {
        val retriever = retrievers.getOrPut(req.uri) {
            MediaMetadataRetriever().apply { setDataSource(appContext, Uri.parse(req.uri)) }
        }
        if (retrievers.size > MAX_RETRIEVERS) {
            val eldest = retrievers.keys.first()
            retrievers.remove(eldest)?.release()
        }
        val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 16
        val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 9
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val (vw, vh) = if (rotation % 180 != 0) h to w else w to h
        val targetH = req.heightPx.coerceAtLeast(8)
        val targetW = (targetH * vw.toFloat() / vh.coerceAtLeast(1)).toInt().coerceAtLeast(8)
        return if (Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(req.timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetW, targetH)
        } else {
            retriever.getFrameAtTime(req.timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { full ->
                Bitmap.createScaledBitmap(full, targetW, targetH, true).also { if (it != full) full.recycle() }
            }
        }
    }

    fun release() {
        released = true
        executor.execute {
            retrievers.values.forEach { runCatching { it.release() } }
            retrievers.clear()
        }
        executor.shutdown()
        cache.evictAll()
    }

    companion object {
        private const val BUCKET_US = 500_000L
        private const val MAX_BYTES = 24 * 1024 * 1024
        private const val MAX_QUEUE = 48
        private const val MAX_RETRIEVERS = 4
    }
}
