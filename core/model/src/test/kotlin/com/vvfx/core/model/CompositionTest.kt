package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositionTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun media(name: String, seconds: Int, audio: Boolean = true) =
        MediaInfo("content://$name", name, seconds * 1_000_000L, 1080, 1920, hasVideo = true, hasAudio = audio)

    private fun base(vararg seconds: Int): Project {
        val p = Project.create("Test", Canvas.PORTRAIT_9_16, 0)
        return TimelineEditor.insertMedia(p, seconds.mapIndexed { i, s -> media("m$i", s) }, null, ids).first
    }

    private fun mainIds(p: Project) = p.mainLayer.clips.sortedBy { it.startUs }.map { it.id }

    private fun done(r: Precompose.Result): Precompose.Result.Done {
        assertTrue("expected Done, got $r", r is Precompose.Result.Done)
        return r as Precompose.Result.Done
    }

    @Test fun precomposingMainClipsKeepsTimingAndFillsTheGapsBetweenPicks() {
        val p = base(2, 3, 4, 5)
        val clips = mainIds(p)
        // Picking the second and fourth clips takes the third too, so the main layer stays continuous.
        val r = done(Precompose.precompose(p, setOf(clips[1], clips[3]), emptySet(), "Precomp 1", leaveAttributes = false, newId = ids))
        val q = r.project
        assertEquals(2, q.mainLayer.clips.size)
        val cc = q.clip(r.clipId) as CompClip
        assertEquals(2_000_000L, cc.startUs)
        assertEquals(12_000_000L, cc.durationUs)
        assertEquals(14_000_000L, q.durationUs)
        val comp = q.composition(r.compId)!!
        assertEquals(12_000_000L, comp.durationUs)
        val inner = comp.layers.single { it.isMain }
        assertEquals(listOf(clips[1], clips[2], clips[3]), inner.clips.sortedBy { it.startUs }.map { it.id })
        assertEquals(0L, inner.clips.minOf { it.startUs })
        // The frame shows the composition's clip at the same moment as before.
        val recipe = FrameRecipes.build(q, 6_000_000)
        assertNotNull(recipe.mainComp)
        assertEquals(clips[2], recipe.mainComp!!.mainBlend!!.clipId.substringAfterLast('/'))
        assertEquals(FrameBlend.OFF, recipe.mainComp!!.mainBlend!!.mode)
        assertTrue(recipe.mainComp!!.nested)
        assertEquals(cc.id + "/", recipe.mainComp!!.instanceKey)
    }

    @Test fun precomposingAnOverlayLayerMovesTheWholeLayer() {
        var p = base(10)
        p = TimelineEditor.insertOverlays(p, listOf(media("a", 2), media("b", 2)), 1_000_000, ids).first
        val overlay = p.layers.first { it.type == LayerType.VIDEO && !it.isMain }
        val r = done(Precompose.precompose(p, emptySet(), setOf(overlay.id), "Precomp 1", leaveAttributes = false, newId = ids))
        val q = r.project
        val cc = q.clip(r.clipId) as CompClip
        assertEquals(1_000_000L, cc.startUs)
        assertEquals(4_000_000L, cc.durationUs)
        // The compound clip takes the layer's place; the composition gets an empty main layer.
        assertEquals(overlay.id, q.layerOf(cc.id)!!.id)
        val comp = q.composition(r.compId)!!
        assertTrue(comp.layers.single { it.isMain }.clips.isEmpty())
        val innerOverlay = comp.layers.single { !it.isMain }
        assertEquals(listOf(0L, 2_000_000L), innerOverlay.clips.map { it.startUs })
        // Drawn as an overlay that shows the composition's frame.
        val recipe = FrameRecipes.build(q, 2_000_000)
        val o = recipe.overlays.single()
        assertNotNull(o.comp)
        assertEquals(1, o.comp!!.overlays.size)
        assertNull(o.comp!!.mainBlend)
    }

    @Test fun leaveAttributesKeepsTheClipsLookOnTheCompoundClip() {
        var p = base(10)
        p = TimelineEditor.insertOverlays(p, listOf(media("a", 3)), 2_000_000, ids).first
        val clip = p.layers.first { !it.isMain }.clips.single() as MediaClip
        p = TimelineEditor.updateClip(p, clip.id) { (it as MediaClip).copy(volume = 0.5f, fadeInUs = 500_000, blendMode = BlendMode.SCREEN) }
        assertTrue(Precompose.canLeaveAttributes(p, setOf(clip.id), emptySet()))
        val r = done(Precompose.precompose(p, setOf(clip.id), emptySet(), "Precomp 1", leaveAttributes = true, newId = ids))
        val cc = r.project.clip(r.clipId) as CompClip
        assertEquals(clip.transform, cc.transform)
        assertEquals(0.5f, cc.volume, 1e-6f)
        assertEquals(500_000L, cc.fadeInUs)
        assertEquals(BlendMode.SCREEN, cc.blendMode)
        val inner = r.project.composition(r.compId)!!.layers.single { it.isMain }.clips.single() as MediaClip
        assertEquals(Transform(), inner.transform)
        assertEquals(1f, inner.volume, 1e-6f)
        assertEquals(0L, inner.fadeInUs)
        assertEquals(BlendMode.NORMAL, inner.blendMode)
    }

    @Test fun leaveAttributesNeedsExactlyOneClip() {
        val p = base(2, 3)
        assertFalse(Precompose.canLeaveAttributes(p, mainIds(p).toSet(), emptySet()))
        assertTrue(Precompose.canLeaveAttributes(p, setOf(mainIds(p).first()), emptySet()))
        // Asking for it anyway moves everything.
        val r = done(Precompose.precompose(p, mainIds(p).toSet(), emptySet(), "P", leaveAttributes = true, newId = ids))
        assertEquals(2, r.project.composition(r.compId)!!.layers.single { it.isMain }.clips.size)
    }

    @Test fun clipsStartingBeforeTheMainRunAreRefused() {
        var p = base(4, 4)
        p = TimelineEditor.insertOverlays(p, listOf(media("a", 2)), 1_000_000, ids).first
        val overlayClip = p.layers.first { !it.isMain }.clips.single().id
        val second = mainIds(p)[1]
        val r = Precompose.precompose(p, setOf(second, overlayClip), emptySet(), "P", leaveAttributes = false, newId = ids)
        assertTrue(r is Precompose.Result.Refused)
    }

    @Test fun editingInsideACompositionWritesBackAndGrowsIt() {
        val p = base(2, 3)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        val path = listOf(r.clipId)
        val view = Compositions.resolve(r.project, path)
        assertTrue(view.isCompView)
        assertEquals(3_000_000L, view.durationUs)
        // Add a clip to the composition's main layer: it grows, the compound clip learns the new length.
        val edited = Compositions.edit(r.project, path) { v -> TimelineEditor.insertMedia(v, listOf(media("x", 2)), null, ids).first }!!
        assertEquals(5_000_000L, edited.composition(r.compId)!!.durationUs)
        val cc = edited.clip(r.clipId) as CompClip
        assertEquals(5_000_000L, cc.sourceDurationUs)
        // Not trimmed out by itself: still 3 s on the parent timeline, ready to be dragged out.
        assertEquals(3_000_000L, cc.durationUs)
        val trimmed = TimelineEditor.trimClip(edited, cc.id, TrimEdge.END, 7_000_000)
        assertEquals(5_000_000L, trimmed.clip(cc.id)!!.durationUs)
        assertEquals(7_000_000L, trimmed.durationUs)
    }

    @Test fun shorteningACompositionCutsItsCompoundClips() {
        val p = base(2, 3)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        val path = listOf(r.clipId)
        val edited = Compositions.edit(r.project, path) { v ->
            val inner = v.mainLayer.clips.single()
            TimelineEditor.setCompDuration(TimelineEditor.trimClip(v, inner.id, TrimEdge.END, 1_000_000), 1_000_000)
        }!!
        assertEquals(1_000_000L, edited.composition(r.compId)!!.durationUs)
        assertEquals(1_000_000L, edited.clip(r.clipId)!!.durationUs)
        assertEquals(3_000_000L, edited.durationUs)
    }

    @Test fun splittingACompoundClipKeepsItsCompositionTime() {
        val p = base(2, 6)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        val (q, rightId) = TimelineEditor.splitClip(r.project, r.clipId, 5_000_000, ids)
        val left = q.clip(r.clipId) as CompClip
        val right = q.clip(rightId!!) as CompClip
        assertEquals(3_000_000L, left.durationUs)
        assertEquals(3_000_000L, right.trimInUs)
        assertEquals(left.compId, right.compId)
        assertEquals(3_500_000L, right.compTime(5_500_000))
    }

    @Test fun unusedCompositionsArePruned() {
        val p = base(2, 3)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        assertEquals(setOf(r.compId), Compositions.used(r.project))
        val deleted = TimelineEditor.deleteClip(r.project, r.clipId)
        assertTrue(Compositions.prune(deleted).compositions.isEmpty())
        assertEquals(1, Compositions.prune(r.project).compositions.size)
    }

    @Test fun nestedCompositionsResolveAlongThePath() {
        val p = base(2, 3)
        val outer = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "Outer", leaveAttributes = false, newId = ids))
        val path = listOf(outer.clipId)
        var innerResult: Precompose.Result.Done? = null
        val q = Compositions.edit(outer.project, path) { v ->
            done(Precompose.precompose(v, setOf(v.mainLayer.clips.single().id), emptySet(), "Inner", false, ids)).also { innerResult = it }.project
        }!!
        val inner = innerResult!!
        assertEquals(2, q.compositions.size)
        assertTrue(Compositions.contains(q, outer.compId, inner.compId))
        assertFalse(Compositions.contains(q, inner.compId, outer.compId))
        val deep = Compositions.resolve(q, listOf(outer.clipId, inner.clipId))
        assertEquals(inner.compId, deep.id)
        assertEquals(listOf(outer.clipId, inner.clipId), Compositions.validPath(q, listOf(outer.clipId, inner.clipId, "gone")))
        // Two levels of nesting in the frame, with path-prefixed decoder keys.
        val frame = FrameRecipes.build(q, 3_000_000)
        val nestedMain = frame.mainComp!!.mainComp!!.mainBlend!!
        assertEquals("${outer.clipId}/${inner.clipId}/${mainIds(p)[1]}", nestedMain.clipId)
        assertEquals("Precomp 1", Compositions.nextName(q))
    }

    @Test fun soundInsideCompositionsBecomesTracksCutToTheCompoundClip() {
        val p = base(2, 6)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        // Show only comp time 1..4 s, at parent 2..5 s.
        var q = TimelineEditor.trimClip(r.project, r.clipId, TrimEdge.START, 3_000_000)
        q = TimelineEditor.trimClip(q, r.clipId, TrimEdge.END, 5_000_000)
        val cc = q.clip(r.clipId) as CompClip
        assertEquals(1_000_000L, cc.trimInUs)
        assertEquals(4_000_000L, cc.trimOutUs)
        val tracks = Sound.tracks(q)
        val track = tracks.single()
        assertEquals(q.mainLayer.id, track.layerIds.first())
        val s = track.clips.single()
        assertEquals(listOf(cc.id), s.path)
        assertEquals(2_000_000L, s.startUs)
        assertEquals(3_000_000L, s.durationUs)
        assertEquals(1_000_000L, s.source.trimInUs)
        assertEquals(4_000_000L, s.source.trimOutUs)
        // Gain goes through the compound clip's volume.
        val quiet = TimelineEditor.updateClip(q, cc.id) { (it as CompClip).copy(volume = 0.25f) }
        assertEquals(0.25f, Sound.gainPan(quiet, track, s, 3_000_000).first, 1e-4f)
        val muted = TimelineEditor.updateClip(q, cc.id) { (it as CompClip).copy(muted = true) }
        assertEquals(0f, Sound.gainPan(muted, track, s, 3_000_000).first, 1e-4f)
        // The main layer's own video sound is not a track: it plays with the picture.
        assertTrue(Sound.tracks(p).isEmpty())
    }

    @Test fun mainPlaylistPlaysTheClockUnderCompoundClips() {
        val p = base(2, 3)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        val items = MainPlaylist.items(r.project)
        assertTrue(items[0] is MainItem.Video)
        assertTrue(items[1] is MainItem.Clock)
        assertEquals(3_000_000L, (items[1] as MainItem.Clock).durationUs)
        val map = PlaybackMap.mainLayer(r.project)
        assertEquals(2_500_000L, map.toTimeline(2_500_000))
        // A long stretch uses several clock pieces.
        val long = TimelineEditor.updateClip(r.project, r.clipId) { (it as CompClip).copy(sourceDurationUs = 20_000_000, trimOutUs = 20_000_000) }
        val clocks = MainPlaylist.items(TimelineEditor.repackMain(long)).filterIsInstance<MainItem.Clock>()
        assertEquals(20_000_000L, clocks.sumOf { it.durationUs })
        assertTrue(clocks.all { it.durationUs <= MainPlaylist.CLOCK_PIECE_US })
        // Inside a composition the clock runs on past its main layer to its full length.
        val view = TimelineEditor.setCompDuration(Compositions.resolve(r.project, listOf(r.clipId)), 5_000_000)
        assertEquals(2_000_000L, (MainPlaylist.items(view).last() as MainItem.Clock).durationUs)
    }

    @Test fun compositionsSurviveSaving() {
        val p = base(2, 3)
        val r = done(Precompose.precompose(p, setOf(mainIds(p)[1]), emptySet(), "P", leaveAttributes = false, newId = ids))
        val back = ProjectJson.decode(ProjectJson.encode(r.project))
        assertEquals(r.project, back)
        assertTrue(back.clip(r.clipId) is CompClip)
    }

    @Test fun parentingAcrossTheBoundaryIsClearedKeepingPlacement() {
        var p = base(10)
        p = TimelineEditor.insertOverlays(p, listOf(media("a", 3), media("b", 3)), 1_000_000, ids).first
        val layer = p.layers.first { !it.isMain }
        val (a, b) = layer.clips
        p = TimelineEditor.updateClip(p, a.id) { it.withTransform(Transform.static(TransformValues(x = 0.1f, scale = 0.5f))) }
        p = TimelineEditor.updateClip(p, b.id) { it.withTransform(Transform.static(TransformValues(x = 0.2f, y = 0.1f))) }
        p = TimelineEditor.setParent(p, b.id, a.id, b.startUs)
        val before = Parenting.world(p, p.clip(b.id)!!, b.startUs + 100_000)
        val r = done(Precompose.precompose(p, setOf(a.id), emptySet(), "P", leaveAttributes = false, newId = ids))
        val after = r.project.clip(b.id)!!
        assertNull(after.parentIdOrNull)
        val world = Parenting.world(r.project, after, b.startUs + 100_000)
        assertEquals(before.x, world.x, 1e-4f)
        assertEquals(before.y, world.y, 1e-4f)
        assertEquals(before.scale, world.scale, 1e-4f)
    }
}
