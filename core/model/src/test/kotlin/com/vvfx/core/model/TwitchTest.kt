package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitchTest {
    private val fps = 30.0
    private fun bakes(e: Effect, frames: Int = 300) = (0 until frames).map { MotionFx.bake(e, (it * 1_000_000.0 / fps).toLong(), fps, 1f)!! }

    @Test fun hitsComeAndGoInsteadOfWobblingAllTheTime() {
        val b = bakes(Effect("t", EffectType.V_TWITCH))
        val active = b.count { !it.isIdentity }
        // Default speed is busy, as the plug-in is, but frames between hits are untouched.
        assertTrue("active $active", active in 40..255)
    }

    @Test fun sameFrameSameLook() {
        val e = Effect("t", EffectType.V_TWITCH)
        assertEquals(bakes(e, 60).map { it.rows.toList() }, bakes(e, 60).map { it.rows.toList() })
    }

    @Test fun consecutiveFramesDiffer() {
        // Each output frame is its own frame: no two-frame holds from rounding frame times.
        val b = bakes(Effect("t", EffectType.V_TWITCH).copy(params = mapOf("speed" to 100f)), 120)
        val held = (1 until b.size).count { !b[it].isIdentity && b[it].rows.contentEquals(b[it - 1].rows) && b[it].gain.contentEquals(b[it - 1].gain) }
        assertEquals(0, held)
    }

    @Test fun colourHitsSplitChannels() {
        val e = Effect("t", EffectType.V_TWITCH).copy(params = mapOf("colorOn" to 1f, "speed" to 100f, "colorAmount" to 100f))
        assertTrue(bakes(e).any { it.rgbSplit })
    }

    @Test fun zeroAmountDoesNothing() {
        assertTrue(bakes(Effect("t", EffectType.V_TWITCH).copy(params = mapOf("amount" to 0f))).all { it.isIdentity })
    }
}
