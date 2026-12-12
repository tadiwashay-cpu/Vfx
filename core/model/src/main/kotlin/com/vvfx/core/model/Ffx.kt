package com.vvfx.core.model

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * An After Effects animation preset (.ffx), read into plain data: the effects it holds, in stack
 * order, with every setting's value or keyframes, plus layer properties such as Opacity.
 *
 * The file is a big-endian RIFF ("RIFX", form "FaFX") of nested chunks. What matters here:
 * - `beso`: the time scale (units per second), frame rate and comp size the preset was saved in.
 * - `sspc`: one effect instance. `fnam` is its display name; `parT` (only on the first instance
 *   of an effect type) lists its settings: each `tdmn` match name followed by a `pard` with the
 *   setting's display name and, for menus, a `pdnm` with the choices ("A|B|C").
 * - `tdgp` inside `sspc`: the instance's values, as `tdmn` + `LIST tdbs` pairs. In a `tdbs`,
 *   `cdat` holds the static value(s) as doubles and `LIST list` (`lhd3` header + `ldat` records)
 *   holds keyframes.
 * - A `tdbs` outside an effect is a layer property; the `tdsp` before it gives its path
 *   (e.g. ADBE Transform Group / ADBE Opacity).
 *
 * A one-dimensional keyframe record is 48 bytes: time (u32, in time-scale units), in and out
 * interpolation (1 linear, 2 bezier, 3 hold), flags, then value, in speed, in influence, out speed
 * and out influence as doubles. Speeds are in value units per second, influences 0..1.
 */
object Ffx {
    class FormatException(message: String) : Exception(message)

    fun read(bytes: ByteArray): FfxPreset {
        if (bytes.size < 12 || ascii(bytes, 0) != "RIFX" || ascii(bytes, 8) != "FaFX") {
            throw FormatException("Not an After Effects preset (.ffx)")
        }
        return Reader(bytes).read()
    }

    /** True when [bytes] start like a preset file. */
    fun looksLikeFfx(bytes: ByteArray): Boolean = bytes.size >= 12 && ascii(bytes, 0) == "RIFX" && ascii(bytes, 8) == "FaFX"

    private fun ascii(b: ByteArray, off: Int) = String(b, off, 4, Charsets.ISO_8859_1)

    private class Chunk(val id: String, val data: Int, val size: Int) {
        val end get() = data + size
    }

    private class ParamDef(val name: String, val options: List<String>)

    private class Reader(private val b: ByteArray) {
        private val buf = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
        private var timescale = 30720.0
        private var fps = 30.0
        private var width = 1920
        private var height = 1080
        private val defs = HashMap<String, ParamDef>()
        private val effects = ArrayList<FfxEffect>()
        private val layerProps = ArrayList<FfxParam>()
        private var path: List<String> = emptyList()

        fun read(): FfxPreset {
            // Settings' names come first in file order for the first instance only, so collect
            // every definition before building effects.
            collectDefs(12, b.size)
            walk(12, b.size)
            return FfxPreset(fps, timescale, width, height, effects, layerProps)
        }

        private fun chunks(start: Int, end: Int): Sequence<Chunk> = sequence {
            var off = start
            while (off + 8 <= end && off + 8 <= b.size) {
                val id = String(b, off, 4, Charsets.ISO_8859_1)
                val size = buf.getInt(off + 4)
                if (size < 0 || off + 8 + size > b.size) return@sequence
                yield(Chunk(id, off + 8, size))
                off += 8 + size + (size and 1)
            }
        }

        private fun cstr(c: Chunk): String {
            var n = 0
            while (n < c.size && b[c.data + n] != 0.toByte()) n++
            return String(b, c.data, n, Charsets.ISO_8859_1).trim()
        }

        private fun cstr(off: Int, max: Int): String {
            var n = 0
            while (n < max && off + n < b.size && b[off + n] != 0.toByte()) n++
            return String(b, off, n, Charsets.ISO_8859_1).trim()
        }

        /** Text of a chunk holding a nested `Utf8` chunk (`tdsn`, `fnam`, `pdnm`). */
        private fun utf8(c: Chunk): String =
            chunks(c.data, c.end).firstOrNull { it.id == "Utf8" }?.let { String(b, it.data, it.size, Charsets.UTF_8) }.orEmpty()

        private fun listType(c: Chunk) = if (c.size >= 4) String(b, c.data, 4, Charsets.ISO_8859_1) else ""

        private fun collectDefs(start: Int, end: Int) {
            for (c in chunks(start, end)) {
                if (c.id != "LIST") continue
                when (listType(c)) {
                    "parT" -> {
                        var match: String? = null
                        for (p in chunks(c.data + 4, c.end)) {
                            when (p.id) {
                                "tdmn" -> match = cstr(p)
                                "pard" -> match?.let { defs[it] = ParamDef(cstr(p.data + 16, 32), emptyList()) }
                                "pdnm" -> match?.let { m ->
                                    val d = defs[m] ?: ParamDef("", emptyList())
                                    defs[m] = ParamDef(d.name, utf8(p).split('|'))
                                }
                            }
                        }
                    }
                    else -> collectDefs(c.data + 4, c.end)
                }
            }
        }

        private fun walk(start: Int, end: Int) {
            var lastName: String? = null
            for (c in chunks(start, end)) {
                when (c.id) {
                    "beso" -> readHeader(c)
                    "tdmn" -> lastName = cstr(c)
                    "LIST" -> when (listType(c)) {
                        "tdsp" -> readPath(c)
                        "sspc" -> readEffect(c)
                        "tdbs" -> {
                            val match = path.lastOrNull() ?: lastName ?: "?"
                            layerProps += readValue(c, match, match.removePrefix("ADBE ").trim(), emptyList())
                        }
                        "btdk" -> Unit
                        else -> walk(c.data + 4, c.end)
                    }
                }
            }
        }

        private fun readHeader(c: Chunk) {
            if (c.size < 28) return
            val ts = buf.getInt(c.data + 12).toLong() and 0xFFFFFFFFL
            val rate = (buf.getInt(c.data + 16).toLong() and 0xFFFFFFFFL) / 65536.0
            if (ts > 0) timescale = ts.toDouble()
            if (rate > 0) fps = rate
            val w = buf.getShort(c.data + 24).toInt() and 0xFFFF
            val h = buf.getShort(c.data + 26).toInt() and 0xFFFF
            if (w > 0 && h > 0) {
                width = w
                height = h
            }
        }

        private fun readPath(c: Chunk) {
            val names = ArrayList<String>()
            fun collect(s: Int, e: Int) {
                for (x in chunks(s, e)) {
                    if (x.id == "tdmn") names += cstr(x) else if (x.id == "LIST") collect(x.data + 4, x.end)
                }
            }
            collect(c.data + 4, c.end)
            val real = names.filter { it != "ADBE End of path sentinel" }
            if (real.isNotEmpty()) path = real
        }

        private fun readEffect(c: Chunk) {
            var display = ""
            val params = ArrayList<FfxParam>()
            for (x in chunks(c.data + 4, c.end)) {
                if (x.id == "fnam") display = utf8(x)
                if (x.id == "LIST" && listType(x) == "tdgp") readGroup(x, params)
            }
            val match = params.firstOrNull { it.matchName.contains('-') }?.matchName?.substringBeforeLast('-')
                ?: path.lastOrNull() ?: display
            effects += FfxEffect(match, display.ifBlank { match }, params)
        }

        private fun readGroup(c: Chunk, out: MutableList<FfxParam>) {
            var match: String? = null
            for (x in chunks(c.data + 4, c.end)) {
                when (x.id) {
                    "tdmn" -> match = cstr(x)
                    "LIST" -> when (listType(x)) {
                        "tdbs" -> match?.let { m ->
                            val d = defs[m]
                            out += readValue(x, m, d?.name.orEmpty(), d?.options.orEmpty())
                        }
                        "tdgp" -> readGroup(x, out)
                        // Arbitrary data a plug-in keeps with the setting just read (e.g. a look).
                        "aRbs" -> match?.let { m ->
                            val i = out.indexOfLast { it.matchName == m }
                            val blob = chunks(x.data + 4, x.end).firstOrNull { it.id == "aRbp" }
                            if (i >= 0 && blob != null) out[i] = out[i].copy(data = b.copyOfRange(blob.data, blob.end))
                        }
                    }
                }
            }
        }

        private fun readValue(c: Chunk, match: String, name: String, options: List<String>): FfxParam {
            var values: List<Double> = emptyList()
            var keys: List<FfxKey> = emptyList()
            var min: Double? = null
            var max: Double? = null
            for (x in chunks(c.data + 4, c.end)) {
                when (x.id) {
                    "cdat" -> values = List(x.size / 8) { buf.getDouble(x.data + it * 8) }
                    "tdum" -> if (x.size >= 8) min = buf.getDouble(x.data)
                    "tduM" -> if (x.size >= 8) max = buf.getDouble(x.data)
                    "LIST" -> if (listType(x) == "list") keys = readKeys(x)
                }
            }
            return FfxParam(match, name, values, keys, options, min, max)
        }

        private fun readKeys(c: Chunk): List<FfxKey> {
            var count = 0
            var size = 0
            val out = ArrayList<FfxKey>()
            for (x in chunks(c.data + 4, c.end)) {
                if (x.id == "lhd3" && x.size >= 20) {
                    count = buf.getInt(x.data + 8)
                    size = buf.getInt(x.data + 16)
                }
                if (x.id == "ldat" && size >= 16 && count > 0) {
                    for (i in 0 until count) {
                        val r = x.data + i * size
                        if (r + size > x.end) break
                        val time = (buf.getInt(r).toLong() and 0xFFFFFFL) / timescale
                        val inInterp = b[r + 4].toInt()
                        val outInterp = b[r + 5].toInt()
                        val doubles = (size - 8) / 8
                        fun d(k: Int) = if (k < doubles) buf.getDouble(r + 8 + k * 8) else 0.0
                        out += if (size == ONE_D_RECORD) {
                            FfxKey(time, d(0), d(1), d(2), d(3), d(4), inInterp, outInterp)
                        } else {
                            // Multi-dimensional records: keep the first value; easing defaults to smooth.
                            FfxKey(time, d(0), 0.0, 1.0 / 3, 0.0, 1.0 / 3, inInterp, outInterp, simplified = true)
                        }
                    }
                }
            }
            return out.sortedBy { it.timeSec }
        }
    }

    private const val ONE_D_RECORD = 48
}

data class FfxPreset(
    val fps: Double,
    val timescale: Double,
    val width: Int,
    val height: Int,
    val effects: List<FfxEffect>,
    /** Layer properties the preset animates (Opacity, Position...), outside any effect. */
    val layerProperties: List<FfxParam>,
) {
    /** Time from the first to the last keyframe anywhere in the preset, in seconds (0 when nothing is animated). */
    val animatedSpanSec: Double
        get() {
            val times = (effects.flatMap { it.params } + layerProperties).flatMap { p -> p.keys.map { it.timeSec } }
            return if (times.isEmpty()) 0.0 else times.max()
        }
}

data class FfxEffect(
    /** Internal name, e.g. "S_Shake", "BCC6LensBlur", "ADBE Brightness & Contrast 2". */
    val matchName: String,
    /** Name shown in the effect panel, e.g. "BCC Lens Blur". */
    val displayName: String,
    val params: List<FfxParam>,
) {
    /** Setting by display name (case-insensitive), first match. */
    fun param(name: String): FfxParam? = params.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** Setting by match-name suffix, e.g. "0050" for "S_Shake-0050". */
    fun byIndex(suffix: String): FfxParam? = params.firstOrNull { it.matchName.endsWith("-$suffix") }

    /** Static value of a setting found by name, or [default]. */
    fun value(name: String, default: Double): Double = param(name)?.value ?: default
}

data class FfxParam(
    val matchName: String,
    val name: String,
    val values: List<Double>,
    val keys: List<FfxKey> = emptyList(),
    /** Menu choices; the value is a 1-based index into them. */
    val options: List<String> = emptyList(),
    val min: Double? = null,
    val max: Double? = null,
    /** A plug-in's own data stored with this setting (Magic Bullet Looks keeps its whole look here). */
    val data: ByteArray? = null,
) {
    val value: Double? get() = keys.firstOrNull()?.value ?: values.firstOrNull()
    val isAnimated: Boolean get() = keys.isNotEmpty()

    /** The chosen menu entry, if this is a menu. */
    val choice: String? get() = value?.toInt()?.let { options.getOrNull(it - 1) }?.trim()

    /** True for a checkbox that is on. */
    val isOn: Boolean get() = (value ?: 0.0) >= 0.5
}

data class FfxKey(
    val timeSec: Double,
    val value: Double,
    val inSpeed: Double,
    val inInfluence: Double,
    val outSpeed: Double,
    val outInfluence: Double,
    /** 1 linear, 2 bezier, 3 hold. */
    val inInterp: Int,
    val outInterp: Int,
    /** True when the record was multi-dimensional and only its first value was read. */
    val simplified: Boolean = false,
)
