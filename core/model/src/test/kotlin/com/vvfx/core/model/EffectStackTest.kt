package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EffectStackTest {
    private val base = listOf(Effect("a", EffectType.BLUR), Effect("b", EffectType.INVERT), Effect("c", EffectType.MONO))

    @Test fun addAppendsWithDefaults() {
        val s = EffectStack.add(emptyList(), EffectType.VIGNETTE, "v")
        assertEquals(1, s.size)
        assertEquals(0.5f, s[0].param("amount"), 0f)
    }

    @Test fun disabledEffectsAreSkipped() {
        val s = EffectStack.update(base, "b") { it.copy(enabled = false) }
        assertEquals(listOf(EffectType.BLUR, EffectType.MONO), EffectStack.active(s).map { it.type })
    }

    @Test fun moveReordersAndClamps() {
        assertEquals(listOf("b", "a", "c"), EffectStack.move(base, "a", 1).map { it.id })
        assertEquals(listOf("c", "a", "b"), EffectStack.move(base, "c", -5).map { it.id })
        assertEquals(base, EffectStack.move(base, "c", 1))
    }

    @Test fun removeAndParams() {
        val s = EffectStack.setParam(EffectStack.remove(base, "b"), "a", "radius", 3f)
        assertEquals(listOf("a", "c"), s.map { it.id })
        assertEquals(3f, s[0].param("radius"), 0f)
    }

    @Test fun freshIdsKeepTypes() {
        var n = 0
        val copy = EffectStack.withFreshIds(base) { "x${n++}" }
        assertEquals(base.map { it.type }, copy.map { it.type })
        assertTrue(copy.none { c -> base.any { it.id == c.id } })
    }
}
