package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MasksTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private val w = 1920f
    private val h = 1080f

    private fun base(vararg seconds: Int): Project {
        val p = Project.create("Test", Canvas.LANDSCAPE_16_9, 0)
        val media = seconds.mapIndexed { i, s -> MediaInfo("content://m$i", "m$i", s * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = true) }
        return TimelineEditor.insertMedia(p, media, null, ids).first
    }

    private fun mainClips(p: Project) = p.mainLayer.clips.sortedBy { it.startUs }.map { it as MediaClip }

    private fun box(l: Float, t: Float, r: Float, b: Float, mode: MaskMode = MaskMode.ADD, inverted: Boolean = false) =
        Mask(ids(), "Mask", Masks.rectangle(l, t, r, b), mode = mode, inverted = inverted)

    private fun assertPath(expected: MaskPath, actual: MaskPath) {
        assertEquals(expected.vertices.size, actual.vertices.size)
        expected.vertices.zip(actual.vertices).forEach { (e, a) ->
            assertEquals(e.x, a.x, 1e-5f)
            assertEquals(e.y, a.y, 1e-5f)
            assertEquals(e.outX, a.outX, 1e-5f)
            assertEquals(e.inY, a.inY, 1e-5f)
        }
    }

    private fun cov(masks: List<Mask>, x: Float, y: Float, at: Long = 0) = Masks.coverage(Masks.resolve(masks, at), x, y, w, h)

    // region Shapes and paths

    @Test fun rectangleCoversInsideOnly() {
        val m = listOf(box(0.25f, 0.25f, 0.75f, 0.75f))
        assertEquals(1f, cov(m, 0.5f, 0.5f), 1e-4f)
        assertEquals(0f, cov(m, 0.1f, 0.5f), 1e-4f)
        assertEquals(0f, cov(m, 0.5f, 0.9f), 1e-4f)
        // On the edge it is half.
        assertEquals(0.5f, cov(m, 0.25f, 0.5f), 0.05f)
    }

    @Test fun noMasksMeansWholeLayer() {
        assertEquals(1f, cov(emptyList(), 0.1f, 0.1f), 0f)
        // A mask set to None takes no part.
        assertEquals(1f, cov(listOf(box(0.4f, 0.4f, 0.6f, 0.6f, MaskMode.NONE)), 0.1f, 0.1f), 0f)
    }

    @Test fun ellipseIsRound() {
        val m = listOf(Mask("e", "E", Masks.ellipse(0.25f, 0.25f, 0.75f, 0.75f)))
        assertEquals(1f, cov(m, 0.5f, 0.5f), 1e-4f)
        // The box corner is outside the ellipse; the middle of each side is on it.
        assertEquals(0f, cov(m, 0.27f, 0.27f), 1e-4f)
        assertEquals(1f, cov(m, 0.5f, 0.28f), 1e-4f)
        // Its edge passes close to the true circle at 45 degrees.
        val r = 0.25f
        val d = 0.70710677f
        assertEquals(0.5f, cov(m, 0.5f + r * d, 0.5f + r * d), 0.2f)
    }

    @Test fun flattenStaysWithinTheRendererLimit() {
        // Many curved vertices.
        val verts = (0 until 64).map { i ->
            val a = i / 64.0 * Math.PI * 2
            MaskVertex(0.5f + 0.4f * Math.cos(a).toFloat(), 0.5f + 0.4f * Math.sin(a).toFloat(), -0.01f, 0.01f, 0.01f, -0.01f)
        }
        val segs = Masks.flatten(MaskPath(verts))
        assertTrue(segs.size / 4 <= Masks.MAX_SEGMENTS)
        assertEquals(0, segs.size % 4)
        // A rectangle is four straight segments.
        assertEquals(16, Masks.flatten(Masks.rectangle(0f, 0f, 1f, 1f)).size)
        // Segments join up and close.
        val e = Masks.flatten(Masks.ellipse(0f, 0f, 1f, 1f))
        for (i in 0 until e.size / 4) {
            val j = (i + 1) % (e.size / 4)
            assertEquals(e[i * 4 + 2], e[j * 4], 1e-5f)
            assertEquals(e[i * 4 + 3], e[j * 4 + 1], 1e-5f)
        }
    }

    @Test fun splitKeepsTheCurve() {
        val p = Masks.ellipse(0.2f, 0.2f, 0.8f, 0.8f)
        val (x0, y0) = p.pointOn(0, 0.75f)
        val s = p.split(0, 0.5f)
        assertEquals(5, s.vertices.size)
        // The point three quarters along the old segment is half way along the second new one.
        val (x1, y1) = s.pointOn(1, 0.5f)
        assertEquals(x0, x1, 1e-5f)
        assertEquals(y0, y1, 1e-5f)
        // A straight segment splits into a corner.
        val r = Masks.rectangle(0f, 0f, 1f, 1f).split(0, 0.5f)
        assertEquals(0.5f, r.vertices[1].x, 1e-6f)
        assertEquals(0f, r.vertices[1].y, 1e-6f)
    }

    @Test fun openOrTinyPathsDoNotMask() {
        assertFalse(MaskPath(listOf(MaskVertex(0f, 0f), MaskVertex(1f, 1f), MaskVertex(0f, 1f)), closed = false).canMask)
        assertFalse(MaskPath(listOf(MaskVertex(0f, 0f), MaskVertex(1f, 1f))).canMask)
        assertTrue(Masks.rectangle(0f, 0f, 1f, 1f).canMask)
        val open = Mask("o", "O", MaskPath(Masks.rectangle(0f, 0f, 1f, 1f).vertices, closed = false))
        assertTrue(Masks.resolve(listOf(open), 0).isEmpty())
    }

    @Test fun defaultBoxIsSquareOnScreen() {
        val b = Masks.defaultBox(16f / 9f)
        assertEquals((b[2] - b[0]) * 16f, (b[3] - b[1]) * 9f, 1e-4f)
        val tall = Masks.defaultBox(9f / 16f)
        assertEquals((tall[2] - tall[0]) * 9f, (tall[3] - tall[1]) * 16f, 1e-4f)
        assertEquals("Mask 2", Masks.nextName(listOf(Mask("a", "Mask 1", Masks.rectangle(0f, 0f, 1f, 1f)))))
    }

    @Test fun toggleSmoothRoundTrips() {
        val r = Masks.rectangle(0f, 0f, 1f, 1f)
        val smooth = Masks.toggleSmooth(r, 1)
        assertFalse(smooth.vertices[1].isCorner)
        assertTrue(Masks.toggleSmooth(smooth, 1).vertices[1].isCorner)
    }

    // endregion

    // region Combining

    @Test fun modesCombineTopToBottom() {
        val left = box(0f, 0f, 0.6f, 1f)
        val right = box(0.4f, 0f, 1f, 1f)
        // Add: union.
        assertEquals(1f, cov(listOf(left, right.copy(mode = MaskMode.ADD)), 0.2f, 0.5f), 1e-4f)
        assertEquals(1f, cov(listOf(left, right.copy(mode = MaskMode.ADD)), 0.8f, 0.5f), 1e-4f)
        // Subtract: left without right.
        val sub = listOf(left, right.copy(mode = MaskMode.SUBTRACT))
        assertEquals(1f, cov(sub, 0.2f, 0.5f), 1e-4f)
        assertEquals(0f, cov(sub, 0.5f, 0.5f), 1e-4f)
        // Intersect: only the overlap.
        val both = listOf(left, right.copy(mode = MaskMode.INTERSECT))
        assertEquals(0f, cov(both, 0.2f, 0.5f), 1e-4f)
        assertEquals(1f, cov(both, 0.5f, 0.5f), 1e-4f)
        // Difference: everything but the overlap.
        val diff = listOf(left, right.copy(mode = MaskMode.DIFFERENCE))
        assertEquals(1f, cov(diff, 0.2f, 0.5f), 1e-4f)
        assertEquals(0f, cov(diff, 0.5f, 0.5f), 1e-4f)
        assertEquals(1f, cov(diff, 0.8f, 0.5f), 1e-4f)
    }

    @Test fun firstMaskSubtractingStartsFromTheWholeLayer() {
        val hole = listOf(box(0.4f, 0.4f, 0.6f, 0.6f, MaskMode.SUBTRACT))
        assertEquals(1f, cov(hole, 0.1f, 0.1f), 1e-4f)
        assertEquals(0f, cov(hole, 0.5f, 0.5f), 1e-4f)
    }

    @Test fun invertOpacityFeatherAndExpansion() {
        val inv = listOf(box(0.4f, 0.4f, 0.6f, 0.6f, inverted = true))
        assertEquals(0f, cov(inv, 0.5f, 0.5f), 1e-4f)
        assertEquals(1f, cov(inv, 0.1f, 0.1f), 1e-4f)

        val half = listOf(box(0.4f, 0.4f, 0.6f, 0.6f).copy(opacity = AnimatableProperty(50f)))
        assertEquals(0.5f, cov(half, 0.5f, 0.5f), 1e-4f)

        // 100 px feather: soft for 50 px either side of the edge (x = 0.4 is 768 px).
        val soft = listOf(box(0.4f, 0.0f, 0.6f, 1f).copy(feather = AnimatableProperty(100f)))
        assertEquals(0.5f, cov(soft, 0.4f, 0.5f), 1e-3f)
        val inside25 = cov(soft, (768f + 25f) / w, 0.5f)
        assertTrue(inside25 > 0.6f && inside25 < 1f)
        assertEquals(1f, cov(soft, (768f + 60f) / w, 0.5f), 1e-4f)
        assertEquals(0f, cov(soft, (768f - 60f) / w, 0.5f), 1e-4f)

        // Growing by 100 px takes in a point 50 px outside.
        val grown = listOf(box(0.4f, 0.0f, 0.6f, 1f).copy(expansion = AnimatableProperty(100f)))
        assertEquals(1f, cov(grown, (768f - 50f) / w, 0.5f), 1e-4f)
        val shrunk = listOf(box(0.4f, 0.0f, 0.6f, 1f).copy(expansion = AnimatableProperty(-100f)))
        assertEquals(0f, cov(shrunk, (768f + 50f) / w, 0.5f), 1e-4f)
    }

    // endregion

    // region Animation

    @Test fun pathKeyframesBlendTheShape() {
        val a = Masks.rectangle(0f, 0f, 0.2f, 0.2f)
        val b = a.translated(0.6f, 0.6f)
        var m = Mask("m", "M", a)
        m = Masks.togglePathKey(m, 0)
        m = Masks.togglePathKey(m, 2_000_000)
        assertEquals(2, m.pathKeys.size)
        m = Masks.setPath(m, 2_000_000, b)
        val mid = m.pathAt(1_000_000)
        assertEquals(0.3f, mid.vertices[0].x, 1e-5f)
        assertEquals(0.3f, mid.vertices[0].y, 1e-5f)
        // Before the first and after the last key the shape holds.
        assertEquals(a, m.pathAt(-1))
        assertEquals(b, m.pathAt(5_000_000))
        // Editing between keys adds one.
        m = Masks.setPath(m, 500_000, a.translated(0.1f, 0f))
        assertEquals(3, m.pathKeys.size)
        assertEquals(listOf(0L, 500_000L, 2_000_000L), m.keyframeTimes())
    }

    @Test fun removingTheLastPathKeyKeepsItsShape() {
        val b = Masks.rectangle(0.5f, 0.5f, 0.9f, 0.9f)
        var m = Masks.togglePathKey(Mask("m", "M", Masks.rectangle(0f, 0f, 0.1f, 0.1f)), 1_000_000)
        m = Masks.setPath(m, 1_000_000, b)
        m = Masks.togglePathKey(m, 1_000_000)
        assertFalse(m.isPathAnimated)
        assertEquals(b, m.path)
        // Without keys, editing changes the one path.
        assertEquals(Masks.rectangle(0f, 0f, 1f, 1f), Masks.setPath(m, 3_000_000, Masks.rectangle(0f, 0f, 1f, 1f)).path)
    }

    @Test fun addingAVertexKeepsEveryKeyInStep() {
        var m = Mask("m", "M", Masks.rectangle(0f, 0f, 0.5f, 0.5f))
        m = Masks.togglePathKey(m, 0)
        m = Masks.togglePathKey(m, 1_000_000)
        m = Masks.setPath(m, 1_000_000, m.pathAt(1_000_000).translated(0.5f, 0.5f))
        m = Masks.insertVertex(m, 0, 0, 0.5f)
        assertTrue(m.pathKeys.all { it.path.vertices.size == 5 })
        // Still animates (same vertex count) rather than holding.
        assertEquals(0.5f, m.pathAt(500_000).vertices[1].x, 1e-5f)
        m = Masks.deleteVertex(m, 1)
        assertTrue(m.pathKeys.all { it.path.vertices.size == 4 })
        // A closed shape keeps three points.
        var tri = Mask("t", "T", MaskPath(listOf(MaskVertex(0f, 0f), MaskVertex(1f, 0f), MaskVertex(0f, 1f))))
        tri = Masks.deleteVertex(tri, 0)
        assertEquals(3, tri.path.vertices.size)
    }

    @Test fun settingsAnimate() {
        val opacity = AnimatableProperty(100f, listOf(Keyframe(0, 0f), Keyframe(1_000_000, 100f)))
        val m = listOf(box(0f, 0f, 1f, 1f).copy(opacity = opacity))
        assertEquals(0f, cov(m, 0.5f, 0.5f, 0), 1e-4f)
        assertEquals(0.5f, cov(m, 0.5f, 0.5f, 500_000), 1e-3f)
        assertEquals(1f, cov(m, 0.5f, 0.5f, 1_000_000), 1e-4f)
    }

    // endregion

    // region Timeline edits

    private fun withAnimatedMask(p: Project, clipId: String): Project = TimelineEditor.updateClip(p, clipId) { c ->
        var m = Mask("mask", "Mask 1", Masks.rectangle(0f, 0f, 0.2f, 0.2f))
        m = Masks.togglePathKey(m, 0)
        m = Masks.togglePathKey(m, 4_000_000)
        m = Masks.setPath(m, 4_000_000, Masks.rectangle(0.8f, 0.8f, 1f, 1f))
        (c as MediaClip).copy(masks = listOf(m))
    }

    @Test fun splitKeepsTheMotionOnBothHalves() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = withAnimatedMask(p, id)
        val before = mainClips(p).single().masks.single()
        val (split, rightId) = TimelineEditor.splitClip(p, id, 1_000_000, ids)
        val (l, r) = mainClips(split)
        assertEquals(rightId, r.id)
        val lm = l.masks.single()
        val rm = r.masks.single()
        assertPath(before.pathAt(500_000), lm.pathAt(500_000))
        // The right half starts where the left ended.
        assertPath(before.pathAt(1_000_000), rm.pathAt(0))
        assertPath(before.pathAt(2_500_000), rm.pathAt(1_500_000))
        assertTrue(lm.id != rm.id)
        assertEquals(listOf(0L, 1_000_000L), lm.pathKeys.map { it.timeUs })
        assertEquals(listOf(0L, 3_000_000L), rm.pathKeys.map { it.timeUs })
    }

    @Test fun trimAndSpeedCarryMasks() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = withAnimatedMask(p, id)
        val before = mainClips(p).single().masks.single()
        val trimmed = TimelineEditor.trimClip(p, id, TrimEdge.START, 1_000_000)
        val tm = mainClips(trimmed).single().masks.single()
        // The same source frame shows the same shape.
        assertPath(before.pathAt(2_000_000), tm.pathAt(1_000_000))

        val slow = TimelineEditor.setSpeed(p, id, 0.5f)
        val sm = mainClips(slow).single().masks.single()
        assertEquals(listOf(0L, 8_000_000L), sm.pathKeys.map { it.timeUs })
        assertPath(before.pathAt(1_000_000), sm.pathAt(2_000_000))
    }

    @Test fun duplicateAndMoveKeys() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = withAnimatedMask(p, id)
        val (dup, newId) = TimelineEditor.duplicateClip(p, id, ids)
        val copy = mainClips(dup).first { it.id == newId }
        assertEquals(1, copy.masks.size)
        assertTrue(copy.masks.single().id != "mask")

        val clip = mainClips(p).single()
        assertTrue(4_000_000L in clip.keyframeTimes())
        val moved = clip.moveKeyframes(4_000_000, 3_000_000) as MediaClip
        assertEquals(listOf(0L, 3_000_000L), moved.masks.single().pathKeys.map { it.timeUs })
        // Onto another key: refused.
        assertNull(clip.moveKeyframes(4_000_000, 0))
    }

    @Test fun precomposeLeavingAttributesTakesTheMasksOutside() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = withAnimatedMask(p, id)
        val r = Precompose.precompose(p, setOf(id), emptySet(), "Comp", leaveAttributes = true, newId = ids) as Precompose.Result.Done
        val comp = r.project.mainLayer.clips.single() as CompClip
        assertEquals(1, comp.masks.size)
        val inner = r.project.compositions.single().layers.flatMap { it.clips }.single() as MediaClip
        assertTrue(inner.masks.isEmpty())
    }

    @Test fun jsonRoundTripAndOldProjects() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = withAnimatedMask(p, id)
        p = TimelineEditor.updateClip(p, id) { c ->
            val m = (c as MediaClip).masks.single()
            c.copy(masks = listOf(m.copy(mode = MaskMode.SUBTRACT, inverted = true, feather = AnimatableProperty(12f))))
        }
        val back = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(p, back)
        // A project saved before masks opens with none.
        val plain = ProjectJson.encode(base(2))
        assertTrue(plain.contains("\"masks\":[]"))
        val clip = ProjectJson.decode(plain.replace(",\"masks\":[]", "")).mainLayer.clips.single() as MediaClip
        assertTrue(clip.masks.isEmpty())
    }

    // endregion
}
