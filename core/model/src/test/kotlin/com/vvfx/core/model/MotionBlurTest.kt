package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionBlurTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun project(moving: Boolean, blur: Boolean): Pair<Project, String> {
        val p0 = Project.create("T", Canvas.PORTRAIT_9_16, 0)
        val info = MediaInfo("content://a", "a", 4_000_000, 1080, 1920, hasVideo = true, hasAudio = false)
        var p = TimelineEditor.insertMedia(p0, listOf(info), null, ids).first
        val id = p.mainLayer.clips.single().id
        if (moving) {
            p = TimelineEditor.updateClip(p, id) { c ->
                val clip = c as MediaClip
                val x = AnimatableProperty(0f, listOf(Keyframe(0, 0f, Easing.LINEAR), Keyframe(1_000_000, 1f, Easing.LINEAR)))
                clip.copy(transform = clip.transform.copy(positionX = x))
            }
        }
        p = TimelineEditor.updateLayer(p, p.mainLayer.id) { it.copy(motionBlur = blur) }
        return p to id
    }

    @Test fun sampleTimesSpanTheShutterCentredOnTheFrame() {
        val times = MotionBlur.sampleTimes(MotionBlurSettings(shutterAngle = 180f, shutterPhase = -90f, samples = 4), 25, 1_000_000)
        // 180 degrees at 25 fps = 20 ms, starting 10 ms before the frame.
        assertEquals(listOf(992_500L, 997_500L, 1_002_500L, 1_007_500L), times.toList())
    }

    @Test fun movingClipWithBlurOnGetsSamples() {
        val (p, _) = project(moving = true, blur = true)
        val r = FrameRecipes.build(p, 500_000)
        assertEquals(8, r.motionSamples.size)
        val xs = r.motionSamples.map { it.x }
        assertTrue(xs.first() < r.transform.x && xs.last() > r.transform.x)
    }

    @Test fun staticClipOrBlurOffGetsNone() {
        assertTrue(FrameRecipes.build(project(moving = false, blur = true).first, 500_000).motionSamples.isEmpty())
        assertTrue(FrameRecipes.build(project(moving = true, blur = false).first, 500_000).motionSamples.isEmpty())
    }

    @Test fun closedShutterGetsNone() {
        val p = project(moving = true, blur = true).first.copy(motionBlur = MotionBlurSettings(shutterAngle = 0f))
        assertTrue(FrameRecipes.build(p, 500_000).motionSamples.isEmpty())
    }

    @Test fun effectKeyframesAreResolvedInTheRecipe() {
        val (p0, id) = project(moving = false, blur = false)
        val stack = EffectStack.setParamAt(
            EffectStack.toggleKeyframe(EffectStack.toggleKeyframe(listOf(Effect("fx", EffectType.INVERT)), "fx", "mix", 0), "fx", "mix", 2_000_000),
            "fx",
            "mix",
            0f,
            0,
        )
        val p = TimelineEditor.updateClip(p0, id) { (it as MediaClip).copy(effects = stack) }
        val mix = FrameRecipes.build(p, 1_000_000).effects.single().param("mix")
        assertTrue("mix between 0 and 1, was $mix", mix > 0f && mix < 1f)
    }
}
