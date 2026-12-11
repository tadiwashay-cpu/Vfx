package com.vvfx.core.model

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Not a check: writes warp bakes for a run of frames as JSON so they can be rendered through the
 * shader outside Android. Runs only when VVFX_BAKE_DUMP names an output file.
 */
class WarpDumpTest {
    @Test fun dump() {
        val out = System.getenv("VVFX_BAKE_DUMP")
        assumeTrue(out != null)
        val fps = (System.getenv("VVFX_BAKE_FPS") ?: "30").toDouble()
        val frames = (System.getenv("VVFX_BAKE_FRAMES") ?: "48").toInt()
        val params = (System.getenv("VVFX_BAKE_PARAMS") ?: "").split(',').filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=').toFloat() }
        val type = EffectType.valueOf(System.getenv("VVFX_BAKE_TYPE") ?: "V_TWITCH")
        var e = Effect("fx", type)
        params.forEach { (k, v) -> e = e.copy(params = e.params + (k to v)) }
        val sb = StringBuilder("[")
        for (i in 0 until frames) {
            val us = (i * 1_000_000.0 / fps).toLong()
            val b = MotionFx.bake(e, us, fps, 1f)!!
            if (i > 0) sb.append(',')
            sb.append("{\"rows\":[").append(b.rows.joinToString(",")).append("],\"samples\":").append(b.samples)
                .append(",\"split\":").append(if (b.rgbSplit) 1 else 0).append(",\"wrap\":").append(b.wrap)
                .append(",\"gain\":[").append(b.gain.joinToString(",")).append("],\"tint\":[").append(b.tint.joinToString(","))
                .append("],\"tintMix\":").append(b.tintMix).append('}')
        }
        File(out!!).writeText(sb.append(']').toString())
    }
}
