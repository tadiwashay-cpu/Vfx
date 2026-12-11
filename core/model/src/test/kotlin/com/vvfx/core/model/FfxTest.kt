package com.vvfx.core.model

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert
import org.junit.Assert.assertThrows
import org.junit.Test

class FfxTest {
    // region A tiny preset writer, enough to build test files ------------------------------------------

    private fun chunk(id: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(ByteBuffer.allocate(4).putInt(body.size).array())
        out.write(body)
        if (body.size % 2 == 1) out.write(0)
        return out.toByteArray()
    }

    private fun list(type: String, vararg children: ByteArray): ByteArray =
        chunk("LIST", type.toByteArray(Charsets.ISO_8859_1) + children.fold(ByteArray(0)) { a, b -> a + b })

    private fun name(s: String): ByteArray = chunk("tdmn", s.toByteArray(Charsets.ISO_8859_1).copyOf(40))

    private fun utf8(id: String, s: String) = chunk(id, chunk("Utf8", s.toByteArray(Charsets.UTF_8)))

    private fun pard(label: String): ByteArray {
        val b = ByteArray(148)
        label.toByteArray(Charsets.ISO_8859_1).copyInto(b, 16)
        return chunk("pard", b)
    }

    private fun doubles(vararg v: Double): ByteArray {
        val bb = ByteBuffer.allocate(v.size * 8)
        v.forEach { bb.putDouble(it) }
        return bb.array()
    }

    private fun static(v: Double) = list("tdbs", chunk("cdat", doubles(v, 0.0, 0.0, 0.0, 0.0)))

    private fun keyed(timescale: Int, vararg keys: DoubleArray): ByteArray {
        val hdr = ByteBuffer.allocate(52).apply {
            putInt(0x00d00bee); putInt(0); putInt(keys.size); putInt(1); putInt(48); putInt(4)
        }.array()
        val data = ByteBuffer.allocate(keys.size * 48)
        keys.forEach { k ->
            data.putInt((k[0] * timescale).toInt())
            data.put(2); data.put(2); data.put(0); data.put(0)
            for (i in 1..5) data.putDouble(k[i])
        }
        return list("tdbs", list("list", chunk("lhd3", hdr), chunk("ldat", data.array())))
    }

    private fun preset(vararg body: ByteArray): ByteArray {
        val beso = ByteBuffer.allocate(56).apply {
            putInt(1); putInt(1); putInt(0); putInt(30720); putInt(30 * 65536); putInt(0)
            putShort(1080); putShort(1080)
        }.array()
        val content = list("besc", chunk("beso", beso), *body)
        val form = "FaFX".toByteArray(Charsets.ISO_8859_1) + content
        return "RIFX".toByteArray(Charsets.ISO_8859_1) + ByteBuffer.allocate(4).putInt(form.size).array() + form
    }

    private fun shakePreset(): ByteArray = preset(
        list(
            "sspc",
            utf8("fnam", "S_Shake"),
            list(
                "parT",
                name("S_Shake-0050"), pard("Amplitude"),
                name("S_Shake-0001"), pard("Style"), utf8("pdnm", "Normal|Twitchy|Jumpy"),
                name("S_Shake-0059"), pard("X Rand Amp"),
            ),
            list(
                "tdgp",
                name("S_Shake-0050"), keyed(30720, doubleArrayOf(0.0, 2.0, 0.0, 1.0 / 3, -10.0, 0.2), doubleArrayOf(0.5, 0.0, 4.0, 0.5, 0.0, 1.0 / 3)),
                name("S_Shake-0001"), static(2.0),
                name("S_Shake-0059"), static(40.0),
            ),
        ),
        list("sspc", utf8("fnam", "Mystery FX"), list("tdgp", name("Mystery-0001"), static(1.0))),
    )

    // endregion

    @Test
    fun readsEffectsSettingsAndKeyframes() {
        val p = Ffx.read(shakePreset())
        assertEquals(30.0, p.fps)
        assertEquals(1080, p.width)
        assertEquals(2, p.effects.size)
        val shake = p.effects[0]
        assertEquals("S_Shake", shake.matchName)
        val amp = assertNotNull(shake.param("Amplitude"))
        assertEquals(2, amp.keys.size)
        assertEquals(0.5, amp.keys[1].timeSec, 1e-9)
        assertEquals(-10.0, amp.keys[0].outSpeed, 1e-9)
        assertEquals(0.2, amp.keys[0].outInfluence, 1e-9)
        assertEquals("Twitchy", shake.param("Style")?.choice)
        assertEquals(40.0, shake.value("X Rand Amp", 0.0))
        assertEquals(0.5, p.animatedSpanSec, 1e-9)
    }

    @Test
    fun rejectsOtherFiles() {
        assertThrows(Ffx.FormatException::class.java) { Ffx.read("not a preset".toByteArray()) }
    }

    @Test
    fun convertsToVEffectsAndLogsMissing() {
        val conv = PresetImport.convert(Ffx.read(shakePreset()), newId = { "id" })
        assertEquals(1, conv.effects.size)
        val e = conv.effects[0]
        assertEquals(EffectType.V_SHAKE, e.type)
        assertEquals("v_Shake", e.type.label)
        assertEquals(1f, e.param("style"))
        assertEquals(40f, e.param("xRandAmp"))
        val kfs = e.keyframes["amplitude"].orEmpty()
        assertEquals(listOf(0L, 500_000L), kfs.map { it.timeUs })
        assertEquals(Easing.BEZIER, kfs[0].easing)
        assertEquals(-10f, kfs[0].outEase?.speed)
        assertEquals(1, conv.missingEffects.size)
        assertEquals("Mystery FX", conv.missingEffects[0].effect)
        assertEquals(500_000L, conv.spanUs)
    }

    @Test
    fun stretchingTimingScalesTimesAndSpeeds() {
        val conv = PresetImport.convert(Ffx.read(shakePreset()), newId = { "id" }, timeScale = 2.0)
        val kfs = conv.effects[0].keyframes["amplitude"].orEmpty()
        assertEquals(1_000_000L, kfs[1].timeUs)
        assertEquals(-5f, kfs[0].outEase?.speed)
    }

    @Test
    fun appliesAtPlayheadOnClipAndAsAdjustment() {
        val clip = MediaClip("c1", "u", "clip", startUs = 0, sourceDurationUs = 4_000_000)
        val project = Project(id = "p", name = "p", layers = listOf(Layer("main", "Main", LayerType.VIDEO, clips = listOf(clip), isMain = true)))
        val conv = PresetImport.convert(Ffx.read(shakePreset()), newId = { "e1" })
        val (onClip, id) = PresetImport.apply(project, conv, PresetTarget.OnClip("c1"), atUs = 1_000_000)
        assertEquals("c1", id)
        val e = (onClip.clip("c1") as MediaClip).effects.single()
        assertEquals(1_000_000L, e.keyframes["amplitude"]!!.first().timeUs)

        val (withAdj, adjId) = PresetImport.apply(project, conv, PresetTarget.NewAdjustment(1_000_000, 500_000), atUs = 1_000_000, newId = { "a1" })
        val adj = withAdj.clip(assertNotNull(adjId)) as EffectClip
        assertEquals(1_000_000L, adj.startUs)
        assertEquals(0L, adj.effects.single().keyframes["amplitude"]!!.first().timeUs)
    }

    @Test
    fun shakeBakeMovesAndIsDeterministic() {
        val e = Effect("s", EffectType.V_SHAKE).copy(params = EffectType.V_SHAKE.defaultParams() + ("motionBlur" to 0f))
        val a = MotionFx.bake(e, 250_000, 30.0, 9f / 16f)!!
        val b = MotionFx.bake(e, 250_000, 30.0, 9f / 16f)!!
        assertTrue(a.rows.contentEquals(b.rows))
        assertEquals(1, a.samples)
        val still = e.copy(params = e.params + ("amplitude" to 0f))
        assertTrue(MotionFx.bake(still, 250_000, 30.0, 1f)!!.isIdentity)
    }

    @Test
    fun retimeIntegratesSpeedCurve() {
        val e = Effect("r", EffectType.V_RETIME).withProperty("speed", AnimatableProperty(200f))
        assertEquals(2_000_000L, Retime.sourceTime(e, 1_000_000, 0, 1f), "double speed covers two seconds of source")
        val ramp = Effect("r", EffectType.V_RETIME).withProperty(
            "speed",
            AnimatableProperty(100f, listOf(Keyframe(0, 100f, Easing.LINEAR), Keyframe(1_000_000, 300f, Easing.LINEAR))),
        )
        val t = Retime.sourceTime(ramp, 1_000_000, 0, 1f)
        assertTrue(t in 1_990_000..2_010_000, "average 200% over one second: $t")
    }

    @Test
    fun recipeUsesRetimedSource() {
        val clip = MediaClip(
            "c1", "u", "clip", startUs = 0, sourceDurationUs = 10_000_000,
            effects = listOf(Effect("r", EffectType.V_RETIME).withProperty("speed", AnimatableProperty(50f))),
        )
        val project = Project(id = "p", name = "p", layers = listOf(Layer("main", "Main", LayerType.VIDEO, clips = listOf(clip), isMain = true)))
        val r = FrameRecipes.build(project, 2_000_000)
        val blend = assertNotNull(r.mainBlend)
        assertTrue(blend.retimed)
        assertEquals(1_000_000L, blend.sourceUs)
        assertTrue(r.effects.none { it.type == EffectType.V_RETIME })
        assertNotNull(r.withoutFrameBlend().mainBlend, "playback keeps drawing the retimed frame")
        assertNull(FrameRecipes.build(project.copy(layers = listOf(project.layers[0].copy(clips = listOf(clip.copy(effects = emptyList()))))), 0).mainBlend)
    }

    /**
     * Cross-check with real presets when a folder of them is given (VVFX_FFX_DIR): writes a
     * summary of every file for comparison with an independent reader.
     */
    @Test
    fun summarizesRealPresetsWhenAvailable() {
        val dir = System.getenv("VVFX_FFX_DIR")?.let(::File)?.takeIf { it.isDirectory } ?: return
        val out = StringBuilder()
        dir.listFiles { f -> f.name.endsWith(".ffx") }!!.sortedBy { it.name }.forEach { f ->
            val p = Ffx.read(f.readBytes())
            out.append("== ${f.name} fps=${"%.3f".format(p.fps)} size=${p.width}x${p.height}\n")
            p.effects.forEach { e ->
                out.append("  ${e.matchName} params=${e.params.size}\n")
                e.params.filter { it.isAnimated }.forEach { prm ->
                    out.append("    ${prm.name.ifBlank { prm.matchName }} keys=${prm.keys.joinToString { "%.4f@%.4g".format(it.timeSec, it.value) }}\n")
                }
            }
            p.layerProperties.forEach { prm -> out.append("  layer ${prm.matchName} keys=${prm.keys.joinToString { "%.4f@%.4g".format(it.timeSec, it.value) }}\n") }
            val conv = PresetImport.convert(p, newId = { "x" })
            out.append("  -> ${conv.mapped.joinToString { "${it.first}=>${it.second}" }}\n")
            conv.notes.forEach { out.append("  note ${if (it.missing) "MISSING" else "partial"} ${it.effect}: ${it.message}\n") }
        }
        File(System.getenv("VVFX_FFX_OUT") ?: "build/ffx-summary.txt").writeText(out.toString())
    }
}

private fun assertEquals(expected: Any?, actual: Any?, message: String? = null) =
    Assert.assertEquals(message, expected, actual)

private fun assertEquals(expected: Double, actual: Double, delta: Double) =
    Assert.assertEquals(expected, actual, delta)

private fun assertTrue(value: Boolean, message: String? = null) = Assert.assertTrue(message, value)

private fun <T : Any> assertNotNull(value: T?, message: String? = null): T {
    Assert.assertNotNull(message, value)
    return value!!
}

private fun assertNull(value: Any?) = Assert.assertNull(value)
