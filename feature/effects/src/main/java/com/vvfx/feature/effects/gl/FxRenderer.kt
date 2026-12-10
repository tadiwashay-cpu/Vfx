package com.vvfx.feature.effects.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLUtils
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
import com.vvfx.core.model.TextDraw
import com.vvfx.feature.effects.FrameRecipeProvider
import com.vvfx.feature.effects.lut.LutStore
import com.vvfx.feature.effects.text.TextEngine
import kotlin.math.min
import kotlin.math.pow

/**
 * Media3 shader program that renders a [FrameRecipe]: clip transform, primary grade + LUT, the
 * clip's effect stack, adjustment-layer effects and text overlays, as a sequence of GPU passes.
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
    }

    /** One pass: reads [inputs] (register indices), writes register [output]. */
    private class Step(val kind: Kind, val inputs: IntArray, val output: Int, val setup: (FxProgram, IntArray) -> Unit)

    private val lutStore = LutStore.get(context)
    private val textEngine = TextEngine()
    private val programs = HashMap<Kind, FxProgram>()
    private val targets = RenderTargetPool(useHdr)
    private val lutTextures = HashMap<String, Pair<Int, Int>>() // ref -> (texId, size)
    private var overlay: OverlayTexture? = null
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
            execute(plan(recipe), inputTexId)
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

        // 1. Transform, fade and primary grade (always runs; identity values make it a copy).
        var cur = reg()
        steps += gradeStep(0, cur, recipe.grade, recipe.transform.let { t ->
            Mat3.inverseTransform(t.scale, t.rotationDeg, t.x * width, -t.y * height)
        }, recipe.transform.opacity * recipe.fade)

        // 2. Clip effect stack, then 3. adjustment layers in stacking order.
        cur = appendEffects(steps, recipe.effects, cur, scale, time, ::reg)
        for (adj in recipe.adjustments) {
            if (!adj.grade.isIdentity) {
                val out = reg()
                steps += gradeStep(cur, out, adj.grade, Mat3.IDENTITY, 1f)
                cur = out
            }
            cur = appendEffects(steps, adj.effects, cur, scale, time, ::reg)
        }

        // 4. Text overlays.
        if (recipe.texts.isNotEmpty()) {
            val tex = overlayFor(recipe.texts)
            val out = reg()
            steps += Step(Kind.OVERLAY, intArrayOf(cur), out) { p, _ -> p.bindTexture("uOverlay", 1, tex) }
        }
        return steps
    }

    private fun gradeStep(input: Int, output: Int, grade: ColorGrade, inverse: FloatArray, opacity: Float): Step =
        Step(Kind.GRADE, intArrayOf(input), output) { p, inputs ->
            p.set2f("uSize", width.toFloat(), height.toFloat())
            p.setMat3("uInv", inverse)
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
            // The sampler must always point at a valid texture, even when the LUT is unused.
            p.bindTexture("uLut", 1, lut?.first ?: inputs[0])
            p.set1f("uLutSize", (lut?.second ?: 2).toFloat())
            p.set1f("uLutMix", if (lut != null) grade.lutIntensity else 0f)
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
        program.bindTexture("uTex", 0, inputTex[0])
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

    private fun overlayFor(texts: List<TextDraw>): Int {
        val o = overlay?.takeIf { it.width == width && it.height == height }
            ?: OverlayTexture(width, height).also { overlay?.release(); overlay = it }
        return o.update(texts, textEngine)
    }

    // endregion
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

    fun update(texts: List<TextDraw>, engine: TextEngine): Int {
        val key = texts.map { Triple(it.clip, it.transform, it.animation) }
        if (key != lastKey) {
            bitmap.eraseColor(Color.TRANSPARENT)
            texts.forEach { engine.draw(canvas, it, width, height) }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            lastKey = key
        }
        return textureId
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        bitmap.recycle()
    }
}
