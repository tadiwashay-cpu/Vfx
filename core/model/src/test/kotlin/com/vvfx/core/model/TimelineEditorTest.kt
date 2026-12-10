package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineEditorTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun media(name: String, seconds: Int) =
        MediaInfo("content://$name", name, seconds * 1_000_000L, 1080, 1920, hasVideo = true, hasAudio = true)

    private fun projectWith(vararg seconds: Int): Project {
        val base = Project.create("Test", Canvas.PORTRAIT_9_16, 0)
        return TimelineEditor.insertMedia(base, seconds.mapIndexed { i, s -> media("m$i", s) }, null, ids).first
    }

    private fun mainStarts(p: Project) = p.mainLayer.clips.map { it.startUs / 1_000_000 }

    @Test fun insertPacksBackToBack() {
        val p = projectWith(2, 3, 4)
        assertEquals(listOf(0L, 2L, 5L), mainStarts(p))
        assertEquals(9_000_000L, p.durationUs)
    }

    @Test fun insertAtNearestBoundary() {
        val p0 = projectWith(2, 3)
        val (p, newIds) = TimelineEditor.insertMedia(p0, listOf(media("x", 1)), atUs = 2_200_000, newId = ids)
        val order = p.mainLayer.clips.map { (it as MediaClip).name }
        assertEquals(listOf("m0", "x", "m1"), order)
        assertEquals(1, newIds.size)
    }

    @Test fun splitCreatesTwoClipsWithSameTotalLength() {
        val p0 = projectWith(4)
        val id = p0.mainLayer.clips.first().id
        val (p, rightId) = TimelineEditor.splitClip(p0, id, 1_500_000, ids)
        assertNotNull(rightId)
        val clips = p.mainLayer.clips.map { it as MediaClip }
        assertEquals(2, clips.size)
        assertEquals(1_500_000L, clips[0].durationUs)
        assertEquals(1_500_000L, clips[1].trimInUs)
        assertEquals(4_000_000L, p.durationUs)
    }

    @Test fun splitTooCloseToEdgeIsRejected() {
        val p0 = projectWith(4)
        val (p, right) = TimelineEditor.splitClip(p0, p0.mainLayer.clips.first().id, 50_000, ids)
        assertNull(right)
        assertEquals(p0, p)
    }

    @Test fun deleteRipplesMainLayer() {
        val p0 = projectWith(2, 3, 4)
        val p = TimelineEditor.deleteClip(p0, p0.mainLayer.clips[1].id)
        assertEquals(listOf(0L, 2L), mainStarts(p))
    }

    @Test fun trimMainStartRipplesAndKeepsSourceOffset() {
        val p0 = projectWith(4, 2)
        val id = p0.mainLayer.clips[0].id
        val p = TimelineEditor.trimClip(p0, id, TrimEdge.START, 1_000_000)
        val c = p.mainLayer.clips[0] as MediaClip
        assertEquals(1_000_000L, c.trimInUs)
        assertEquals(0L, c.startUs)
        assertEquals(3_000_000L, p.mainLayer.clips[1].startUs)
    }

    @Test fun trimEndClampedToSource() {
        val p0 = projectWith(4)
        val id = p0.mainLayer.clips[0].id
        val p = TimelineEditor.trimClip(p0, id, TrimEdge.END, 10_000_000)
        assertEquals(4_000_000L, p.durationUs)
    }

    @Test fun reorderMainByMoving() {
        val p0 = projectWith(2, 2, 2)
        val first = p0.mainLayer.clips[0].id
        val p = TimelineEditor.moveClip(p0, first, 5_000_000)!!
        assertEquals(first, p.mainLayer.clips.last().id)
        assertEquals(listOf(0L, 2L, 4L), mainStarts(p))
    }

    @Test fun textClipsStackOnNewLayerWhenOverlapping() {
        var p = projectWith(10)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t1", 0, 3_000_000, "A"), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t2", 1_000_000, 3_000_000, "B"), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t3", 5_000_000, 1_000_000, "C"), ids)
        val textLayers = p.layers.filter { it.type == LayerType.TEXT }
        assertEquals(2, textLayers.size)
        assertEquals(listOf("t1", "t3"), textLayers[0].clips.map { it.id })
        assertTrue(p.layers.first().type == LayerType.TEXT)
    }

    @Test fun movingOntoOccupiedSpanIsRejected() {
        var p = projectWith(10)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t1", 0, 2_000_000, "A"), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t2", 3_000_000, 2_000_000, "B"), ids)
        assertNull(TimelineEditor.moveClip(p, "t2", 1_000_000))
        assertNotNull(TimelineEditor.moveClip(p, "t2", 2_000_000))
    }

    @Test fun trimTextClampsAgainstNeighbour() {
        var p = projectWith(10)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t1", 0, 2_000_000, "A"), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t2", 3_000_000, 2_000_000, "B"), ids)
        p = TimelineEditor.trimClip(p, "t1", TrimEdge.END, 4_000_000)
        assertEquals(3_000_000L, p.clip("t1")!!.endUs)
    }

    @Test fun deletingLastClipOnOverlayLayerRemovesLayer() {
        var p = projectWith(10)
        p = TimelineEditor.addClip(p, LayerType.AUDIO, AudioClip("a", "u", "song", 0, 5_000_000), ids)
        p = TimelineEditor.deleteClip(p, "a")
        assertTrue(p.layers.none { it.type == LayerType.AUDIO })
    }

    @Test fun snapping() {
        val pts = listOf(0L, 1_000_000L, 2_500_000L)
        assertEquals(1_000_000L, TimelineEditor.snap(1_040_000, pts, 50_000))
        assertEquals(1_200_000L, TimelineEditor.snap(1_200_000, pts, 50_000))
    }

    @Test fun historyUndoRedo() {
        var h = History(present = 1)
        h = h.push(2).push(3)
        h = h.undo()
        assertEquals(2, h.present)
        h = h.redo()
        assertEquals(3, h.present)
        h = h.undo().push(9)
        assertTrue(!h.canRedo)
        assertEquals(9, h.present)
    }

    @Test fun projectJsonRoundTrip() {
        var p = projectWith(3)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 0, 1_000_000, "Hello", transform = Transform(scale = AnimatableProperty(1f, listOf(Keyframe(0, 1f), Keyframe(500_000, 2f))))), ids)
        p = TimelineEditor.addClip(p, LayerType.EFFECT, EffectClip("e", 0, 1_000_000, graph = NodeGraph.default(ids).appendEffect(NodeType.GLITCH, "g")), ids)
        val decoded = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(p, decoded)
    }

    @Test fun frameRecipeCollectsActiveLayers() {
        var p = projectWith(3)
        val clipId = p.mainLayer.clips[0].id
        p = TimelineEditor.updateClip(p, clipId) { (it as MediaClip).copy(graph = it.graph.appendEffect(NodeType.BLUR, "b")) }
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 1_000_000, 1_000_000, "Hi"), ids)
        val r0 = FrameRecipes.build(p, 500_000)
        assertEquals(clipId, r0.clipId)
        assertEquals(listOf(NodeType.BLUR), r0.nodes.map { it.type })
        assertTrue(r0.texts.isEmpty())
        val r1 = FrameRecipes.build(p, 1_500_000)
        assertEquals(1, r1.texts.size)
    }

    @Test fun canvasSizesAreEven() {
        Canvas.entries.forEach { c ->
            val (w, h) = c.sizeForShortSide(1080)
            assertEquals(0, w % 2)
            assertEquals(0, h % 2)
            assertEquals(1080, minOf(w, h))
        }
    }
}
