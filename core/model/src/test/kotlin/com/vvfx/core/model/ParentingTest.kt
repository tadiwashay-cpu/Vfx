package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParentingTest {
    private val aspect = 9f / 16f

    private fun assertValues(expected: TransformValues, actual: TransformValues) {
        assertEquals(expected.x, actual.x, 1e-4f)
        assertEquals(expected.y, actual.y, 1e-4f)
        assertEquals(expected.scale, actual.scale, 1e-4f)
        assertEquals(expected.rotationDeg, actual.rotationDeg, 1e-3f)
        assertEquals(expected.opacity, actual.opacity, 1e-4f)
    }

    @Test fun identityParentChangesNothing() {
        val local = TransformValues(0.2f, -0.1f, 1.5f, 30f, 0.8f)
        assertValues(local, Parenting.compose(TransformValues.IDENTITY, local, aspect))
    }

    @Test fun parentTranslationAndScaleCarryChild() {
        val parent = TransformValues(x = 0.1f, y = 0.2f, scale = 2f)
        val local = TransformValues(x = 0.05f, y = -0.05f)
        val w = Parenting.compose(parent, local, aspect)
        assertEquals(0.2f, w.x, 1e-5f)
        assertEquals(0.1f, w.y, 1e-5f)
        assertEquals(2f, w.scale, 1e-5f)
    }

    @Test fun rotationIsClockwiseInCanvasUnits() {
        // A child one canvas-height to the right, under a 90° clockwise parent, ends up below.
        val parent = TransformValues(rotationDeg = 90f)
        val local = TransformValues(x = 1f / aspect * 0.25f)
        val w = Parenting.compose(parent, local, aspect)
        assertEquals(0f, w.x, 1e-5f)
        assertEquals(0.25f, w.y, 1e-5f)
        assertEquals(90f, w.rotationDeg, 1e-4f)
    }

    @Test fun decomposeInvertsCompose() {
        val parent = TransformValues(x = -0.3f, y = 0.15f, scale = 0.7f, rotationDeg = -42f, opacity = 0.2f)
        val local = TransformValues(x = 0.12f, y = 0.33f, scale = 1.3f, rotationDeg = 12f, opacity = 0.9f)
        val world = Parenting.compose(parent, local, aspect)
        assertEquals(0.9f, world.opacity, 0f) // parent opacity is not inherited
        assertValues(local, Parenting.decompose(parent, world, aspect))
    }

    @Test fun worldFollowsChainAndRejectsLoops() {
        var p = Project.create("P", Canvas.PORTRAIT_9_16, 0)
        p = TimelineEditor.addClip(p, LayerType.NULL, NullClip("a", 0, 2_000_000, transform = Transform.static(TransformValues(x = 0.1f))))
        p = TimelineEditor.addClip(p, LayerType.NULL, NullClip("b", 0, 2_000_000, transform = Transform.static(TransformValues(y = 0.2f)), parentId = "a"))
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 0, 1_000_000, "Hi", parentId = "b"))
        val w = Parenting.world(p, p.clip("t")!!, 500_000)
        assertEquals(0.1f, w.x, 1e-5f)
        assertEquals(0.2f, w.y, 1e-5f)
        assertFalse(Parenting.canParent(p, "a", "b")) // b already descends from a
        assertTrue(Parenting.canParent(p, "t", "a"))
        assertEquals(listOf("a", "b"), Parenting.candidates(p, "t").map { it.id })
        assertTrue(Parenting.candidates(p, "a").isEmpty()) // its only other null is its own child
    }

    @Test fun setParentKeepsStaticClipInPlace() {
        var p = Project.create("P", Canvas.LANDSCAPE_16_9, 0)
        p = TimelineEditor.addClip(p, LayerType.NULL, NullClip("n", 0, 2_000_000, transform = Transform.static(TransformValues(x = 0.2f, scale = 2f, rotationDeg = 30f))))
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 0, 2_000_000, "Hi", transform = Transform.static(TransformValues(x = -0.1f, y = 0.1f))))
        val before = Parenting.world(p, p.clip("t")!!, 0)
        p = TimelineEditor.setParent(p, "t", "n", 0)
        assertEquals("n", (p.clip("t") as TextClip).parentId)
        assertValues(before, Parenting.world(p, p.clip("t")!!, 0))
        p = TimelineEditor.setParent(p, "t", null, 0)
        assertValues(before, Parenting.world(p, p.clip("t")!!, 0))
    }
}
