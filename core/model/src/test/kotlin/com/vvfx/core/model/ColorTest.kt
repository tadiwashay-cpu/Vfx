package com.vvfx.core.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorTest {
    @Test fun identityGradeIsNoOp() {
        val c = floatArrayOf(0.2f, 0.5f, 0.8f)
        assertArrayEquals(c, ColorMath.applyGrade(c, ColorGrade.IDENTITY), 1e-5f)
    }

    @Test fun exposureDoublesPerStop() {
        val out = ColorMath.applyGrade(floatArrayOf(0.2f, 0.2f, 0.2f), ColorGrade(exposure = 1f))
        assertEquals(0.4f, out[0], 1e-5f)
    }

    @Test fun zeroSaturationIsGrey() {
        val out = ColorMath.applyGrade(floatArrayOf(0.9f, 0.1f, 0.3f), ColorGrade(saturation = 0f))
        assertEquals(out[0], out[1], 1e-5f)
        assertEquals(out[1], out[2], 1e-5f)
    }

    @Test fun hueRotationPreservesGrey() {
        val out = ColorMath.applyGrade(floatArrayOf(0.5f, 0.5f, 0.5f), ColorGrade(hueShift = 90f))
        assertArrayEquals(floatArrayOf(0.5f, 0.5f, 0.5f), out, 1e-4f)
    }

    @Test fun warmGainPushesRed() {
        // Puck at angle 0 points at red.
        val out = ColorMath.applyGrade(floatArrayOf(0.5f, 0.5f, 0.5f), ColorGrade(gain = ColorWheel(1f, 0f)))
        assertTrue(out[0] > out[1] && out[0] > out[2])
    }

    @Test fun hsvRoundTrip() {
        val rgb = floatArrayOf(0.25f, 0.6f, 0.9f)
        val hsv = ColorMath.rgbToHsv(rgb[0], rgb[1], rgb[2])
        assertArrayEquals(rgb, ColorMath.hsvToRgb(hsv[0], hsv[1], hsv[2]), 1e-5f)
    }

    @Test fun cubeParseAndIdentitySample() {
        val text = buildString {
            appendLine("TITLE \"id\"")
            appendLine("LUT_3D_SIZE 2")
            for (b in 0..1) for (g in 0..1) for (r in 0..1) appendLine("$r.0 $g.0 $b.0")
        }
        val lut = CubeLut.parse(text)
        assertEquals("id", lut.title)
        assertArrayEquals(floatArrayOf(0.3f, 0.6f, 0.1f), lut.sample(0.3f, 0.6f, 0.1f), 1e-5f)
    }

    @Test(expected = LutParseException::class)
    fun cubeWithWrongCountFails() {
        CubeLut.parse("LUT_3D_SIZE 2\n0 0 0\n1 1 1\n")
    }

    @Test fun packedLayoutMatchesLattice() {
        val lut = CubeLut.identity(4)
        val packed = lut.toPackedArgb()
        // r=3, g=1, b=2 -> x = b*size + r = 11, y = g = 1
        val argb = packed[1 * 16 + 11]
        assertEquals(255, (argb shr 16) and 0xFF)
        assertEquals(85, (argb shr 8) and 0xFF)
        assertEquals(170, argb and 0xFF)
    }

    @Test fun builtInLutsStayInGamut() {
        BuiltInLut.entries.forEach { b ->
            val lut = b.generate(9)
            assertTrue(lut.data.all { it in 0f..1f })
        }
        val bw = BuiltInLut.BW.generate(9).sample(0.8f, 0.2f, 0.1f)
        assertEquals(bw[0], bw[1], 1e-4f)
    }

    @Test fun lutRefs() {
        val ref = LutRef.builtin(BuiltInLut.WARM)
        assertEquals(BuiltInLut.WARM, LutRef.builtinOf(ref))
        assertEquals("abc", LutRef.fileIdOf(LutRef.file("abc")))
    }

    @Test fun textAnimationFadesInAndOut() {
        val clip = TextClip("t", 0, 2_000_000, "Hello", animationIn = TextAnimation.FADE, animationOut = TextAnimation.TYPEWRITER)
        assertEquals(0f, TextAnimator.evaluate(clip, 0).alpha, 1e-5f)
        assertEquals(1f, TextAnimator.evaluate(clip, 1_000_000).alpha, 1e-5f)
        assertTrue(TextAnimator.evaluate(clip, 1_990_000).visibleChars < 5)
    }

    @Test fun fadeGainEnvelope() {
        assertEquals(0.5f, fadeGain(500_000, 4_000_000, 1_000_000, 0), 1e-5f)
        assertEquals(0.25f, fadeGain(3_750_000, 4_000_000, 0, 1_000_000), 1e-5f)
        assertEquals(1f, fadeGain(2_000_000, 4_000_000, 1_000_000, 1_000_000), 1e-5f)
    }

    @Test fun timecode() {
        assertEquals("00:01:15", TimeFormat.timecode(1_500_000, 30))
        assertEquals("1:00:00:00", TimeFormat.timecode(3_600_000_000, 30))
    }
}
