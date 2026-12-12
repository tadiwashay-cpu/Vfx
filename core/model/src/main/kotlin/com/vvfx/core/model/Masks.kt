package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** How a mask combines with the masks above it, as in a compositor. */
@Serializable
enum class MaskMode(val label: String) {
    NONE("None"),
    ADD("Add"),
    SUBTRACT("Subtract"),
    INTERSECT("Intersect"),
    LIGHTEN("Lighten"),
    DARKEN("Darken"),
    DIFFERENCE("Difference"),
}

/**
 * A point of a mask path in the layer's own frame (x 0..1 left to right, y 0..1 top to bottom),
 * with its bezier handles relative to it. Both handles at zero make a corner.
 */
@Serializable
data class MaskVertex(
    val x: Float,
    val y: Float,
    val inX: Float = 0f,
    val inY: Float = 0f,
    val outX: Float = 0f,
    val outY: Float = 0f,
) {
    val isCorner: Boolean get() = inX == 0f && inY == 0f && outX == 0f && outY == 0f

    fun moved(dx: Float, dy: Float): MaskVertex = copy(x = x + dx, y = y + dy)

    fun lerp(o: MaskVertex, t: Float): MaskVertex = MaskVertex(
        x + (o.x - x) * t, y + (o.y - y) * t,
        inX + (o.inX - inX) * t, inY + (o.inY - inY) * t,
        outX + (o.outX - outX) * t, outY + (o.outY - outY) * t,
    )
}

/** A mask's shape: vertices joined by bezier segments, closed back to the first one when [closed]. */
@Serializable
data class MaskPath(val vertices: List<MaskVertex>, val closed: Boolean = true) {
    /** Only closed paths with an area mask anything; an open path is still being drawn. */
    val canMask: Boolean get() = closed && vertices.size >= 2 && (vertices.size >= 3 || vertices.any { !it.isCorner })

    val segmentCount: Int get() = if (closed) vertices.size else max(0, vertices.size - 1)

    fun translated(dx: Float, dy: Float): MaskPath = copy(vertices = vertices.map { it.moved(dx, dy) })

    fun withVertex(i: Int, v: MaskVertex): MaskPath = copy(vertices = vertices.mapIndexed { j, o -> if (j == i) v else o })

    /** Vertex by vertex; a path with a different vertex count can't be blended and holds instead. */
    fun lerp(o: MaskPath, t: Float): MaskPath =
        if (o.vertices.size != vertices.size) (if (t < 1f) this else o)
        else copy(vertices = vertices.mapIndexed { i, v -> v.lerp(o.vertices[i], t) })

    /** The four bezier control points of segment [i] (from vertex i to the next): x0,y0 .. x3,y3. */
    fun segment(i: Int): FloatArray {
        val a = vertices[i]
        val b = vertices[(i + 1) % vertices.size]
        return floatArrayOf(a.x, a.y, a.x + a.outX, a.y + a.outY, b.x + b.inX, b.y + b.inY, b.x, b.y)
    }

    /** Point on segment [i] at [t] in 0..1. */
    fun pointOn(i: Int, t: Float): Pair<Float, Float> {
        val s = segment(i)
        return Masks.cubic(s[0], s[2], s[4], s[6], t) to Masks.cubic(s[1], s[3], s[5], s[7], t)
    }

    /** The same shape with a vertex added on segment [i] at [t]; neighbouring handles shrink to keep the curve. */
    fun split(i: Int, t: Float): MaskPath {
        if (i !in 0 until segmentCount) return this
        val s = segment(i)
        // De Casteljau.
        fun mid(a: Float, b: Float) = a + (b - a) * t
        val p01x = mid(s[0], s[2]); val p01y = mid(s[1], s[3])
        val p12x = mid(s[2], s[4]); val p12y = mid(s[3], s[5])
        val p23x = mid(s[4], s[6]); val p23y = mid(s[5], s[7])
        val ax = mid(p01x, p12x); val ay = mid(p01y, p12y)
        val bx = mid(p12x, p23x); val by = mid(p12y, p23y)
        val mx = mid(ax, bx); val my = mid(ay, by)
        val next = (i + 1) % vertices.size
        val list = vertices.toMutableList()
        list[i] = list[i].copy(outX = p01x - s[0], outY = p01y - s[1])
        list[next] = list[next].copy(inX = p23x - s[6], inY = p23y - s[7])
        list.add(i + 1, MaskVertex(mx, my, ax - mx, ay - my, bx - mx, by - my))
        return copy(vertices = list)
    }

    fun withoutVertex(i: Int): MaskPath = copy(vertices = vertices.filterIndexed { j, _ -> j != i })

    /** Bounds as (left, top, right, bottom), handles left out. */
    fun bounds(): FloatArray {
        if (vertices.isEmpty()) return floatArrayOf(0f, 0f, 0f, 0f)
        return floatArrayOf(vertices.minOf { it.x }, vertices.minOf { it.y }, vertices.maxOf { it.x }, vertices.maxOf { it.y })
    }
}

/** The mask path at [timeUs] (clip-local), easing into the next path keyframe. */
@Serializable
data class PathKeyframe(
    val timeUs: Long,
    val path: MaskPath,
    val easing: Easing = Easing.LINEAR,
)

/**
 * A mask on a clip: a closed path in the clip's own frame that cuts the clip out (or, on an
 * adjustment clip, limits where its grade and effects apply). Masks combine top to bottom by
 * [mode]. The path can be animated with [pathKeys] for rotoscoping; feather, opacity and
 * expansion animate like any setting. Feather and expansion are pixels at 1080p.
 */
@Serializable
data class Mask(
    val id: String,
    val name: String,
    val path: MaskPath,
    val pathKeys: List<PathKeyframe> = emptyList(),
    val mode: MaskMode = MaskMode.ADD,
    val inverted: Boolean = false,
    val feather: AnimatableProperty = AnimatableProperty(0f),
    val opacity: AnimatableProperty = AnimatableProperty(100f),
    val expansion: AnimatableProperty = AnimatableProperty(0f),
) {
    val isPathAnimated: Boolean get() = pathKeys.isNotEmpty()

    fun pathAt(localUs: Long): MaskPath {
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

    /** The settings that animate like an effect's, by key. */
    fun property(key: String): AnimatableProperty = when (key) {
        FEATHER -> feather
        OPACITY -> opacity
        EXPANSION -> expansion
        else -> AnimatableProperty(0f)
    }

    fun withProperty(key: String, p: AnimatableProperty): Mask = when (key) {
        FEATHER -> copy(feather = p)
        OPACITY -> copy(opacity = p)
        EXPANSION -> copy(expansion = p)
        else -> this
    }

    /** Every keyframe time, path and settings alike. */
    fun keyframeTimes(): List<Long> =
        (pathKeys.map { it.timeUs } + listOf(feather, opacity, expansion).flatMap { p -> p.keyframes.map { it.timeUs } }).distinct().sorted()

    companion object {
        const val FEATHER = "feather"
        const val OPACITY = "opacity"
        const val EXPANSION = "expansion"

        /** Range of each animatable setting: (min, max). */
        val ranges: Map<String, Pair<Float, Float>> = mapOf(
            FEATHER to (0f to 500f),
            OPACITY to (0f to 100f),
            EXPANSION to (-500f to 500f),
        )
        val labels: Map<String, String> = mapOf(FEATHER to "Feather", OPACITY to "Opacity", EXPANSION to "Expansion")
    }
}

/**
 * A mask resolved for one frame: straight segments of its path ([segments] holds ax, ay, bx, by
 * per segment, in the layer's own frame, y down) with its combine settings. Feather and expansion
 * are pixels at 1080p; opacity is 0..1.
 */
class MaskDraw(
    val segments: FloatArray,
    val mode: MaskMode,
    val inverted: Boolean,
    val opacity: Float,
    val feather: Float,
    val expansion: Float,
) {
    val segmentCount: Int get() = segments.size / 4

    override fun equals(other: Any?): Boolean = other is MaskDraw && other.mode == mode && other.inverted == inverted &&
        other.opacity == opacity && other.feather == feather && other.expansion == expansion && other.segments.contentEquals(segments)

    override fun hashCode(): Int = ((segments.contentHashCode() * 31 + mode.hashCode()) * 31 + inverted.hashCode()) * 31 + opacity.hashCode()

    override fun toString(): String = "MaskDraw($mode, ${segmentCount} segments, inverted=$inverted, opacity=$opacity, feather=$feather, expansion=$expansion)"
}

/** Making, editing and resolving masks. */
object Masks {
    /** Most straight segments a mask is drawn with (the renderer's limit). */
    const val MAX_SEGMENTS = 96

    /** Segments a curved bezier segment is split into, at most. */
    private const val CURVE_STEPS = 16

    /** Handle length of a quarter circle drawn with one cubic bezier, per unit radius. */
    private const val KAPPA = 0.5522848f

    // region Shapes -----------------------------------------------------------------------------------

    fun rectangle(left: Float, top: Float, right: Float, bottom: Float): MaskPath = MaskPath(
        listOf(MaskVertex(left, top), MaskVertex(right, top), MaskVertex(right, bottom), MaskVertex(left, bottom)),
    )

    /** An ellipse filling the box, drawn clockwise from the top like a compositor's ellipse tool. */
    fun ellipse(left: Float, top: Float, right: Float, bottom: Float): MaskPath {
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rx = (right - left) / 2f
        val ry = (bottom - top) / 2f
        val kx = rx * KAPPA
        val ky = ry * KAPPA
        return MaskPath(
            listOf(
                MaskVertex(cx, cy - ry, -kx, 0f, kx, 0f),
                MaskVertex(cx + rx, cy, 0f, -ky, 0f, ky),
                MaskVertex(cx, cy + ry, kx, 0f, -kx, 0f),
                MaskVertex(cx - rx, cy, 0f, ky, 0f, -ky),
            ),
        )
    }

    /** Box of a new rectangle or ellipse: centred, a little smaller than the layer, square on screen. */
    fun defaultBox(layerAspect: Float): FloatArray {
        val a = if (layerAspect > 0f) layerAspect else 1f
        // 60% of the short side, in each axis's own units.
        val w = if (a >= 1f) 0.6f / a else 0.6f
        val h = if (a >= 1f) 0.6f else 0.6f * a
        return floatArrayOf(0.5f - w / 2f, 0.5f - h / 2f, 0.5f + w / 2f, 0.5f + h / 2f)
    }

    /** "Mask 1", "Mask 2", ...: the first number not in use. */
    fun nextName(masks: List<Mask>): String {
        var n = 1
        while (masks.any { it.name == "Mask $n" }) n++
        return "Mask $n"
    }

    // endregion

    // region Editing ----------------------------------------------------------------------------------

    /**
     * Sets the path at [localUs]. Once the path is animated this sets (or adds) the path keyframe
     * there, as in a compositor; otherwise it changes the one path.
     */
    fun setPath(m: Mask, localUs: Long, path: MaskPath): Mask {
        if (!m.isPathAnimated) return m.copy(path = path)
        val near = m.pathKeyNear(localUs)
        val keys = if (near != null) m.pathKeys.map { if (it === near) it.copy(path = path) else it }
        else (m.pathKeys + PathKeyframe(localUs.coerceAtLeast(0), path, m.pathKeys.lastOrNull { it.timeUs < localUs }?.easing ?: Easing.LINEAR))
        return m.copy(pathKeys = keys.sortedBy { it.timeUs })
    }

    /** Adds a path keyframe at [localUs] holding the current shape, or removes the one there. */
    fun togglePathKey(m: Mask, localUs: Long): Mask {
        val near = m.pathKeyNear(localUs)
        if (near == null) {
            val key = PathKeyframe(localUs.coerceAtLeast(0), m.pathAt(localUs), m.pathKeys.lastOrNull { it.timeUs < localUs }?.easing ?: Easing.LINEAR)
            return m.copy(pathKeys = (m.pathKeys + key).sortedBy { it.timeUs })
        }
        val rest = m.pathKeys.filter { it !== near }
        // Removing the last keyframe leaves the shape it had.
        return if (rest.isEmpty()) m.copy(path = near.path, pathKeys = emptyList()) else m.copy(pathKeys = rest)
    }

    /** Stops animating the path, keeping the shape at [localUs]. */
    fun clearPathKeys(m: Mask, localUs: Long): Mask = m.copy(path = m.pathAt(localUs), pathKeys = emptyList())

    fun setPathEasing(m: Mask, localUs: Long, easing: Easing): Mask {
        val near = m.pathKeyNear(localUs) ?: return m
        return m.copy(pathKeys = m.pathKeys.map { if (it === near) it.copy(easing = easing) else it })
    }

    /**
     * Adds a vertex on segment [segment] at [t] in the shape at [localUs], and at the matching
     * place in every path keyframe, so the animation keeps working.
     */
    fun insertVertex(m: Mask, localUs: Long, segment: Int, t: Float): Mask =
        m.copy(path = m.path.split(segment, t), pathKeys = m.pathKeys.map { it.copy(path = it.path.split(segment, t)) })

    /** Removes vertex [index] from the shape and every path keyframe; a closed shape keeps at least three. */
    fun deleteVertex(m: Mask, index: Int): Mask {
        val min = if (m.path.closed) 3 else 1
        if (m.path.vertices.size <= min) return m
        return m.copy(path = m.path.withoutVertex(index), pathKeys = m.pathKeys.map { it.copy(path = it.path.withoutVertex(index)) })
    }

    /** Turns a corner into a smooth point (handles along its neighbours) or a smooth point into a corner. */
    fun toggleSmooth(path: MaskPath, index: Int): MaskPath {
        val v = path.vertices.getOrNull(index) ?: return path
        if (!v.isCorner) return path.withVertex(index, v.copy(inX = 0f, inY = 0f, outX = 0f, outY = 0f))
        val n = path.vertices.size
        val prev = path.vertices[(index - 1 + n) % n]
        val next = path.vertices[(index + 1) % n]
        val dx = (next.x - prev.x) / 6f
        val dy = (next.y - prev.y) / 6f
        return path.withVertex(index, v.copy(inX = -dx, inY = -dy, outX = dx, outY = dy))
    }

    /** Gives [masks] new ids (a split clip's right half, a duplicate). */
    fun withFreshIds(masks: List<Mask>, newId: () -> String): List<Mask> = masks.map { it.copy(id = newId()) }

    // endregion

    // region Timing -------------------------------------------------------------------------------------

    /** Shifts every mask keyframe by [deltaUs] and keeps 0..[durationUs], adding path keys at the cut so the motion is kept. */
    fun shiftedAndClipped(masks: List<Mask>, deltaUs: Long, durationUs: Long): List<Mask> = masks.map { m ->
        var out = m.copy(
            feather = m.feather.shiftedAndClipped(deltaUs, durationUs),
            opacity = m.opacity.shiftedAndClipped(deltaUs, durationUs),
            expansion = m.expansion.shiftedAndClipped(deltaUs, durationUs),
        )
        if (m.pathKeys.isNotEmpty()) {
            val shifted = m.copy(pathKeys = m.pathKeys.map { it.copy(timeUs = it.timeUs + deltaUs) })
            val keys = shifted.pathKeys
            var inside = keys.filter { it.timeUs in 0..durationUs }
            if (keys.any { it.timeUs < 0 } && inside.none { it.timeUs == 0L }) {
                val easing = keys.last { it.timeUs < 0 }.easing
                inside = listOf(PathKeyframe(0, shifted.pathAt(0), easing)) + inside
            }
            if (keys.any { it.timeUs > durationUs } && inside.none { it.timeUs == durationUs }) {
                inside = inside + PathKeyframe(durationUs, shifted.pathAt(durationUs))
            }
            out = if (inside.size >= 2) out.copy(pathKeys = inside)
            else out.copy(path = inside.singleOrNull()?.path ?: shifted.pathAt(0), pathKeys = emptyList())
        }
        out
    }

    /** Stretches mask animation in time by [factor] (a speed change), within 0..[durationUs]. */
    fun timeScaled(masks: List<Mask>, factor: Double, durationUs: Long): List<Mask> = masks.map { m ->
        m.copy(
            pathKeys = m.pathKeys.map { it.copy(timeUs = (it.timeUs * factor).roundToLong().coerceIn(0, durationUs)) }.distinctBy { it.timeUs },
            feather = m.feather.timeScaled(factor, durationUs),
            opacity = m.opacity.timeScaled(factor, durationUs),
            expansion = m.expansion.timeScaled(factor, durationUs),
        )
    }

    /** Moves mask keyframes at [fromUs] to [toUs]; null if one would land on another key. */
    fun moveKeys(masks: List<Mask>, fromUs: Long, toUs: Long, toleranceUs: Long): List<Mask>? {
        var blocked = false
        val out = masks.map { m ->
            val i = m.pathKeys.indexOfFirst { abs(it.timeUs - fromUs) <= toleranceUs }
            var next = m
            if (i >= 0) {
                if (m.pathKeys.withIndex().any { (j, k) -> j != i && abs(k.timeUs - toUs) < AnimatableProperty.MIN_KEYFRAME_GAP_US }) blocked = true
                else next = next.copy(pathKeys = m.pathKeys.mapIndexed { j, k -> if (j == i) k.copy(timeUs = toUs) else k }.sortedBy { it.timeUs })
            }
            for (key in listOf(Mask.FEATHER, Mask.OPACITY, Mask.EXPANSION)) {
                val p = next.property(key)
                val k = p.keyframes.indexOfFirst { abs(it.timeUs - fromUs) <= toleranceUs }
                if (k < 0) continue
                if (p.keyframes.withIndex().any { (j, kf) -> j != k && abs(kf.timeUs - toUs) < AnimatableProperty.MIN_KEYFRAME_GAP_US }) {
                    blocked = true
                    continue
                }
                next = next.withProperty(key, p.copy(keyframes = p.keyframes.mapIndexed { j, kf -> if (j == k) kf.copy(timeUs = toUs) else kf }.sortedBy { it.timeUs }))
            }
            next
        }
        return if (blocked) null else out
    }

    fun keyframeTimes(masks: List<Mask>): List<Long> = masks.flatMap { it.keyframeTimes() }.distinct().sorted()

    // endregion

    // region Drawing --------------------------------------------------------------------------------------

    /** The masks that act at [localUs], top first, as straight segments; empty when none does. */
    fun resolve(masks: List<Mask>, localUs: Long): List<MaskDraw> = masks.mapNotNull { m ->
        if (m.mode == MaskMode.NONE) return@mapNotNull null
        val path = m.pathAt(localUs)
        if (!path.canMask) return@mapNotNull null
        MaskDraw(
            segments = flatten(path, MAX_SEGMENTS),
            mode = m.mode,
            inverted = m.inverted,
            opacity = (m.opacity.valueAt(localUs) / 100f).coerceIn(0f, 1f),
            feather = m.feather.valueAt(localUs).coerceAtLeast(0f),
            expansion = m.expansion.valueAt(localUs),
        )
    }

    /** Straight segments (ax, ay, bx, by each) along [path], closed, at most [maxSegments] of them. */
    fun flatten(path: MaskPath, maxSegments: Int = MAX_SEGMENTS): FloatArray {
        val n = path.segmentCount
        if (n == 0) return FloatArray(0)
        val curved = (0 until n).count { i -> !isStraight(path.segment(i)) }
        val straight = n - curved
        val budget = max(0, maxSegments - straight)
        val steps = if (curved == 0) 1 else min(CURVE_STEPS, max(1, budget / curved))
        val out = ArrayList<Float>(min(maxSegments, n * steps) * 4)
        for (i in 0 until n) {
            val s = path.segment(i)
            if (isStraight(s)) {
                out += s[0]; out += s[1]; out += s[6]; out += s[7]
                continue
            }
            // Fewer steps for short curves.
            val len = hypot(s[2] - s[0], s[3] - s[1]) + hypot(s[4] - s[2], s[5] - s[3]) + hypot(s[6] - s[4], s[7] - s[5])
            val k = min(steps, max(2, ceil(len * 40f).toInt()))
            var px = s[0]
            var py = s[1]
            for (j in 1..k) {
                val t = j / k.toFloat()
                val x = cubic(s[0], s[2], s[4], s[6], t)
                val y = cubic(s[1], s[3], s[5], s[7], t)
                out += px; out += py; out += x; out += y
                px = x
                py = y
            }
        }
        val arr = out.toFloatArray()
        // Never more than the renderer can take: drop every other segment's end until it fits.
        return if (arr.size / 4 <= maxSegments) arr else reduce(arr, maxSegments)
    }

    private fun reduce(segs: FloatArray, maxSegments: Int): FloatArray {
        val count = segs.size / 4
        val stride = ceil(count / maxSegments.toFloat()).toInt()
        val out = ArrayList<Float>()
        var i = 0
        while (i < count) {
            val last = min(count - 1, i + stride - 1)
            out += segs[i * 4]; out += segs[i * 4 + 1]; out += segs[last * 4 + 2]; out += segs[last * 4 + 3]
            i += stride
        }
        return out.toFloatArray()
    }

    private fun isStraight(s: FloatArray): Boolean =
        s[2] == s[0] && s[3] == s[1] && s[4] == s[6] && s[5] == s[7]

    internal fun cubic(a: Float, b: Float, c: Float, d: Float, t: Float): Float {
        val u = 1f - t
        return u * u * u * a + 3f * u * u * t * b + 3f * u * t * t * c + t * t * t * d
    }

    /**
     * CPU reference of the mask the renderer draws: coverage 0..1 at layer point ([x], [y]) for a
     * layer of [layerW]x[layerH] pixels at 1080p scale. Used by tests and hit-testing.
     */
    fun coverage(draws: List<MaskDraw>, x: Float, y: Float, layerW: Float, layerH: Float): Float {
        if (draws.isEmpty()) return 1f
        var acc = startValue(draws.first().mode)
        for (d in draws) {
            var m = shapeCoverage(d, x, y, layerW, layerH)
            if (d.inverted) m = 1f - m
            m *= d.opacity
            acc = combine(acc, m, d.mode)
        }
        return acc.coerceIn(0f, 1f)
    }

    /** What the masks start from: nothing, or the whole layer when the first one takes away. */
    fun startValue(first: MaskMode): Float = when (first) {
        MaskMode.SUBTRACT, MaskMode.INTERSECT, MaskMode.DARKEN -> 1f
        else -> 0f
    }

    fun combine(acc: Float, m: Float, mode: MaskMode): Float = when (mode) {
        MaskMode.NONE -> acc
        MaskMode.ADD -> min(1f, acc + m)
        MaskMode.SUBTRACT -> max(0f, acc - m)
        MaskMode.INTERSECT -> acc * m
        MaskMode.LIGHTEN -> max(acc, m)
        MaskMode.DARKEN -> min(acc, m)
        MaskMode.DIFFERENCE -> abs(acc - m)
    }

    /** One mask's coverage before invert and opacity: inside by even-odd, softened by feather, grown by expansion. */
    fun shapeCoverage(d: MaskDraw, x: Float, y: Float, layerW: Float, layerH: Float): Float {
        val px = x * layerW
        val py = y * layerH
        var inside = false
        var best = Float.MAX_VALUE
        val s = d.segments
        for (i in 0 until d.segmentCount) {
            val ax = s[i * 4] * layerW
            val ay = s[i * 4 + 1] * layerH
            val bx = s[i * 4 + 2] * layerW
            val by = s[i * 4 + 3] * layerH
            if ((ay > py) != (by > py) && px < (bx - ax) * (py - ay) / (by - ay) + ax) inside = !inside
            best = min(best, segmentDistance(px, py, ax, ay, bx, by))
        }
        val signed = (if (inside) best else -best) + d.expansion
        val f = max(d.feather, 1f)
        return smoothstep(-f / 2f, f / 2f, signed)
    }

    private fun segmentDistance(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 > 0f) (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f) else 0f
        return hypot(px - (ax + dx * t), py - (ay + dy * t))
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    // endregion
}
