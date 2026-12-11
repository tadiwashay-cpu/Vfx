package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun media(name: String, seconds: Int) =
        MediaInfo("content://$name", name, seconds * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = true)

    private fun base(vararg seconds: Int): Project {
        val p = Project.create("Test", Canvas.PORTRAIT_9_16, 0)
        return TimelineEditor.insertMedia(p, seconds.mapIndexed { i, s -> media("m$i", s) }, null, ids).first
    }

    private fun mainClips(p: Project) = p.mainLayer.clips.sortedBy { it.startUs }.map { it as MediaClip }

    @Test fun halfSpeedDoublesTheClipAndMapsSourceTime() {
        var p = base(4, 2)
        val first = mainClips(p).first().id
        p = TimelineEditor.setSpeed(p, first, 0.5f)
        val (a, b) = mainClips(p)
        assertEquals(8_000_000L, a.durationUs)
        // The main layer closes up behind it.
        assertEquals(8_000_000L, b.startUs)
        assertEquals(10_000_000L, p.durationUs)
        assertEquals(1_500_000L, a.sourceTime(3_000_000))
        assertEquals(Speed.MIN, mainClips(TimelineEditor.setSpeed(p, first, 0.01f)).first().speed)
    }

    @Test fun speedChangeStretchesKeyframesAndHandleSpeeds() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = TimelineEditor.updateClip(p, id) { c ->
            val m = c as MediaClip
            val x = AnimatableProperty(0f, listOf(Keyframe(0, 0f), Keyframe(2_000_000, 1f))).withOutEase(0, TemporalEase(0.5f))
            m.copy(transform = m.transform.with(TransformProperty.POSITION_X, x), fadeOutUs = 3_000_000)
        }
        p = TimelineEditor.setSpeed(p, id, 2f)
        val c = mainClips(p).single()
        assertEquals(2_000_000L, c.durationUs)
        val x = c.transform[TransformProperty.POSITION_X]
        assertEquals(listOf(0L, 1_000_000L), x.keyframes.map { it.timeUs })
        // Twice as fast: the handle's units-per-second speed doubles.
        assertEquals(1f, x.keyframes.first().outEase!!.speed, 1e-5f)
        assertEquals(2_000_000L, c.fadeOutUs)
    }

    @Test fun trimmingAFastClipUsesSourceTime() {
        var p = base(10)
        val id = mainClips(p).single().id
        p = TimelineEditor.setSpeed(p, id, 2f)
        assertEquals(5_000_000L, p.durationUs)
        // Pull the end in by one second of timeline: two seconds of source.
        p = TimelineEditor.trimClip(p, id, TrimEdge.END, 4_000_000)
        val c = mainClips(p).single()
        assertEquals(8_000_000L, c.trimOutUs)
        assertEquals(4_000_000L, c.durationUs)
        p = TimelineEditor.trimClip(p, id, TrimEdge.START, 1_000_000)
        assertEquals(2_000_000L, mainClips(p).single().trimInUs)
    }

    @Test fun splittingASlowClipSplitsTheSourceAtTheSamePicture() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = TimelineEditor.setSpeed(p, id, 0.5f)
        val (split, rightId) = TimelineEditor.splitClip(p, id, 3_000_000, ids)
        assertNotNull(rightId)
        val (left, right) = mainClips(split)
        assertEquals(1_500_000L, left.trimOutUs)
        assertEquals(1_500_000L, right.trimInUs)
        assertEquals(0.5f, right.speed)
        assertEquals(8_000_000L, split.durationUs)
    }

    @Test fun extractedAudioKeepsTheSpeedAndPitchSetting() {
        var p = base(4)
        val id = mainClips(p).single().id
        p = TimelineEditor.setSpeed(p, id, 0.5f)
        p = TimelineEditor.setKeepPitch(p, id, false)
        val (withAudio, audioId) = TimelineEditor.extractAudio(p, id, ids)
        val audio = withAudio.clip(audioId!!) as AudioClip
        assertEquals(0.5f, audio.speed)
        assertFalse(audio.keepPitch)
        assertEquals(8_000_000L, audio.durationUs)
    }

    @Test fun aLongerOverlayPushesTheNextOneOnItsLayer() {
        var p = TimelineEditor.insertOverlays(base(20), listOf(media("a", 2), media("b", 2)), 0, ids).first
        val layer = p.layers.first { it.type == LayerType.VIDEO && !it.isMain }
        val (a, b) = layer.clips.sortedBy { it.startUs }
        p = TimelineEditor.setSpeed(p, a.id, 0.5f)
        assertEquals(4_000_000L, p.clip(a.id)!!.durationUs)
        assertEquals(4_000_000L, p.clip(b.id)!!.startUs)
    }

    @Test fun playbackMapConvertsBetweenTimelineAndPlayerTime() {
        var p = base(4, 2)
        val (a, _) = mainClips(p)
        p = TimelineEditor.setSpeed(p, a.id, 0.5f)
        val map = PlaybackMap.mainLayer(p)
        assertFalse(map.isIdentity)
        // 3 s into the timeline is 1.5 s into the first file.
        assertEquals(1_500_000L, map.toMedia(3_000_000))
        assertEquals(3_000_000L, map.toTimeline(1_500_000))
        // The second clip starts at 8 s on the timeline and 4 s into the player.
        assertEquals(4_000_000L, map.toMedia(8_000_000))
        assertEquals(9_000_000L, map.toTimeline(5_000_000))
        assertEquals(1, map.segmentAtMedia(4_000_000))
        assertEquals(0.5f, map.segments[map.segmentAtTimeline(1)].speed)

        val identity = PlaybackMap.mainLayer(base(3, 3))
        assertTrue(identity.isIdentity)
        assertEquals(4_200_000L, identity.toMedia(4_200_000))
    }

    @Test fun soundPlaylistMapCountsSilenceAtFullSpeed() {
        val clip = AudioClip("x", "content://x", "x", startUs = 2_000_000, sourceDurationUs = 3_000_000, speed = 2f)
        val layer = Layer("l", "Audio 1", LayerType.AUDIO, clips = listOf(clip))
        val playlist = Sound.playlist(layer)
        assertTrue(playlist.first() is SoundItem.Silence)
        val map = PlaybackMap.sound(playlist)
        assertEquals(2_000_000L, map.toMedia(2_000_000))
        // One second into the clip at 2× is two seconds into its file.
        assertEquals(4_000_000L, map.toMedia(3_000_000))
        assertEquals(3_000_000L, map.toTimeline(4_000_000))
    }

    @Test fun recipeBlendsOnlyRetimedClipsOnBlendingLayers() {
        var p = base(4)
        val id = mainClips(p).single().id
        assertNull(FrameRecipes.build(p, 1_000_000).mainBlend)
        p = TimelineEditor.setSpeed(p, id, 0.5f)
        // Speed alone does not blend: the layer's switch is off.
        assertNull(FrameRecipes.build(p, 1_000_000).mainBlend)
        p = TimelineEditor.updateLayer(p, p.mainLayer.id) { it.copy(frameBlend = FrameBlend.PIXEL_MOTION) }
        val recipe = FrameRecipes.build(p, 1_000_000)
        val blend = recipe.mainBlend!!
        assertEquals(500_000L, blend.sourceUs)
        assertEquals(FrameBlend.PIXEL_MOTION, blend.mode)
        assertNull(recipe.withoutFrameBlend().mainBlend)
    }

    @Test fun oldProjectsLoadAtFullSpeed() {
        val p = base(3)
        val json = ProjectJson.encode(p).replace(Regex(",?\"speed\":[0-9.]+"), "").replace(Regex(",?\"keepPitch\":(true|false)"), "")
        val back = ProjectJson.decode(json)
        assertEquals(1f, (back.mainLayer.clips.single() as MediaClip).speed)
        assertEquals(Speed.label(0.5f), "50%")
        assertEquals(Speed.label(2f), "2×")
        assertEquals(Speed.label(1.5f), "1.5×")
    }
}
