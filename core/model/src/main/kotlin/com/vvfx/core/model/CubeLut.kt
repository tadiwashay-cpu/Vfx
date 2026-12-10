package com.vvfx.core.model

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * A 3D color lookup table. [data] holds `size³` RGB triples in .cube order: red varies fastest,
 * then green, then blue.
 */
class CubeLut(
    val size: Int,
    val data: FloatArray,
    val title: String = "",
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
) {
    init {
        require(size in 2..256) { "LUT size $size out of range" }
        require(data.size == size * size * size * 3) { "LUT data has ${data.size} values, expected ${size * size * size * 3}" }
    }

    private fun index(r: Int, g: Int, b: Int): Int = ((b * size + g) * size + r) * 3

    /** Trilinear lookup of a 0..1 color. */
    fun sample(r: Float, g: Float, b: Float): FloatArray {
        val n = size - 1
        fun norm(v: Float, c: Int) = ((v - domainMin[c]) / (domainMax[c] - domainMin[c])).coerceIn(0f, 1f) * n
        val fr = norm(r, 0)
        val fg = norm(g, 1)
        val fb = norm(b, 2)
        val r0 = floor(fr).toInt().coerceIn(0, n)
        val g0 = floor(fg).toInt().coerceIn(0, n)
        val b0 = floor(fb).toInt().coerceIn(0, n)
        val r1 = min(r0 + 1, n)
        val g1 = min(g0 + 1, n)
        val b1 = min(b0 + 1, n)
        val dr = fr - r0
        val dg = fg - g0
        val db = fb - b0
        val out = FloatArray(3)
        for (c in 0..2) {
            val c000 = data[index(r0, g0, b0) + c]
            val c100 = data[index(r1, g0, b0) + c]
            val c010 = data[index(r0, g1, b0) + c]
            val c110 = data[index(r1, g1, b0) + c]
            val c001 = data[index(r0, g0, b1) + c]
            val c101 = data[index(r1, g0, b1) + c]
            val c011 = data[index(r0, g1, b1) + c]
            val c111 = data[index(r1, g1, b1) + c]
            val c00 = c000 + (c100 - c000) * dr
            val c10 = c010 + (c110 - c010) * dr
            val c01 = c001 + (c101 - c001) * dr
            val c11 = c011 + (c111 - c011) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            out[c] = c0 + (c1 - c0) * db
        }
        return out
    }

    /**
     * Packs the lattice into a 2D RGBA8 image `size*size` wide and `size` tall: blue slice `b`
     * occupies columns `b*size .. b*size+size-1`, red runs along x within a slice, green along y.
     * This is the layout the LUT shader samples.
     */
    fun toPackedArgb(): IntArray {
        val w = size * size
        val out = IntArray(w * size)
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val i = index(r, g, b)
            out[g * w + b * size + r] = ColorMath.toArgb(floatArrayOf(data[i], data[i + 1], data[i + 2]))
        }
        return out
    }

    companion object {
        /** Parses Adobe/Resolve `.cube` text (3D LUTs only). */
        fun parse(text: String): CubeLut {
            var size = -1
            var title = ""
            val min = floatArrayOf(0f, 0f, 0f)
            val max = floatArrayOf(1f, 1f, 1f)
            val values = ArrayList<Float>(33 * 33 * 33 * 3)
            text.lineSequence().forEachIndexed { lineNo, raw ->
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEachIndexed
                val parts = line.split(Regex("\\s+"))
                when (parts[0].uppercase()) {
                    "TITLE" -> title = line.substringAfter(' ').trim().trim('"')
                    "LUT_3D_SIZE" -> size = parts.getOrNull(1)?.toIntOrNull() ?: throw LutParseException("Bad LUT_3D_SIZE on line ${lineNo + 1}")
                    "LUT_1D_SIZE" -> throw LutParseException("1D LUTs are not supported")
                    "DOMAIN_MIN" -> for (i in 0..2) min[i] = parts.getOrNull(i + 1)?.toFloatOrNull() ?: 0f
                    "DOMAIN_MAX" -> for (i in 0..2) max[i] = parts.getOrNull(i + 1)?.toFloatOrNull() ?: 1f
                    "LUT_3D_INPUT_RANGE" -> {
                        val lo = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                        val hi = parts.getOrNull(2)?.toFloatOrNull() ?: 1f
                        for (i in 0..2) { min[i] = lo; max[i] = hi }
                    }
                    else -> {
                        if (parts.size < 3) throw LutParseException("Unexpected content on line ${lineNo + 1}: $line")
                        for (i in 0..2) {
                            values += parts[i].toFloatOrNull()
                                ?: throw LutParseException("Unexpected content on line ${lineNo + 1}: $line")
                        }
                    }
                }
            }
            if (size < 2) throw LutParseException("Missing LUT_3D_SIZE")
            if (values.size != size * size * size * 3) {
                throw LutParseException("Expected ${size * size * size} entries, found ${values.size / 3}")
            }
            return CubeLut(size, values.toFloatArray(), title, min, max)
        }

        /** Builds a LUT by evaluating [transform] on every lattice point. */
        fun generate(size: Int = 33, title: String = "", transform: (FloatArray) -> FloatArray): CubeLut {
            val data = FloatArray(size * size * size * 3)
            val n = (size - 1).toFloat()
            var i = 0
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                val out = transform(floatArrayOf(r / n, g / n, b / n))
                data[i++] = out[0].coerceIn(0f, 1f)
                data[i++] = out[1].coerceIn(0f, 1f)
                data[i++] = out[2].coerceIn(0f, 1f)
            }
            return CubeLut(size, data, title)
        }

        fun identity(size: Int = 17): CubeLut = generate(size, "Identity") { it }
    }
}

class LutParseException(message: String) : Exception(message)

/** The six looks that ship with VVFX, generated procedurally so no asset files are needed. */
enum class BuiltInLut(val label: String) {
    CINEMATIC("Cinematic"),
    WARM("Warm"),
    COLD("Cold"),
    BW("B&W"),
    FADE("Fade"),
    PUNCHY("Punchy");

    fun generate(size: Int = 33): CubeLut = CubeLut.generate(size, label) { c -> apply(c) }

    /** The look applied to a single 0..1 color. */
    fun apply(c: FloatArray): FloatArray {
        val l = ColorMath.luma(c[0], c[1], c[2])
        return when (this) {
            CINEMATIC -> {
                // Teal shadows, warm highlights, gentle S-curve.
                val s = sCurve(l, 1.15f)
                val shadow = 1f - smoothstep(0f, 0.55f, l)
                val high = smoothstep(0.45f, 1f, l)
                val r = c[0] + (s - l) - 0.06f * shadow + 0.07f * high
                val g = c[1] + (s - l) + 0.01f * shadow + 0.02f * high
                val b = c[2] + (s - l) + 0.08f * shadow - 0.06f * high
                saturate(floatArrayOf(r, g, b), 0.9f)
            }
            WARM -> floatArrayOf(c[0] * 1.08f + 0.02f, c[1] * 1.01f + 0.01f, c[2] * 0.88f)
            COLD -> floatArrayOf(c[0] * 0.9f, c[1] * 1.0f + 0.01f, c[2] * 1.1f + 0.03f)
            BW -> {
                val v = sCurve(0.3f * c[0] + 0.59f * c[1] + 0.11f * c[2], 1.1f)
                floatArrayOf(v, v, v)
            }
            FADE -> {
                // Lifted blacks, compressed whites, slightly desaturated.
                val d = saturate(c, 0.75f)
                FloatArray(3) { 0.08f + d[it] * 0.86f }
            }
            PUNCHY -> saturate(FloatArray(3) { sCurve(c[it], 1.3f) }, 1.3f)
        }
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun sCurve(x: Float, strength: Float): Float {
        val v = x.coerceIn(0f, 1f)
        val k = max(0.01f, strength)
        return if (v < 0.5f) 0.5f * (2f * v).pow(k) else 1f - 0.5f * (2f * (1f - v)).pow(k)
    }

    private fun saturate(c: FloatArray, amount: Float): FloatArray {
        val l = ColorMath.luma(c[0], c[1], c[2])
        return FloatArray(3) { l + (c[it] - l) * amount }
    }
}
