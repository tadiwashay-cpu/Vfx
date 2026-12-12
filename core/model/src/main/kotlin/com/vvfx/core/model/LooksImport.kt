package com.vvfx.core.model

import kotlin.math.abs

/**
 * Turns a Magic Bullet Looks effect from a preset into VVFX effects, keeping the look's tool chain
 * order: runs of colour tools become a v_Looks effect (one table, tools in the stored order), and
 * Diffusion, Haze and Edge Softness become v_Diffusion, v_Haze and v_EdgeSoftness. The look's
 * Strength becomes v_Looks' strength; the other effects take it into their own strength.
 */
internal object LooksImport {
    private val colourCodes = mapOf(
        "expo" to Looks.Tool.EXPOSURE,
        "shad" to Looks.Tool.SHADOWS,
        "4way" to Looks.Tool.FOUR_WAY,
        "husa" to Looks.Tool.HUE_SAT,
        "fltr" to Looks.Tool.FILTER,
        "crv2" to Looks.Tool.CURVES,
    )

    /** Tool names for the import log, by code. */
    private val names = mapOf(
        "expo" to "Exposure", "shad" to "Shadows & Highlights", "4way" to "4-Way", "husa" to "Hue/Saturation",
        "fltr" to "Filter", "crv2" to "Curves", "diff" to "Diffusion", "haze" to "Haze", "edgs" to "Edge Softness",
    )

    fun convert(fx: FfxEffect, c: PresetImport.Ctx, newId: () -> String, notes: MutableList<String>): List<Effect> {
        val data = fx.params.firstNotNullOfOrNull { p -> p.data?.takeIf { MblLook.isLook(it) } }
        if (data == null) {
            notes += "The look's data is missing from the preset"
            return emptyList()
        }
        val tools = MblLook.tools(data)
        if (tools.isEmpty()) {
            notes += "The look has no tools"
            return emptyList()
        }
        val strengthParam = fx.param("Strength")
        val strength = c.prop(strengthParam, 100f)
        val staticStrength = (strengthParam?.value ?: 100.0) / 100.0

        val out = ArrayList<Effect>()
        var colour = ColourRun()
        fun flush() {
            if (colour.tools.isNotEmpty()) out += colour.effect(newId(), strength)
            colour = ColourRun()
        }
        for (t in tools) {
            val name = names[t.code] ?: "Tool \"${t.code}\""
            val kind = colourCodes[t.code]
            when {
                kind != null -> {
                    if (kind in colour.tools) flush()
                    colour.add(kind, t, notes, name)
                }
                t.code == "diff" -> { flush(); out += diffusion(t, newId(), staticStrength, notes, name) }
                t.code == "haze" -> { flush(); out += haze(t, newId(), staticStrength, notes, name) }
                t.code == "edgs" -> { flush(); out += edges(t, newId(), staticStrength, notes, name) }
                else -> notes += "$name has no v_ version yet"
            }
        }
        flush()
        if (out.size > 1 && (strengthParam?.isAnimated == true || staticStrength < 1.0) && out.any { it.type != EffectType.V_LOOKS }) {
            notes += "Look strength ${"%.0f".format(staticStrength * 100)}% is applied to each tool separately"
        }
        return out
    }

    /** Consecutive colour tools that become one v_Looks effect. */
    private class ColourRun {
        val tools = ArrayList<Looks.Tool>()
        private val values = HashMap<String, Float>()

        fun add(kind: Looks.Tool, t: MblTool, notes: MutableList<String>, name: String) {
            tools += kind
            val v = t.values
            fun at(i: Int, d: Double = 0.0) = v.getOrElse(i) { d }
            when (kind) {
                Looks.Tool.EXPOSURE -> values["exposure"] = at(0).toFloat().coerceIn(-4f, 4f)
                Looks.Tool.SHADOWS -> {
                    values["shadows"] = at(0).toFloat().coerceIn(-1f, 1f)
                    values["highlights"] = at(1).toFloat().coerceIn(-1f, 1f)
                }
                Looks.Tool.FOUR_WAY -> {
                    // [?, ?, ?, then per wheel r, g, b, strength %, then range settings].
                    for ((k, w) in Looks.wheels.withIndex()) {
                        val base = 3 + k * 4
                        if (base + 2 >= v.size) break
                        val (level, hue, amount) = Looks.wheelFromRgb(at(base, 0.5), at(base + 1, 0.5), at(base + 2, 0.5))
                        val s = (at(base + 3, 100.0) / 100.0).toFloat()
                        values["${w}Level"] = (level * s).coerceIn(-1f, 1f)
                        values["${w}Hue"] = hue
                        values["${w}Color"] = (amount * s).coerceIn(0f, 1f)
                    }
                    if (abs(at(0)) > 1e-6 || abs(at(1)) > 1e-6) notes += "$name: its first two settings are not supported yet"
                    val range = v.drop(19)
                    if (range.isNotEmpty() && range != listOf(50.0, 50.0, 0.0, 0.0, 1.0).take(range.size)) {
                        notes += "$name: tonal range settings are shown with the defaults"
                    }
                }
                Looks.Tool.HUE_SAT -> {
                    values["hue"] = at(0).toFloat().coerceIn(-180f, 180f)
                    values["saturation"] = at(1, 100.0).toFloat().coerceIn(0f, 200f)
                }
                Looks.Tool.FILTER -> {
                    val r = at(0, 1.0).toFloat()
                    val g = at(1, 1.0).toFloat()
                    val b = at(2, 1.0).toFloat()
                    val hsv = ColorMath.rgbToHsv(r, g, b)
                    values["filterHue"] = hsv[0] * 360f
                    values["filterColor"] = hsv[1]
                    values["filterStrength"] = at(3).toFloat().coerceIn(-1f, 1f)
                    values["filterLuma"] = 1f
                }
                Looks.Tool.CURVES -> {
                    // Blocks of 36 numbers per curve (master, red, green, blue): on flag, point
                    // count, then (x, offset from the diagonal) pairs.
                    for ((k, ch) in Looks.curveChannels.withIndex()) {
                        val base = k * CURVE_BLOCK
                        if (base + 1 >= v.size) break
                        val n = at(base + 1).toInt().coerceIn(0, (CURVE_BLOCK - 2) / 2)
                        if (at(base) < 0.5 || n == 0) continue
                        val pts = (0 until n).map { i ->
                            val x = at(base + 2 + i * 2).toFloat().coerceIn(0f, 1f)
                            x to (x + at(base + 3 + i * 2).toFloat()).coerceIn(0f, 1f)
                        }
                        val kept = if (pts.size <= Looks.MAX_CURVE_POINTS) pts else {
                            notes += "$name: ${pts.size} points on one curve; ${Looks.MAX_CURVE_POINTS} are kept"
                            List(Looks.MAX_CURVE_POINTS) { i -> pts[i * (pts.size - 1) / (Looks.MAX_CURVE_POINTS - 1)] }
                        }
                        values += Looks.curveParams(ch, kept)
                    }
                }
            }
        }

        fun effect(id: String, strength: AnimatableProperty): Effect {
            val order = tools + Looks.Tool.entries.filter { it !in tools }
            val base = Effect(id, EffectType.V_LOOKS).let { e -> e.copy(params = e.params + values + ("order" to Looks.orderCode(order).toFloat())) }
            return base.withProperty("strength", strength)
        }
    }

    private const val CURVE_BLOCK = 36

    private fun tint(r: Double, g: Double, b: Double): Pair<Float, Float> {
        val hsv = ColorMath.rgbToHsv(r.toFloat(), g.toFloat(), b.toFloat())
        return hsv[0] * 360f to hsv[1]
    }

    private fun diffusion(t: MblTool, id: String, strength: Double, notes: MutableList<String>, name: String): Effect {
        val v = t.values
        fun at(i: Int, d: Double = 0.0) = v.getOrElse(i) { d }
        if (abs(at(5)) > 1e-6) notes += "$name: grunge is not supported yet"
        val (hue, sat) = tint(at(6, 1.0), at(7, 1.0), at(8, 1.0))
        return Effect(id, EffectType.V_DIFFUSION).let { e ->
            e.copy(
                params = e.params + mapOf(
                    "size" to at(0, 40.0).toFloat().coerceIn(0f, 400f),
                    "strength" to (at(1, 0.5) * 100 * strength).toFloat().coerceIn(0f, 100f),
                    "highlights" to at(2).toFloat().coerceIn(0f, 100f),
                    "bias" to at(3, 50.0).toFloat().coerceIn(0f, 100f),
                    "brightness" to at(4).toFloat().coerceIn(-2f, 2f),
                    "tintHue" to hue,
                    "tint" to sat,
                ),
            )
        }
    }

    private fun haze(t: MblTool, id: String, strength: Double, notes: MutableList<String>, name: String): Effect {
        val v = t.values
        fun at(i: Int, d: Double = 0.0) = v.getOrElse(i) { d }
        if ((4..7).any { abs(at(it)) > 1e-6 }) notes += "$name: position settings are not supported yet"
        val (hue, sat) = tint(at(8, 1.0), at(9, 1.0), at(10, 1.0))
        return Effect(id, EffectType.V_HAZE).let { e ->
            e.copy(
                params = e.params + mapOf(
                    "size" to at(0, 40.0).toFloat().coerceIn(0f, 400f),
                    "strength" to (at(1, 50.0) * strength).toFloat().coerceIn(0f, 100f),
                    "veil" to at(2, 50.0).toFloat().coerceIn(0f, 100f),
                    "brightness" to at(3, -1.0).toFloat().coerceIn(-4f, 2f),
                    "hazeHue" to hue,
                    "hazeColor" to sat,
                ),
            )
        }
    }

    private fun edges(t: MblTool, id: String, strength: Double, notes: MutableList<String>, name: String): Effect {
        val v = t.values
        fun at(i: Int, d: Double = 0.0) = v.getOrElse(i) { d }
        notes += "$name: shape settings are approximated"
        return Effect(id, EffectType.V_EDGE_SOFT).let { e ->
            e.copy(
                params = e.params + mapOf(
                    "size" to (at(0, 3.0) * 10).toFloat().coerceIn(0f, 200f),
                    "strength" to (100 * strength).toFloat().coerceIn(0f, 100f),
                    "radius" to at(4, 1.0).toFloat().coerceIn(0.2f, 2f),
                    "feather" to at(5, 0.5).toFloat().coerceIn(0f, 1f),
                ),
            )
        }
    }
}
