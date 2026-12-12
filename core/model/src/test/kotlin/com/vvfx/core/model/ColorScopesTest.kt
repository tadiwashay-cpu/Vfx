package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ColorScopesTest {

    /** A [width] x [height] frame whose pixel at (x, y) is [color] (r, g, b as 0..255). */
    private fun frame(width: Int, height: Int, color: (x: Int, y: Int) -> Triple<Int, Int, Int>): ByteArray {
        val out = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            val (r, g, b) = color(x, y)
            val o = (y * width + x) * 4
            out[o] = r.toByte()
            out[o + 1] = g.toByte()
            out[o + 2] = b.toByte()
            out[o + 3] = 255.toByte()
        }
        return out
    }

    private fun levelsOfColumn(counts: IntArray, x: Int): Map<Int, Int> =
        (0 until ColorScopes.LEVELS).mapNotNull { l -> counts[x * ColorScopes.LEVELS + l].takeIf { it > 0 }?.let { l to it } }.toMap()

    @Test
    fun lumaWaveformPutsEachColumnAtItsBrightness() {
        // Left column black, right column white.
        val f = frame(2, 5) { x, _ -> if (x == 0) Triple(0, 0, 0) else Triple(255, 255, 255) }
        val counts = ColorScopes.waveform(f, 2, 5)
        assertEquals(mapOf(0 to 5), levelsOfColumn(counts, 0))
        assertEquals(mapOf(ColorScopes.LEVELS - 1 to 5), levelsOfColumn(counts, 1))
    }

    @Test
    fun waveformCountsEveryPixelOnce() {
        val f = frame(7, 3) { x, y -> Triple(x * 30, y * 80, 128) }
        listOf(ColorScopes.LUMA, 0, 1, 2).forEach { ch ->
            assertEquals(21, ColorScopes.waveform(f, 7, 3, ch).sum())
        }
    }

    @Test
    fun paradeChannelsReadTheirOwnColour() {
        val f = frame(1, 1) { _, _ -> Triple(255, 128, 0) }
        assertEquals(mapOf(ColorScopes.LEVELS - 1 to 1), levelsOfColumn(ColorScopes.waveform(f, 1, 1, 0), 0))
        assertEquals(mapOf(64 to 1), levelsOfColumn(ColorScopes.waveform(f, 1, 1, 1), 0))
        assertEquals(mapOf(0 to 1), levelsOfColumn(ColorScopes.waveform(f, 1, 1, 2), 0))
    }

    @Test
    fun lumaUsesRec709Weights() {
        // Pure green is much brighter than pure blue on a luma waveform.
        assertEquals(0.7152f, ColorScopes.luma(0f, 1f, 0f), 1e-4f)
        assertEquals(0.0722f, ColorScopes.luma(0f, 0f, 1f), 1e-4f)
        assertEquals(1f, ColorScopes.luma(1f, 1f, 1f), 1e-4f)
    }

    @Test
    fun greysSitInTheMiddleOfTheVectorscope() {
        val size = 65
        val f = frame(3, 1) { x, _ -> Triple(x * 120, x * 120, x * 120) }
        val counts = ColorScopes.vectorscope(f, 3, 1, size)
        assertEquals(3, counts[32 * size + 32])
        assertEquals(3, counts.sum())
    }

    @Test
    fun vectorscopePutsRedUpAndBlueRight() {
        val size = 101
        val centre = 50f
        val (redCol, redRow) = ColorScopes.vectorPoint(1f, 0f, 0f, size)
        val (blueCol, blueRow) = ColorScopes.vectorPoint(0f, 0f, 1f, size)
        val (greenCol, greenRow) = ColorScopes.vectorPoint(0f, 1f, 0f, size)
        assertTrue("red is above the centre", redRow < centre)
        assertTrue("blue is right of the centre", blueCol > centre)
        assertTrue("green is below and left", greenRow > centre && greenCol < centre)
        // Full saturation primaries reach the edge on their own axis.
        assertEquals(0f, ColorScopes.vectorPoint(1f, 0f, 0f, size).second, 0.6f)
        assertEquals(size - 1f, blueCol, 0.6f)
        assertTrue("red leans away from blue", redCol < centre)
        assertTrue("blue leans away from red", blueRow > centre)
    }

    @Test
    fun vectorscopeCountsMatchVectorPoint() {
        val size = 33
        val f = frame(1, 1) { _, _ -> Triple(230, 160, 120) }
        val counts = ColorScopes.vectorscope(f, 1, 1, size)
        val (col, row) = ColorScopes.vectorPoint(230 / 255f, 160 / 255f, 120 / 255f, size)
        assertEquals(1, counts[Math.round(row) * size + Math.round(col)])
    }

    @Test
    fun histogramBinsEachChannel() {
        val f = frame(4, 1) { x, _ -> if (x < 3) Triple(255, 0, 0) else Triple(0, 0, 255) }
        val (r, g, b, l) = ColorScopes.histogram(f, 4, 1, 16).toList()
        assertEquals(3, r[15])
        assertEquals(1, r[0])
        assertEquals(4, g[0])
        assertEquals(1, b[15])
        assertEquals(4, l.sum())
        // Red's luma (0.21) lands near the bottom quarter.
        assertEquals(3, l[Math.round(0.2126f * 15)])
    }

    @Test
    fun shortBuffersAreReadSafely() {
        // A buffer smaller than width x height only counts the pixels it has.
        val f = frame(2, 1) { _, _ -> Triple(10, 10, 10) }
        assertEquals(2, ColorScopes.waveform(f, 4, 4).sum())
        assertEquals(2, ColorScopes.histogram(f, 4, 4, 8)[3].sum())
    }
}
