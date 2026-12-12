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
import com.vvfx.core.model.FrameBlend
import com.vvfx.core.model.FrameRecipe
import com.vvfx.core.model.Looks
import com.vvfx.core.model.MaskDraw
import com.vvfx.core.model.MotionFx
import com.vvfx.core.model.OverlayDraw
import com.vvfx.core.model.ShapeDraw
import com.vvfx.core.model.TextDraw
import com.vvfx.core.model.TransformValues
import com.vvfx.core.model.WarpBake
import com.vvfx.feature.effects.FrameRecipeProvider
import com.vvfx.feature.effects.ScopeFrame
import com.vvfx.feature.effects.ScopeTap
import com.vvfx.feature.effects.lut.LutStore
import com.vvfx.feature.effects.shape.ShapeRaster
import com.vvfx.feature.effects.text.TextEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.pow

/**
 * Media3 shader program that renders a [FrameRecipe]: clip transform, primary grade + LUT, the
 * clip's effect stack, overlay videos (each placed, graded, run through its own effects and blended),
 * adjustment-layer effects and text, as a sequence of GPU passes.
 *
 * Overlay frames come from [VideoFrameDecoder]s owned here, one per overlay clip, decoded to the
 * exact source time of each output frame. Decoders that go unused for a while are released.
 * Retimed clips with frame blending (the main clip included) are decoded here too: [FrameBlender]
 * keeps the two source frames around the output time and the plan mixes or warps them.
 *
 * A compound clip's composition is drawn by the same plan, nested: its passes come first and
 * leave a transparent canvas-sized layer that the parent places and blends like an overlay (or
 * uses as its main picture). Every clip inside is decoded here, keyed by its path of compound
 * clip ids so two instances of one composition never share a decoder.
 *
 * Intermediate results live in a small pool of frame-sized textures that are recycled as soon as
 * no later pass reads them, so a long effect stack needs at most three or four extra textures.
 */
@UnstableApi
internal class FxRenderer(
    context: Context,
    private val provider: FrameRecipeProvider,
    useHdr: Boolean,
    /** Copy finished frames to [ScopeTap] while it has a listener (the preview only). */
    private val scopes: Boolean = false,
) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity= */ 1) {

    private enum class Kind(val source: String) {
        COPY(FxShaders.COPY), GRADE(FxShaders.GRADE), BLUR(FxShaders.BLUR), SHARPEN(FxShaders.SHARPEN),
        VIGNETTE(FxShaders.VIGNETTE), GRAIN(FxShaders.GRAIN), CHROMATIC(FxShaders.CHROMATIC),
        PIXELATE(FxShaders.PIXELATE), GLITCH(FxShaders.GLITCH), MIRROR(FxShaders.MIRROR),
        INVERT(FxShaders.INVERT), MONO(FxShaders.MONO), BRIGHT(FxShaders.BRIGHT_PASS),
        GLOW_COMBINE(FxShaders.GLOW_COMBINE), OVERLAY(FxShaders.OVERLAY),
        PLACE_OES(FxShaders.PLACE_OES), BLEND(FxShaders.BLEND), FLATTEN(FxShaders.FLATTEN),
        FRAME_MIX(FxShaders.FRAME_MIX), FRAME_WARP(FxShaders.FRAME_WARP),
        WARP(FxShaders.WARP), LENS_BLUR(FxShaders.LENS_BLUR), GLOW_PREP(FxShaders.GLOW_PREP),
        FILM_GLOW_COMBINE(FxShaders.FILM_GLOW_COMBINE), DETAIL_SHARPEN(FxShaders.DETAIL_SHARPEN),
        UNSHARP(FxShaders.UNSHARP), BRIGHTNESS_CONTRAST(FxShaders.BRIGHTNESS_CONTRAST), EXPOSURE(FxShaders.EXPOSURE),
        LOOK(FxShaders.LOOK), DIFFUSE_PREP(FxShaders.DIFFUSE_PREP), DIFFUSE_COMBINE(FxShaders.DIFFUSE_COMBINE),
        HAZE(FxShaders.HAZE), EDGE_SOFT(FxShaders.EDGE_SOFT),
        FISHEYE(FxShaders.FISHEYE), SQUEEZE(FxShaders.SQUEEZE), BULGE(FxShaders.BULGE), TWIRL(FxShaders.TWIRL),
        WAVES(FxShaders.WAVES), RIPPLE(FxShaders.RIPPLE), CIRCLE_WIPE(FxShaders.CIRCLE_WIPE),
        LINEAR_WIPE(FxShaders.LINEAR_WIPE), SCRATCHES(FxShaders.SCRATCHES), SLICE_SHIFT(FxShaders.SLICE_SHIFT),
        MASK(FxShaders.MASK), MASK_MIX(FxShaders.MASK_MIX),
    }

    /**
     * One pass: reads [inputs], writes register [output]. Register 0 is the incoming frame, positive
     * registers are earlier passes' results and negative ones are textures held elsewhere
     * ([externals]), such as blended source frames. Overlay placement reads none. A step with a
     * [fixed] target draws into it instead of a pooled one (a mask kept between frames).
     */
    private class Step(
        val kind: Kind,
        val inputs: IntArray,
        val output: Int,
        val fixed: RenderTarget? = null,
        val setup: (FxProgram, IntArray) -> Unit,
    )

    /** A layer's masks drawn over its frame, kept while they stay the same. */
    private class MaskEntry(val target: RenderTarget) {
        var key: Any? = null
        var lastUsed = 0L
    }

    private val appContext = context.applicationContext
    private val lutStore = LutStore.get(context)
    private val textEngine = TextEngine()
    private val programs = HashMap<Kind, FxProgram>()
    private val targets = RenderTargetPool(useHdr)
    private val lutTextures = HashMap<String, Pair<Int, Int>>() // ref -> (texId, size)
    /** v_Looks tables uploaded as textures, by bake key, least recently used first. */
    private val lookTextures = LinkedHashMap<String, Int>(16, 0.75f, true)
    /** Text layers, per composition instance ("" is the top level). */
    private val textTextures = HashMap<String, OverlayTexture>()
    private val textLastUsed = HashMap<String, Long>()
    /** Shape layers drawn to textures, by clip; redrawn only when their contents change. */
    private val shapeTextures = HashMap<String, ShapeTexture>()
    private val shapeRaster = ShapeRaster()
    private val decoders = HashMap<String, VideoFrameDecoder>() // clip id -> decoder
    private val blender = FrameBlender(useHdr)
    /** Texture ids for this frame's negative registers: register -1 is index 0. */
    private val externals = ArrayList<Int>()
    private val failedSources = HashSet<String>()
    private var frameCounter = 0L
    private var dummyTexture = 0
    private var width = 0
    private var height = 0
    private var firstFrameUs = Long.MIN_VALUE
    private val savedFbo = IntArray(1)
    /** Small target the finished frame is copied into for the scopes. */
    private var scopeTarget: RenderTarget? = null
    /** Masks per layer (by clip path), redrawn only when they change. */
    private val maskCache = HashMap<String, MaskEntry>()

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
            val steps = plan(recipe)
            val scopeListener = if (scopes) ScopeTap.listener else null
            if (scopeListener != null && steps.isNotEmpty()) {
                // One more pass so the finished frame sits in a texture the scopes can copy.
                steps += Step(Kind.COPY, intArrayOf(steps.last().output), steps.maxOf { it.output } + 1) { _, _ -> }
            }
            execute(steps, inputTexId, scopeListener)
            evictIdleDecoders()
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GlUtil.checkGlError()
        } catch (e: Exception) {
            // A frame that failed may have left a mask half drawn.
            maskCache.values.forEach { it.key = null }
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
            lookTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
            lookTextures.clear()
            textTextures.values.forEach { it.release() }
            textTextures.clear()
            textLastUsed.clear()
            shapeTextures.values.forEach { it.release() }
            shapeTextures.clear()
            decoders.values.forEach { it.release() }
            decoders.clear()
            blender.release()
            scopeTarget?.delete()
            scopeTarget = null
            maskCache.values.forEach { it.target.delete() }
            maskCache.clear()
            if (dummyTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(dummyTexture), 0)
            dummyTexture = 0
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e)
        }
    }

    // region Planning --------------------------------------------------------------------------------

    private fun plan(recipe: FrameRecipe): MutableList<Step> {
        val steps = mutableListOf<Step>()
        externals.clear()
        var next = 1
        compose(steps, recipe) { next++ }
        return steps
    }

    /**
     * Appends the passes that draw [recipe] and returns the register holding the result. At the
     * top level the last pass appended is the final one, drawn to the output. A nested recipe (a
     * composition shown by a compound clip) starts transparent and is never flattened, so its
     * parent can place, grade and blend it like a layer.
     */
    private fun compose(steps: MutableList<Step>, recipe: FrameRecipe, reg: () -> Int): Int {
        val scale = min(width, height) / 1080f
        val time = recipe.timelineUs / 1_000_000f
        val nested = recipe.nested

        // 1. Transform, fade and primary grade, on the clip's own frame (always runs at the top
        // level; identity values make it a copy). 2. The clip's effects, then onto black.
        val (contentHalfW, contentHalfH) = fitHalf(recipe.sourceWidth, recipe.sourceHeight)
        val mainInverse = inverseRows(recipe.transform, recipe.motionSamples)
        val mainOpacity = recipe.transform.opacity * recipe.fade
        // The incoming frame is the main clip's, unless the main picture is made here: a
        // composition's frame, or a clip decoded here (retimed with frame blending, or inside a
        // composition).
        val mainInput: Int? = when {
            recipe.mainComp != null -> compose(steps, recipe.mainComp!!, reg)
            recipe.mainBlend != null -> recipe.mainBlend!!.let {
                blendedFrame(steps, it.clipId, it.uri, it.sourceUs, it.mode, recipe.sourceWidth, recipe.sourceHeight, reg, it.shutter, it.stepUs)
            } ?: if (nested) null else 0
            nested -> null
            else -> 0
        }
        var cur: Int
        if (mainInput == null) {
            // Nothing on a composition's main layer here: start from transparent.
            cur = external(fallbackTexture())
        } else {
            val mask = masks(steps, "m:" + recipe.instanceKey + recipe.clipId, recipe.masks, contentHalfW / scale * 2f, contentHalfH / scale * 2f, reg)
            cur = reg()
            val flattenNow = !nested && recipe.effects.isEmpty()
            steps += gradeStep(mainInput, cur, recipe.grade, mainInverse, mainOpacity, contentHalfW, contentHalfH, recipe.transform.scale, flattenNow, mask)
            if (recipe.effects.isNotEmpty()) {
                cur = appendEffects(steps, recipe.effects, cur, scale, time, reg)
                if (!nested) {
                    val flat = reg()
                    steps += Step(Kind.FLATTEN, intArrayOf(cur), flat) { _, _ -> }
                    cur = flat
                }
            }
        }

        // 3. Overlay videos and compound clips, bottom first: placed and graded on a transparent
        // layer, then that layer's own effects, then blended onto what is below.
        for (o in recipe.overlays) {
            val (fitHalfW, fitHalfH) = fitHalf(o.width, o.height)
            val t = o.transform
            val inverse = inverseRows(t, o.motionSamples)
            val made = when {
                o.shape != null -> external(shapeTexture(o.clipId, o.shape!!))
                o.comp != null -> compose(steps, o.comp!!, reg)
                o.frameBlend != FrameBlend.OFF -> blendedFrame(steps, o.clipId, o.uri, o.sourceUs, o.frameBlend, o.width, o.height, reg)
                else -> null
            }
            val mask = masks(steps, "o:" + o.clipId, o.masks, fitHalfW / scale * 2f, fitHalfH / scale * 2f, reg)
            val layer = if (made != null) {
                // Made here, canvas-sized like a main-clip frame, so the grade pass places it,
                // on a transparent layer.
                reg().also { steps += gradeStep(made, it, o.grade, inverse, 1f, fitHalfW, fitHalfH, t.scale, flatten = false, mask = mask) }
            } else {
                if (o.comp != null) continue
                val decoder = overlayFrame(o) ?: continue
                val texId = decoder.textureId
                val st = decoder.transform.copyOf()
                reg().also { out ->
                    steps += Step(Kind.PLACE_OES, if (mask != null) intArrayOf(mask) else IntArray(0), out) { p, inputs ->
                        p.bindExternalTexture("uTex", 0, texId)
                        p.setMat4("uSt", st)
                        p.set2f("uFitHalf", fitHalfW, fitHalfH)
                        p.set1f("uScale", t.scale)
                        setGrade(p, o.grade, inverse, 1f, fallbackTexture())
                        setMask(p, inputs.getOrNull(0))
                    }
                }
            }
            val layerOut = appendEffects(steps, o.effects, layer, scale, time, reg)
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

        // 4. Adjustment layers in stacking order (inside a composition they act on it alone).
        recipe.adjustments.forEachIndexed { i, adj ->
            val before = cur
            val mask = masks(steps, "a:" + recipe.instanceKey + i, adj.masks, width / scale, height / scale, reg)
            if (!adj.grade.isIdentity) {
                val out = reg()
                steps += gradeStep(cur, out, adj.grade, IDENTITY_ROWS, 1f, width / 2f, height / 2f, 1f, flatten = !nested)
                cur = out
            }
            cur = appendEffects(steps, adj.effects, cur, scale, time, reg)
            if (mask != null && cur != before) {
                // Masked: the frame before the layer outside its masks.
                val out = reg()
                steps += Step(Kind.MASK_MIX, intArrayOf(before, cur, mask), out) { p, inputs ->
                    p.bindTexture("uAfter", 1, inputs[1])
                    p.bindTexture("uMask", 2, inputs[2])
                }
                cur = out
            }
        }

        // 5. Text.
        if (recipe.texts.isNotEmpty()) {
            val tex = overlayFor(recipe.instanceKey, recipe.texts)
            val out = reg()
            steps += Step(Kind.OVERLAY, intArrayOf(cur), out) { p, _ -> p.bindTexture("uOverlay", 1, tex) }
            cur = out
        }
        // The top level must end with a pass of its own, drawn to the output.
        if (!nested && (steps.isEmpty() || steps.last().output != cur)) {
            val out = reg()
            steps += Step(Kind.COPY, intArrayOf(cur), out) { _, _ -> }
            cur = out
        }
        return cur
    }

    /**
     * Clip [clipId]'s picture at [sourceUs] blended from the source frames either side, letterboxed
     * in the canvas like a main-clip frame: a register for the plan, or null if the file can't be
     * decoded (the caller then falls back to the unblended frame).
     */
    private fun blendedFrame(
        steps: MutableList<Step>,
        clipId: String,
        uri: String,
        sourceUs: Long,
        mode: FrameBlend,
        srcW: Int,
        srcH: Int,
        reg: () -> Int,
        shutter: Float = 0f,
        stepUs: Long = 0,
    ): Int? {
        val decoder = decoderFor(clipId, uri) ?: return null
        val (fitHalfW, fitHalfH) = fitHalf(srcW, srcH)
        val pair = try {
            blender.pair(clipId, decoder, sourceUs, mode == FrameBlend.PIXEL_MOTION, width, height, fitHalfW, fitHalfH, frameCounter)
        } catch (e: Exception) {
            Log.w(TAG, "Frame blend decode failed for $uri", e)
            dropDecoder(clipId)
            null
        } ?: return null
        val a = external(pair.texA)
        // Without blending (a clip inside a composition), the frame at or before the time.
        if (pair.weight <= 0f || mode == FrameBlend.OFF) return a
        val b = external(pair.texB)
        val out = reg()
        val weight = pair.weight
        val flow = pair.flow
        // Motion blur span in "A to B" units: the shutter times how far the clip moves per output frame.
        val blur = if (pair.gapUs > 0) (shutter * stepUs.toFloat() / pair.gapUs).coerceIn(0f, 4f) else 0f
        steps += if (flow == null) {
            Step(Kind.FRAME_MIX, intArrayOf(a, b), out) { p, inputs ->
                p.bindTexture("uTexB", 1, inputs[1])
                p.set1f("uWeight", weight)
            }
        } else {
            Step(Kind.FRAME_WARP, intArrayOf(a, b, external(flow.textureId)), out) { p, inputs ->
                p.bindTexture("uTexB", 1, inputs[1])
                p.bindTexture("uFlow", 2, inputs[2])
                p.set1f("uWeight", weight)
                p.set2f("uFlowScale", 1f / flow.width, 1f / flow.height)
                p.set1f("uBlur", blur)
            }
        }
        return out
    }

    /** Registers [textureId] for this frame's plan and returns its (negative) register. */
    private fun external(textureId: Int): Int {
        externals += textureId
        return -externals.size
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
        mask: Int? = null,
    ): Step = Step(Kind.GRADE, if (mask != null) intArrayOf(input, mask) else intArrayOf(input), output) { p, inputs ->
        setGrade(p, grade, inverse, opacity, inputs[0])
        p.set2f("uContentHalf", contentHalfW, contentHalfH)
        p.set1f("uScale", clipScale.coerceAtLeast(0.01f))
        p.set1f("uFlatten", if (flatten) 1f else 0f)
        setMask(p, inputs.getOrNull(1))
    }

    /** Binds a layer's mask texture to `uMask` (unit 2), or a placeholder with the mask off. */
    private fun setMask(p: FxProgram, maskTex: Int?) {
        p.bindTexture("uMask", 2, maskTex ?: fallbackTexture())
        p.set1f("uMaskOn", if (maskTex != null) 1f else 0f)
    }

    /**
     * The register holding a layer's [draws] combined, drawn over its own frame (y up), or null
     * without masks. [refW] x [refH] is the layer's size in reference pixels (1080 on the canvas's
     * short side), the unit of feather and expansion. The result is kept for the layer under [key]
     * and redrawn only when the masks change.
     */
    private fun masks(steps: MutableList<Step>, key: String, draws: List<MaskDraw>, refW: Float, refH: Float, reg: () -> Int): Int? {
        if (draws.isEmpty()) return null
        val cacheKey = listOf(draws, refW, refH, width, height)
        var entry = maskCache[key]
        if (entry != null && (entry.target.width != width || entry.target.height != height)) {
            entry.target.delete()
            maskCache.remove(key)
            entry = null
        }
        if (entry == null) {
            entry = MaskEntry(RenderTarget.create(width, height, false))
            maskCache[key] = entry
        }
        entry.lastUsed = frameCounter
        if (entry.key == cacheKey) return external(entry.target.textureId)
        val start = com.vvfx.core.model.Masks.startValue(draws.first().mode)
        var acc = external(fallbackTexture())
        draws.forEachIndexed { i, d ->
            val segs = FloatArray(MASK_SEGMENTS * 4)
            val count = min(d.segmentCount, MASK_SEGMENTS)
            var l = Float.MAX_VALUE
            var b = Float.MAX_VALUE
            var r = -Float.MAX_VALUE
            var t = -Float.MAX_VALUE
            for (k in 0 until count) {
                for (e in 0..1) {
                    val x = d.segments[k * 4 + e * 2] * refW
                    // The model's y runs down; the mask is drawn with y up.
                    val y = (1f - d.segments[k * 4 + e * 2 + 1]) * refH
                    segs[k * 4 + e * 2] = x
                    segs[k * 4 + e * 2 + 1] = y
                    l = min(l, x); r = maxOf(r, x); b = min(b, y); t = maxOf(t, y)
                }
            }
            val grow = maxOf(d.feather, 1f) / 2f + maxOf(d.expansion, 0f) + 1f
            val first = i == 0
            val out = reg()
            steps += Step(Kind.MASK, intArrayOf(acc), out, fixed = if (i == draws.lastIndex) entry.target else null) { p, _ ->
                p.set4fv("uSeg", segs, count)
                p.set1f("uCount", count.toFloat())
                p.set2f("uRef", refW, refH)
                p.set4f("uBounds", l - grow, b - grow, r + grow, t + grow)
                p.set1f("uMode", d.mode.ordinal.toFloat())
                p.set1f("uInvert", if (d.inverted) 1f else 0f)
                p.set1f("uOpacity", d.opacity)
                p.set1f("uFeather", d.feather)
                p.set1f("uExpand", d.expansion)
                p.set1f("uFirst", if (first) 1f else 0f)
                p.set1f("uStart", start)
            }
            acc = out
        }
        entry.key = cacheKey
        return acc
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
                EffectType.V_SHAKE, EffectType.V_TWITCH, EffectType.V_BLUR_MO, EffectType.V_FLICKER -> {
                    val bake = node.warp ?: continue
                    if (bake.isIdentity) continue
                    val out = reg()
                    steps += Step(Kind.WARP, intArrayOf(cur), out) { p, _ -> setWarp(p, bake) }
                    cur = out
                }
                EffectType.V_LENS_BLUR -> {
                    val radius = node.param("radius") * LENS_PX_PER_IRIS * scale
                    if (radius < 0.5f || node.param("mix") >= 100f) continue
                    val out = reg()
                    steps += Step(Kind.LENS_BLUR, intArrayOf(cur), out) { p, _ ->
                        p.set2f("uTexel", 1f / width, 1f / height)
                        p.set1f("uRadius", radius)
                        val sides = node.param("sides").toInt()
                        p.set1f("uSides", if (sides == 0) 0f else sides + 2f)
                        p.set1f("uRot", Math.toRadians(node.param("rotation").toDouble()).toFloat())
                        p.set1f("uGamma", node.param("gamma").coerceIn(1f, 8f))
                        p.set1f("uBoost", node.param("boost") / 25f)
                        p.set1f("uThreshold", node.param("threshold") / 100f)
                        p.set1f("uMix", node.param("mix") / 100f)
                    }
                    cur = out
                }
                EffectType.V_FILM_GLOW -> {
                    val intensity = node.param("intensity")
                    if (intensity <= 0f) continue
                    val prep = reg()
                    steps += Step(Kind.GLOW_PREP, intArrayOf(cur), prep) { p, _ ->
                        p.set1f("uThreshold", node.param("threshold") / 100f)
                        p.set1f("uDesat", node.param("desaturation") / 100f)
                        p.set3f("uScale", floatArrayOf(node.param("redScale") / 100f, node.param("greenScale") / 100f, node.param("blueScale") / 100f))
                    }
                    val radius = node.param("radius").coerceAtLeast(1f) * scale
                    val tight = blur(steps, prep, radius, reg)
                    val wide = blur(steps, tight, radius * 3f, reg)
                    val out = reg()
                    val base = cur
                    steps += Step(Kind.FILM_GLOW_COMBINE, intArrayOf(base, tight, wide), out) { p, inputs ->
                        p.bindTexture("uGlow", 1, inputs[1])
                        p.bindTexture("uGlowWide", 2, inputs[2])
                        p.set1f("uIntensity", intensity / 2f)
                        p.set1f("uMode", node.param("mode"))
                    }
                    cur = out
                }
                EffectType.V_SHARPEN -> {
                    val amount = node.param("amount")
                    if (amount <= 0f) continue
                    val r = node.param("smallSize") * (node.param("width") / 20f) * scale
                    val b1 = blur(steps, cur, r * 0.75f, reg)
                    val b2 = blur(steps, cur, r * 2.5f, reg)
                    val b3 = blur(steps, cur, r * 7f, reg)
                    val out = reg()
                    steps += Step(Kind.DETAIL_SHARPEN, intArrayOf(cur, b1, b2, b3), out) { p, inputs ->
                        p.bindTexture("uB1", 1, inputs[1])
                        p.bindTexture("uB2", 2, inputs[2])
                        p.bindTexture("uB3", 3, inputs[3])
                        p.set4f("uBands", node.param("tiny"), node.param("small"), node.param("medium"), node.param("large"))
                        p.set1f("uAmount", amount)
                        p.set1f("uEdge", node.param("edgeThreshold") * 0.1f)
                        p.set1f("uLuma", node.param("luma"))
                        p.set1f("uChroma", node.param("chroma"))
                    }
                    cur = out
                }
                EffectType.UNSHARP -> {
                    val amount = node.param("amount")
                    if (amount <= 0f) continue
                    val blurred = blur(steps, cur, node.param("radius").coerceAtLeast(0.5f) * 2f * scale, reg)
                    val out = reg()
                    steps += Step(Kind.UNSHARP, intArrayOf(cur, blurred), out) { p, inputs ->
                        p.bindTexture("uBlur", 1, inputs[1])
                        p.set1f("uAmount", amount / 100f)
                        p.set1f("uThreshold", node.param("threshold") / 255f)
                    }
                    cur = out
                }
                EffectType.BRIGHTNESS_CONTRAST -> {
                    val b = node.param("brightness")
                    val c = node.param("contrast")
                    if (b == 0f && c == 0f) continue
                    val out = reg()
                    steps += Step(Kind.BRIGHTNESS_CONTRAST, intArrayOf(cur), out) { p, _ ->
                        p.set1f("uBrightness", b / 100f)
                        p.set1f("uContrast", if (c >= 0f) 1f + c / 50f else 1f + c / 100f)
                    }
                    cur = out
                }
                EffectType.EXPOSURE -> {
                    val ev = node.param("exposure")
                    val offset = node.param("offset")
                    val gamma = node.param("gamma").coerceAtLeast(0.01f)
                    if (ev == 0f && offset == 0f && gamma == 1f) continue
                    val out = reg()
                    steps += Step(Kind.EXPOSURE, intArrayOf(cur), out) { p, _ ->
                        p.set1f("uGain", Math.pow(2.0, ev.toDouble()).toFloat())
                        p.set1f("uOffset", offset)
                        p.set1f("uInvGamma", 1f / gamma)
                    }
                    cur = out
                }
                EffectType.V_LOOKS -> {
                    val mix = node.param("strength") / 100f
                    if (mix <= 0f) continue
                    // Baked here on the GL thread (cached), never on the UI thread while a slider moves.
                    val bake = Looks.bake(node) ?: continue
                    val tex = lookTexture(bake)
                    val out = reg()
                    steps += Step(Kind.LOOK, intArrayOf(cur), out) { p, _ ->
                        p.bindTexture("uLut", 1, tex)
                        p.set1f("uLutSize", bake.lut.size.toFloat())
                        p.set1f("uMix", mix.coerceIn(0f, 1f))
                    }
                    cur = out
                }
                EffectType.V_DIFFUSION -> {
                    val strength = node.param("strength") / 100f
                    val size = node.param("size") * scale
                    if (strength <= 0f || size < 0.5f) continue
                    val prep = reg()
                    steps += Step(Kind.DIFFUSE_PREP, intArrayOf(cur), prep) { p, _ ->
                        p.set1f("uHighlights", node.param("highlights") / 100f)
                        p.set1f("uThreshold", 0.35f + 0.55f * node.param("bias") / 100f)
                    }
                    // Two passes (a third, then the full size) so large sizes stay smooth.
                    val soft = blur(steps, blur(steps, prep, size / 3f, reg), size, reg)
                    val out = reg()
                    steps += Step(Kind.DIFFUSE_COMBINE, intArrayOf(cur, soft), out) { p, inputs ->
                        p.bindTexture("uGlow", 1, inputs[1])
                        p.set1f("uStrength", strength.coerceIn(0f, 1f))
                        p.set1f("uGain", 2f.pow(node.param("brightness")))
                        p.set3f("uTint", ColorMath.hsvToRgb(node.param("tintHue") / 360f, node.param("tint").coerceIn(0f, 1f), 1f))
                    }
                    cur = out
                }
                EffectType.V_HAZE -> {
                    val strength = node.param("strength") / 100f
                    if (strength <= 0f) continue
                    val size = node.param("size") * scale
                    val soft = if (size >= 0.5f) blur(steps, blur(steps, cur, size / 3f, reg), size, reg) else cur
                    val out = reg()
                    steps += Step(Kind.HAZE, intArrayOf(cur, soft), out) { p, inputs ->
                        p.bindTexture("uBlur", 1, inputs[1])
                        p.set1f("uStrength", strength.coerceIn(0f, 1f))
                        p.set1f("uVeil", node.param("veil") / 100f)
                        p.set1f("uGain", 2f.pow(node.param("brightness")))
                        p.set3f("uColor", ColorMath.hsvToRgb(node.param("hazeHue") / 360f, node.param("hazeColor").coerceIn(0f, 1f), 1f))
                    }
                    cur = out
                }
                EffectType.V_EDGE_SOFT -> {
                    val strength = node.param("strength") / 100f
                    val size = node.param("size") * scale
                    if (strength <= 0f || size < 0.5f) continue
                    val soft = blur(steps, cur, size, reg)
                    val out = reg()
                    steps += Step(Kind.EDGE_SOFT, intArrayOf(cur, soft), out) { p, inputs ->
                        p.bindTexture("uBlur", 1, inputs[1])
                        p.set1f("uStrength", strength.coerceIn(0f, 1f))
                        p.set1f("uRadius", node.param("radius"))
                        p.set1f("uFeather", node.param("feather").coerceIn(0f, 1f))
                    }
                    cur = out
                }
                EffectType.V_RETIME -> Unit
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
                        EffectType.V_FISHEYE -> Kind.FISHEYE
                        EffectType.V_SQUEEZE -> Kind.SQUEEZE
                        EffectType.V_BULGE -> Kind.BULGE
                        EffectType.V_TWIRL -> Kind.TWIRL
                        EffectType.V_WAVES -> Kind.WAVES
                        EffectType.V_RIPPLE -> Kind.RIPPLE
                        EffectType.V_CIRCLE_WIPE -> Kind.CIRCLE_WIPE
                        EffectType.V_LINEAR_WIPE -> Kind.LINEAR_WIPE
                        EffectType.V_SCRATCHES -> Kind.SCRATCHES
                        EffectType.V_SLICE_SHIFT -> Kind.SLICE_SHIFT
                        else -> null
                    } ?: continue
                    if (changesNothing(node)) continue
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

    private fun setWarp(p: FxProgram, bake: WarpBake) {
        val (rw, rh) = MotionFx.frameSize(width.toFloat() / height)
        p.set2f("uRef", rw, rh)
        val samples = bake.samples.coerceIn(1, WarpBake.MAX_SAMPLES)
        // Padded with a copy of the last sample: the shader blends each sample toward the next.
        val padded = bake.rows.copyOf((samples + 1) * 18)
        System.arraycopy(bake.rows, (samples - 1) * 18, padded, samples * 18, 18)
        p.set3fv("uRows", padded, (samples + 1) * 6)
        p.set1f("uSamples", samples.toFloat())
        p.set1f("uSplit", if (bake.rgbSplit) 1f else 0f)
        p.set1f("uWrap", bake.wrap.toFloat())
        p.set3f("uGain", bake.gain)
        p.set3f("uTint", bake.tint)
        p.set1f("uTintMix", bake.tintMix)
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
            EffectType.V_FISHEYE -> {
                val amount = node.param("amount") / 100f
                setCenter(p, node)
                p.set1f("uK", amount * if (amount > 0f) 0.85f else 0.5f)
                p.set1f("uZoom", (node.param("zoom") / 100f).coerceAtLeast(0.05f))
                p.set1f("uFringe", node.param("fringe") / 100f * 0.03f)
                p.set1f("uWrap", node.param("wrap"))
            }
            EffectType.V_SQUEEZE -> {
                setCenter(p, node)
                p.set1f("uPow", 2f.pow(-node.param("amount") / 100f * 1.6f))
                p.set1f("uAxis", node.param("axis"))
            }
            EffectType.V_BULGE -> {
                val amount = node.param("amount") / 100f
                setCenter(p, node)
                p.set1f("uRadius", node.param("radius") * scale)
                p.set1f("uK", amount * if (amount > 0f) 0.9f else 1f)
                p.set1f("uWrap", node.param("wrap"))
            }
            EffectType.V_TWIRL -> {
                setCenter(p, node)
                p.set1f("uRadius", node.param("radius") * scale)
                p.set1f("uAngle", Math.toRadians(node.param("angle").toDouble()).toFloat())
                p.set1f("uWrap", node.param("wrap"))
            }
            EffectType.V_WAVES -> {
                // Direction like After Effects: 0° up, 90° right, clockwise.
                val d = Math.toRadians(node.param("direction").toDouble())
                p.set2f("uDir", kotlin.math.sin(d).toFloat(), kotlin.math.cos(d).toFloat())
                p.set1f("uHeight", node.param("height") * scale)
                p.set1f("uWidth", node.param("width") * scale)
                p.set1f("uPhase", node.param("speed") * time + node.param("phase") / 360f)
                p.set1f("uType", node.param("waveType"))
                p.set1f("uWrap", node.param("wrap"))
            }
            EffectType.V_RIPPLE -> {
                setCenter(p, node)
                p.set1f("uHeight", node.param("height") * scale)
                p.set1f("uWidth", node.param("width") * scale)
                p.set1f("uRadius", node.param("radius") * scale)
                p.set1f("uPhase", node.param("speed") * time + node.param("phase") / 360f)
                p.set1f("uWrap", node.param("wrap"))
            }
            EffectType.V_CIRCLE_WIPE -> {
                val cx = node.param("centerX") * width
                val cy = (1f - node.param("centerY")) * height
                val far = maxOf(
                    kotlin.math.hypot(cx, cy),
                    kotlin.math.hypot(width - cx, cy),
                    kotlin.math.hypot(cx, height - cy),
                    kotlin.math.hypot(width - cx, height - cy),
                )
                val feather = (node.param("feather") * scale).coerceAtLeast(1f)
                setCenter(p, node)
                p.set1f("uRadius", wipeEdge(node.param("completion"), 0f, far, feather))
                p.set1f("uFeather", feather)
                p.set1f("uInvert", node.param("invert"))
            }
            EffectType.V_LINEAR_WIPE -> {
                val a = Math.toRadians(node.param("angle").toDouble())
                val dx = kotlin.math.sin(a).toFloat()
                val dy = kotlin.math.cos(a).toFloat()
                val half = 0.5f * (kotlin.math.abs(dx) * width + kotlin.math.abs(dy) * height)
                val feather = (node.param("feather") * scale).coerceAtLeast(1f)
                p.set2f("uDir", dx, dy)
                p.set1f("uEdge", wipeEdge(node.param("completion"), -half, half, feather))
                p.set1f("uFeather", feather)
            }
            EffectType.V_SCRATCHES -> {
                p.set1f("uScale", scale)
                p.set1f("uCount", node.param("count"))
                p.set1f("uThickness", node.param("thickness"))
                p.set1f("uOpacity", node.param("opacity") / 100f)
                p.set1f("uTone", node.param("tone"))
                p.set1f("uStep", kotlin.math.floor(time * node.param("rate")))
                p.set1f("uWobble", node.param("wobble"))
                p.set1f("uDust", node.param("dust") / 100f)
                p.set1f("uSeed", node.param("seed"))
            }
            EffectType.V_SLICE_SHIFT -> {
                p.set1f("uAmount", node.param("amount") * scale)
                p.set1f("uSlices", node.param("slices"))
                p.set1f("uVar", node.param("variation") / 100f * 0.9f)
                p.set1f("uT", time * node.param("rate"))
                p.set1f("uJumpy", node.param("motion"))
                p.set1f("uAxis", node.param("axis"))
                p.set1f("uSplit", node.param("rgbSplit") * scale)
                p.set1f("uSeed", node.param("seed"))
                p.set1f("uWrap", node.param("wrap"))
            }
            else -> Unit
        }
    }

    /** `uCenter` from an effect's Center X / Y (y down) as a 0..1 point with y up. */
    private fun setCenter(p: FxProgram, node: Effect) = p.set2f("uCenter", node.param("centerX"), 1f - node.param("centerY"))

    /**
     * Where a wipe's edge is at [completion] percent, moving from [from] to [to] pixels: just
     * outside the picture at 0 and 100 so a feathered edge is fully off it.
     */
    private fun wipeEdge(completion: Float, from: Float, to: Float, feather: Float): Float {
        val t = (completion / 100f).coerceIn(0f, 1f)
        val start = from - feather / 2f - 1f
        val end = to + feather / 2f + 1f
        return start + (end - start) * t
    }

    /** True for a single-pass effect whose settings leave the picture as it is, so its pass is skipped. */
    private fun changesNothing(node: Effect): Boolean = when (node.type) {
        EffectType.V_FISHEYE -> node.param("amount") == 0f && node.param("zoom") == 100f && node.param("fringe") <= 0f
        EffectType.V_SQUEEZE -> node.param("amount") == 0f
        EffectType.V_BULGE -> node.param("amount") == 0f || node.param("radius") <= 0f
        EffectType.V_TWIRL -> node.param("angle") == 0f || node.param("radius") <= 0f
        EffectType.V_WAVES, EffectType.V_RIPPLE -> node.param("height") <= 0f
        EffectType.V_CIRCLE_WIPE -> node.param("completion") <= 0f && node.param("invert") < 0.5f
        EffectType.V_LINEAR_WIPE -> node.param("completion") <= 0f
        EffectType.V_SCRATCHES -> node.param("opacity") <= 0f || (node.param("count") < 1f && node.param("dust") <= 0f)
        EffectType.V_SLICE_SHIFT -> node.param("amount") <= 0f && node.param("rgbSplit") <= 0f
        else -> false
    }

    // endregion

    // region Execution -------------------------------------------------------------------------------

    /** Runs [steps]; with a [scopeListener], the input of the final pass (the finished frame) is copied to it first. */
    private fun execute(steps: List<Step>, inputTexId: Int, scopeListener: ((ScopeFrame) -> Unit)? = null) {
        if (steps.isEmpty()) {
            scopeListener?.let { copyForScopes(inputTexId, it) }
            runStep(Step(Kind.COPY, intArrayOf(0), 1) { _, _ -> }, intArrayOf(inputTexId), finalPass = true)
            return
        }
        // Last read of each register, so its texture can be recycled right after.
        val lastUse = HashMap<Int, Int>()
        steps.forEachIndexed { i, s -> s.inputs.forEach { lastUse[it] = i } }
        val registers = HashMap<Int, RenderTarget>()
        // Targets kept between frames: read like any register, never returned to the pool.
        val fixed = HashSet<Int>()
        steps.forEachIndexed { i, step ->
            val isFinal = i == steps.lastIndex
            val inputTex = IntArray(step.inputs.size) { k ->
                val r = step.inputs[k]
                when {
                    r == 0 -> inputTexId
                    r < 0 -> externals[-r - 1]
                    else -> registers.getValue(r).textureId
                }
            }
            if (isFinal) {
                scopeListener?.let { copyForScopes(inputTex[0], it) }
                runStep(step, inputTex, finalPass = true)
            } else if (step.fixed != null) {
                GlUtil.focusFramebufferUsingCurrentContext(step.fixed.fboId, step.fixed.width, step.fixed.height)
                runStep(step, inputTex, finalPass = false)
                registers[step.output] = step.fixed
                fixed += step.output
            } else {
                val target = targets.acquire()
                GlUtil.focusFramebufferUsingCurrentContext(target.fboId, width, height)
                runStep(step, inputTex, finalPass = false)
                registers[step.output] = target
            }
            step.inputs.forEach { r ->
                if (r > 0 && lastUse[r] == i) registers.remove(r)?.let { if (r !in fixed) targets.recycle(it) }
            }
        }
        registers.forEach { (r, t) -> if (r !in fixed) targets.recycle(t) }
    }

    /** Draws [texId] into a small target, reads it back (top row first) and hands it to [listener]. */
    private fun copyForScopes(texId: Int, listener: (ScopeFrame) -> Unit) {
        val long = ScopeTap.MAX_SIDE
        val (sw, sh) = if (width >= height) {
            long to (long * height / width.coerceAtLeast(1)).coerceAtLeast(1)
        } else {
            (long * width / height.coerceAtLeast(1)).coerceAtLeast(1) to long
        }
        val target = scopeTarget?.takeIf { it.width == sw && it.height == sh } ?: run {
            scopeTarget?.delete()
            RenderTarget.create(sw, sh, false).also { scopeTarget = it }
        }
        GlUtil.focusFramebufferUsingCurrentContext(target.fboId, sw, sh)
        runStep(Step(Kind.COPY, intArrayOf(0), 0) { _, _ -> }, intArrayOf(texId), finalPass = false)
        val buf = ByteBuffer.allocateDirect(sw * sh * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, sw, sh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        // GL rows run bottom first.
        val out = ByteArray(sw * sh * 4)
        val row = sw * 4
        for (y in 0 until sh) {
            buf.position((sh - 1 - y) * row)
            buf.get(out, y * row, row)
        }
        listener(ScopeFrame(sw, sh, out))
    }

    private fun runStep(step: Step, inputTex: IntArray, finalPass: Boolean) {
        if (finalPass) GlUtil.focusFramebufferUsingCurrentContext(savedFbo[0], width, height)
        val program = programs.getOrPut(step.kind) { FxProgram(FxShaders.VERTEX, step.kind.source) }
        program.use()
        // Overlay placement's uTex is the decoder's external texture, bound by the step.
        if (inputTex.isNotEmpty() && step.kind != Kind.PLACE_OES) program.bindTexture("uTex", 0, inputTex[0])
        step.setup(program, inputTex)
        program.drawQuad()
    }

    // endregion

    // region Resources -----------------------------------------------------------------------------

    /** The texture of a v_Looks table, uploaded on first use; a few recent ones are kept. */
    private fun lookTexture(bake: com.vvfx.core.model.Looks.Bake): Int {
        lookTextures[bake.key]?.let { return it }
        while (lookTextures.size >= MAX_LOOK_TEXTURES) {
            val eldest = lookTextures.entries.first()
            GLES20.glDeleteTextures(1, intArrayOf(eldest.value), 0)
            lookTextures.remove(eldest.key)
        }
        val lut = bake.lut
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
        lookTextures[bake.key] = tex[0]
        return tex[0]
    }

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
        val decoder = decoderFor(o.clipId, o.uri) ?: return null
        val ok = try {
            decoder.frameAt(o.sourceUs)
        } catch (e: Exception) {
            Log.w(TAG, "Overlay decode failed for ${o.uri}", e)
            dropDecoder(o.clipId)
            false
        }
        return decoder.takeIf { ok }
    }

    private fun dropDecoder(key: String) {
        decoders.remove(key)?.release()
    }

    /** The open decoder for clip [key], opening one if needed; null if [uri] can't be decoded now. */
    private fun decoderFor(key: String, uri: String): VideoFrameDecoder? {
        var decoder = decoders[key]
        if (decoder != null && decoder.uri != uri) {
            decoder.release()
            decoders.remove(key)
            decoder = null
        }
        if (decoder == null) {
            if (key + uri in failedSources) return null
            if (decoders.size >= MAX_DECODERS) {
                val idle = decoders.entries.filter { it.value.lastUsed < frameCounter }.minByOrNull { it.value.lastUsed } ?: return null
                idle.value.release()
                decoders.remove(idle.key)
            }
            decoder = try {
                VideoFrameDecoder(appContext, uri)
            } catch (e: Exception) {
                Log.w(TAG, "Can't open video $uri", e)
                failedSources += key + uri
                return null
            }
            decoders[key] = decoder
        }
        decoder.lastUsed = frameCounter
        return decoder
    }

    private fun evictIdleDecoders() {
        blender.evictIdle(frameCounter, IDLE_FRAMES)
        if (maskCache.isNotEmpty()) {
            maskCache.filter { frameCounter - it.value.lastUsed > IDLE_FRAMES }.keys.forEach { k -> maskCache.remove(k)?.target?.delete() }
        }
        if (shapeTextures.isNotEmpty()) {
            shapeTextures.filter { frameCounter - it.value.lastUsed > IDLE_FRAMES }.keys.forEach { k -> shapeTextures.remove(k)?.release() }
        }
        if (textTextures.size > 1) {
            textLastUsed.filter { (k, used) -> k.isNotEmpty() && frameCounter - used > IDLE_FRAMES }.keys.forEach { k ->
                textTextures.remove(k)?.release()
                textLastUsed.remove(k)
            }
        }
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

    private fun shapeTexture(clipId: String, shape: ShapeDraw): Int {
        val t = shapeTextures[clipId]?.takeIf { it.width == width && it.height == height }
            ?: ShapeTexture(width, height).also { shapeTextures.put(clipId, it)?.release() }
        t.lastUsed = frameCounter
        return t.update(shape, shapeRaster)
    }

    private fun overlayFor(instanceKey: String, texts: List<TextDraw>): Int {
        val o = textTextures[instanceKey]?.takeIf { it.width == width && it.height == height }
            ?: OverlayTexture(width, height).also { textTextures.put(instanceKey, it)?.release() }
        textLastUsed[instanceKey] = frameCounter
        return o.update(texts, textEngine)
    }

    // endregion

    private companion object {
        /** v_LensBlur radius in reference pixels per unit of iris scale. */
        const val LENS_PX_PER_IRIS = 2f
        const val TAG = "FxRenderer"
        /** Matches the `uRows[32]` array size in the shaders. */
        const val MAX_MOTION_SAMPLES = 16
        /** Matches the `uSeg[96]` array size in the mask shader. */
        const val MASK_SEGMENTS = com.vvfx.core.model.Masks.MAX_SEGMENTS

        /** Looks tables kept on the GPU; far more than one frame uses, so none is freed mid-frame. */
        const val MAX_LOOK_TEXTURES = 12
        val IDENTITY_ROWS = InverseRows(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f), 1)
        /** Decoders open at once (overlays, retimed clips, clips inside compositions); hardware decoders are limited. */
        const val MAX_DECODERS = 6
        /** Release a decoder after this many output frames without its overlay on screen. */
        const val IDLE_FRAMES = 90L
    }
}

/**
 * Frame-sized texture holding rasterised text. Re-rendered only when the visible text state
 * changes, so static titles cost one upload.
 */
/** A shape layer drawn into a texture, the right way up for GL (row 0 at the bottom). */
internal class ShapeTexture(val width: Int, val height: Int) {
    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val textureId: Int
    private var last: ShapeDraw? = null
    var lastUsed = 0L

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

    fun update(shape: ShapeDraw, raster: ShapeRaster): Int {
        if (shape != last) {
            bitmap.eraseColor(Color.TRANSPARENT)
            canvas.save()
            canvas.scale(1f, -1f, width / 2f, height / 2f)
            raster.draw(canvas, shape, width, height)
            canvas.restore()
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            last = shape
        }
        return textureId
    }

    fun release() {
        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        bitmap.recycle()
    }
}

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
        val key = texts.map { listOf(it.clip, it.transform, it.animation, it.motionSamples, it.animatorUs) }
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
