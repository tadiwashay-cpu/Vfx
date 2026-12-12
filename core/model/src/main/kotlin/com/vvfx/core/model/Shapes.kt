package com.vvfx.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

@Serializable
enum class ShapeKind(val label: String) {
    RECTANGLE("Rectangle"),
    ELLIPSE("Ellipse"),
    POLYGON("Polygon"),
    STAR("Star"),
    PATH("Path"),
}

@Serializable
enum class FillKind(val label: String) { SOLID("Solid"), LINEAR("Linear"), RADIAL("Radial") }

@Serializable
enum class LineCap(val label: String) { BUTT("Butt"), ROUND("Round"), SQUARE("Square") }

@Serializable
enum class LineJoin(val label: String) { MITER("Miter"), ROUND("Round"), BEVEL("Bevel") }

/** Operators that change a shape's path, applied in list order (like an After Effects group's contents). */
@Serializable
enum class ShapeOpType(val label: String, val params: List<ParamSpec>) {
    TRIM(
        "Trim paths",
        listOf(ParamSpec("start", "Start", 0f, 100f, 0f), ParamSpec("end", "End", 0f, 100f, 100f), ParamSpec("offset", "Offset", -1440f, 1440f, 0f)),
    ),
    REPEATER(
        "Repeater",
        listOf(
            ParamSpec("copies", "Copies", 1f, 60f, 3f),
            ParamSpec("offset", "Offset", -30f, 30f, 0f),
            ParamSpec("x", "Position X", -2000f, 2000f, 150f),
            ParamSpec("y", "Position Y", -2000f, 2000f, 0f),
            ParamSpec("scale", "Scale", 0f, 400f, 100f),
            ParamSpec("rotation", "Rotation", -360f, 360f, 0f),
            ParamSpec("startOpacity", "Start opacity", 0f, 100f, 100f),
            ParamSpec("endOpacity", "End opacity", 0f, 100f, 100f),
        ),
    ),
    ROUND_CORNERS("Round corners", listOf(ParamSpec("radius", "Radius", 0f, 1000f, 40f))),
    OFFSET("Offset paths", listOf(ParamSpec("amount", "Amount", -400f, 400f, 20f))),
    WIGGLE(
        "Wiggle paths",
        listOf(
            ParamSpec("size", "Size", 0f, 400f, 20f),
            ParamSpec("detail", "Detail", 0.1f, 40f, 6f),
            ParamSpec("wps", "Wiggles / second", 0f, 20f, 2f),
            ParamSpec("correlation", "Correlation", 0f, 100f, 50f),
        ),
    ),
    ZIG_ZAG(
        "Zig zag",
        listOf(
            ParamSpec("size", "Size", 0f, 400f, 14f),
            ParamSpec("ridges", "Ridges per segment", 0f, 100f, 8f),
            ParamSpec("smooth", "Points", 0f, 1f, 0f, steps = 2),
        ),
    ),
    TWIST("Twist", listOf(ParamSpec("angle", "Angle", -1440f, 1440f, 90f))),
    PUCKER_BLOAT("Pucker & bloat", listOf(ParamSpec("amount", "Amount", -100f, 100f, 30f))),
}

@Serializable
data class ShapeOp(
    val id: String,
    val type: ShapeOpType,
    val params: AnimParams = AnimParams(),
    val enabled: Boolean = true,
) {
    fun spec(key: String): ParamSpec = type.params.firstOrNull { it.key == key } ?: ParamSpec(key, key, -1000f, 1000f, 0f)
    fun value(key: String, localUs: Long): Float = params.valueAt(spec(key), localUs)
    fun property(key: String): AnimatableProperty = params.property(spec(key))
    fun withProperty(key: String, p: AnimatableProperty): ShapeOp = copy(params = params.with(key, p))
}

/**
 * One piece of a shape layer: a path (a rectangle, ellipse, polygon, star or a drawn path) with
 * its own fill, stroke, operators and transform, like a group in an After Effects shape layer.
 * Sizes and positions are in reference pixels (1080 on the canvas short side), from the layer
 * centre, +y down. A drawn [path] lives in the layer frame (0..1, y down), like a mask.
 */
@Serializable
data class ShapeItem(
    val id: String,
    val name: String,
    val kind: ShapeKind,
    val path: MaskPath? = null,
    val pathKeys: List<PathKeyframe> = emptyList(),
    val params: AnimParams = AnimParams(),
    val fill: Boolean = true,
    val fillKind: FillKind = FillKind.SOLID,
    val fillColor: Int = 0xFFFFFFFF.toInt(),
    val fillColor2: Int = 0xFF000000.toInt(),
    val stroke: Boolean = false,
    val strokeColor: Int = 0xFFFFFFFF.toInt(),
    val cap: LineCap = LineCap.ROUND,
    val join: LineJoin = LineJoin.ROUND,
    val ops: List<ShapeOp> = emptyList(),
    val visible: Boolean = true,
) {
    fun spec(key: String): ParamSpec = Shapes.specs(kind).firstOrNull { it.key == key } ?: ParamSpec(key, key, -1000f, 1000f, 0f)
    fun value(key: String, localUs: Long): Float = params.valueAt(spec(key), localUs)
    fun property(key: String): AnimatableProperty = params.property(spec(key))
    fun withProperty(key: String, p: AnimatableProperty): ShapeItem = copy(params = params.with(key, p))

    fun pathAt(localUs: Long): MaskPath? {
        val keys = pathKeys
        if (keys.isEmpty()) return path
        if (localUs <= keys.first().timeUs) return keys.first().path
        if (localUs >= keys.last().timeUs) return keys.last().path
        val i = keys.indexOfLast { it.timeUs <= localUs }
        val a = keys[i]
        val b = keys[i + 1]
        val span = (b.timeUs - a.timeUs).toFloat()
        if (span <= 0f) return b.path
        val easing = if (a.easing == Easing.BEZIER) Easing.LINEAR else a.easing
        return a.path.lerp(b.path, easing.apply((localUs - a.timeUs) / span))
    }

    fun pathKeyNear(localUs: Long): PathKeyframe? =
        pathKeys.firstOrNull { abs(it.timeUs - localUs) <= AnimatableProperty.KEYFRAME_TOLERANCE_US }

    val isAnimated: Boolean get() = params.isAnimated || pathKeys.isNotEmpty() || ops.any { it.params.isAnimated }
}

/** Shape layer clip: vector shapes drawn in the layer's own frame, placed by its transform. */
@Serializable
@SerialName("shape")
data class ShapeClip(
    override val id: String,
    override val startUs: Long,
    override val durationUs: Long,
    val name: String = "Shape",
    /** Top first, like layers: the first item is drawn over the others. */
    val items: List<ShapeItem> = emptyList(),
    val transform: Transform = Transform(),
    val parentId: String? = null,
    val grade: ColorGrade = ColorGrade(),
    val effects: List<Effect> = emptyList(),
    val masks: List<Mask> = emptyList(),
    val blendMode: BlendMode = BlendMode.NORMAL,
) : Clip {
    override val displayName: String get() = name
    override fun withStart(startUs: Long): Clip = copy(startUs = startUs)
}

/** One flattened path, in reference pixels from the layer centre, +y down: x0, y0, x1, y1, ... */
class ShapePoly(val points: FloatArray, val closed: Boolean) {
    val size: Int get() = points.size / 2
    override fun equals(other: Any?): Boolean = other is ShapePoly && closed == other.closed && points.contentEquals(other.points)
    override fun hashCode(): Int = points.contentHashCode() * 31 + closed.hashCode()
}

/** A shape item resolved for one frame: its paths and how to paint them. */
data class ShapeDrawItem(
    val polys: List<ShapePoly>,
    /** ARGB fill with opacity applied, or null for no fill. */
    val fill: Int?,
    val fillKind: FillKind = FillKind.SOLID,
    val fillColor2: Int = 0,
    /** Gradient: start and end points (linear), or centre and a point on the rim (radial). */
    val gradient: FloatArray? = null,
    val stroke: Int?,
    val strokeWidth: Float = 0f,
    val cap: LineCap = LineCap.ROUND,
    val join: LineJoin = LineJoin.ROUND,
    /** Dash and gap lengths; empty for a solid line. */
    val dashes: FloatArray? = null,
    val dashOffset: Float = 0f,
) {
    override fun equals(other: Any?): Boolean = other is ShapeDrawItem && polys == other.polys && fill == other.fill &&
        fillKind == other.fillKind && fillColor2 == other.fillColor2 && (gradient?.contentEquals(other.gradient ?: FloatArray(0)) ?: (other.gradient == null)) &&
        stroke == other.stroke && strokeWidth == other.strokeWidth && cap == other.cap && join == other.join &&
        (dashes?.contentEquals(other.dashes ?: FloatArray(0)) ?: (other.dashes == null)) && dashOffset == other.dashOffset

    override fun hashCode(): Int = (polys.hashCode() * 31 + (fill ?: 0)) * 31 + (stroke ?: 0)
}

/** A shape layer resolved for one frame, bottom item first. */
data class ShapeDraw(val items: List<ShapeDrawItem>)

object Shapes {

    // region Parameters

    val RECTANGLE = listOf(
        ParamSpec("w", "Width", 0f, 4000f, 500f),
        ParamSpec("h", "Height", 0f, 4000f, 500f),
        ParamSpec("round", "Roundness", 0f, 2000f, 0f),
    )
    val ELLIPSE = listOf(ParamSpec("w", "Width", 0f, 4000f, 500f), ParamSpec("h", "Height", 0f, 4000f, 500f))
    val POLYGON = listOf(
        ParamSpec("points", "Points", 3f, 40f, 6f),
        ParamSpec("radius", "Radius", 0f, 3000f, 280f),
        ParamSpec("outerRound", "Roundness", 0f, 100f, 0f),
    )
    val STAR = listOf(
        ParamSpec("points", "Points", 3f, 40f, 5f),
        ParamSpec("radius", "Outer radius", 0f, 3000f, 300f),
        ParamSpec("inner", "Inner radius", 0f, 3000f, 130f),
        ParamSpec("outerRound", "Outer roundness", 0f, 100f, 0f),
        ParamSpec("innerRound", "Inner roundness", 0f, 100f, 0f),
    )
    val FILL = listOf(
        ParamSpec("fillOpacity", "Opacity", 0f, 100f, 100f),
        ParamSpec("gAngle", "Angle", -360f, 360f, 90f),
        ParamSpec("gLength", "Length", 1f, 400f, 100f),
    )
    val STROKE = listOf(
        ParamSpec("strokeWidth", "Width", 0f, 400f, 12f),
        ParamSpec("strokeOpacity", "Opacity", 0f, 100f, 100f),
        ParamSpec("dash", "Dash", 0f, 1000f, 0f),
        ParamSpec("gap", "Gap", 0f, 1000f, 0f),
        ParamSpec("dashOffset", "Dash offset", -4000f, 4000f, 0f),
    )
    val TRANSFORM = listOf(
        ParamSpec("x", "Position X", -4000f, 4000f, 0f),
        ParamSpec("y", "Position Y", -4000f, 4000f, 0f),
        ParamSpec("scale", "Scale", 0f, 1000f, 100f),
        ParamSpec("rotation", "Rotation", -1440f, 1440f, 0f),
        ParamSpec("opacity", "Opacity", 0f, 100f, 100f),
    )

    fun geometry(kind: ShapeKind): List<ParamSpec> = when (kind) {
        ShapeKind.RECTANGLE -> RECTANGLE
        ShapeKind.ELLIPSE -> ELLIPSE
        ShapeKind.POLYGON -> POLYGON
        ShapeKind.STAR -> STAR
        ShapeKind.PATH -> emptyList()
    }

    fun specs(kind: ShapeKind): List<ParamSpec> = geometry(kind) + FILL + STROKE + TRANSFORM

    fun unit(key: String): String = when (key) {
        "rotation", "gAngle", "angle" -> "°"
        "fillOpacity", "strokeOpacity", "opacity", "scale", "gLength", "start", "end", "startOpacity", "endOpacity", "correlation", "outerRound", "innerRound" -> "%"
        "points", "copies", "ridges", "detail", "wps", "smooth" -> ""
        "offset" -> ""
        else -> " px"
    }

    // endregion

    // region New contents

    fun nextName(items: List<ShapeItem>, kind: ShapeKind): String {
        var n = items.count { it.kind == kind } + 1
        while (items.any { it.name == "${kind.label} $n" }) n++
        return "${kind.label} $n"
    }

    fun newItem(id: String, kind: ShapeKind, existing: List<ShapeItem>, color: Int = 0xFFFFFFFF.toInt(), path: MaskPath? = null): ShapeItem =
        ShapeItem(id = id, name = nextName(existing, kind), kind = kind, path = path, fillColor = color)

    fun newOp(id: String, type: ShapeOpType): ShapeOp = ShapeOp(id, type)

    // endregion

    // region Geometry

    private const val KAPPA = 0.5522848f

    /** The item's own outline before operators, in reference px from its centre. */
    fun outline(item: ShapeItem, localUs: Long, refW: Float, refH: Float): MaskPath? {
        fun v(key: String) = item.value(key, localUs)
        return when (item.kind) {
            ShapeKind.RECTANGLE -> rectangle(v("w"), v("h"), v("round"))
            ShapeKind.ELLIPSE -> ellipse(v("w"), v("h"))
            ShapeKind.POLYGON -> polystar(v("points"), v("radius"), v("radius"), v("outerRound"), v("outerRound"), star = false)
            ShapeKind.STAR -> polystar(v("points"), v("radius"), v("inner"), v("outerRound"), v("innerRound"), star = true)
            ShapeKind.PATH -> item.pathAt(localUs)?.let { p ->
                // Layer frame (0..1) to reference px around the path's own centre.
                val (cx, cy) = pathCentre(p)
                MaskPath(p.vertices.map { MaskVertex((it.x - cx) * refW, (it.y - cy) * refH, it.inX * refW, it.inY * refH, it.outX * refW, it.outY * refH) }, p.closed)
            }
        }
    }

    /** Centre of a drawn path's bounds, in the layer frame. */
    fun pathCentre(p: MaskPath): Pair<Float, Float> {
        val b = p.bounds()
        return (b[0] + b[2]) / 2f to (b[1] + b[3]) / 2f
    }

    fun rectangle(w: Float, h: Float, round: Float): MaskPath {
        val hw = abs(w) / 2f
        val hh = abs(h) / 2f
        val r = round.coerceIn(0f, min(hw, hh))
        if (r <= 0f) {
            return MaskPath(listOf(MaskVertex(-hw, -hh), MaskVertex(hw, -hh), MaskVertex(hw, hh), MaskVertex(-hw, hh)))
        }
        val k = r * KAPPA
        return MaskPath(
            listOf(
                MaskVertex(-hw + r, -hh, inX = -k),
                MaskVertex(hw - r, -hh, outX = k),
                MaskVertex(hw, -hh + r, inY = -k),
                MaskVertex(hw, hh - r, outY = k),
                MaskVertex(hw - r, hh, inX = k),
                MaskVertex(-hw + r, hh, outX = -k),
                MaskVertex(-hw, hh - r, inY = k),
                MaskVertex(-hw, -hh + r, outY = -k),
            ),
        )
    }

    fun ellipse(w: Float, h: Float): MaskPath {
        val rx = abs(w) / 2f
        val ry = abs(h) / 2f
        val kx = rx * KAPPA
        val ky = ry * KAPPA
        return MaskPath(
            listOf(
                MaskVertex(0f, -ry, -kx, 0f, kx, 0f),
                MaskVertex(rx, 0f, 0f, -ky, 0f, ky),
                MaskVertex(0f, ry, kx, 0f, -kx, 0f),
                MaskVertex(-rx, 0f, 0f, ky, 0f, -ky),
            ),
        )
    }

    /** A polygon, or a star with [star] (alternating outer and inner points). Starts at the top, clockwise. */
    fun polystar(points: Float, outer: Float, inner: Float, outerRound: Float, innerRound: Float, star: Boolean): MaskPath {
        val n = points.roundToInt().coerceIn(3, 100)
        val count = if (star) n * 2 else n
        val step = 2.0 * PI / count
        val list = ArrayList<MaskVertex>(count)
        for (i in 0 until count) {
            val isOuter = !star || i % 2 == 0
            val r = if (isOuter) outer else inner
            val round = (if (isOuter) outerRound else innerRound) / 100f
            val a = -PI / 2 + i * step
            val x = (r * cos(a)).toFloat()
            val y = (r * sin(a)).toFloat()
            // Handles along the tangent, as long as a circle through the points would need.
            val len = (round * r * 4.0 / 3.0 * tan(step / 4.0)).toFloat()
            val tx = (-sin(a)).toFloat() * len
            val ty = cos(a).toFloat() * len
            list += MaskVertex(x, y, -tx, -ty, tx, ty)
        }
        return MaskPath(list)
    }

    // endregion

    // region Flattening

    /** A flattened path while operators work on it. [w] is 1 at the source vertices and -1 halfway between them. */
    internal class Poly(val x: FloatArray, val y: FloatArray, val closed: Boolean, val w: FloatArray) {
        val n: Int get() = x.size
        fun lengths(): FloatArray {
            val segs = if (closed) n else n - 1
            val out = FloatArray(max(0, segs) + 1)
            for (i in 0 until segs) {
                val j = (i + 1) % n
                out[i + 1] = out[i] + hypot(x[j] - x[i], y[j] - y[i])
            }
            return out
        }
        fun map(f: (Float, Float, Float) -> Pair<Float, Float>): Poly {
            val nx = FloatArray(n); val ny = FloatArray(n)
            for (i in 0 until n) { val (a, b) = f(x[i], y[i], w[i]); nx[i] = a; ny[i] = b }
            return Poly(nx, ny, closed, w)
        }
    }

    internal fun flatten(path: MaskPath, tolerance: Float = 2f): Poly? {
        val vs = path.vertices
        if (vs.isEmpty()) return null
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val ws = ArrayList<Float>()
        val segs = path.segmentCount
        if (segs == 0) return Poly(floatArrayOf(vs[0].x), floatArrayOf(vs[0].y), false, floatArrayOf(1f))
        for (i in 0 until segs) {
            val s = path.segment(i)
            val straight = vs[i].outX == 0f && vs[i].outY == 0f && vs[(i + 1) % vs.size].inX == 0f && vs[(i + 1) % vs.size].inY == 0f
            val approx = hypot(s[2] - s[0], s[3] - s[1]) + hypot(s[4] - s[2], s[5] - s[3]) + hypot(s[6] - s[4], s[7] - s[5])
            // Straight edges still get a midpoint so pucker and bloat can bend them.
            val steps = if (straight) 2 else ceil(approx / (tolerance * 4f)).toInt().coerceIn(4, 96)
            for (k in 0 until steps) {
                val t = k.toFloat() / steps
                xs += Masks.cubic(s[0], s[2], s[4], s[6], t)
                ys += Masks.cubic(s[1], s[3], s[5], s[7], t)
                ws += cos(2.0 * PI * t).toFloat()
            }
        }
        if (!path.closed) {
            val last = vs.last()
            xs += last.x; ys += last.y; ws += 1f
        }
        return Poly(xs.toFloatArray(), ys.toFloatArray(), path.closed, ws.toFloatArray())
    }

    /** [poly] resampled every [step] px along its length. */
    internal fun resample(poly: Poly, step: Float): Poly {
        val len = poly.lengths()
        val total = len.last()
        if (total <= 0f || poly.n < 2) return poly
        val count = (total / step).toInt().coerceIn(8, 4000)
        val m = if (poly.closed) count else count + 1
        val nx = FloatArray(m); val ny = FloatArray(m); val nw = FloatArray(m)
        var seg = 0
        for (k in 0 until m) {
            val d = total * k / count
            while (seg < len.size - 2 && len[seg + 1] < d) seg++
            val a = seg
            val b = (seg + 1) % poly.n
            val segLen = len[seg + 1] - len[seg]
            val t = if (segLen > 0f) ((d - len[seg]) / segLen).coerceIn(0f, 1f) else 0f
            nx[k] = poly.x[a] + (poly.x[b] - poly.x[a]) * t
            ny[k] = poly.y[a] + (poly.y[b] - poly.y[a]) * t
            nw[k] = poly.w[a] + (poly.w[b] - poly.w[a]) * t
        }
        return Poly(nx, ny, poly.closed, nw)
    }

    /** Unit normals of [poly] that point outward on a closed path. */
    internal fun normals(poly: Poly): Pair<FloatArray, FloatArray> {
        val n = poly.n
        var area = 0f
        if (poly.closed) for (i in 0 until n) { val j = (i + 1) % n; area += poly.x[i] * poly.y[j] - poly.x[j] * poly.y[i] }
        val sign = if (poly.closed && area < 0f) -1f else 1f
        val nx = FloatArray(n); val ny = FloatArray(n)
        for (i in 0 until n) {
            val prev = if (i > 0) i - 1 else if (poly.closed) n - 1 else i
            val next = if (i < n - 1) i + 1 else if (poly.closed) 0 else i
            var dx = poly.x[next] - poly.x[prev]
            var dy = poly.y[next] - poly.y[prev]
            val l = hypot(dx, dy)
            if (l > 0f) { dx /= l; dy /= l }
            nx[i] = dy * sign
            ny[i] = -dx * sign
        }
        return nx to ny
    }

    // endregion

    // region Operators

    internal fun trim(poly: Poly, start: Float, end: Float, offsetDeg: Float): List<Poly> {
        var s = (start / 100f).coerceIn(0f, 1f)
        var e = (end / 100f).coerceIn(0f, 1f)
        if (s > e) { val t = s; s = e; e = t }
        if (e - s >= 0.9999f) return listOf(poly)
        if (e - s <= 0f) return emptyList()
        val len = poly.lengths()
        val total = len.last()
        if (total <= 0f) return emptyList()
        var a = (s + offsetDeg / 360f) % 1f
        if (a < 0f) a += 1f
        val b = a + (e - s)
        return if (b <= 1f) listOfNotNull(piece(poly, len, a * total, b * total))
        else if (poly.closed) listOfNotNull(join(piece(poly, len, a * total, total), piece(poly, len, 0f, (b - 1f) * total)))
        else listOfNotNull(piece(poly, len, a * total, total), piece(poly, len, 0f, (b - 1f) * total))
    }

    private fun join(a: Poly?, b: Poly?): Poly? {
        if (a == null) return b
        if (b == null) return a
        return Poly(a.x + b.x.drop(1), a.y + b.y.drop(1), false, a.w + b.w.drop(1))
    }

    /** The open stretch of [poly] between distances [d0] and [d1] along it. */
    private fun piece(poly: Poly, len: FloatArray, d0: Float, d1: Float): Poly? {
        if (d1 - d0 <= 0.01f) return null
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val ws = ArrayList<Float>()
        fun at(d: Float) {
            var i = 0
            while (i < len.size - 2 && len[i + 1] < d) i++
            val j = (i + 1) % poly.n
            val segLen = len[i + 1] - len[i]
            val t = if (segLen > 0f) ((d - len[i]) / segLen).coerceIn(0f, 1f) else 0f
            xs += poly.x[i] + (poly.x[j] - poly.x[i]) * t
            ys += poly.y[i] + (poly.y[j] - poly.y[i]) * t
            ws += poly.w[i] + (poly.w[j] - poly.w[i]) * t
        }
        at(d0)
        for (i in 1 until len.size - 1) if (len[i] > d0 && len[i] < d1) { xs += poly.x[i % poly.n]; ys += poly.y[i % poly.n]; ws += poly.w[i % poly.n] }
        at(d1)
        return Poly(xs.toFloatArray(), ys.toFloatArray(), false, ws.toFloatArray())
    }

    internal fun roundCorners(poly: Poly, radius: Float): Poly {
        if (radius <= 0f || poly.n < 3) return poly
        val n = poly.n
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val ws = ArrayList<Float>()
        for (i in 0 until n) {
            val ends = !poly.closed && (i == 0 || i == n - 1)
            val p = (i - 1 + n) % n
            val q = (i + 1) % n
            val ax = poly.x[i] - poly.x[p]; val ay = poly.y[i] - poly.y[p]
            val bx = poly.x[q] - poly.x[i]; val by = poly.y[q] - poly.y[i]
            val la = hypot(ax, ay); val lb = hypot(bx, by)
            val turn = if (la > 0f && lb > 0f) abs(atan2(ax * by - ay * bx, ax * bx + ay * by)) else 0f
            if (ends || turn < 0.35f) { xs += poly.x[i]; ys += poly.y[i]; ws += poly.w[i]; continue }
            // A fillet: cut back along both edges and bend through the corner.
            val cut = min(radius * tan(turn / 2f), min(la, lb) / 2f)
            val x1 = poly.x[i] - ax / la * cut; val y1 = poly.y[i] - ay / la * cut
            val x2 = poly.x[i] + bx / lb * cut; val y2 = poly.y[i] + by / lb * cut
            val steps = 8
            for (k in 0..steps) {
                val t = k.toFloat() / steps
                val m = 1f - t
                xs += m * m * x1 + 2f * m * t * poly.x[i] + t * t * x2
                ys += m * m * y1 + 2f * m * t * poly.y[i] + t * t * y2
                ws += poly.w[i]
            }
        }
        return Poly(xs.toFloatArray(), ys.toFloatArray(), poly.closed, ws.toFloatArray())
    }

    internal fun offset(poly: Poly, amount: Float): Poly {
        if (amount == 0f || poly.n < 2) return poly
        val (nx, ny) = normals(poly)
        return Poly(FloatArray(poly.n) { poly.x[it] + nx[it] * amount }, FloatArray(poly.n) { poly.y[it] + ny[it] * amount }, poly.closed, poly.w)
    }

    internal fun wiggle(poly: Poly, size: Float, detail: Float, wps: Float, correlation: Float, seed: Int, timeS: Float): Poly {
        if (size == 0f) return poly
        val r = resample(poly, 4f)
        val (nx, ny) = normals(r)
        val len = r.lengths()
        val total = len.last().coerceAtLeast(1f)
        val corr = (correlation / 100f).coerceIn(0f, 1f)
        // Whole-number waves around a closed path so the seam does not jump.
        val waves = if (r.closed) max(1f, floor(total / 100f * detail)) else total / 100f * detail
        return Poly(
            FloatArray(r.n) { i ->
                val u = len[i] / total * waves * (1f - corr) + timeS * wps
                r.x[i] + nx[i] * size * loopNoise(seed, u, waves * (1f - corr), r.closed)
            },
            FloatArray(r.n) { i ->
                val u = len[i] / total * waves * (1f - corr) + timeS * wps
                r.y[i] + ny[i] * size * loopNoise(seed, u, waves * (1f - corr), r.closed)
            },
            r.closed, r.w,
        )
    }

    private fun loopNoise(seed: Int, u: Float, period: Float, closed: Boolean): Float {
        if (!closed || period < 1f) return TextAnimators.noise(seed, u)
        // Wraps so the start and end of a closed path meet.
        val p = period.roundToInt().coerceAtLeast(1)
        val i = floor(u).toInt()
        val f = u - i
        val s = f * f * (3f - 2f * f)
        fun h(k: Int) = TextAnimators.noise(seed, (((k % p) + p) % p).toFloat() + 0.0f)
        return h(i) + (h(i + 1) - h(i)) * s
    }

    internal fun zigZag(poly: Poly, size: Float, ridges: Float, smooth: Boolean, segments: Int): Poly {
        if (size == 0f || ridges <= 0f) return poly
        val len = poly.lengths()
        val total = len.last()
        if (total <= 0f) return poly
        val waves = max(1, (ridges * max(1, segments)).roundToInt())
        val r = resample(poly, if (smooth) total / (waves * 12f) else total / (waves * 2f))
        val (nx, ny) = normals(r)
        val rl = r.lengths()
        val rt = rl.last().coerceAtLeast(1f)
        fun off(i: Int): Float {
            val phase = rl[i] / rt * waves
            return if (smooth) size * cos(2.0 * PI * phase).toFloat()
            else size * (if (((phase * 2f).roundToInt()) % 2 == 0) 1f else -1f)
        }
        return Poly(FloatArray(r.n) { r.x[it] + nx[it] * off(it) }, FloatArray(r.n) { r.y[it] + ny[it] * off(it) }, r.closed, r.w)
    }

    internal fun twist(polys: List<Poly>, angleDeg: Float): List<Poly> {
        if (angleDeg == 0f) return polys
        val maxD = polys.maxOfOrNull { p -> (0 until p.n).maxOfOrNull { hypot(p.x[it], p.y[it]) } ?: 0f } ?: 0f
        if (maxD <= 0f) return polys
        return polys.map { p ->
            val r = resample(p, 6f)
            r.map { x, y, _ ->
                val a = Math.toRadians(angleDeg * (hypot(x, y) / maxD).toDouble())
                (x * cos(a) - y * sin(a)).toFloat() to (x * sin(a) + y * cos(a)).toFloat()
            }
        }
    }

    internal fun puckerBloat(poly: Poly, amount: Float): Poly {
        if (amount == 0f) return poly
        val k = amount / 100f * 0.5f
        return poly.map { x, y, w -> val f = 1f - k * w; x * f to y * f }
    }

    // endregion

    // region Resolve

    private class Copy(val polys: List<Poly>, val opacity: Float)

    /** [clip]'s contents at clip-local [localUs], ready to draw. [refW] x [refH] is the layer frame in reference px. */
    fun resolve(clip: ShapeClip, localUs: Long, refW: Float, refH: Float): ShapeDraw =
        ShapeDraw(clip.items.asReversed().filter { it.visible }.flatMap { resolveItem(it, localUs, refW, refH) })

    fun resolveItem(item: ShapeItem, localUs: Long, refW: Float, refH: Float): List<ShapeDrawItem> {
        val outline = outline(item, localUs, refW, refH) ?: return emptyList()
        val base = flatten(outline) ?: return emptyList()
        val time = localUs / 1_000_000f
        var copies = listOf(Copy(listOf(base), 1f))
        for (op in item.ops) {
            if (!op.enabled) continue
            fun v(key: String) = op.value(key, localUs)
            val seed = op.id.hashCode()
            copies = when (op.type) {
                ShapeOpType.TRIM -> copies.map { c -> Copy(c.polys.flatMap { trim(it, v("start"), v("end"), v("offset")) }, c.opacity) }
                ShapeOpType.ROUND_CORNERS -> copies.map { c -> Copy(c.polys.map { roundCorners(it, v("radius")) }, c.opacity) }
                ShapeOpType.OFFSET -> copies.map { c -> Copy(c.polys.map { offset(it, v("amount")) }, c.opacity) }
                ShapeOpType.WIGGLE -> copies.map { c -> Copy(c.polys.map { wiggle(it, v("size"), v("detail"), v("wps"), v("correlation"), seed, time) }, c.opacity) }
                ShapeOpType.ZIG_ZAG -> copies.map { c -> Copy(c.polys.map { zigZag(it, v("size"), v("ridges"), v("smooth") >= 0.5f, outline.segmentCount) }, c.opacity) }
                ShapeOpType.TWIST -> copies.map { c -> Copy(twist(c.polys, v("angle")), c.opacity) }
                ShapeOpType.PUCKER_BLOAT -> copies.map { c -> Copy(c.polys.map { puckerBloat(it, v("amount")) }, c.opacity) }
                ShapeOpType.REPEATER -> repeater(copies, v("copies"), v("offset"), v("x"), v("y"), v("scale"), v("rotation"), v("startOpacity"), v("endOpacity"))
            }
        }
        // The item's own transform; a drawn path keeps its place on the layer.
        fun v(key: String) = item.value(key, localUs)
        val (ox, oy) = if (item.kind == ShapeKind.PATH) item.pathAt(localUs)?.let { p -> pathCentre(p).let { (it.first - 0.5f) * refW to (it.second - 0.5f) * refH } } ?: (0f to 0f) else 0f to 0f
        val tx = ox + v("x")
        val ty = oy + v("y")
        val sc = v("scale") / 100f
        val rot = Math.toRadians(v("rotation").toDouble())
        val cs = (cos(rot) * sc).toFloat()
        val sn = (sin(rot) * sc).toFloat()
        val itemOpacity = (v("opacity") / 100f).coerceIn(0f, 1f)
        val fillOpacity = (v("fillOpacity") / 100f).coerceIn(0f, 1f)
        val strokeOpacity = (v("strokeOpacity") / 100f).coerceIn(0f, 1f)
        val strokeWidth = v("strokeWidth") * abs(sc)
        val dash = v("dash") * abs(sc)
        val gap = v("gap") * abs(sc)
        return copies.mapNotNull { c ->
            if (c.polys.isEmpty()) return@mapNotNull null
            val polys = c.polys.filter { it.n >= 2 }.map { p ->
                val pts = FloatArray(p.n * 2)
                for (i in 0 until p.n) {
                    pts[i * 2] = tx + p.x[i] * cs - p.y[i] * sn
                    pts[i * 2 + 1] = ty + p.x[i] * sn + p.y[i] * cs
                }
                ShapePoly(pts, p.closed)
            }
            if (polys.isEmpty()) return@mapNotNull null
            val a = itemOpacity * c.opacity
            val fill = if (item.fill && fillOpacity * a > 0f) withAlpha(item.fillColor, fillOpacity * a) else null
            val stroke = if (item.stroke && strokeOpacity * a > 0f && strokeWidth > 0f) withAlpha(item.strokeColor, strokeOpacity * a) else null
            if (fill == null && stroke == null) return@mapNotNull null
            ShapeDrawItem(
                polys = polys,
                fill = fill,
                fillKind = item.fillKind,
                fillColor2 = withAlpha(item.fillColor2, fillOpacity * a),
                gradient = if (fill != null && item.fillKind != FillKind.SOLID) gradient(polys, item.fillKind, v("gAngle"), v("gLength")) else null,
                stroke = stroke,
                strokeWidth = strokeWidth,
                cap = item.cap,
                join = item.join,
                dashes = if (dash > 0f) floatArrayOf(dash, max(gap, 0.01f)) else null,
                dashOffset = v("dashOffset") * abs(sc),
            )
        }
    }

    private fun repeater(copies: List<Copy>, count: Float, offset: Float, x: Float, y: Float, scale: Float, rotation: Float, startOp: Float, endOp: Float): List<Copy> {
        val n = count.roundToInt().coerceIn(1, 200)
        val out = ArrayList<Copy>()
        for (c in copies) {
            for (j in 0 until n) {
                val m = j + offset
                // Copy m is the repeater's transform applied m times.
                val s = (scale / 100f).toDouble().coerceAtLeast(0.0).pow(m.toDouble()).toFloat()
                val rot = Math.toRadians((rotation * m).toDouble())
                var px = 0f; var py = 0f
                val whole = floor(m).toInt()
                val frac = m - whole
                val r1 = Math.toRadians(rotation.toDouble())
                val s1 = scale / 100f
                fun step(f: Float) {
                    val rr = r1 * f
                    val ss = 1f + (s1 - 1f) * f
                    val nx = (px * cos(rr) - py * sin(rr)).toFloat() * ss + x * f
                    val ny = (px * sin(rr) + py * cos(rr)).toFloat() * ss + y * f
                    px = nx; py = ny
                }
                if (whole >= 0) { repeat(whole) { step(1f) }; if (frac > 0f) step(frac) }
                else { px = x * m; py = y * m }
                val cs = (cos(rot) * s).toFloat()
                val sn = (sin(rot) * s).toFloat()
                val op = (startOp + (endOp - startOp) * (if (n > 1) j.toFloat() / (n - 1) else 0f)) / 100f
                out += Copy(c.polys.map { p -> p.map { a, b, _ -> px + a * cs - b * sn to py + a * sn + b * cs } }, c.opacity * op.coerceIn(0f, 1f))
            }
        }
        return out
    }

    private fun gradient(polys: List<ShapePoly>, kind: FillKind, angleDeg: Float, length: Float): FloatArray {
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        polys.forEach { p ->
            for (i in 0 until p.size) {
                minX = min(minX, p.points[i * 2]); maxX = max(maxX, p.points[i * 2])
                minY = min(minY, p.points[i * 2 + 1]); maxY = max(maxY, p.points[i * 2 + 1])
            }
        }
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        val half = sqrt((maxX - minX) * (maxX - minX) + (maxY - minY) * (maxY - minY)) / 2f * (length / 100f)
        val a = Math.toRadians(angleDeg.toDouble())
        val dx = (cos(a) * half).toFloat()
        val dy = (sin(a) * half).toFloat()
        return if (kind == FillKind.RADIAL) floatArrayOf(cx, cy, cx + half, cy) else floatArrayOf(cx - dx, cy - dy, cx + dx, cy + dy)
    }

    fun withAlpha(color: Int, alpha: Float): Int {
        val a = (((color ushr 24) and 0xFF) * alpha.coerceIn(0f, 1f)).roundToInt()
        return (a shl 24) or (color and 0xFFFFFF)
    }

    // endregion

    // region Clip-time edits

    fun shiftedAndClipped(items: List<ShapeItem>, deltaUs: Long, durationUs: Long): List<ShapeItem> = items.map { item ->
        item.copy(
            params = item.params.mapAnimated { it.shiftedAndClipped(deltaUs, durationUs) },
            pathKeys = PathKeys.shiftedAndClipped(item.pathKeys, deltaUs, durationUs),
            ops = item.ops.map { op -> op.copy(params = op.params.mapAnimated { it.shiftedAndClipped(deltaUs, durationUs) }) },
        )
    }

    fun timeScaled(items: List<ShapeItem>, factor: Double, durationUs: Long): List<ShapeItem> = items.map { item ->
        item.copy(
            params = item.params.mapAnimated { it.timeScaled(factor, durationUs) },
            pathKeys = PathKeys.timeScaled(item.pathKeys, factor, durationUs),
            ops = item.ops.map { op -> op.copy(params = op.params.mapAnimated { it.timeScaled(factor, durationUs) }) },
        )
    }

    fun withFreshIds(items: List<ShapeItem>, newId: () -> String): List<ShapeItem> =
        items.map { item -> item.copy(id = newId(), ops = item.ops.map { it.copy(id = newId()) }) }

    fun keyframeTimes(items: List<ShapeItem>): List<Long> = items.flatMap { item ->
        item.params.keyframeTimes() + item.pathKeys.map { it.timeUs } + item.ops.flatMap { it.params.keyframeTimes() }
    }

    // endregion
}
