package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitchTimeAndWarpsTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun frameUs(f: Int) = f * 1_000_000L / 30

    private fun twitch(direction: Int, timeOn: Boolean = true, timeAmount: Float = 100f) = Effect(
        "tw",
        EffectType.V_TWITCH,
        EffectType.V_TWITCH.defaultParams() + mapOf(
            "timeOn" to if (timeOn) 1f else 0f,
            "timeDirection" to direction.toFloat(),
            "timeAmount" to timeAmount,
            "speed" to 80f,
        ),
    )

    private fun push(e: Effect, f: Int) = MotionFx.twitchTimeOffsetUs(e, frameUs(f), 30.0)

    private fun base(seconds: Int): Project {
        val p = Project.create("Test", Canvas.PORTRAIT_9_16, 0)
        val media = MediaInfo("content://m", "m", seconds * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = true)
        return TimelineEditor.insertMedia(p, listOf(media), null, ids).first
    }

    private fun withMainEffects(p: Project, effects: List<Effect>): Project {
        val id = p.mainLayer.clips.single().id
        return TimelineEditor.updateClip(p, id) { (it as MediaClip).copy(effects = effects) }
    }

    // region v_Twitch Time ------------------------------------------------------------------------

    @Test fun timeIsStillWhenOff() {
        val e = twitch(0, timeOn = false)
        for (f in 0 until 300) assertEquals(0L, push(e, f))
    }

    @Test fun forwardJumpsHoldAFrameAndNeverStepBack() {
        val e = twitch(1)
        var last = -1L
        var pushed = 0
        for (f in 0 until 600) {
            val p = push(e, f)
            assertTrue(p >= 0)
            if (p > 0) pushed++
            // Whole output frames only.
            val frames = p * 30.0 / 1_000_000.0
            assertEquals(Math.round(frames).toDouble(), frames, 1e-3)
            val shown = frameUs(f) + p
            assertTrue("frame $f steps back", shown >= last - 2)
            last = shown
        }
        assertTrue("only $pushed pushed frames", pushed > 20)
    }

    @Test fun backwardJumpsReplayFrames() {
        val e = twitch(2)
        val pushes = (0 until 600).map { push(e, it) }
        assertTrue(pushes.all { it <= 0 })
        assertTrue(pushes.count { it < 0 } > 20)
    }

    @Test fun bothDirectionsJumpBothWaysAndRepeatExactly() {
        val e = twitch(0)
        val pushes = (0 until 600).map { push(e, it) }
        assertTrue(pushes.any { it > 0 })
        assertTrue(pushes.any { it < 0 })
        assertEquals(pushes, (0 until 600).map { push(e, it) })
    }

    @Test fun moreTimeAmountJumpsFurther() {
        fun reach(amount: Float) = (0 until 600).maxOf { kotlin.math.abs(push(twitch(0, timeAmount = amount), it)) }
        assertTrue(reach(250f) > reach(50f))
    }

    @Test fun mainClipWithTimeOnIsDrawnFromThePushedSourceTime() {
        val e = twitch(1)
        val p = withMainEffects(base(20), listOf(e))
        val f = (0 until 300).first { push(e, it) > 0 }
        val blend = FrameRecipes.build(p, frameUs(f)).mainBlend!!
        assertTrue(blend.retimed)
        assertEquals(frameUs(f) + push(e, f), blend.sourceUs)
        // Quiet frames are drawn the same way, so jumps don't switch where the frame comes from.
        val q = (0 until 300).first { push(e, it) == 0L }
        assertEquals(frameUs(q), FrameRecipes.build(p, frameUs(q)).mainBlend!!.sourceUs)
        // Playback keeps drawing it.
        assertNotNull(FrameRecipes.build(p, frameUs(f)).withoutFrameBlend().mainBlend)
        // With Time off the player's decoded frame is used as before.
        assertNull(FrameRecipes.build(withMainEffects(p, listOf(twitch(1, timeOn = false))), frameUs(f)).mainBlend)
    }

    @Test fun adjustmentLayerTimePushesTheVideoUnderItButNotText() {
        val e = twitch(1)
        var p = base(20)
        p = TimelineEditor.addClip(p, LayerType.EFFECT, EffectClip("adj", 0, 20_000_000, effects = listOf(e)), ids)
        p = TimelineEditor.addClip(p, LayerType.TEXT, TextClip("txt", 0, 20_000_000, "Hi"), ids)
        val f = (0 until 300).first { push(e, it) > 0 }
        val r = FrameRecipes.build(p, frameUs(f))
        assertEquals(frameUs(f), r.timelineUs)
        assertEquals(frameUs(f) + push(e, f), r.mainBlend!!.sourceUs)
        assertEquals(1, r.adjustments.size)
        assertEquals("txt", r.texts.single().clip.id)
    }

    @Test fun twitchTimeImportsFromPresets() {
        fun p(name: String, v: Double, options: List<String> = emptyList()) = FfxParam("Videocopilot Twitch-00", name, listOf(v), options = options)
        val fx = FfxEffect(
            "Videocopilot Twitch", "Twitch",
            listOf(
                p("Amount", 100.0),
                p("Time", 1.0),
                // The operator group repeats the name; the switch above wins.
                p("Time", 0.0),
                p("Time Amount", 80.0),
                p("Time Direction", 3.0, listOf("Both", "Forward", "Backward")),
            ),
        )
        val conv = PresetImport.convert(FfxPreset(30.0, 30.0, 1920, 1080, listOf(fx), emptyList()), ids)
        val e = conv.effects.single()
        assertEquals(1f, e.param("timeOn"))
        assertEquals(80f, e.param("timeAmount"))
        assertEquals(2f, e.param("timeDirection"))
        assertTrue(conv.notes.none { "Time" in it.message })
    }

    // endregion

    // region Warps and wipes ------------------------------------------------------------------------

    private fun p(name: String, vararg v: Double, options: List<String> = emptyList()) = FfxParam("x", name, v.toList(), options = options)

    @Test fun afterEffectsWarpsAndWipesImport() {
        val wave = FfxEffect("ADBE Wave Warp", "Wave Warp", listOf(p("Wave Type", 2.0, options = listOf("Sine", "Square", "Triangle")), p("Wave Height", 20.0), p("Wave Width", 80.0), p("Direction", 45.0)))
        val bulge = FfxEffect("ADBE Bulge", "Bulge", listOf(p("Horizontal Radius", 100.0), p("Vertical Radius", 100.0), p("Bulge Center", 960.0, 270.0), p("Bulge Height", 1.0)))
        val wipe = FfxEffect("ADBE Linear Wipe", "Linear Wipe", listOf(p("Transition Completion", 30.0), p("Wipe Angle", 0.0), p("Feather", 10.0)))
        val optics = FfxEffect("ADBE Optics Compensation", "Optics Compensation", listOf(p("Field Of View (FOV)", 90.0), p("Reverse Lens Distortion", 1.0)))
        val conv = PresetImport.convert(FfxPreset(30.0, 30.0, 1920, 1080, listOf(wave, bulge, wipe, optics), emptyList()), ids)
        val (w, b, l, o) = conv.effects
        assertEquals(EffectType.V_WAVES, w.type)
        assertEquals(2f, w.param("waveType"))
        assertEquals(20f, w.param("height"))
        assertEquals(80f, w.param("width"))
        assertEquals(45f, w.param("direction"))
        assertEquals(EffectType.V_BULGE, b.type)
        assertEquals(50f, b.param("amount"))
        assertEquals(100f, b.param("radius"))
        assertEquals(0.5f, b.param("centerX"), 1e-4f)
        assertEquals(0.25f, b.param("centerY"), 1e-4f)
        assertEquals(EffectType.V_LINEAR_WIPE, l.type)
        assertEquals(30f, l.param("completion"))
        assertEquals(EffectType.V_FISHEYE, o.type)
        assertEquals(50f, o.param("amount"), 1e-3f)
        // After Effects' own warps need no "approximate" note.
        assertTrue(conv.notes.isEmpty())
    }

    @Test fun pluginWarpsImportApproximately() {
        val fisheye = FfxEffect("S_WarpFishEye", "S_WarpFishEye", listOf(p("Amount", 0.4)))
        val conv = PresetImport.convert(FfxPreset(30.0, 30.0, 1920, 1080, listOf(fisheye), emptyList()), ids)
        assertEquals(40f, conv.effects.single().param("amount"), 1e-3f)
        assertTrue(conv.notes.single().message.contains("approximately"))
        assertTrue(conv.missingEffects.isEmpty())
    }

    @Test fun everyChoiceSettingHasALabelPerStep() {
        EffectType.entries.forEach { type ->
            type.params.filter { it.steps > 0 && !it.hidden }.forEach { spec ->
                val labels = EffectType.choices(type, spec.key)
                assertNotNull("${type.name}.${spec.key}", labels)
                assertEquals("${type.name}.${spec.key}", spec.steps, labels!!.size)
            }
        }
    }

    @Test fun wipesShowSomethingInThumbnails() {
        listOf(EffectType.V_CIRCLE_WIPE, EffectType.V_LINEAR_WIPE).forEach { t ->
            assertEquals(0f, t.defaultParams().getValue("completion"))
            assertTrue(EffectType.thumbnailParams(t).getValue("completion") > 0f)
        }
    }

    // endregion
}
