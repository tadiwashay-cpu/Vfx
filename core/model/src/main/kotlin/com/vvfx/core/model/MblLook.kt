package com.vvfx.core.model

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One tool of a Magic Bullet Looks look: its four-letter code, layout version and stored numbers. */
data class MblTool(val code: String, val version: Int, val values: List<Double>)

/**
 * Reads the look Magic Bullet Looks keeps in a preset (the plug-in data of its "Look" setting).
 *
 * The data starts with "MBL2" and is a list of tagged items (four-letter tag, big-endian u32
 * length, body). The tool chain is the `#tls` item: a u32 tool count, then one `tool` item per
 * tool, in chain order. A tool's body is its code (e.g. `expo`), a u32 layout version, a u32 count
 * and that many big-endian doubles.
 */
object MblLook {
    fun isLook(data: ByteArray?): Boolean = data != null && data.size >= 8 && String(data, 0, 4, Charsets.ISO_8859_1) == "MBL2"

    /** The tools of the look in [data], in chain order; empty when there are none or the data is not a look. */
    fun tools(data: ByteArray): List<MblTool> {
        if (!isLook(data)) return emptyList()
        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val list = indexOf(data, "#tls".toByteArray(Charsets.ISO_8859_1))
        if (list < 0 || list + 12 > data.size) return emptyList()
        val count = buf.getInt(list + 8)
        if (count !in 0..256) return emptyList()
        val out = ArrayList<MblTool>()
        var p = list + 12
        repeat(count) {
            if (p + 8 > data.size || String(data, p, 4, Charsets.ISO_8859_1) != "tool") return out
            val len = buf.getInt(p + 4)
            val body = p + 8
            if (len < 12 || body + len > data.size) return out
            val code = String(data, body, 4, Charsets.ISO_8859_1)
            val version = buf.getInt(body + 4)
            val n = buf.getInt(body + 8)
            if (n < 0 || 12 + n.toLong() * 8 > len) return out
            out += MblTool(code, version, List(n) { buf.getDouble(body + 12 + it * 8) })
            p = body + len
        }
        return out
    }

    private fun indexOf(data: ByteArray, tag: ByteArray): Int {
        outer@ for (i in 0..data.size - tag.size) {
            for (k in tag.indices) if (data[i + k] != tag[k]) continue@outer
            return i
        }
        return -1
    }
}
