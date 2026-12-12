package com.vvfx.core.model

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** What a range selector counts: its start, end and offset are percentages of these units. */
@Serializable
enum class SelectorBasis(val label: String) {
    CHARACTERS("Characters"),
    NO_SPACES("Characters, no spaces"),
    WORDS("Words"),
    LINES("Lines"),
}

/** How strongly a range selector picks the units across its range. */
@Serializable
enum class SelectorShape(val label: String) {
    SQUARE("Square"),
    RAMP_UP("Ramp up"),
    RAMP_DOWN("Ramp down"),
    TRIANGLE("Triangle"),
    ROUND("Round"),
    SMOOTH("Smooth"),
}

/**
 * A text animator: properties that are applied to each character as strongly as its selector
 * picks it. With the range at 0–100% every character gets the full values; animating the range
 * sweeps them across the text.
 */
@Serializable
data class TextAnimatorDef(
    val id: String,
    val name: String = "Animator 1",
    val enabled: Boolean = true,
    /** Keys of [TextAnimators.PROPERTIES] this animator sets, in the order they were added. */
    val props: List<String> = emptyList(),
    /** Fill colour the selected characters take on; null leaves the fill alone. */
    val fillColor: Int? = null,
    val params: AnimParams = AnimParams(),
    val basis: SelectorBasis = SelectorBasis.CHARACTERS,
    val shape: SelectorShape = SelectorShape.SQUARE,
    /** Picks the units in a shuffled order (the same order every frame). */
    val randomize: Boolean = false,
    val seed: Int = 0,
    /** Adds a wiggly selector: the selection wanders between -100% and 100% over time. */
    val wiggly: Boolean = false,
) {
    fun value(key: String, localUs: Long): Float = params.valueAt(TextAnimators.spec(key), localUs)

    fun property(key: String): AnimatableProperty = params.property(TextAnimators.spec(key))

    fun withProperty(key: String, p: AnimatableProperty): TextAnimatorDef = copy(params = params.with(key, p))

    val isAnimated: Boolean get() = params.isAnimated
}

/** How one character is drawn, on top of its laid-out place. */
data class GlyphState(
    /** Offset in reference pixels (1080 on the canvas short side), +y down. */
    val dx: Float = 0f,
    val dy: Float = 0f,
    val scale: Float = 1f,
    val rotationDeg: Float = 0f,
    val opacity: Float = 1f,
    /** Extra space after this character, in reference pixels. */
    val tracking: Float = 0f,
    val blur: Float = 0f,
    /** Fill colour mixed in by [colorMix] (0 keeps the style's colour). */
    val color: Int = 0,
    val colorMix: Float = 0f,
) {
    companion object {
        val NONE = GlyphState()
    }
}

/** Evaluates text animators per character. Shared by the preview and the export renderer. */
object TextAnimators {

    // Animated properties. A property that is added starts at its "added" value (the spec default).
    val PROPERTIES = listOf(
        ParamSpec("posX", "Position X", -2000f, 2000f, 0f),
        ParamSpec("posY", "Position Y", -2000f, 2000f, 80f),
        ParamSpec("scale", "Scale", 0f, 1000f, 0f),
        ParamSpec("rotation", "Rotation", -1440f, 1440f, 90f),
        ParamSpec("opacity", "Opacity", 0f, 100f, 0f),
        ParamSpec("tracking", "Tracking", -200f, 1000f, 40f),
        ParamSpec("blur", "Blur", 0f, 200f, 40f),
    )
    const val FILL = "fill"

    // Range selector.
    val SELECTOR = listOf(
        ParamSpec("start", "Start", 0f, 100f, 0f),
        ParamSpec("end", "End", 0f, 100f, 100f),
        ParamSpec("offset", "Offset", -100f, 100f, 0f),
        ParamSpec("amount", "Amount", -100f, 100f, 100f),
        ParamSpec("smooth", "Smoothness", 0f, 100f, 100f),
        ParamSpec("easeHigh", "Ease high", 0f, 100f, 0f),
        ParamSpec("easeLow", "Ease low", 0f, 100f, 0f),
    )

    // Wiggly selector.
    val WIGGLY = listOf(
        ParamSpec("wps", "Wiggles / second", 0f, 20f, 2f),
        ParamSpec("correlation", "Correlation", 0f, 100f, 50f),
    )

    private val all = (PROPERTIES + SELECTOR + WIGGLY).associateBy { it.key }

    fun spec(key: String): ParamSpec = all[key] ?: ParamSpec(key, key, -1000f, 1000f, 0f)

    fun unit(key: String): String = when (key) {
        "posX", "posY", "tracking", "blur" -> " px"
        "scale", "opacity", "start", "end", "offset", "amount", "smooth", "easeHigh", "easeLow", "correlation" -> "%"
        "rotation" -> "°"
        else -> ""
    }

    /** Next free "Animator n" name. */
    fun nextName(existing: List<TextAnimatorDef>): String {
        var n = existing.size + 1
        while (existing.any { it.name == "Animator $n" }) n++
        return "Animator $n"
    }

    // region Units

    /**
     * Which unit of [basis] each character cluster belongs to (-1: not counted), and how many units
     * there are. [clusterStarts] are the char offsets where clusters start; [lineOf] the line of
     * each cluster.
     */
    fun units(text: String, clusterStarts: IntArray, lineOf: IntArray, basis: SelectorBasis): Pair<IntArray, Int> {
        val n = clusterStarts.size
        val out = IntArray(n)
        fun isSpace(i: Int): Boolean {
            val start = clusterStarts[i]
            val end = if (i + 1 < n) clusterStarts[i + 1] else text.length
            return (start until end).all { text[it].isWhitespace() }
        }
        var count = 0
        when (basis) {
            SelectorBasis.CHARACTERS -> { for (i in 0 until n) out[i] = i; count = n }
            SelectorBasis.NO_SPACES -> for (i in 0 until n) out[i] = if (isSpace(i)) -1 else count++
            SelectorBasis.WORDS -> {
                var inWord = false
                for (i in 0 until n) {
                    if (isSpace(i)) { out[i] = -1; inWord = false } else {
                        if (!inWord) { count++; inWord = true }
                        out[i] = count - 1
                    }
                }
            }
            SelectorBasis.LINES -> {
                for (i in 0 until n) out[i] = lineOf.getOrElse(i) { 0 }
                count = (lineOf.maxOrNull() ?: -1) + 1
            }
        }
        return out to count
    }

    // endregion

    // region Selector

    /** How strongly unit [k] of [count] is picked, before amount and wiggle: 0..1. */
    fun rangeValue(k: Int, count: Int, start: Float, end: Float, offset: Float, shape: SelectorShape, smooth: Float): Float {
        if (count <= 0) return 0f
        var s = (start + offset) / 100f
        var e = (end + offset) / 100f
        if (s > e) { val t = s; s = e; e = t }
        val a = k.toFloat() / count
        val b = (k + 1).toFloat() / count
        val c = (a + b) / 2f
        val width = e - s
        return when (shape) {
            SelectorShape.SQUARE -> {
                val covered = (min(b, e) - max(a, s)).coerceAtLeast(0f) * count
                val hard = if (c >= s && c < e) 1f else 0f
                val soft = covered.coerceIn(0f, 1f)
                hard + (soft - hard) * (smooth / 100f).coerceIn(0f, 1f)
            }
            SelectorShape.RAMP_UP -> if (width <= 0f) (if (c >= e) 1f else 0f) else ((c - s) / width).coerceIn(0f, 1f)
            SelectorShape.RAMP_DOWN -> if (width <= 0f) (if (c < s) 1f else 0f) else (1f - (c - s) / width).coerceIn(0f, 1f)
            SelectorShape.TRIANGLE -> if (c < s || c > e || width <= 0f) 0f else 1f - abs((c - s) / width * 2f - 1f)
            SelectorShape.ROUND -> if (c < s || c > e || width <= 0f) 0f else {
                val u = (c - s) / width * 2f - 1f
                sqrt((1f - u * u).coerceAtLeast(0f))
            }
            SelectorShape.SMOOTH -> if (c < s || c > e || width <= 0f) 0f else {
                val u = (c - s) / width
                ((1.0 - cos(2.0 * PI * u)) / 2.0).toFloat()
            }
        }
    }

    /** Ease high flattens the curve near full selection, ease low near none (a cubic Bézier remap). */
    fun ease(v: Float, easeHigh: Float, easeLow: Float): Float {
        if (easeHigh <= 0f && easeLow <= 0f) return v
        val x1 = (easeLow / 100f).coerceIn(0f, 1f)
        val x2 = 1f - (easeHigh / 100f).coerceIn(0f, 1f)
        // Solve x(t) = v for the curve (0,0) (x1,0) (x2,1) (1,1), then return y(t).
        var lo = 0f
        var hi = 1f
        var t = v
        repeat(24) {
            val m = 1f - t
            val x = 3f * m * m * t * x1 + 3f * m * t * t * x2 + t * t * t
            if (x < v) lo = t else hi = t
            t = (lo + hi) / 2f
        }
        val m = 1f - t
        return 3f * m * t * t + t * t * t
    }

    /** A shuffled order of [count] units, the same for the same seed. */
    fun order(count: Int, seed: Int): IntArray {
        val a = IntArray(count) { it }
        var state = (seed.toLong() * 6364136223846793005L + 1442695040888963407L)
        for (i in count - 1 downTo 1) {
            state = state * 6364136223846793005L + 1442695040888963407L
            val j = ((state ushr 33) % (i + 1)).toInt()
            val t = a[i]; a[i] = a[j]; a[j] = t
        }
        return a
    }

    /** Smooth noise in -1..1 along [x], different for each [seed]. */
    fun noise(seed: Int, x: Float): Float {
        val i = floor(x).toInt()
        val f = x - i
        val u = f * f * (3f - 2f * f)
        return hash(seed, i) + (hash(seed, i + 1) - hash(seed, i)) * u
    }

    private fun hash(seed: Int, i: Int): Float {
        var h = seed * 374761393 + i * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xFFFFFF) / 8388607.5f - 1f
    }

    /** Selection of each unit by [a] at [localUs]: -1..1 with a wiggly selector, else 0..1 (times amount). */
    fun selection(a: TextAnimatorDef, count: Int, localUs: Long): FloatArray {
        val start = a.value("start", localUs)
        val end = a.value("end", localUs)
        val offset = a.value("offset", localUs)
        val amount = a.value("amount", localUs) / 100f
        val smooth = a.value("smooth", localUs)
        val easeHigh = a.value("easeHigh", localUs)
        val easeLow = a.value("easeLow", localUs)
        val order = if (a.randomize) order(count, a.seed) else null
        val wps = a.value("wps", localUs)
        val corr = (a.value("correlation", localUs) / 100f).coerceIn(0f, 1f)
        val time = localUs / 1_000_000f
        return FloatArray(count) { k ->
            val slot = order?.get(k) ?: k
            var v = ease(rangeValue(slot, count, start, end, offset, a.shape, smooth), easeHigh, easeLow) * amount
            if (a.wiggly) v *= noise(a.seed * 31 + 7, time * wps + k * (1f - corr) * 3.7f)
            v
        }
    }

    // endregion

    /**
     * Per-cluster drawing state for [animators] at clip-local [localUs]. Clusters that no unit
     * counts (spaces, for some bases) are left untouched.
     */
    fun evaluate(animators: List<TextAnimatorDef>, text: String, clusterStarts: IntArray, lineOf: IntArray, localUs: Long): Array<GlyphState> {
        val n = clusterStarts.size
        val dx = FloatArray(n); val dy = FloatArray(n); val sc = FloatArray(n) { 1f }; val rot = FloatArray(n)
        val op = FloatArray(n) { 1f }; val tr = FloatArray(n); val bl = FloatArray(n)
        val col = IntArray(n); val mix = FloatArray(n)
        for (a in animators) {
            if (!a.enabled || (a.props.isEmpty() && a.fillColor == null)) continue
            val (unitOf, count) = units(text, clusterStarts, lineOf, a.basis)
            val sel = selection(a, count, localUs)
            val values = a.props.associateWith { a.value(it, localUs) }
            for (i in 0 until n) {
                val u = unitOf[i]
                if (u < 0) continue
                val s = sel[u]
                if (s == 0f) continue
                values["posX"]?.let { dx[i] += it * s }
                values["posY"]?.let { dy[i] += it * s }
                values["scale"]?.let { sc[i] *= (1f + (it / 100f - 1f) * s).coerceAtLeast(0f) }
                values["rotation"]?.let { rot[i] += it * s }
                values["opacity"]?.let { op[i] *= (1f + (it / 100f - 1f) * s).coerceIn(0f, 1f) }
                values["tracking"]?.let { tr[i] += it * s }
                values["blur"]?.let { bl[i] += abs(it * s) }
                a.fillColor?.let { c ->
                    val m = abs(s).coerceIn(0f, 1f)
                    if (m > 0f) {
                        // A later animator's colour lands on top of an earlier one.
                        col[i] = if (mix[i] > 0f) mixColor(col[i], c, m) else c
                        mix[i] = mix[i] + (1f - mix[i]) * m
                    }
                }
            }
        }
        return Array(n) { i ->
            if (dx[i] == 0f && dy[i] == 0f && sc[i] == 1f && rot[i] == 0f && op[i] == 1f && tr[i] == 0f && bl[i] == 0f && mix[i] == 0f) GlyphState.NONE
            else GlyphState(dx[i], dy[i], sc[i], rot[i], op[i], tr[i], bl[i], col[i], mix[i])
        }
    }

    fun mixColor(a: Int, b: Int, t: Float): Int {
        fun ch(x: Int, sh: Int) = (x ushr sh) and 0xFF
        fun lerp(sh: Int) = (ch(a, sh) + (ch(b, sh) - ch(a, sh)) * t).toInt().coerceIn(0, 255)
        return (lerp(24) shl 24) or (lerp(16) shl 16) or (lerp(8) shl 8) or lerp(0)
    }

    // region Presets

    /** One-tap animators, keyed from the clip's start. */
    enum class Preset(val label: String) {
        TYPEWRITER("Typewriter"),
        FADE("Fade in"),
        SLIDE_UP("Slide up"),
        POP("Pop in"),
        BLUR("Blur in"),
        TRACKING("Tracking in"),
        RANDOM("Random fade"),
        WAVE("Wave"),
        DROP_WORDS("Drop words"),
        ROTATE("Rotate in"),
        JITTER("Jitter"),
    }

    fun preset(preset: Preset, id: String, name: String, clipDurationUs: Long, seed: Int = 0): TextAnimatorDef {
        val span = min(1_000_000L, max(200_000L, clipDurationUs / 2))
        fun ramp(key: String, from: Float, to: Float, ease: Easing = Easing.EASE_OUT) = AnimatableProperty(
            from,
            listOf(Keyframe(0, from, ease), Keyframe(span, to, ease)),
        )
        val base = TextAnimatorDef(id = id, name = name, seed = seed)
        fun TextAnimatorDef.set(vararg pairs: Pair<String, Float>) =
            copy(props = props + pairs.map { it.first }, params = pairs.fold(params) { p, (k, v) -> p.withValue(k, v) })
        fun TextAnimatorDef.key(key: String, p: AnimatableProperty) = copy(params = params.with(key, p))
        val reveal = ramp("start", 0f, 100f)
        return when (preset) {
            Preset.TYPEWRITER -> base.set("opacity" to 0f).key("start", ramp("start", 0f, 100f, Easing.LINEAR)).key("smooth", AnimatableProperty(0f))
            Preset.FADE -> base.set("opacity" to 0f).key("start", reveal)
            Preset.SLIDE_UP -> base.set("opacity" to 0f, "posY" to 80f).key("start", reveal).key("easeHigh", AnimatableProperty(60f))
            Preset.POP -> base.set("opacity" to 0f, "scale" to 0f).key("start", reveal)
            Preset.BLUR -> base.set("opacity" to 0f, "blur" to 40f).key("start", reveal)
            Preset.TRACKING -> base.set("tracking" to 40f, "opacity" to 0f).key("amount", ramp("amount", 100f, 0f))
            Preset.RANDOM -> base.set("opacity" to 0f).copy(randomize = true).key("start", reveal)
            Preset.WAVE -> base.set("posY" to -40f).copy(shape = SelectorShape.SMOOTH)
                .key("end", AnimatableProperty(30f)).key("offset", ramp("offset", -30f, 100f, Easing.LINEAR))
            Preset.DROP_WORDS -> base.set("opacity" to 0f, "posY" to -120f).copy(basis = SelectorBasis.WORDS).key("start", reveal)
            Preset.ROTATE -> base.set("opacity" to 0f, "rotation" to -90f).key("start", reveal)
            Preset.JITTER -> base.set("posX" to 12f, "posY" to 12f, "rotation" to 8f).copy(wiggly = true)
                .key("wps", AnimatableProperty(6f)).key("correlation", AnimatableProperty(0f))
        }
    }

    // endregion

    // region Clip-time edits

    fun shiftedAndClipped(list: List<TextAnimatorDef>, deltaUs: Long, durationUs: Long): List<TextAnimatorDef> =
        list.map { a -> a.copy(params = a.params.mapAnimated { it.shiftedAndClipped(deltaUs, durationUs) }) }

    fun timeScaled(list: List<TextAnimatorDef>, factor: Double, durationUs: Long): List<TextAnimatorDef> =
        list.map { a -> a.copy(params = a.params.mapAnimated { it.timeScaled(factor, durationUs) }) }

    fun withFreshIds(list: List<TextAnimatorDef>, newId: () -> String): List<TextAnimatorDef> = list.map { it.copy(id = newId()) }

    fun keyframeTimes(list: List<TextAnimatorDef>): List<Long> = list.flatMap { it.params.keyframeTimes() }

    // endregion
}
