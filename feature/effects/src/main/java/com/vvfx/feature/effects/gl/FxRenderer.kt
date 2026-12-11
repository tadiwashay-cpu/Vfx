package com.vvfx.feature.effects.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import com.vvfx.core.model.ColorGrade
import com.vvfx.core.model.ColorMath
import com.vvfx.core.model.Effect
import com.vvfx.core.model.EffectType
import com.vvfx.core.model.FrameRecipe
import com.vvfx.core.model.OverlayDraw
import com.vvfx.core.model.TextDraw
import com.vvfx.core.model.TransformValues
import com.vvfx.feature.effects.FrameRecipeProvider
import com.vvfx.feature.effects.lut.LutStore
import com.vvfx.feature.effects.text.TextEngine
import kotlin.math.min
import kotlin.math.pow

/**
 * Media3 shader program that renders a [FrameRecipe]: clip transform, primary grade + LUT, the
 * clip's effect stack, overlay videos (each placed, graded, run through its own effects and blended),
 * adjustment-layer effects and text, as a sequence of GPU passes.
 *
 * Overlay frames come from [VideoFrameDecoder]s owned here, one per overlay clip, decoded to the
 * exact source time of each output frame. Decoders that go unused for a while are released.
 *
 * Intermediate results live in a small pool of frame-sized textures that are recycled as soon as
 * no later pass reads them, so a long effect stack needs at most three or four extra textures.
 */
@UnstableApi
internal class FxRenderer(
    context: Context,
    private val provider: FrameRecipeProvider,
    useHdr: Boolean,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

    private enum class Kind(val source: String) {
        COPY(FxShaders.COPY), GRADE(FxShaders.GRADE), BLUR(FxShaders.BLUR), SHARPEN(FxShaders.SHARPEN),
        VIGNETTE(FxShaders.VIGNETTE), GRAIN(FxShaders.GRAIN), CHROMATIC(FxShaders.CHROMATIC),
        PIXELATE(FxShaders.PIXELATE), GLITCH(FxShaders.GLITCH), MIRROR(FxShaders.MIRROR),
        INVERT(FxShaders.INVERT), MONO(FxShaders.MONO), BRIGHT(FxShaders.BRIGHT_PASS),
        GLOW_COMBINE(FxShaders.GLOW_COMBINE), OVERLAY(FxShaders.OVERLAY),
        PLACE_OES(FxShaders.PLACE_OES), BLEND(FxShaders.BLEND), FLATTEN(FxShaders.FLATTEN),
    }

    /** One pass: reads [inputs] (register indices; none for overlay placement), writes register [output]. */
    private class Step(val kind: Kind, val inputs: IntArray, val output: Int, val setup: (FxProgram, IntArray) -> Unit)

    private val appContext = context.applicationContext
    private val lutStore = LutStore.get(context)
    private val textEngine = TextEngine()
    private val programs = HashMap<Kind, FxProgram>()
    private val targets = RenderTargetPool(useHdr)
    private val lutTextures = HashMap<String, Pair<Int, Int>>() // ref -> (texId, size)
    private var overlay: OverlayTexture? = null
    private val decoders = HashMap<String, VideoFrameDecoder>() // overlay clip id -> decoder
    private val failedSources = HashSet<String>()
    private var frameCounter = 0L
    private var dummyTexture = 0
    private var width = 0
    private var height = 0
    private var firstFrameUs = Long.MIN_VALUE
    private val savedFbo = IntArray(1)

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth
        height = inputHeight
        targets.ensureSize(inputWidth, inputHeight)
        return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            if (firstFrameUs == Long.MIN_VALUE) firstFrameUs = presentationTimeUs
            val recipe = provider.recipeAt(presentationTimeUs, presentationTimeUs - firstFrameUs)
            GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, savedFbo, 0)
            GLES20.glDisable(GLES20.GL_BLEND)
            frameCounter++
            execute(plan(recipe), inputTexId)
            evictIdleDecoders()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GlUtil.checkGlError()
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun flush() {
        super.flush()
        firstFrameUs = Long.MIN_VALUE
    }

    override fun release() {
        super.release()
        try {
            programs.values.forEach { it.delete() }
            programs.clear()
            targets.release()
            lutTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
            lutTextures.clear()
            overlay?.release()
            overlay = null
            decoders.values.forEach { it.release() }
            decoders.clear()
            if (dummyTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(dummyTexture), 0)
            dummyTexture = 0
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    // region Planning --------------------------------------------------------------------------------

    private fun plan(recipe: FrameRecipe): List<Step> {
        val steps = mutableListOf<Step>()
        var next = 1
        fun reg() = next++
        val scale = min(width, height) / 1080f
        val time = recipe.timelineUs / 1_000_000f

        // 1. Transform, fade and primary grade, on the clip's own frame (always runs; identity
        // values make it a copy). 2. The clip's effects, then onto black.
        val (contentHalfW, contentHalfH) = fitHalf(recipe.sourceWidth, recipe.sourceHeight)
        val mainInverse = inverseRows(recipe.transform, recipe.motionSamples)
        val mainOpacity = recipe.transform.opacity * recipe.fade
        var cur = reg()
        val flattenNow = recipe.effects.isEmpty()
        steps += gradeStep(0, cur, recipe.grade, mainInverse, mainOpacity, contentHalfW, contentHalfH, recipe.transform.scale, flattenNow)
        if (!flattenNow) {
            cur = appendEffects(steps, recipe.effects, cur, scale, time, ::reg)
            val flat = reg()
            steps += Step(Kind.FLATTEN, intArrayOf(cur), flat) { _, _ -> }
            cur = flat
        }

        // 3. Overlay videos, bottom first: placed and graded on a transparent layer, then that
        // layer's own effects, then blended onto what is below.
        for (o in recipe.overlays) {
            val decoder = overlayFrame(o) ?: continue
            val texId = decoder.textureId
            val st = decoder.transform.copyOf()
            val (fitHalfW, fitHalfH) = fitHalf(o.width, o.height)
            val t = o.transform
            val inverse = inverseRows(t, o.motionSamples)
            val layer = reg()
            steps += Step(Kind.PLACE_OES, IntArray(0), layer) { p, _ ->
                p.bindExternalTexture("uTex", 0, texId)
                p.setMat4("uSt", st)
                p.set2f("uFitHalf", fitHalfW, fitHalfH)
                p.set1f("uScale", t.scale)
                setGrade(p, o.grade, inverse, 1f, fallbackTexture())
            }
            val layerOut = appendEffects(steps, o.effects, layer, scale, time, ::reg)
            val out = reg()
            val opacity = t.opacity * o.fade
            val mode = o.blend.ordinal.toFloat()
            steps += Step(Kind.BLEND, intArrayOf(cur, layerOut), out) { p, inputs ->
                p.bindTexture("uLayer", 1, inputs[1])
                p.set1f("uOpacity", opacity)
                p.set1f("uMode", mode)
            }
            cur = out
        }

        // 4. Adjustment layers in stacking order.
        for (adj in recipe.adjustments) {
            if (!adj.grade.isIdentity) {
                val out = reg()
                steps += gradeStep(cur, out, adj.grade, IDENTITY_ROWS, 1f, width / 2f, height / 2f, 1f, flatten = true)
                cur = out
            }
            cur = appendEffects(steps, adj.effects, cur, scale, time, ::reg)
        }

        // 5. Text.
        if (recipe.texts.isNotEmpty()) {
            val tex = overlayFor(recipe.texts)
            val out = reg()
            steps += Step(Kind.OVERLAY, intArrayOf(cur), out) { p, _ -> p.bindTexture("uOverlay", 1, tex) }
        }
        return steps
    }

    private fun gradeStep(
        input: Int,
        output: Int,
        grade: ColorGrade,
        inverse: InverseRows,
        opacity: Float,
        contentHalfW: Float,
        contentHalfH: Float,
        clipScale: Float,
        flatten: Boolean,
    ): Step = Step(Kind.GRADE, intArrayOf(input), output) { p, inputs ->
        setGrade(p, grade, inverse, opacity, inputs[0])
        p.set2f("uContentHalf", contentHalfW, contentHalfH)
        p.set1f("uScale", clipScale.coerceAtLeast(0.01f))
        p.set1f("uFlatten", if (flatten) 1f else 0f)
    }

    /** Inverse transform rows for the shaders' `uRows`: one pair per motion blur sample, or one pair. */
    class InverseRows(val rows: FloatArray, val samples: Int)

    private fun inverseRows(t: TransformValues, motionSamples: List<TransformValues>): InverseRows {
        val list = motionSamples.ifEmpty { listOf(t) }.take(MAX_MOTION_SAMPLES)
        val rows = FloatArray(list.size * 6)
        list.forEachIndexed { i, v ->
            Mat3.inverseRowMajor(v.scale, v.rotationDeg, v.x * width, -v.y * height).copyInto(rows, i * 6, 0, 6)
        }
        return InverseRows(rows, list.size)
    }

    /** Uniforms shared by the grade and overlay-placement shaders. */
    private fun setGrade(p: FxProgram, grade: ColorGrade, inverse: InverseRows, opacity: Float, fallbackTex: Int) {
        p.set2f("uSize", width.toFloat(), height.toFloat())
        p.set3fv("uRows", inverse.rows, inverse.samples * 2)
        p.set1f("uSamples", inverse.samples.toFloat())
        p.set1f("uOpacity", opacity.coerceIn(0f, 1f))
        p.set1f("uExposure", 2f.pow(grade.exposure))
        p.set3f("uWb", ColorMath.whiteBalance(grade))
        p.set3f("uLift", ColorMath.liftRgb(grade))
        p.set3f("uInvGamma", ColorMath.gammaRgb(grade).map { 1f / it }.toFloatArray())
        p.set3f("uGain", ColorMath.gainRgb(grade))
        p.set1f("uContrast", grade.contrast)
        p.set1f("uSaturation", grade.saturation)
        p.setMat3("uHue", Mat3.transpose(ColorMath.hueMatrix(grade.hueShift)))
        val lut = grade.lutId?.takeIf { grade.lutIntensity > 0f }?.let(::lutTexture)
        // The sampler must always point at a valid 2D texture, even when the LUT is unused.
        p.bindTexture("uLut", 1, lut?.first ?: fallbackTex)
        p.set1f("uLutSize", (lut?.second ?: 2).toFloat())
        p.set1f("uLutMix", if (lut != null) grade.lutIntensity else 0f)
    }

    /** Half the size, in output pixels, of a source frame of [srcW]x[srcH] fitted inside the canvas at scale 1. */
    private fun fitHalf(srcW: Int, srcH: Int): Pair<Float, Float> {
        val w = width.toFloat()
        val h = height.toFloat()
        val canvasAspect = w / h
        val srcAspect = if (srcW > 0 && srcH > 0) srcW.toFloat() / srcH else canvasAspect
        return if (srcAspect > canvasAspect) w / 2f to w / srcAspect / 2f else h * srcAspect / 2f to h / 2f
    }

    private fun appendEffects(steps: MutableList<Step>, effects: List<Effect>, start: Int, scale: Float, time: Float, reg: () -> Int): Int {
        var cur = start
        for (node in effects) {
            when (node.type) {
                EffectType.BLUR -> {
                    val radius = node.param("radius") * scale
                    if (radius < 0.5f) continue
                    cur = blur(steps, cur, radius, reg)
                }
                EffectType.GLOW -> {
                    val bright = reg()
                    steps += Step(Kind.BRIGHT, intArrayOf(cur), bright) { p, _ -> p.set1f("uThreshold", node.param("threshold")) }
                    val blurred = blur(steps, bright, node.param("radius") * scale, reg)
                    val out = reg()
                    val base = cur
                    steps += Step(Kind.GLOW_COMBINE, intArrayOf(base, blurred), out) { p, inputs ->
                        p.bindTexture("uGlow", 1, inputs[1])
                        p.set1f("uIntensity", node.param("intensity"))
                    }
                    cur = out
                }
                else -> {
                    val kind = when (node.type) {
                        EffectType.SHARPEN -> Kind.SHARPEN
                        EffectType.VIGNETTE -> Kind.VIGNETTE
                        EffectType.FILM_GRAIN -> Kind.GRAIN
                        EffectType.CHROMATIC -> Kind.CHROMATIC
                        EffectType.PIXELATE -> Kind.PIXELATE
                        EffectType.GLITCH -> Kind.GLITCH
                        EffectType.MIRROR -> Kind.MIRROR
                        EffectType.INVERT -> Kind.INVERT
                        EffectType.MONO -> Kind.MONO
                        EffectType.BLUR, EffectType.GLOW -> null
                    } ?: continue
                    val out = reg()
                    steps += Step(kind, intArrayOf(cur), out) { p, _ -> setNodeUniforms(p, node, scale, time) }
                    cur = out
                }
            }
        }
        return cur
    }

    private fun blur(steps: MutableList<Step>, input: Int, radiusPx: Float, reg: () -> Int): Int {
        // 13 taps spanning +-radius: spacing = radius / 6.
        val spacing = radiusPx / 6f
        val h = reg()
        steps += Step(Kind.BLUR, intArrayOf(input), h) { p, _ -> p.set2f("uStep", spacing / width, 0f) }
        val v = reg()
        steps += Step(Kind.BLUR, intArrayOf(h), v) { p, _ -> p.set2f("uStep", 0f, spacing / height) }
        return v
    }

    private fun setNodeUniforms(p: FxProgram, node: Effect, scale: Float, time: Float) {
        p.set2f("uSize", width.toFloat(), height.toFloat())
        p.set2f("uTexel", 1f / width, 1f / height)
        p.set1f("uTime", time)
        when (node.type) {
            EffectType.SHARPEN -> p.set1f("uAmount", node.param("amount"))
            EffectType.VIGNETTE -> {
                p.set1f("uAmount", node.param("amount"))
                p.set1f("uRadius", node.param("radius"))
                p.set1f("uSoftness", node.param("softness"))
            }
            EffectType.FILM_GRAIN -> {
                p.set1f("uAmount", node.param("amount"))
                p.set1f("uGrainSize", (node.param("size") * scale).coerceAtLeast(1f))
            }
            EffectType.CHROMATIC -> p.set1f("uAmount", node.param("amount"))
            EffectType.PIXELATE -> p.set1f("uCell", (node.param("size") * scale).coerceAtLeast(1f))
            EffectType.GLITCH -> {
                p.set1f("uAmount", node.param("amount"))
                p.set1f("uSpeed", node.param("speed"))
            }
            EffectType.MIRROR -> p.set1f("uMode", node.param("mode"))
            EffectType.INVERT -> p.set1f("uMix", node.param("mix"))
            EffectType.MONO -> {
                p.set1f("uAmount", node.param("amount"))
                p.set1f("uTint", node.param("tint"))
                p.set3f("uTintColor", ColorMath.hsvToRgb(node.param("hue") / 360f, 0.6f, 1f))
            }
            else -> Unit
        }
    }

    // endregion

    // region Execution -------------------------------------------------------------------------------

    private fun execute(steps: List<Step>, inputTexId: Int) {
        if (steps.isEmpty()) {
            runStep(Step(Kind.COPY, intArrayOf(0), 1) { _, _ -> }, intArrayOf(inputTexId), finalPass = true)
            return
        }
        // Last read of each register, so its texture can be recycled right after.
        val lastUse = HashMap<Int, Int>()
        steps.forEachIndexed { i, s -> s.inputs.forEach { lastUse[it] = i } }
        val registers = HashMap<Int, RenderTarget>()
        steps.forEachIndexed { i, step ->
            val isFinal = i == steps.lastIndex
            val inputTex = IntArray(step.inputs.size) { k ->
                val r = step.inputs[k]
                if (r == 0) inputTexId else registers.getValue(r).textureId
            }
            if (isFinal) {
                runStep(step, inputTex, finalPass = true)
            } else {
                val target = targets.acquire()
                GlUtil.focusFramebufferUsingCurrentContext(target.fboId, width, height)
                runStep(step, inputTex, finalPass = false)
                registers[step.output] = target
            }
            step.inputs.forEach { r -> if (r != 0 && lastUse[r] == i) registers.remove(r)?.let(targets::recycle) }
        }
        registers.values.forEach(targets::recycle)
    }

    private fun runStep(step: Step, inputTex: IntArray, finalPass: Boolean) {
        if (finalPass) GlUtil.focusFramebufferUsingCurrentContext(savedFbo[0], width, height)
        val program = programs.getOrPut(step.kind) { FxProgram(FxShaders.VERTEX, step.kind.source) }
        program.use()
        if (inputTex.isNotEmpty()) program.bindTexture("uTex", 0, inputTex[0])
        step.setup(program, inputTex)
        program.drawQuad()
    }

    // endregion

    // region Resources -----------------------------------------------------------------------------

    private fun lutTexture(ref: String): Pair<Int, Int>? {
        lutTextures[ref]?.let { return it }
        val lut = lutStore.get(ref) ?: return null
        val bmp = Bitmap.createBitmap(lut.toPackedArgb(), lut.size * lut.size, lut.size, Bitmap.Config.ARGB_8888)
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        bmp.recycle()
        return (tex[0] to lut.size).also { lutTextures[ref] = it }
    }

    /**
     * The decoder for [o], advanced to its source time, or null if the overlay can't be shown this
     * frame (unreadable file, too many decoders open, decode failure). Failures never stop the
     * main video.
     */
    private fun overlayFrame(o: OverlayDraw): VideoFrameDecoder? {
        val key = o.clipId
        var decoder = decoders[key]
        if (decoder != null && decoder.uri != o.uri) {
            decoder.release()
            decoders.remove(key)
            decoder = null
        }
        if (decoder == null) {
            if (key + o.uri in failedSources) return null
            if (decoders.size >= MAX_DECODERS) {
                val idle = decoders.entries.filter { it.value.lastUsed < frameCounter }.minByOrNull { it.value.lastUsed } ?: return null
                idle.value.release()
                decoders.remove(idle.key)
            }
            decoder = try {
                VideoFrameDecoder(appContext, o.uri)
            } catch (e: Exception) {
                Log.w(TAG, "Can't open overlay ${o.uri}", e)
                failedSources += key + o.uri
                return null
            }
            decoders[key] = decoder
        }
        decoder.lastUsed = frameCounter
        val ok = try {
            decoder.frameAt(o.sourceUs)
        } catch (e: Exception) {
            Log.w(TAG, "Overlay decode failed for ${o.uri}", e)
            decoder.release()
            decoders.remove(key)
            false
        }
        return decoder.takeIf { ok }
    }

    private fun evictIdleDecoders() {
        if (decoders.isEmpty()) return
        val stale = decoders.entries.filter { frameCounter - it.value.lastUsed > IDLE_FRAMES }
        stale.forEach { (k, d) ->
            d.release()
            decoders.remove(k)
        }
    }

    /** A 1x1 texture to keep unused 2D samplers valid in passes with no 2D input. */
    private fun fallbackTexture(): Int {
        if (dummyTexture == 0) {
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.allocateDirect(4))
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
            dummyTexture = tex[0]
        }
        return dummyTexture
    }

    private fun overlayFor(texts: List<TextDraw>): Int {
        val o = overlay?.takeIf { it.width == width && it.height == height }
            ?: OverlayTexture(width, height).also { overlay?.release(); overlay = it }
        return o.update(texts, textEngine)
    }

    // endregion

    private companion object {
        const val TAG = "FxRenderer"
        /** Matches the `uRows[32]` array size in the shaders. */
        const val MAX_MOTION_SAMPLES = 16
        val IDENTITY_ROWS = InverseRows(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f), 1)
        /** Overlay decoders open at once; hardware decoders are a limited resource. */
        const val MAX_DECODERS = 4
        /** Release a decoder after this many output frames without its overlay on screen. */
        const val IDLE_FRAMES = 90L
    }
}

/**
 * Frame-sized texture holding rasterised text. Re-rendered only when the visible text state
 * changes, so static titles cost one upload.
 */
internal class OverlayTexture(val width: Int, val height: Int) {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val textureId: Int
    private var lastKey: Any? = null

    init {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
    }

    private val blurLayerPaint = android.graphics.Paint().apply {
        xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.ADD)
    }

    fun update(texts: List<TextDraw>, engine: TextEngine): Int {
        val key = texts.map { listOf(it.clip, it.transform, it.animation, it.motionSamples) }
        if (key != lastKey) {
            bitmap.eraseColor(Color.TRANSPARENT)
            texts.forEach { draw ->
                if (draw.motionSamples.isEmpty()) {
                    engine.draw(canvas, draw, width, height)
                } else {
                    drawMotionBlurred(draw, engine)
                }
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            lastKey = key
        }
        return textureId
    }

    /**
     * Motion blur for text: each shutter sample is drawn into its own layer and the layers are
     * added at 1/n strength (premultiplied), which averages them exactly; the result is then
     * composited over what is already drawn.
     */
    private fun drawMotionBlurred(draw: TextDraw, engine: TextEngine) {
        val n = draw.motionSamples.size
        canvas.saveLayer(null, null)
        blurLayerPaint.alpha = (255f / n).toInt().coerceAtLeast(1)
        for (sample in draw.motionSamples) {
            canvas.saveLayer(null, blurLayerPaint)
            engine.draw(canvas, draw.copy(transform = sample), width, height)
            canvas.restore()
        }
        canvas.restore()
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        bitmap.recycle()
    }
}
