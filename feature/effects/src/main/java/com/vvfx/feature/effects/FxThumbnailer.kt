package com.vvfx.feature.effects

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log
import android.util.LruCache
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectStack
import com.vvfx.core.model.FrameRecipe
import com.vvfx.feature.effects.gl.FxRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Renders effect stacks onto the sample picture with the same GL renderer the preview and export
 * use, so a thumbnail shows exactly what the effect will do. One GL context on its own thread;
 * results are kept in memory and on disk, keyed by the stack's settings.
 */
@UnstableApi
class FxThumbnailer private constructor(context: Context) {

    private val app = context.applicationContext
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "vvfx-thumbs") }
    private val gl = thread.asCoroutineDispatcher()
    private val memory = LruCache<String, Bitmap>(MEMORY_ENTRIES)
    private val diskDir = File(app.cacheDir, "fx-thumbs").apply { mkdirs() }

    // GL state, touched only on [thread].
    private var display: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var surface: EGLSurface? = null
    private var renderer: FxRenderer? = null
    private var recipe = FrameRecipe(timelineUs = 0, clipId = null)
    private var sourceTex = 0
    private var outTex = 0
    private var fbo = 0
    private var failed = false

    /** The untouched sample picture, for placeholders. */
    val sample: Bitmap by lazy { BitmapFactory.decodeResource(app.resources, com.vvfx.core.ui.R.drawable.vvfx_fx_sample) }

    /** A cached thumbnail, without rendering. */
    fun cached(effects: List<Effect>, localUs: Long = 0): Bitmap? = memory.get(key(effects, localUs))

    /**
     * [effects] evaluated at clip-local [localUs] on the sample picture. Null when GL isn't
     * available (the caller keeps the plain picture).
     */
    suspend fun render(effects: List<Effect>, localUs: Long = 0): Bitmap? {
        val k = key(effects, localUs)
        memory.get(k)?.let { return it }
        val file = File(diskDir, "$k.webp")
        withContext(Dispatchers.IO) { if (file.exists()) BitmapFactory.decodeFile(file.path) else null }?.let {
            memory.put(k, it)
            return it
        }
        val bmp = withContext(gl) { draw(effects, localUs) } ?: return null
        memory.put(k, bmp)
        withContext(Dispatchers.IO) {
            runCatching {
                @Suppress("DEPRECATION")
                val format = if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
                file.outputStream().use { bmp.compress(format, 88, it) }
            }
        }
        return bmp
    }

    private fun key(effects: List<Effect>, localUs: Long): String =
        // toString of the data classes is stable across runs (enum names, not identity hashes).
        "v$RENDER_VERSION-" + Integer.toHexString((effects.map { it.copy(id = "") }.toString() + "@" + localUs).hashCode())

    private fun draw(effects: List<Effect>, localUs: Long): Bitmap? {
        if (failed) return null
        return try {
            ensureGl()
            val r = renderer ?: return null
            recipe = FrameRecipe(
                timelineUs = localUs,
                clipId = "thumb",
                sourceWidth = SIZE,
                sourceHeight = SIZE,
                effects = EffectStack.resolveForFrame(effects, localUs, FPS, 1f),
                canvas = Canvas.SQUARE_1_1,
            )
            GlUtil.focusFramebufferUsingCurrentContext(fbo, SIZE, SIZE)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            r.drawFrame(sourceTex, localUs)
            GlUtil.focusFramebufferUsingCurrentContext(fbo, SIZE, SIZE)
            readBack()
        } catch (e: Exception) {
            Log.w(TAG, "Thumbnail render failed", e)
            failed = true
            null
        }
    }

    private fun ensureGl() {
        if (renderer != null) return
        val d = GlUtil.getDefaultEglDisplay()
        val c = GlUtil.createEglContext(d)
        display = d
        eglContext = c
        surface = GlUtil.createFocusedPlaceholderEglSurface(c, d)
        // GL textures are bottom-up, so the picture is uploaded flipped, as Media3 does for bitmaps.
        val src = Bitmap.createScaledBitmap(sample, SIZE, SIZE, true)
        val flipped = Bitmap.createBitmap(src, 0, 0, SIZE, SIZE, Matrix().apply { preScale(1f, -1f) }, false)
        sourceTex = GlUtil.createTexture(flipped)
        outTex = GlUtil.createTexture(SIZE, SIZE, false)
        fbo = GlUtil.createFboForTexture(outTex)
        renderer = FxRenderer(app, { _, _ -> recipe }, false).also { it.configure(SIZE, SIZE) }
    }

    private fun readBack(): Bitmap {
        val buf = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, SIZE, SIZE, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val raw = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buf)
        // Rows come back bottom first.
        return Bitmap.createBitmap(raw, 0, 0, SIZE, SIZE, Matrix().apply { preScale(1f, -1f) }, false)
    }

    companion object {
        private const val TAG = "FxThumbnailer"
        /** Bump when shaders change so old thumbnails are redrawn. */
        private const val RENDER_VERSION = 1
        private const val SIZE = 256
        private const val FPS = 30.0
        private const val MEMORY_ENTRIES = 96

        @Volatile private var instance: FxThumbnailer? = null

        fun get(context: Context): FxThumbnailer =
            instance ?: synchronized(this) { instance ?: FxThumbnailer(context).also { instance = it } }
    }
}
