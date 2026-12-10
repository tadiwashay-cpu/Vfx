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
        p = TimelineEditor.addClip(p, LayerType.EFFECT, EffectClip("e", 0, 1_000_000, effects = listOf(Effect("g", EffectType.GLITCH))), ids)
        p = TimelineEditor.addClip(p, LayerType.NULL, NullClip("n", 0, 1_000_000), ids)
        p = TimelineEditor.updateClip(p, "t") { it.withParentId("n") }
        p = TimelineEditor.addBookmark(p, 400_000, "bm", "Drop", BookmarkColors.palette[2])
        val decoded = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(p, decoded)
    }

    @Test fun frameRecipeCollectsActiveLayers() {
        var p = projectWith(3)
        val clipId = p.mainLayer.clips[0].id
        p = TimelineEditor.updateClip(p, clipId) { (it as MediaClip).copy(effects = listOf(Effect("b", EffectType.BLUR), Effect("x", EffectType.INVERT, enabled = false))) }
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 1_000_000, 1_000_000, "Hi"), ids)
        val r0 = FrameRecipes.build(p, 500_000)
        assertEquals(clipId, r0.clipId)
        assertEquals(listOf(EffectType.BLUR), r0.effects.map { it.type })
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

    @Test fun extractAudioMakesAlignedAudioClipAndMutesVideo() {
        var p = projectWith(2, 3)
        val second = p.mainLayer.clips[1] as MediaClip
        val (np, audioId) = TimelineEditor.extractAudio(p, second.id, ids)
        assertNotNull(audioId)
        val audio = np.clip(audioId!!) as AudioClip
        assertEquals(second.startUs, audio.startUs)
        assertEquals(second.trimInUs, audio.trimInUs)
        assertEquals(second.trimOutUs, audio.trimOutUs)
        assertEquals(second.uri, audio.uri)
        assertTrue((np.clip(second.id) as MediaClip).muted)
        assertEquals(LayerType.AUDIO, np.layerOf(audioId)!!.type)
        // A clip without sound cannot be extracted.
        p = TimelineEditor.updateClip(np, second.id) { (it as MediaClip).copy(hasAudio = false) }
        assertNull(TimelineEditor.extractAudio(p, second.id, ids).second)
    }

    @Test fun bookmarksStaySortedAndSnap() {
        var p = projectWith(5)
        p = TimelineEditor.addBookmark(p, 3_000_000, "b1")
        p = TimelineEditor.addBookmark(p, 1_000_000, "b2", "Intro", BookmarkColors.palette[1])
        assertEquals(listOf("b2", "b1"), p.bookmarks.map { it.id })
        p = TimelineEditor.moveBookmark(p, "b2", 4_000_000)
        assertEquals(listOf("b1", "b2"), p.bookmarks.map { it.id })
        p = TimelineEditor.moveBookmark(p, "b1", -5)
        assertEquals(0L, p.bookmark("b1")!!.timeUs)
        assertTrue(4_000_000L in TimelineEditor.snapPoints(p, null, 0))
        assertEquals("b2", TimelineEditor.bookmarkNear(p, 4_020_000, 50_000)?.id)
        p = TimelineEditor.deleteBookmark(p, "b2")
        assertEquals(listOf("b1"), p.bookmarks.map { it.id })
    }

    @Test fun nullsCannotBeSplitAndDeletingOrphansChildren() {
        var p = projectWith(4)
        p = TimelineEditor.addClip(p, LayerType.NULL, NullClip("n", 0, 4_000_000), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 0, 2_000_000, "Hi", parentId = "n"), ids)
        assertNull(TimelineEditor.splitClip(p, "n", 2_000_000, ids).second)
        p = TimelineEditor.deleteClip(p, "n")
        assertNull((p.clip("t") as TextClip).parentId)
        assertTrue(p.layers.none { it.type == LayerType.NULL })
    }
}
