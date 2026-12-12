package com.vvfx.core.model

import kotlin.math.roundToInt

/**
 * Colour scope maths over a small RGBA frame (`width` x `height`, top row first): the counts the
 * scope view draws. Values are display values (what the screen shows), 0..1.
 */
object ColorScopes {
    /** Rows of a waveform: signal levels from 0 (bottom) to 100% (top). */
    const val LEVELS = 128

    /** Luma channel index for [waveform]. */
    const val LUMA = -1

    /** Rec. 709 luma of display values. */
    fun luma(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    /** Rec. 709 colour difference: blue (Cb) and red (Cr), each -0.5..0.5. */
    fun cb(r: Float, g: Float, b: Float): Float = (b - luma(r, g, b)) / 1.8556f

    fun cr(r: Float, g: Float, b: Float): Float = (r - luma(r, g, b)) / 1.5748f

    private inline fun forEachPixel(rgba: ByteArray, width: Int, height: Int, block: (x: Int, r: Float, g: Float, b: Float) -> Unit) {
        val n = minOf(width * height, rgba.size / 4)
        for (i in 0 until n) {
            val o = i * 4
            block(i % width, (rgba[o].toInt() and 0xFF) / 255f, (rgba[o + 1].toInt() and 0xFF) / 255f, (rgba[o + 2].toInt() and 0xFF) / 255f)
        }
    }

    private fun level(v: Float): Int = (v.coerceIn(0f, 1f) * (LEVELS - 1)).roundToInt()

    /**
     * Waveform of [channel] (0 red, 1 green, 2 blue, or [LUMA]): `counts[x * LEVELS + level]` is how
     * many pixels in image column x sit at that level.
     */
    fun waveform(rgba: ByteArray, width: Int, height: Int, channel: Int = LUMA): IntArray {
        val counts = IntArray(width * LEVELS)
        forEachPixel(rgba, width, height) { x, r, g, b ->
            val v = when (channel) {
                0 -> r
                1 -> g
                2 -> b
                else -> luma(r, g, b)
            }
            counts[x * LEVELS + level(v)]++
        }
        return counts
    }

    /**
     * Vectorscope: `counts[row * size + col]` over a [size] x [size] grid where columns run along
     * Cb (blue to the right) and rows along Cr (red up, row 0 at the top). The grid edge is ±0.5.
     */
    fun vectorscope(rgba: ByteArray, width: Int, height: Int, size: Int): IntArray {
        val counts = IntArray(size * size)
        val half = (size - 1) / 2f
        forEachPixel(rgba, width, height) { _, r, g, b ->
            val col = (half + cb(r, g, b) * 2f * half).roundToInt().coerceIn(0, size - 1)
            val row = (half - cr(r, g, b) * 2f * half).roundToInt().coerceIn(0, size - 1)
            counts[row * size + col]++
        }
        return counts
    }

    /** Where a colour lands on a [vectorscope] of [size]: (column, row). */
    fun vectorPoint(r: Float, g: Float, b: Float, size: Int): Pair<Float, Float> {
        val half = (size - 1) / 2f
        return (half + cb(r, g, b) * 2f * half) to (half - cr(r, g, b) * 2f * half)
    }

    /** Histograms with [bins] bins each, in order red, green, blue, luma. */
    fun histogram(rgba: ByteArray, width: Int, height: Int, bins: Int): Array<IntArray> {
        val out = Array(4) { IntArray(bins) }
        fun bin(v: Float) = (v.coerceIn(0f, 1f) * (bins - 1)).roundToInt()
        forEachPixel(rgba, width, height) { _, r, g, b ->
            out[0][bin(r)]++
            out[1][bin(g)]++
            out[2][bin(b)]++
            out[3][bin(luma(r, g, b))]++
        }
        return out
    }
}
