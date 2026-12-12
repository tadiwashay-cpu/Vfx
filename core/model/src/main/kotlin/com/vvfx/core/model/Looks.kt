package com.vvfx.core.model

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v_Looks, VVFX's colour look chain: Exposure, Shadows & Highlights, a 4-way colour corrector,
 * Hue & Saturation, a colour filter and curves, run in the order the look stores.
 *
 * Like the desktop look tools it is modelled on, the chain works on scene light: the incoming
 * Rec.709 picture is taken back through a filmic output curve (an ACES-style RRT/ODT fit) to scene
 * values, the tools run there, and the same filmic curve brings the result back. With every tool
 * neutral that round trip is the identity, but pushes now roll off the way film does: +2 stops of
 * exposure bends highlights into white instead of clipping them.
 *
 * Every tool is a per-pixel colour transform, so the whole chain is baked on the CPU into a 33³
 * lookup table ([bake]) that the renderer applies in one pass, whatever the number of tools.
 * Curves are the exception to the scene-light rule: they shape the displayed picture, as a curves
 * tool is expected to.
 */
object Looks {
    const val LUT_SIZE = 33

    /** The colour tools, in the order a v_Looks effect runs them unless it stores another order. */
    enum class Tool { EXPOSURE, SHADOWS, FOUR_WAY, HUE_SAT, FILTER, CURVES }

    /** Curve channels: the master curve runs first, then each colour's own. */
    val curveChannels = listOf("M", "R", "G", "B")
    const val MAX_CURVE_POINTS = 4

    /** Wheels of the 4-way corrector, by parameter prefix. */
    val wheels = listOf("s", "m", "h", "o")

    /** Stops a wheel at full brightness or full colour moves its range by. */
    private const val WHEEL_STOPS = 4.0
    private const val SHADOW_STOPS = 2.0

    private val LUMA = doubleArrayOf(0.2126, 0.7152, 0.0722)

    // region Parameters -----------------------------------------------------------------------------

    /** v_Looks parameters, shown and hidden (curve points and tool order have their own editor). */
    fun params(): List<ParamSpec> = buildList {
        add(ParamSpec("strength", "Strength", 0f, 100f, 100f))
        add(ParamSpec("exposure", "Exposure", -4f, 4f, 0f))
        add(ParamSpec("shadows", "Shadows", -1f, 1f, 0f))
        add(ParamSpec("highlights", "Highlights", -1f, 1f, 0f))
        for ((prefix, name) in wheels.zip(listOf("Shadows", "Midtones", "Highlights", "Offset"))) {
            add(ParamSpec("${prefix}Level", "$name level", -1f, 1f, 0f))
            add(ParamSpec("${prefix}Hue", "$name hue", 0f, 360f, 0f))
            add(ParamSpec("${prefix}Color", "$name color", 0f, 1f, 0f))
        }
        add(ParamSpec("hue", "Hue", -180f, 180f, 0f))
        add(ParamSpec("saturation", "Saturation", 0f, 200f, 100f))
        add(ParamSpec("filterHue", "Filter hue", 0f, 360f, 30f))
        add(ParamSpec("filterColor", "Filter color", 0f, 1f, 0.5f))
        add(ParamSpec("filterStrength", "Filter strength", -1f, 1f, 0f))
        add(ParamSpec("filterLuma", "Keep brightness", 0f, 1f, 1f, steps = 2))
        add(ParamSpec("order", "Tool order", 0f, (ORDERS - 1).toFloat(), 0f, steps = ORDERS, hidden = true))
        for (ch in curveChannels) {
            add(ParamSpec("c${ch}n", "$ch points", 0f, MAX_CURVE_POINTS.toFloat(), 0f, steps = MAX_CURVE_POINTS + 1, hidden = true))
            for (i in 1..MAX_CURVE_POINTS) {
                val x = i / (MAX_CURVE_POINTS + 1f)
                add(ParamSpec("c$ch${i}x", "$ch point $i x", 0f, 1f, x, hidden = true))
                add(ParamSpec("c$ch${i}y", "$ch point $i y", 0f, 1f, x, hidden = true))
            }
        }
    }

    private val ORDERS = (1..Tool.entries.size).fold(1) { a, b -> a * b }

    /** Number for [order] (a permutation of every tool) as stored in the "order" parameter. */
    fun orderCode(order: List<Tool>): Int {
        require(order.toSet().size == Tool.entries.size && order.size == Tool.entries.size) { "Order must list every tool once" }
        val left = Tool.entries.toMutableList()
        var code = 0
        for (t in order) {
            val i = left.indexOf(t)
            code = code * left.size + i
            left.removeAt(i)
        }
        return code
    }

    /** Inverse of [orderCode]; out-of-range codes give the default order. */
    fun order(code: Int): List<Tool> {
        if (code !in 0 until ORDERS) return Tool.entries
        val left = Tool.entries.toMutableList()
        val digits = IntArray(left.size)
        var c = code
        for (k in left.indices.reversed()) {
            val base = left.size - k
            digits[k] = c % base
            c /= base
        }
        return digits.map { left.removeAt(it) }
    }

    /** Curve points of [channel] ("M", "R", "G" or "B") as (x, y) pairs sorted by x, endpoints excluded. */
    fun curvePoints(e: Effect, channel: String): List<Pair<Float, Float>> {
        val n = e.param("c${channel}n").toInt().coerceIn(0, MAX_CURVE_POINTS)
        return (1..n).map { e.param("c$channel${it}x") to e.param("c$channel${it}y") }.sortedBy { it.first }
    }

    /** Parameter values that store [points] as [channel]'s curve (at most [MAX_CURVE_POINTS]). */
    fun curveParams(channel: String, points: List<Pair<Float, Float>>): Map<String, Float> {
        val pts = points.sortedBy { it.first }.take(MAX_CURVE_POINTS)
        val out = HashMap<String, Float>()
        out["c${channel}n"] = pts.size.toFloat()
        for (i in 1..MAX_CURVE_POINTS) {
            val p = pts.getOrNull(i - 1) ?: (i / (MAX_CURVE_POINTS + 1f)).let { it to it }
            out["c$channel${i}x"] = p.first.coerceIn(0f, 1f)
            out["c$channel${i}y"] = p.second.coerceIn(0f, 1f)
        }
        return out
    }

    // endregion

    // region Wheel colours --------------------------------------------------------------------------

    /**
     * A wheel's colour as offsets per channel (zero mean), from its hue (degrees) and amount
     * (0..1). Hue 0 is red, 120 green, 240 blue; amount 1 is the edge of the wheel.
     */
    fun wheelChroma(hueDeg: Double, amount: Double): DoubleArray {
        val a = Math.toRadians(hueDeg)
        val c = cos(a) * amount
        val s = sin(a) * amount
        // Unit vectors of the chroma plane (perpendicular to grey), scaled so amount 1 moves a
        // channel by at most 0.5 wheel units.
        val e1 = doubleArrayOf(2.0, -1.0, -1.0).map { it / sqrt(6.0) }
        val e2 = doubleArrayOf(0.0, 1.0, -1.0).map { it / sqrt(2.0) }
        val k = 0.5 / (2.0 / sqrt(6.0))
        return DoubleArray(3) { (c * e1[it] + s * e2[it]) * k }
    }

    /**
     * Wheel settings (level -1..1, hue degrees, amount 0..1) for a wheel stored as an RGB position
     * where 0.5 grey is neutral, as desktop colour correctors save them.
     */
    fun wheelFromRgb(r: Double, g: Double, b: Double): Triple<Float, Float, Float> {
        val o = doubleArrayOf(r - 0.5, g - 0.5, b - 0.5)
        val mean = o.average()
        val ch = DoubleArray(3) { o[it] - mean }
        val k = 0.5 / (2.0 / sqrt(6.0))
        val x = (ch[0] * 2 - ch[1] - ch[2]) / sqrt(6.0) / k
        val y = (ch[1] - ch[2]) / sqrt(2.0) / k
        val amount = hypot(x, y)
        val hue = if (amount < 1e-9) 0.0 else (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        return Triple((mean * 2).toFloat().coerceIn(-1f, 1f), hue.toFloat(), amount.toFloat().coerceIn(0f, 1f))
    }

    // endregion

    // region Baking ----------------------------------------------------------------------------------

    /** A v_Looks colour chain baked for the renderer. [key] identifies the table for texture caching. */
    class Bake(val key: String, val lut: CubeLut)

    private val cache = object : LinkedHashMap<String, Bake>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bake>?) = size > 8
    }

    /** The table for [e]'s colour tools (strength is applied by the renderer), or null when every tool is neutral. */
    fun bake(e: Effect): Bake? {
        if (isNeutral(e)) return null
        val key = e.type.params.filter { it.key != "strength" }.joinToString(",") { "%.5f".format(e.param(it.key)) }
        synchronized(cache) { cache[key]?.let { return it } }
        val chain = Chain(e)
        val n = LUT_SIZE
        val data = FloatArray(n * n * n * 3)
        val c = DoubleArray(3)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            c[0] = r / (n - 1.0)
            c[1] = g / (n - 1.0)
            c[2] = b / (n - 1.0)
            chain.apply(c)
            val i = ((b * n + g) * n + r) * 3
            data[i] = c[0].toFloat()
            data[i + 1] = c[1].toFloat()
            data[i + 2] = c[2].toFloat()
        }
        val bake = Bake(key.hashCode().toString(16) + "-" + key.length, CubeLut(n, data))
        synchronized(cache) { cache[key] = bake }
        return bake
    }

    /** [e]'s chain applied to one display colour (0..1 each), without the table; used by tests and previews. */
    fun applyExact(e: Effect, rgb: FloatArray): FloatArray {
        val c = DoubleArray(3) { rgb[it].toDouble() }
        Chain(e).apply(c)
        val s = e.param("strength") / 100.0
        return FloatArray(3) { (rgb[it] + (c[it] - rgb[it]) * s).toFloat() }
    }

    fun isNeutral(e: Effect): Boolean =
        e.param("exposure") == 0f && e.param("shadows") == 0f && e.param("highlights") == 0f &&
            wheels.all { e.param("${it}Level") == 0f && e.param("${it}Color") == 0f } &&
            e.param("hue") == 0f && e.param("saturation") == 100f && e.param("filterStrength") == 0f &&
            curveChannels.all { ch -> curvePoints(e, ch).all { abs(it.first - it.second) < 1e-6f } }

    /** One look's tools, ready to run on display colours. */
    private class Chain(e: Effect) {
        private val order = order(e.param("order").toInt())
        private val exposure = 2.0.pow(e.param("exposure").toDouble())
        private val shadows = e.param("shadows").toDouble()
        private val highlights = e.param("highlights").toDouble()
        /** Per wheel (shadows, midtones, highlights, offset): stops added to each channel. */
        private val wheelStops = wheels.map { w ->
            val chroma = wheelChroma(e.param("${w}Hue").toDouble(), e.param("${w}Color").toDouble())
            val level = e.param("${w}Level") / 2.0
            DoubleArray(3) { (level + chroma[it]) * WHEEL_STOPS }
        }
        private val wheelsOn = wheelStops.any { s -> s.any { it != 0.0 } }
        private val sat = e.param("saturation") / 100.0
        private val hueMatrix = hueRotation(e.param("hue").toDouble())
        private val hueOn = e.param("hue") != 0f
        private val filter: DoubleArray? = e.param("filterStrength").toDouble().takeIf { it != 0.0 }?.let { s ->
            val rgb = ColorMath.hsvToRgb(e.param("filterHue") / 360f, e.param("filterColor").coerceIn(0f, 1f), 1f).map { it.toDouble() }
            val l = rgb.indices.sumOf { rgb[it] * LUMA[it] }.coerceAtLeast(1e-6)
            val gel = if (e.param("filterLuma") >= 0.5f) rgb.map { it / l } else rgb
            DoubleArray(3) { if (s >= 0) 1 + (gel[it] - 1) * s else 1 + (1 / gel[it].coerceAtLeast(1e-3) - 1) * -s }
        }
        private val curves: List<MonotoneCurve?> = curveChannels.map { ch ->
            val pts = curvePoints(e, ch)
            if (pts.all { abs(it.first - it.second) < 1e-6f }) null else MonotoneCurve(pts)
        }

        fun apply(c: DoubleArray) {
            toScene(c)
            for (t in order) when (t) {
                Tool.EXPOSURE -> if (exposure != 1.0) for (i in 0..2) c[i] *= exposure
                Tool.SHADOWS -> if (shadows != 0.0 || highlights != 0.0) shadowsHighlights(c)
                Tool.FOUR_WAY -> if (wheelsOn) fourWay(c)
                Tool.HUE_SAT -> hueSat(c)
                Tool.FILTER -> filter?.let { f -> for (i in 0..2) c[i] *= f[i] }
                Tool.CURVES -> if (curves.any { it != null }) {
                    toDisplay(c)
                    curves[0]?.let { m -> for (i in 0..2) c[i] = m(c[i]) }
                    for (i in 0..2) curves[i + 1]?.let { c[i] = it(c[i]) }
                    toScene(c)
                }
            }
            toDisplay(c)
        }

        private fun stopsOf(c: DoubleArray): Double {
            val l = (c[0] * LUMA[0] + c[1] * LUMA[1] + c[2] * LUMA[2]).coerceAtLeast(1e-6)
            return ln(l / MID_GREY) / LN2
        }

        private fun shadowsHighlights(c: DoubleArray) {
            val x = stopsOf(c)
            val stops = shadows * SHADOW_STOPS * (1 - smooth(-5.0, 0.5, x)) + highlights * SHADOW_STOPS * smooth(-0.5, 4.0, x)
            val k = 2.0.pow(stops)
            for (i in 0..2) c[i] *= k
        }

        private fun fourWay(c: DoubleArray) {
            val x = stopsOf(c)
            val ws = 1 - smooth(-5.0, 0.0, x)
            val wh = smooth(0.0, 5.0, x)
            val wm = (1 - ws - wh).coerceAtLeast(0.0)
            val w = doubleArrayOf(ws, wm, wh, 1.0)
            for (i in 0..2) {
                var stops = 0.0
                for (k in 0..3) stops += w[k] * wheelStops[k][i]
                c[i] *= 2.0.pow(stops)
            }
        }

        private fun hueSat(c: DoubleArray) {
            if (hueOn) {
                val r = c[0]
                val g = c[1]
                val b = c[2]
                for (i in 0..2) c[i] = hueMatrix[i * 3] * r + hueMatrix[i * 3 + 1] * g + hueMatrix[i * 3 + 2] * b
            }
            if (sat != 1.0) {
                val l = c[0] * LUMA[0] + c[1] * LUMA[1] + c[2] * LUMA[2]
                for (i in 0..2) c[i] = l + (c[i] - l) * sat
            }
        }
    }

    /** Rotation about the grey axis that keeps Rec.709 luminance, as a row-major 3x3. */
    private fun hueRotation(deg: Double): DoubleArray {
        val a = Math.toRadians(deg)
        val cs = cos(a)
        val sn = sin(a)
        val (lr, lg, lb) = LUMA.toList()
        // The usual luminance-preserving hue rotation (as in common colour-matrix filters).
        return doubleArrayOf(
            lr + cs * (1 - lr) + sn * -lr, lg + cs * -lg + sn * -lg, lb + cs * -lb + sn * (1 - lb),
            lr + cs * -lr + sn * 0.143, lg + cs * (1 - lg) + sn * 0.140, lb + cs * -lb + sn * -0.283,
            lr + cs * -lr + sn * -(1 - lr), lg + cs * -lg + sn * lg, lb + cs * (1 - lb) + sn * lb,
        )
    }

    private fun smooth(e0: Double, e1: Double, x: Double): Double {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
        return t * t * (3 - 2 * t)
    }

    private const val MID_GREY = 0.18
    private val LN2 = ln(2.0)

    // endregion

    // region Filmic round trip ---------------------------------------------------------------------

    // ACES RRT+ODT fit (sRGB primaries), as widely used in real-time rendering.
    private val IN = doubleArrayOf(0.59719, 0.35458, 0.04823, 0.07600, 0.90834, 0.01566, 0.02840, 0.13383, 0.83777)
    private val OUT = doubleArrayOf(1.60475, -0.53108, -0.07367, -0.10208, 1.10813, -0.00605, -0.00327, -0.07276, 1.07602)
    private val IN_INV = invert(IN)
    private val OUT_INV = invert(OUT)
    private val FIT_MAX = 1 / 0.983729

    private fun fit(v: Double) = (v * (v + 0.0245786) - 0.000090537) / (v * (0.983729 * v + 0.4329510) + 0.238081)

    private fun fitInverse(y0: Double): Double {
        val y = y0.coerceIn(fit(0.0), FIT_MAX - 1e-6)
        val a = 1 - 0.983729 * y
        val b = 0.0245786 - 0.4329510 * y
        val c = -(0.000090537 + 0.238081 * y)
        return ((-b + sqrt(b * b - 4 * a * c)) / (2 * a)).coerceAtLeast(0.0)
    }

    /** Display (sRGB-encoded) colour to scene light, in place. */
    internal fun toScene(c: DoubleArray) {
        for (i in 0..2) c[i] = srgbToLinear(c[i].coerceIn(0.0, 1.0))
        mul(OUT_INV, c)
        for (i in 0..2) c[i] = fitInverse(c[i])
        mul(IN_INV, c)
    }

    /** Scene light to display colour (sRGB-encoded, 0..1), in place. */
    internal fun toDisplay(c: DoubleArray) {
        // Saturated colours sit slightly outside the scene primaries (negative values); they are
        // kept so the round trip stays exact.
        mul(IN, c)
        for (i in 0..2) c[i] = fit(c[i])
        mul(OUT, c)
        for (i in 0..2) c[i] = linearToSrgb(c[i].coerceIn(0.0, 1.0))
    }

    private fun srgbToLinear(v: Double) = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    private fun linearToSrgb(v: Double) = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055

    private fun mul(m: DoubleArray, c: DoubleArray) {
        val r = c[0]
        val g = c[1]
        val b = c[2]
        c[0] = m[0] * r + m[1] * g + m[2] * b
        c[1] = m[3] * r + m[4] * g + m[5] * b
        c[2] = m[6] * r + m[7] * g + m[8] * b
    }

    private fun invert(m: DoubleArray): DoubleArray {
        val (a, b, c, d, e, f, g, h, i) = m.toList()
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }

    private operator fun <T> List<T>.component6() = this[5]
    private operator fun <T> List<T>.component7() = this[6]
    private operator fun <T> List<T>.component8() = this[7]
    private operator fun <T> List<T>.component9() = this[8]

    // endregion
}

/**
 * A smooth curve through (0,0), the given points and (1,1) that never turns back on itself
 * (monotone cubic, Fritsch–Carlson), as curves tools draw them. Points are (x, y) in 0..1.
 */
class MonotoneCurve(points: List<Pair<Float, Float>>) {
    private val xs: DoubleArray
    private val ys: DoubleArray
    private val ms: DoubleArray

    init {
        val pts = (listOf(0f to 0f) + points.sortedBy { it.first } + listOf(1f to 1f))
            .fold(ArrayList<Pair<Float, Float>>()) { acc, p ->
                // Points closer than 1% in x would make a cliff; keep the first.
                if (acc.isEmpty() || p.first - acc.last().first > 0.01f) acc.add(p)
                acc
            }
        xs = DoubleArray(pts.size) { pts[it].first.toDouble() }
        ys = DoubleArray(pts.size) { pts[it].second.toDouble().coerceIn(0.0, 1.0) }
        val n = xs.size
        val d = DoubleArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
        ms = DoubleArray(n)
        ms[0] = d[0]
        ms[n - 1] = d[n - 2]
        for (k in 1 until n - 1) ms[k] = if (d[k - 1] * d[k] <= 0) 0.0 else (d[k - 1] + d[k]) / 2
        for (k in 0 until n - 1) {
            if (d[k] == 0.0) {
                ms[k] = 0.0
                ms[k + 1] = 0.0
                continue
            }
            val a = ms[k] / d[k]
            val b = ms[k + 1] / d[k]
            val s = a * a + b * b
            if (s > 9) {
                val t = 3 / sqrt(s)
                ms[k] = t * a * d[k]
                ms[k + 1] = t * b * d[k]
            }
        }
    }

    operator fun invoke(x0: Double): Double {
        val x = x0.coerceIn(0.0, 1.0)
        var k = 0
        while (k < xs.size - 2 && x > xs[k + 1]) k++
        val h = xs[k + 1] - xs[k]
        val t = (x - xs[k]) / h
        val t2 = t * t
        val t3 = t2 * t
        val y = (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * h * ms[k] + (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * h * ms[k + 1]
        return min(1.0, max(0.0, y))
    }
}
