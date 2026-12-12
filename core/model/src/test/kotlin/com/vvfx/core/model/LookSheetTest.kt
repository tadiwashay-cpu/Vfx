package com.vvfx.core.model

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Not a check: renders the colour looks of a preset over a picture, side by side with the
 * original, so a look can be judged by eye. Runs only with VVFX_LOOK_FFX, VVFX_LOOK_SRC and
 * VVFX_LOOK_OUT set.
 */
class LookSheetTest {
    @Test
    fun renderSheet() {
        val ffx = System.getenv("VVFX_LOOK_FFX")
        val src = System.getenv("VVFX_LOOK_SRC")
        val out = System.getenv("VVFX_LOOK_OUT")
        assumeTrue(ffx != null && src != null && out != null)
        val looks = PresetImport.convert(Ffx.read(File(ffx!!).readBytes())).effects.filter { it.type == EffectType.V_LOOKS }.flatMap { e ->
            // VVFX_LOOK_ALT=1 adds the look again with its red curve read as the master curve.
            val red = Looks.curvePoints(e, "R")
            if (System.getenv("VVFX_LOOK_ALT") == "1" && red.isNotEmpty()) {
                listOf(e, e.copy(params = e.params + Looks.curveParams("R", emptyList()) + Looks.curveParams("M", red)))
            } else listOf(e)
        }
        val img = ImageIO.read(File(src!!))
        val w = img.width
        val h = img.height
        val sheet = BufferedImage(w * (looks.size + 1), h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) sheet.setRGB(x, y, img.getRGB(x, y))
        looks.forEachIndexed { k, e ->
            val lut = Looks.bake(e)?.lut
            val s = e.param("strength") / 100f
            for (y in 0 until h) for (x in 0 until w) {
                val p = img.getRGB(x, y)
                val c = floatArrayOf((p shr 16 and 255) / 255f, (p shr 8 and 255) / 255f, (p and 255) / 255f)
                val g = lut?.sample(c[0], c[1], c[2]) ?: c
                sheet.setRGB(w * (k + 1) + x, y, ColorMath.toArgb(FloatArray(3) { c[it] + (g[it] - c[it]) * s }))
            }
            println("look $k: " + e.type.params.filter { !it.hidden && e.param(it.key) != it.default }.joinToString { "${it.key}=${e.param(it.key)}" })
        }
        ImageIO.write(sheet, "png", File(out!!))
    }
}
