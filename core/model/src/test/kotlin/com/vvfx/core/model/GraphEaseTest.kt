package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphEaseTest {

    private fun twoKeys(easing: Easing = Easing.LINEAR) =
        AnimatableProperty(0f, listOf(Keyframe(0, 0f, easing), Keyframe(1_000_000, 10f, easing)))

    @Test fun linearHandlesReproduceTheLine() {
        val p = twoKeys().withOutEase(0, TemporalEase(10f)).withInEase(1, TemporalEase(10f))
        assertEquals(Easing.BEZIER, p.keyframes[0].easing)
        for (t in listOf(0L, 250_000L, 500_000L, 900_000L)) assertEquals(t / 100_000f, p.valueAt(t), 0.01f)
        assertEquals(10f, p.speedAt(500_000), 0.05f)
    }

    @Test fun easyEaseStartsAndEndsAtRest() {
        val p = twoKeys().applyEase(0, KeyframeEase.EASY_EASE).applyEase(1, KeyframeEase.EASY_EASE)
        assertEquals(0f, p.speedAt(0), 0.01f)
        assertEquals(0f, p.speedAt(1_000_000), 0.01f)
        assertEquals(5f, p.valueAt(500_000), 0.01f)
        assertTrue(p.speedAt(500_000) > 10f)
    }

    @Test fun presetHandlesMatchTheCubicPresets() {
        // Ease in is exactly the cubic u^3 with handles (0, 1/3) and (3·slope, 1/3).
        val preset = twoKeys(Easing.EASE_IN)
        val (out, inn) = preset.segmentHandles(0)
        val bezier = twoKeys().withOutEase(0, out).withInEase(1, inn)
        for (t in listOf(200_000L, 500_000L, 800_000L)) assertEquals(preset.valueAt(t), bezier.valueAt(t), 0.02f)
    }

    @Test fun draggingOneHandleKeepsTheOtherSideOfAPreset() {
        val preset = twoKeys(Easing.EASE_OUT)
        val (_, inBefore) = preset.segmentHandles(0)
        val p = preset.withOutEase(0, TemporalEase(5f, 0.5f))
        assertEquals(inBefore, p.keyframes[1].inEase)
        assertEquals(TemporalEase(5f, 0.5f), p.keyframes[0].outEase)
    }

    @Test fun overshootHandleGoesPastTheTarget() {
        val p = twoKeys().withOutEase(0, TemporalEase(40f, 0.5f)).withInEase(1, TemporalEase(0f, 0.3f))
        val peak = (0..100).maxOf { p.valueAt(it * 10_000L) }
        assertTrue("peak $peak", peak > 10f)
        assertEquals(10f, p.valueAt(1_000_000), 0.001f)
    }

    @Test fun movingAKeyframeStaysBetweenItsNeighbours() {
        val p = AnimatableProperty(0f, listOf(Keyframe(0, 0f), Keyframe(1_000_000, 1f), Keyframe(2_000_000, 2f)))
        val moved = p.moveKeyframe(1, 5_000_000, 3f)
        assertEquals(2_000_000L - AnimatableProperty.MIN_KEYFRAME_GAP_US, moved.keyframes[1].timeUs)
        assertEquals(3f, moved.keyframes[1].value, 0f)
        assertEquals(listOf(0L, 1_990_000L, 2_000_000L), moved.keyframes.map { it.timeUs })
    }

    @Test fun holdAndLinearButtons() {
        val p = AnimatableProperty(0f, listOf(Keyframe(0, 0f), Keyframe(1_000_000, 10f), Keyframe(2_000_000, 0f)))
        val held = p.applyEase(1, KeyframeEase.HOLD)
        assertEquals(10f, held.valueAt(1_900_000), 0f)
        val linear = p.applyEase(1, KeyframeEase.LINEAR)
        assertEquals(TemporalEase(10f), linear.keyframes[1].inEase)
        assertEquals(TemporalEase(-10f), linear.keyframes[1].outEase)
    }

    @Test fun clipPropertiesListAndEditAnimatedOnes() {
        val x = AnimatableProperty(0f, listOf(Keyframe(0, 0f), Keyframe(1_000_000, 1f)))
        val fx = Effect("fx", EffectType.BLUR).withProperty("radius", AnimatableProperty(0f, listOf(Keyframe(0, 0f), Keyframe(500_000, 9f))))
        val clip = MediaClip("c", "u", "n", 0, 2_000_000, transform = Transform(positionX = x), effects = listOf(fx))
        val list = ClipProperties.animated(clip)
        assertEquals(listOf("Position X", "Blur · Radius"), list.map { it.label })
        val ref = list[1].ref
        val edited = ClipProperties.set(clip, ref, ClipProperties.get(clip, ref)!!.moveKeyframe(1, 600_000, 12f))
        assertEquals(12f, (edited as MediaClip).effects.single().valueAt("radius", 600_000), 0f)
    }
}
