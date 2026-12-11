package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyframeMoveTest {
    private fun clip(): MediaClip {
        var stack = listOf(Effect("fx", EffectType.BLUR))
        stack = EffectStack.toggleKeyframe(stack, "fx", "radius", 0)
        stack = EffectStack.setParamAt(stack, "fx", "radius", 0f, 0)
        stack = EffectStack.toggleKeyframe(stack, "fx", "radius", 2_000_000)
        stack = EffectStack.setParamAt(stack, "fx", "radius", 30f, 2_000_000)
        val transform = Transform().let { t -> t.with(TransformProperty.SCALE, t.scale.addKeyframe(2_000_000)) }
        return MediaClip("c", "u", "n", 0, 5_000_000, transform = transform, effects = stack)
    }

    @Test fun movesTransformAndEffectKeysTogether() {
        val moved = clip().moveKeyframes(2_000_000, 3_000_000)!!
        assertEquals(listOf(0L, 3_000_000L), moved.keyframeTimes())
        assertEquals(30f, moved.effectsOrNull!!.single().valueAt("radius", 3_000_000), 0.001f)
    }

    @Test fun refusesToLandOnAnotherKey() {
        assertNull(clip().moveKeyframes(2_000_000, 0))
    }

    @Test fun staysInsideTheClip() {
        val moved = clip().moveKeyframes(2_000_000, 9_000_000)!!
        assertEquals(5_000_000L, moved.keyframeTimes().max())
    }

    @Test fun keysKeepTheirOrderWhenDraggedPastANeighbour() {
        val moved = clip().moveKeyframes(0, 2_500_000)!!
        val keys = moved.effectsOrNull!!.single().keyframes.getValue("radius")
        assertTrue(keys.zipWithNext().all { (a, b) -> a.timeUs < b.timeUs })
        assertEquals(30f, keys.first().value, 0f)
    }

    @Test fun liveliestTimeIsTheStrongestKey() {
        assertEquals(2_000_000L, EffectStack.liveliestTime(clip().effects))
        assertEquals(0L, EffectStack.liveliestTime(listOf(Effect("a", EffectType.BLUR))))
    }

    @Test fun exportFollowsTheProjectFrameRate() {
        val p = ExportPreset.FHD_1080.forFps(60)
        assertEquals(60, p.fps)
        assertTrue(p.bitrateMbps > ExportPreset.FHD_1080.bitrateMbps)
        assertEquals(120, ExportPreset.FHD_1080.forFps(500).fps)
        assertEquals(1, Project.create("a", Canvas.SQUARE_1_1, 0, fps = 0).fps)
    }
}
