package com.vvfx.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EffectKeyframeTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun blur(id: String = "fx") = Effect(id, EffectType.BLUR)

    private fun animatedBlur(): List<Effect> {
        var stack = listOf(blur())
        stack = EffectStack.toggleKeyframe(stack, "fx", "radius", 0)
        stack = EffectStack.setParamAt(stack, "fx", "radius", 0f, 0)
        stack = EffectStack.toggleKeyframe(stack, "fx", "radius", 2_000_000)
        stack = EffectStack.setParamAt(stack, "fx", "radius", 20f, 2_000_000)
        return EffectStack.update(stack, "fx") { e -> e.withProperty("radius", e.property("radius").setEasing(0, Easing.LINEAR)) }
    }

    @Test fun staticParameterChangesItsValue() {
        val stack = EffectStack.setParamAt(listOf(blur()), "fx", "radius", 12f, 500_000)
        assertEquals(12f, stack.single().param("radius"), 0f)
        assertFalse(stack.single().isAnimated)
    }

    @Test fun keyframedParameterInterpolatesAndResolves() {
        val stack = animatedBlur()
        val e = stack.single()
        assertTrue(e.isAnimated("radius"))
        assertEquals(10f, e.valueAt("radius", 1_000_000), 0.001f)
        val resolved = EffectStack.resolve(stack, 1_500_000).single()
        assertEquals(15f, resolved.param("radius"), 0.001f)
        assertTrue(resolved.keyframes.isEmpty())
    }

    @Test fun movingTheSliderOnAnAnimatedParameterAddsAKeyframe() {
        val stack = EffectStack.setParamAt(animatedBlur(), "fx", "radius", 5f, 1_000_000)
        val kfs = stack.single().keyframes.getValue("radius")
        assertEquals(listOf(0L, 1_000_000L, 2_000_000L), kfs.map { it.timeUs })
        assertEquals(5f, stack.single().valueAt("radius", 1_000_000), 0f)
    }

    @Test fun clearingKeyframesKeepsTheValueAtThePlayhead() {
        val stack = EffectStack.clearKeyframes(animatedBlur(), "fx", "radius", 1_000_000)
        val e = stack.single()
        assertFalse(e.isAnimated)
        assertEquals(10f, e.param("radius"), 0.001f)
    }

    @Test fun disabledEffectsAreNotResolved() {
        val stack = EffectStack.update(animatedBlur(), "fx") { it.copy(enabled = false) }
        assertTrue(EffectStack.resolve(stack, 0).isEmpty())
    }

    @Test fun resetClearsKeyframes() {
        val e = EffectStack.reset(animatedBlur(), "fx").single()
        assertFalse(e.isAnimated)
        assertEquals(EffectType.BLUR.params.single().default, e.param("radius"), 0f)
    }

    @Test fun clipKeyframeTimesIncludeEffects() {
        val clip = MediaClip("c", "u", "n", 0, 5_000_000, effects = animatedBlur())
        assertEquals(listOf(0L, 2_000_000L), clip.keyframeTimes())
    }

    @Test fun trimmingTheStartShiftsEffectKeyframes() {
        val p0 = Project.create("T", Canvas.PORTRAIT_9_16, 0)
        val info = MediaInfo("content://a", "a", 5_000_000, 1080, 1920, hasVideo = true, hasAudio = false)
        var p = TimelineEditor.insertMedia(p0, listOf(info), null, ids).first
        val id = p.mainLayer.clips.single().id
        p = TimelineEditor.updateClip(p, id) { c -> (c as MediaClip).copy(effects = animatedBlur()) }
        p = TimelineEditor.trimClip(p, id, TrimEdge.START, 1_000_000)
        val e = (p.clip(id) as MediaClip).effects.single()
        // The keyframe at 2 s is now 1 s into the trimmed clip; the one at 0 fell off the front.
        assertEquals(listOf(1_000_000L), e.keyframes.getValue("radius").map { it.timeUs })
    }

    @Test fun splittingKeepsEachHalfsKeyframes() {
        val p0 = Project.create("T", Canvas.PORTRAIT_9_16, 0)
        val info = MediaInfo("content://a", "a", 5_000_000, 1080, 1920, hasVideo = true, hasAudio = false)
        var p = TimelineEditor.insertMedia(p0, listOf(info), null, ids).first
        val id = p.mainLayer.clips.single().id
        p = TimelineEditor.updateClip(p, id) { c -> (c as MediaClip).copy(effects = animatedBlur()) }
        val (split, rightId) = TimelineEditor.splitClip(p, id, 1_000_000, ids)
        val left = (split.clip(id) as MediaClip).effects.single()
        val right = (split.clip(rightId!!) as MediaClip).effects.single()
        assertEquals(listOf(0L), left.keyframes.getValue("radius").map { it.timeUs })
        assertEquals(listOf(1_000_000L), right.keyframes.getValue("radius").map { it.timeUs })
    }

    @Test fun oldProjectsWithoutKeyframesStillLoad() {
        val json = Json { ignoreUnknownKeys = true }
        val e = json.decodeFromString(Effect.serializer(), """{"id":"x","type":"BLUR","params":{"radius":3.0}}""")
        assertEquals(3f, e.param("radius"), 0f)
        assertFalse(e.isAnimated)
        val roundTrip = json.decodeFromString(Effect.serializer(), json.encodeToString(Effect.serializer(), animatedBlur().single()))
        assertEquals(animatedBlur().single(), roundTrip)
    }
}
