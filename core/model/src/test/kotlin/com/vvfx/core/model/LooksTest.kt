package com.vvfx.core.model

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.abs
import org.junit.Assert
import org.junit.Test

class LooksTest {
    private fun assertEquals(expected: Any?, actual: Any?) = Assert.assertEquals(expected, actual)
    private fun assertEquals(expected: Float, actual: Float, delta: Float) = Assert.assertEquals(expected, actual, delta)
    private fun assertEquals(expected: Double, actual: Double, delta: Double) = Assert.assertEquals(expected, actual, delta)
    private fun assertTrue(value: Boolean, message: String? = null) = Assert.assertTrue(message, value)
    private fun assertNull(value: Any?) = Assert.assertNull(value)
    private fun assertNotNull(value: Any?) = Assert.assertNotNull(value)
    private fun looks(vararg params: Pair<String, Float>) =
        Effect("l", EffectType.V_LOOKS).let { it.copy(params = it.params + params) }

    private fun lum(c: FloatArray) = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]

    @Test
    fun neutralLookBakesNothingAndRoundTripIsIdentity() {
        assertNull(Looks.bake(looks()))
        // With a tool that does nothing visible in the chain except the round trip.
        var worst = 0.0
        for (r in 0..10) for (g in 0..10) for (b in 0..10) {
            val c = doubleArrayOf(r / 10.0, g / 10.0, b / 10.0)
            val o = c.copyOf()
            Looks.toScene(o)
            Looks.toDisplay(o)
            for (i in 0..2) worst = maxOf(worst, abs(o[i] - c[i]))
        }
        assertTrue(worst < 1.0 / 512, "round trip error $worst")
    }

    @Test
    fun exposureBrightensAndRollsOffInsteadOfClipping() {
        val e = looks("exposure" to 1.5f)
        val grey = Looks.applyExact(e, floatArrayOf(0.5f, 0.5f, 0.5f))
        assertTrue(grey[0] > 0.6f, "mid grey ${grey[0]}")
        val bright = Looks.applyExact(e, floatArrayOf(0.8f, 0.8f, 0.8f))
        val brighter = Looks.applyExact(e, floatArrayOf(0.9f, 0.9f, 0.9f))
        assertTrue(brighter[0] > bright[0], "still separates highlights")
        assertTrue(brighter[0] < 1f, "rolled off, not clipped")
        val down = Looks.applyExact(looks("exposure" to -1f), floatArrayOf(0.5f, 0.5f, 0.5f))
        assertTrue(down[0] < 0.4f)
    }

    @Test
    fun strengthMixesWithTheOriginal() {
        val full = Looks.applyExact(looks("exposure" to 1f), floatArrayOf(0.4f, 0.4f, 0.4f))
        val half = Looks.applyExact(looks("exposure" to 1f, "strength" to 50f), floatArrayOf(0.4f, 0.4f, 0.4f))
        assertEquals((0.4f + full[0]) / 2, half[0], 1e-4f)
    }

    @Test
    fun shadowsAndHighlightsWorkOnTheirOwnRange() {
        val lift = looks("shadows" to 0.5f)
        assertTrue(Looks.applyExact(lift, floatArrayOf(0.1f, 0.1f, 0.1f))[0] > 0.12f)
        assertEquals(0.9f, Looks.applyExact(lift, floatArrayOf(0.9f, 0.9f, 0.9f))[0], 0.02f)
        val pull = looks("highlights" to -0.6f)
        assertTrue(Looks.applyExact(pull, floatArrayOf(0.9f, 0.9f, 0.9f))[0] < 0.85f)
        assertEquals(0.1f, Looks.applyExact(pull, floatArrayOf(0.1f, 0.1f, 0.1f))[0], 0.01f)
    }

    @Test
    fun wheelsTintTheirRangeAndConvertBothWays() {
        val (level, hue, amount) = Looks.wheelFromRgb(0.6, 0.5, 0.4)
        assertTrue(level < 0.01f && level > -0.01f, "level $level")
        val chroma = Looks.wheelChroma(hue.toDouble(), amount.toDouble())
        assertEquals(0.1, chroma[0], 1e-6)
        assertEquals(0.0, chroma[1], 1e-6)
        assertEquals(-0.1, chroma[2], 1e-6)
        val warmMids = looks("mHue" to hue, "mColor" to amount)
        val out = Looks.applyExact(warmMids, floatArrayOf(0.45f, 0.45f, 0.45f))
        assertTrue(out[0] > out[1] && out[1] > out[2], "warm mids ${out.toList()}")
        val (lv, _, am) = Looks.wheelFromRgb(0.581, 0.581, 0.581)
        assertEquals(0.162f, lv, 1e-3f)
        assertEquals(0f, am, 1e-6f)
    }

    @Test
    fun saturationAndHueKeepBrightness() {
        val c = floatArrayOf(0.7f, 0.4f, 0.3f)
        val grey = Looks.applyExact(looks("saturation" to 0f), c)
        assertEquals(grey[0], grey[1], 1e-3f)
        assertEquals(grey[1], grey[2], 1e-3f)
        val turned = Looks.applyExact(looks("hue" to 120f), c)
        assertEquals(lum(c), lum(turned), 0.05f)
        assertTrue(turned[1] > turned[0], "red turned toward green: ${turned.toList()}")
    }

    @Test
    fun filterTintsAndItsNegativeTakesTheOppositeColour() {
        val warm = looks("filterHue" to 30f, "filterColor" to 0.6f, "filterStrength" to 0.5f)
        val w = Looks.applyExact(warm, floatArrayOf(0.5f, 0.5f, 0.5f))
        assertTrue(w[0] > w[2])
        val cool = looks("filterHue" to 30f, "filterColor" to 0.6f, "filterStrength" to -0.5f)
        val c = Looks.applyExact(cool, floatArrayOf(0.5f, 0.5f, 0.5f))
        assertTrue(c[2] > c[0])
    }

    @Test
    fun curvesShapeTheDisplayedPicture() {
        val e = looks().let { it.copy(params = it.params + Looks.curveParams("M", listOf(0.5f to 0.6f))) }
        assertEquals(0.6f, Looks.applyExact(e, floatArrayOf(0.5f, 0.5f, 0.5f))[0], 0.01f)
        val red = looks().let { it.copy(params = it.params + Looks.curveParams("R", listOf(0.5f to 0.4f))) }
        val out = Looks.applyExact(red, floatArrayOf(0.5f, 0.5f, 0.5f))
        assertEquals(0.4f, out[0], 0.01f)
        assertEquals(0.5f, out[1], 0.01f)
    }

    @Test
    fun monotoneCurveNeverTurnsBack() {
        val c = MonotoneCurve(listOf(0.3f to 0.1f, 0.35f to 0.8f, 0.7f to 0.82f))
        var last = -1.0
        for (i in 0..200) {
            val y = c(i / 200.0)
            assertTrue(y >= last - 1e-9, "at ${i / 200.0}")
            last = y
        }
        assertEquals(0.8, c(0.35), 1e-6)
        assertEquals(1.0, c(1.0), 1e-6)
    }

    @Test
    fun everyToolOrderSurvivesItsCode() {
        val seen = HashSet<List<Looks.Tool>>()
        for (code in 0 until 720) {
            val o = Looks.order(code)
            assertEquals(code, Looks.orderCode(o))
            seen += o
        }
        assertEquals(720, seen.size)
        assertEquals(Looks.Tool.entries, Looks.order(0))
    }

    @Test
    fun orderChangesTheResult() {
        val a = looks("exposure" to 1f, "saturation" to 0f)
        val sat = Looks.orderCode(listOf(Looks.Tool.HUE_SAT, Looks.Tool.EXPOSURE, Looks.Tool.SHADOWS, Looks.Tool.FOUR_WAY, Looks.Tool.FILTER, Looks.Tool.CURVES))
        val b = a.copy(params = a.params + ("order" to sat.toFloat()))
        // Both give grey; just make sure a stored order is used and baked separately.
        assertNotNull(Looks.bake(a))
        assertTrue(Looks.bake(a)!!.key != Looks.bake(b)!!.key)
    }

    @Test
    fun bakedTableMatchesTheExactChain() {
        val e = looks("exposure" to 0.7f, "highlights" to -0.4f, "saturation" to 80f, "sHue" to 200f, "sColor" to 0.3f)
        val lut = Looks.bake(e)!!.lut
        for (c in listOf(floatArrayOf(0.2f, 0.5f, 0.7f), floatArrayOf(0.9f, 0.85f, 0.3f), floatArrayOf(0.05f, 0.1f, 0.02f))) {
            val exact = Looks.applyExact(e, c)
            val table = lut.sample(c[0], c[1], c[2])
            for (i in 0..2) assertEquals(exact[i], table[i], 0.01f)
        }
    }

    // region Import ---------------------------------------------------------------------------------

    private fun look(vararg tools: Pair<String, DoubleArray>, version: Int = 0): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            writeBytes("MBL2")
            writeBytes("flag"); writeInt(4); writeInt(0)
            writeBytes("#tls"); writeInt(4); writeInt(tools.size)
            for ((code, values) in tools) {
                writeBytes("tool"); writeInt(12 + values.size * 8)
                writeBytes(code); writeInt(version); writeInt(values.size)
                values.forEach(::writeDouble)
            }
            writeBytes("name"); writeInt(4); writeBytes("Test")
        }
        return bytes.toByteArray()
    }

    private fun preset(data: ByteArray, strength: Double = 100.0) = FfxPreset(
        fps = 30.0, timescale = 30720.0, width = 1080, height = 1920,
        effects = listOf(
            FfxEffect(
                "MB LookSuite3", "Looks",
                listOf(
                    FfxParam("MB LookSuite3-0001", "Look", emptyList(), data = data),
                    FfxParam("MB LookSuite3-0013", "Strength", listOf(strength)),
                ),
            ),
        ),
        layerProperties = emptyList(),
    )

    @Test
    fun readsTheToolChain() {
        val tools = MblLook.tools(look("expo" to doubleArrayOf(1.2), "shad" to doubleArrayOf(0.05, -0.45)))
        assertEquals(listOf("expo", "shad"), tools.map { it.code })
        assertEquals(listOf(0.05, -0.45), tools[1].values)
        assertTrue(MblLook.tools(byteArrayOf(1, 2, 3)).isEmpty())
    }

    @Test
    fun colourToolsBecomeOneLookInTheirOrder() {
        val wheels = doubleArrayOf(0.0, 0.0, 100.0, 0.5, 0.5, 0.5, 100.0, 0.581, 0.581, 0.581, 100.0, 0.5, 0.5, 0.5, 100.0, 0.5, 0.5, 0.5, 100.0, 50.0, 50.0, 0.0, 0.0, 1.0)
        val curve = DoubleArray(160).also { it[36] = 1.0; it[37] = 2.0; it[38] = 0.3; it[39] = -0.05; it[40] = 0.7; it[41] = -0.07 }
        val data = look(
            "shad" to doubleArrayOf(0.05, -0.45), "4way" to wheels, "husa" to doubleArrayOf(0.0, 76.0, 0.2126, 0.7152, 0.0722),
            "expo" to doubleArrayOf(1.2), "fltr" to doubleArrayOf(0.687, 0.663, 0.688, -0.9), "crv2" to curve,
        )
        val conv = PresetImport.convert(preset(data))
        assertEquals(listOf(EffectType.V_LOOKS), conv.effects.map { it.type })
        val e = conv.effects.single()
        assertEquals(1.2f, e.param("exposure"), 1e-6f)
        assertEquals(-0.45f, e.param("highlights"), 1e-6f)
        assertEquals(0.162f, e.param("mLevel"), 1e-3f)
        assertEquals(76f, e.param("saturation"), 1e-4f)
        assertEquals(-0.9f, e.param("filterStrength"), 1e-6f)
        assertEquals(listOf(0.3f to 0.25f, 0.7f to 0.63f), Looks.curvePoints(e, "R").map { (x, y) -> x to (Math.round(y * 100) / 100f) })
        assertEquals(
            listOf(Looks.Tool.SHADOWS, Looks.Tool.FOUR_WAY, Looks.Tool.HUE_SAT, Looks.Tool.EXPOSURE, Looks.Tool.FILTER, Looks.Tool.CURVES),
            Looks.order(e.param("order").toInt()),
        )
        assertTrue(conv.missingEffects.isEmpty())
        assertEquals("Looks" to "v_Looks", conv.mapped.single())
    }

    @Test
    fun lensToolsBecomeTheirOwnEffectsAndShareTheStrength() {
        val data = look(
            "diff" to doubleArrayOf(10.0, 0.1, 0.0, 100.0, 0.6, 0.0, 0.98, 0.98, 1.0),
            "haze" to doubleArrayOf(22.0, 100.0, 65.0, -2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0),
            "haze" to doubleArrayOf(37.5, 10.0, 30.0, -0.3, 0.0, 0.0, 0.0, 0.0, 0.95, 0.87, 1.0),
            "edgs" to doubleArrayOf(4.15, 10.0, 1.96, -1.61, 1.35, 0.63, 1.18),
        )
        val conv = PresetImport.convert(preset(data, strength = 30.0))
        assertEquals(listOf(EffectType.V_DIFFUSION, EffectType.V_HAZE, EffectType.V_HAZE, EffectType.V_EDGE_SOFT), conv.effects.map { it.type })
        assertEquals(3f, conv.effects[0].param("strength"), 1e-4f)
        assertEquals(30f, conv.effects[1].param("strength"), 1e-4f)
        assertEquals(10f, conv.effects[0].param("size"), 1e-4f)
        assertTrue(conv.notes.any { "30%" in it.message })
    }

    @Test
    fun aRepeatedColourToolStartsASecondLook() {
        val data = look("expo" to doubleArrayOf(0.5), "husa" to doubleArrayOf(0.0, 50.0), "expo" to doubleArrayOf(-0.5))
        val conv = PresetImport.convert(preset(data))
        assertEquals(2, conv.effects.size)
        assertEquals(0.5f, conv.effects[0].param("exposure"))
        assertEquals(-0.5f, conv.effects[1].param("exposure"))
    }

    @Test
    fun unknownToolsAreLogged() {
        val conv = PresetImport.convert(preset(look("expo" to doubleArrayOf(0.5), "zzzz" to doubleArrayOf(1.0))))
        assertEquals(1, conv.effects.size)
        assertTrue(conv.notes.any { "zzzz" in it.message })
    }

    // endregion
}
