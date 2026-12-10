package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun media(name: String, seconds: Int, audio: Boolean = true) =
        MediaInfo("content://$name", name, seconds * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = audio)

    private fun base(vararg seconds: Int): Project {
        val p = Project.create("Test", Canvas.PORTRAIT_9_16, 0)
        return TimelineEditor.insertMedia(p, seconds.mapIndexed { i, s -> media("m$i", s) }, null, ids).first
    }

    private fun overlayLayers(p: Project) = p.layers.filter { it.type == LayerType.VIDEO && !it.isMain }

    @Test fun overlaysGoAboveTheMainLayerAsPictureInPicture() {
        val (p, newIds) = TimelineEditor.insertOverlays(base(10), listOf(media("a", 2), media("b", 3)), atUs = 1_000_000, newId = ids)
        assertEquals(2, newIds.size)
        val layers = overlayLayers(p)
        assertEquals(1, layers.size)
        val clips = layers.single().clips.map { it as MediaClip }
        assertEquals(listOf(1_000_000L, 3_000_000L), clips.map { it.startUs })
        assertEquals(TimelineEditor.OVERLAY_PLACEMENT, clips.first().transform.evaluate(0))
        // The overlay layer sits directly above the main layer, and the program length is unchanged.
        assertTrue(p.layers.indexOf(layers.single()) < p.layers.indexOf(p.mainLayer))
        assertEquals(10_000_000L, p.durationUs)
    }

    @Test fun overlappingOverlaysStackOnANewLayerOnTop() {
        var p = TimelineEditor.insertOverlays(base(10), listOf(media("a", 4)), 0, ids).first
        p = TimelineEditor.insertOverlays(p, listOf(media("b", 4)), 2_000_000, ids).first
        val layers = overlayLayers(p)
        assertEquals(2, layers.size)
        // Newest layer is the topmost, so it draws last.
        assertEquals("b", (layers.first().clips.single() as MediaClip).name)
        val recipe = FrameRecipes.build(p, 3_000_000)
        assertEquals(listOf("a", "b"), recipe.overlays.map { o -> (p.clip(o.clipId) as MediaClip).name })
    }

    @Test fun recipeResolvesSourceTimeFadeBlendAndParent() {
        var p = TimelineEditor.insertOverlays(base(10), listOf(media("a", 5)), 2_000_000, ids).first
        val id = overlayLayers(p).single().clips.single().id
        p = TimelineEditor.trimClip(p, id, TrimEdge.START, 3_000_000)
        p = TimelineEditor.updateClip(p, id) { (it as MediaClip).copy(blendMode = BlendMode.SCREEN, fadeInUs = 1_000_000) }
        val o = FrameRecipes.build(p, 3_500_000).overlays.single()
        assertEquals(1_500_000L, o.sourceUs)
        assertEquals(0.5f, o.fade, 1e-4f)
        assertEquals(BlendMode.SCREEN, o.blend)

        // Parented to a null: the overlay follows it.
        val nul = NullClip("n", 0, 10_000_000, transform = Transform.static(TransformValues(x = 0.1f)))
        p = TimelineEditor.addClip(p, LayerType.NULL, nul, ids)
        p = TimelineEditor.updateClip(p, id) { it.withParentId("n") }
        val moved = FrameRecipes.build(p, 3_500_000).overlays.single()
        assertEquals(TimelineEditor.OVERLAY_PLACEMENT.x + 0.1f, moved.transform.x, 1e-4f)
    }

    @Test fun hiddenOrInvisibleOverlaysAreSkipped() {
        var p = TimelineEditor.insertOverlays(base(10), listOf(media("a", 5)), 0, ids).first
        val layer = overlayLayers(p).single()
        p = TimelineEditor.updateLayer(p, layer.id) { it.copy(hidden = true) }
        assertTrue(FrameRecipes.build(p, 1_000_000).overlays.isEmpty())
        p = TimelineEditor.updateLayer(p, layer.id) { it.copy(hidden = false) }
        p = TimelineEditor.updateClip(p, layer.clips.single().id) { c ->
            (c as MediaClip).copy(transform = Transform.static(TransformValues(opacity = 0f)))
        }
        assertTrue(FrameRecipes.build(p, 1_000_000).overlays.isEmpty())
    }

    @Test fun videosMoveBetweenMainAndOverlayLayers() {
        var p = TimelineEditor.insertOverlays(base(2, 3), listOf(media("a", 1)), 0, ids).first
        val overlay = overlayLayers(p).single()
        val second = p.mainLayer.clips[1].id

        // Main -> overlay: the main layer closes the gap and the clip lands where it was dropped.
        p = TimelineEditor.moveClip(p, second, 4_000_000, overlay.id)!!
        assertEquals(1, p.mainLayer.clips.size)
        assertEquals(2_000_000L, p.durationUs)
        assertEquals(4_000_000L, p.clip(second)!!.startUs)
        assertEquals(overlay.id, p.layerOf(second)!!.id)

        // Overlay -> main: slotted in by centre, layer removed once empty.
        val a = overlayLayers(p).single().clips.first { (it as MediaClip).name == "a" }.id
        p = TimelineEditor.moveClip(p, a, 0, p.mainLayer.id)!!
        assertEquals(listOf("a", "m0"), p.mainLayer.clips.map { (it as MediaClip).name })
        assertEquals(listOf(0L, 1_000_000L), p.mainLayer.clips.map { it.startUs })

        // Videos cannot go onto text or audio layers.
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("t", 0, 1_000_000, text = "Hi"), ids)
        assertNull(TimelineEditor.moveClip(p, a, 0, p.layerOf("t")!!.id))
    }

    @Test fun duplicatingAnOverlayOntoABusyLayerMakesANewOverlayLayer() {
        var p = TimelineEditor.insertOverlays(base(10), listOf(media("a", 2), media("b", 2)), 0, ids).first
        val first = overlayLayers(p).single().clips.first().id
        val (dup, newId) = TimelineEditor.duplicateClip(p, first, ids)
        p = dup
        assertNotNull(newId)
        assertEquals(2, overlayLayers(p).size)
        assertTrue(p.layerOf(newId!!)!!.type == LayerType.VIDEO)
    }

    @Test fun soundComesFromAudioAndOverlayLayers() {
        var p = TimelineEditor.insertOverlays(base(10), listOf(media("a", 3), media("silent", 2, audio = false)), 0, ids).first
        p = TimelineEditor.addClip(p, LayerType.AUDIO, AudioClip("music", "content://music", "Music", 0, 5_000_000), ids)
        val layers = Sound.extraLayers(p)
        assertEquals(setOf(LayerType.VIDEO, LayerType.AUDIO), layers.map { it.type }.toSet())
        assertTrue(layers.none { it.isMain })
        val overlay = layers.first { it.type == LayerType.VIDEO }
        assertEquals(listOf("content://a"), Sound.clips(overlay).mapNotNull { Sound.source(it)?.uri })

        val a = Sound.clips(overlay).single() as MediaClip
        assertEquals(1f, Sound.gain(a, 1_000_000), 1e-4f)
        assertEquals(0f, Sound.gain(a.copy(muted = true), 1_000_000), 1e-4f)
        assertTrue(Sound.signature(overlay).isNotEmpty())
    }

    @Test fun blendModeSurvivesJson() {
        var p = TimelineEditor.insertOverlays(base(4), listOf(media("a", 2)), 0, ids).first
        val id = overlayLayers(p).single().clips.single().id
        p = TimelineEditor.updateClip(p, id) { (it as MediaClip).copy(blendMode = BlendMode.MULTIPLY) }
        val back = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(BlendMode.MULTIPLY, (back.clip(id) as MediaClip).blendMode)
    }
}
