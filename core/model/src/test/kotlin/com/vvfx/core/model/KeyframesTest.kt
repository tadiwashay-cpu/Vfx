package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyframesTest {
    private val linear = AnimatableProperty(
        0f,
        listOf(Keyframe(0, 0f, Easing.LINEAR), Keyframe(1_000_000, 10f, Easing.LINEAR), Keyframe(2_000_000, 0f, Easing.HOLD)),
    )

    @Test fun staticPropertyReturnsValue() {
        assertEquals(3f, AnimatableProperty(3f).valueAt(12345), 0f)
    }

    @Test fun linearInterpolationBetweenKeyframes() {
        assertEquals(5f, linear.valueAt(500_000), 1e-4f)
        assertEquals(10f, linear.valueAt(1_000_000), 1e-4f)
        assertEquals(5f, linear.valueAt(1_500_000), 1e-4f)
    }

    @Test fun clampsOutsideRange() {
        assertEquals(0f, linear.valueAt(-5), 0f)
        assertEquals(0f, linear.valueAt(9_000_000), 0f)
    }

    @Test fun holdKeepsValueUntilNextKeyframe() {
        val p = AnimatableProperty(0f, listOf(Keyframe(0, 1f, Easing.HOLD), Keyframe(1_000_000, 5f)))
        assertEquals(1f, p.valueAt(999_000), 0f)
        assertEquals(5f, p.valueAt(1_000_000), 0f)
    }

    @Test fun easingEndpointsAreExact() {
        Easing.entries.filter { it != Easing.HOLD }.forEach {
            assertEquals("$it start", 0f, it.apply(0f), 1e-5f)
            assertEquals("$it end", 1f, it.apply(1f), 1e-5f)
        }
    }

    @Test fun withValueAtOnStaticChangesBase() {
        val p = AnimatableProperty(1f).withValueAt(500, 2f)
        assertFalse(p.isAnimated)
        assertEquals(2f, p.value, 0f)
    }

    @Test fun withValueAtOnAnimatedInsertsSortedKeyframe() {
        val p = linear.withValueAt(1_500_000, 7f)
        assertEquals(listOf(0L, 1_000_000L, 1_500_000L, 2_000_000L), p.keyframes.map { it.timeUs })
        assertEquals(7f, p.valueAt(1_500_000), 0f)
    }

    @Test fun toggleAddsThenRemovesKeyframe() {
        val added = AnimatableProperty(4f).toggleKeyframe(250_000)
        assertTrue(added.isAnimated)
        assertEquals(4f, added.valueAt(0), 0f)
        val removed = added.toggleKeyframe(250_000 + 5_000)
        assertFalse(removed.isAnimated)
        assertEquals(4f, removed.value, 0f)
    }

    @Test fun shiftedAndClippedDropsOutsideKeyframes() {
        val shifted = linear.shiftedAndClipped(-1_000_000, 1_000_000)
        assertEquals(listOf(0L, 1_000_000L), shifted.keyframes.map { it.timeUs })
        assertEquals(10f, shifted.valueAt(0), 1e-4f)
    }

    @Test fun keyframeNavigation() {
        assertEquals(1_000_000L, linear.nextKeyframeTime(0))
        assertEquals(1_000_000L, linear.previousKeyframeTime(2_000_000))
        assertNull(linear.previousKeyframeTime(0))
    }
}
