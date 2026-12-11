package com.vvfx.feature.effects.gl

import android.opengl.GLES20
import androidx.media3.common.util.GlUtil

/**
 * Frame blending for retimed clips. A slowed (or sped up) clip's output time usually falls between
 * two source frames: A, the newest at or before it, and B, the one after. This keeps both, per
 * clip, as canvas-sized textures with the frame letterboxed the way the main clip's frames arrive,
 * and for Pixel motion also the motion field between them.
 *
 * Slow motion asks for many output frames between the same A and B, so a pair is decoded, drawn
 * and motion-estimated once and then reused; moving on by one source frame reuses B as the new A.
 * Only the final mix (or warp) runs every output frame, as a normal pass in the renderer's plan.
 *
 * Everything runs on the GL thread that owns the renderer.
 */
internal class FrameBlender(private val highPrecision: Boolean) {

    /** What the renderer needs to mix one output frame. [flow] is null for Frame mix. */
    /** [gapUs]: source time between the two frames (0 when they're the same frame). */
    class Pair(val texA: Int, val texB: Int, val weight: Float, val flow: RenderTarget?, val gapUs: Long = 0)

    private class Slot(val target: RenderTarget) {
        var us = -1L
        /** The first frame of the file, shown for times before it too. */
        var first = false
    }

    private class State(val uri: String, val width: Int, val height: Int, val fitHalfW: Float, val fitHalfH: Float, highPrecision: Boolean) {
        var a = Slot(RenderTarget.create(width, height, highPrecision))
        var b = Slot(RenderTarget.create(width, height, highPrecision))
        var lastUsed = 0L

        /** Motion field textures, made on first Pixel motion use. */
        var lumaFine: RenderTarget? = null
        var lumaCoarse: RenderTarget? = null
        var flowCoarse: RenderTarget? = null
        var flowFine: RenderTarget? = null
        var flowSmooth: RenderTarget? = null
        var flowA = -1L
        var flowB = -1L

        fun swap() {
            val t = a
            a = b
            b = t
        }

        fun matches(uri: String, width: Int, height: Int, fitHalfW: Float, fitHalfH: Float) =
            this.uri == uri && this.width == width && this.height == height && this.fitHalfW == fitHalfW && this.fitHalfH == fitHalfH

        fun release() {
            a.target.delete()
            b.target.delete()
            listOfNotNull(lumaFine, lumaCoarse, flowCoarse, flowFine, flowSmooth).forEach { it.delete() }
        }
    }

    private val states = HashMap<String, State>()
    private val programs = HashMap<String, FxProgram>()

    /**
     * The two frames around [sourceUs] for clip [key], drawn from [decoder], and how far between
     * them [sourceUs] is. Null if the decoder can't show a frame.
     */
    fun pair(
        key: String,
        decoder: VideoFrameDecoder,
        sourceUs: Long,
        motion: Boolean,
        width: Int,
        height: Int,
        fitHalfW: Float,
        fitHalfH: Float,
        frame: Long,
    ): Pair? {
        var st = states[key]
        if (st == null || !st.matches(decoder.uri, width, height, fitHalfW, fitHalfH)) {
            st?.release()
            st = State(decoder.uri, width, height, fitHalfW, fitHalfH, highPrecision)
            states[key] = st
        }
        st.lastUsed = frame

        val cached = st.a.us >= 0 && st.b.us > st.a.us && (sourceUs >= st.a.us || st.a.first) && sourceUs < st.b.us
        if (!cached) {
            if (!decoder.frameAtOrBefore(sourceUs)) return null
            when (decoder.shownUs) {
                st.a.us -> Unit
                st.b.us -> st.swap()
                else -> fit(decoder, st, st.a)
            }
            // Asked for a time before the file's first frame: that frame stands in, so later
            // frames in the same gap can reuse the pair instead of seeking back each time.
            st.a.first = decoder.shownUs > sourceUs + SLACK_US
            if (decoder.advance()) {
                if (decoder.shownUs != st.b.us) fit(decoder, st, st.b)
                st.b.first = false
            } else {
                st.b.us = -1 // End of the clip: hold the last frame.
            }
        }

        val a = st.a
        val b = st.b
        if (b.us <= a.us) return Pair(a.target.textureId, a.target.textureId, 0f, null)
        val weight = ((sourceUs - a.us).toFloat() / (b.us - a.us)).coerceIn(0f, 1f)
        val flow = if (motion && weight > 0f) motionField(st) else null
        return Pair(a.target.textureId, b.target.textureId, weight, flow, b.us - a.us)
    }

    /** Releases clips not drawn for more than [idleFrames] output frames. */
    fun evictIdle(frame: Long, idleFrames: Long) {
        val stale = states.filterValues { frame - it.lastUsed > idleFrames }.keys
        stale.forEach { states.remove(it)?.release() }
    }

    fun release() {
        states.values.forEach { it.release() }
        states.clear()
        programs.values.forEach { it.delete() }
        programs.clear()
    }

    /** Draws the decoder's current frame letterboxed into [slot]. */
    private fun fit(decoder: VideoFrameDecoder, st: State, slot: Slot) {
        val st4 = decoder.transform.copyOf()
        draw(FxShaders.FIT_OES, slot.target) { p ->
            p.bindExternalTexture("uTex", 0, decoder.textureId)
            p.setMat4("uSt", st4)
            p.set2f("uSize", st.width.toFloat(), st.height.toFloat())
            p.set2f("uFitHalf", st.fitHalfW, st.fitHalfH)
        }
        slot.us = decoder.shownUs
    }

    /**
     * Motion from A to B at 1/8 size, encoded as in [FxShaders.FRAME_WARP]: luma of both frames at
     * 1/8 and 1/16 size, a wide search at 1/16, a narrow refinement at 1/8, then a light smoothing.
     * Computed once per pair.
     */
    private fun motionField(st: State): RenderTarget {
        val fineW = (st.width + 7) / 8
        val fineH = (st.height + 7) / 8
        val coarseW = (fineW + 1) / 2
        val coarseH = (fineH + 1) / 2
        val lumaFine = st.lumaFine ?: RenderTarget.create(fineW, fineH, false).also { st.lumaFine = it }
        val lumaCoarse = st.lumaCoarse ?: RenderTarget.create(coarseW, coarseH, false).also { st.lumaCoarse = it }
        val flowCoarse = st.flowCoarse ?: RenderTarget.create(coarseW, coarseH, false).also { st.flowCoarse = it }
        val flowFine = st.flowFine ?: RenderTarget.create(fineW, fineH, false).also { st.flowFine = it }
        val flowSmooth = st.flowSmooth ?: RenderTarget.create(fineW, fineH, false).also { st.flowSmooth = it }
        if (st.flowA == st.a.us && st.flowB == st.b.us) return flowSmooth

        val texA = st.a.target.textureId
        val texB = st.b.target.textureId
        draw(FxShaders.LUMA_DOWN, lumaFine) { p ->
            p.bindTexture("uTex", 0, texA)
            p.bindTexture("uTexB", 1, texB)
            p.set2f("uTexel", 1f / st.width, 1f / st.height)
        }
        // Each 1/16 pixel centre sits on the corner of four 1/8 pixels, so a linear copy averages them.
        draw(FxShaders.COPY, lumaCoarse) { p -> p.bindTexture("uTex", 0, lumaFine.textureId) }
        draw(FxShaders.FLOW_COARSE, flowCoarse) { p ->
            p.bindTexture("uTex", 0, lumaCoarse.textureId)
            p.bindTexture("uInit", 1, lumaCoarse.textureId)
            p.set2f("uTexel", 1f / coarseW, 1f / coarseH)
            p.set1f("uUseInit", 0f)
            p.set1f("uLevelScale", 2f)
        }
        draw(FxShaders.FLOW_FINE, flowFine) { p ->
            p.bindTexture("uTex", 0, lumaFine.textureId)
            p.bindTexture("uInit", 1, flowCoarse.textureId)
            p.set2f("uTexel", 1f / fineW, 1f / fineH)
            p.set1f("uUseInit", 1f)
            p.set1f("uLevelScale", 1f)
        }
        draw(FxShaders.FLOW_SMOOTH, flowSmooth) { p ->
            p.bindTexture("uTex", 0, flowFine.textureId)
            p.set2f("uTexel", 1f / fineW, 1f / fineH)
        }
        st.flowA = st.a.us
        st.flowB = st.b.us
        return flowSmooth
    }

    private companion object {
        const val SLACK_US = 1_000L
    }

    private fun draw(source: String, target: RenderTarget, setup: (FxProgram) -> Unit) {
        val program = programs.getOrPut(source) { FxProgram(FxShaders.VERTEX, source) }
        GlUtil.focusFramebufferUsingCurrentContext(target.fboId, target.width, target.height)
        program.use()
        setup(program)
        program.drawQuad()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }
}
