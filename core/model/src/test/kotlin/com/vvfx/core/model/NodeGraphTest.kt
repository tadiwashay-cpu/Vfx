package com.vvfx.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeGraphTest {
    private var n = 0
    private val ids: () -> String = { "n${n++}" }

    @Test fun defaultGraphHasEmptyChain() {
        val g = NodeGraph.default(ids)
        assertTrue(g.evaluateChain().isEmpty())
        assertEquals(2, g.activePath()!!.size)
    }

    @Test fun appendEffectKeepsOrder() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "blur").appendEffect(NodeType.VIGNETTE, "vig")
        assertEquals(listOf(NodeType.BLUR, NodeType.VIGNETTE), g.evaluateChain().map { it.type })
        val out = g.output!!
        assertTrue("output stays right of chain", g.nodes.filter { it.type.isEffect }.all { it.x < out.x })
    }

    @Test fun connectRefusesCycles() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "a").appendEffect(NodeType.INVERT, "b")
        val cyclic = g.connect("b", "a")
        assertEquals(g, cyclic)
    }

    @Test fun brokenPathYieldsNoChain() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "a").disconnectOutput("a")
        assertNull(g.activePath())
        assertTrue(g.evaluateChain().isEmpty())
    }

    @Test fun removeNodeBridgesNeighbours() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "a").appendEffect(NodeType.INVERT, "b").appendEffect(NodeType.MONO, "c")
        val removed = g.removeNode("b")
        assertEquals(listOf(NodeType.BLUR, NodeType.MONO), removed.evaluateChain().map { it.type })
    }

    @Test fun disabledNodesAreSkipped() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "a").appendEffect(NodeType.INVERT, "b")
            .updateNode("a") { it.copy(enabled = false) }
        assertEquals(listOf(NodeType.INVERT), g.evaluateChain().map { it.type })
    }

    @Test fun rewiringBypassesNode() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.BLUR, "a").appendEffect(NodeType.INVERT, "b")
        val src = g.source!!.id
        val bypass = g.connect(src, "b")
        assertEquals(listOf(NodeType.INVERT), bypass.evaluateChain().map { it.type })
    }

    @Test fun freshIdsPreserveTopology() {
        val g = NodeGraph.default(ids).appendEffect(NodeType.GLOW, "x")
        val copy = g.withFreshIds(ids)
        assertEquals(g.evaluateChain().map { it.type }, copy.evaluateChain().map { it.type })
        assertTrue(copy.nodes.none { c -> g.nodes.any { it.id == c.id } })
    }
}
