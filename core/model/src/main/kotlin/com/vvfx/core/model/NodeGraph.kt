package com.vvfx.core.model

import kotlinx.serialization.Serializable

/** A tweakable parameter of a node type. */
data class ParamSpec(
    val key: String,
    val label: String,
    val min: Float,
    val max: Float,
    val default: Float,
    /** Integer-stepped parameters render as discrete choices (e.g. mirror mode). */
    val steps: Int = 0,
)

/** The effect node catalog. Every type maps to one or more GPU passes in the FX renderer. */
@Serializable
enum class NodeType(
    val label: String,
    val hasInput: Boolean,
    val hasOutput: Boolean,
    val params: List<ParamSpec>,
) {
    SOURCE("Source", hasInput = false, hasOutput = true, params = emptyList()),
    OUTPUT("Output", hasInput = true, hasOutput = false, params = emptyList()),
    BLUR(
        "Blur", true, true,
        listOf(ParamSpec("radius", "Radius", 0f, 40f, 8f)),
    ),
    SHARPEN(
        "Sharpen", true, true,
        listOf(ParamSpec("amount", "Amount", 0f, 2f, 0.6f)),
    ),
    VIGNETTE(
        "Vignette", true, true,
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 0.5f),
            ParamSpec("radius", "Radius", 0.2f, 1.2f, 0.75f),
            ParamSpec("softness", "Softness", 0.05f, 1f, 0.45f),
        ),
    ),
    FILM_GRAIN(
        "Film grain", true, true,
        listOf(
            ParamSpec("amount", "Amount", 0f, 0.5f, 0.12f),
            ParamSpec("size", "Size", 1f, 4f, 1.5f),
        ),
    ),
    CHROMATIC(
        "RGB split", true, true,
        listOf(ParamSpec("amount", "Amount", 0f, 2f, 0.6f)),
    ),
    PIXELATE(
        "Pixelate", true, true,
        listOf(ParamSpec("size", "Cell size", 2f, 80f, 14f)),
    ),
    GLITCH(
        "Glitch", true, true,
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 0.45f),
            ParamSpec("speed", "Speed", 0.1f, 4f, 1f),
        ),
    ),
    MIRROR(
        "Mirror", true, true,
        listOf(ParamSpec("mode", "Mode", 0f, 3f, 0f, steps = 4)),
    ),
    INVERT(
        "Invert", true, true,
        listOf(ParamSpec("mix", "Mix", 0f, 1f, 1f)),
    ),
    MONO(
        "Mono tint", true, true,
        listOf(
            ParamSpec("amount", "Amount", 0f, 1f, 1f),
            ParamSpec("hue", "Tint hue", 0f, 360f, 30f),
            ParamSpec("tint", "Tint", 0f, 1f, 0f),
        ),
    ),
    GLOW(
        "Glow", true, true,
        listOf(
            ParamSpec("threshold", "Threshold", 0f, 1f, 0.7f),
            ParamSpec("intensity", "Intensity", 0f, 2f, 0.8f),
            ParamSpec("radius", "Radius", 1f, 30f, 10f),
        ),
    ),
    ;

    val isEffect: Boolean get() = hasInput && hasOutput

    fun defaultParams(): Map<String, Float> = params.associate { it.key to it.default }

    companion object {
        val effects: List<NodeType> get() = entries.filter { it.isEffect }

        /** Labels for MIRROR's discrete modes. */
        val mirrorModes = listOf("Left → right", "Right → left", "Top → bottom", "Quad")
    }
}

@Serializable
data class EffectNode(
    val id: String,
    val type: NodeType,
    /** Position on the infinite node canvas, in dp. */
    val x: Float,
    val y: Float,
    val params: Map<String, Float> = type.defaultParams(),
    val enabled: Boolean = true,
) {
    fun param(key: String): Float =
        params[key] ?: type.params.firstOrNull { it.key == key }?.default ?: 0f
}

/** Directed edge from [fromNodeId]'s output port to [toNodeId]'s input port. */
@Serializable
data class NodeConnection(val fromNodeId: String, val toNodeId: String)

/**
 * A per-clip effect graph. Nodes have one input and one output port, so the active result is the
 * chain of nodes on the path from SOURCE to OUTPUT; nodes off that path are kept but inactive.
 */
@Serializable
data class NodeGraph(
    val nodes: List<EffectNode> = emptyList(),
    val connections: List<NodeConnection> = emptyList(),
) {
    val source: EffectNode? get() = nodes.firstOrNull { it.type == NodeType.SOURCE }
    val output: EffectNode? get() = nodes.firstOrNull { it.type == NodeType.OUTPUT }

    fun node(id: String): EffectNode? = nodes.firstOrNull { it.id == id }

    fun outgoing(id: String): NodeConnection? = connections.firstOrNull { it.fromNodeId == id }
    fun incoming(id: String): NodeConnection? = connections.firstOrNull { it.toNodeId == id }

    /**
     * Effect nodes between SOURCE and OUTPUT in processing order, skipping disabled nodes. Returns
     * an empty list if the path is broken, which renders the clip unprocessed.
     */
    fun evaluateChain(): List<EffectNode> = activePath()?.filter { it.type.isEffect && it.enabled } ?: emptyList()

    /** The full SOURCE..OUTPUT path, or null if SOURCE does not reach OUTPUT. */
    fun activePath(): List<EffectNode>? {
        val start = source ?: return null
        val path = mutableListOf(start)
        val seen = hashSetOf(start.id)
        var current = start
        while (current.type != NodeType.OUTPUT) {
            val next = outgoing(current.id)?.let { node(it.toNodeId) } ?: return null
            if (!seen.add(next.id)) return null // cycle
            path += next
            current = next
        }
        return path
    }

    fun isOnActivePath(nodeId: String): Boolean = activePath()?.any { it.id == nodeId } == true

    /**
     * Connects [fromId]'s output to [toId]'s input, replacing whatever was attached to either port.
     * Refuses connections that would create a cycle or use a missing port.
     */
    fun connect(fromId: String, toId: String): NodeGraph {
        val from = node(fromId) ?: return this
        val to = node(toId) ?: return this
        if (fromId == toId || !from.type.hasOutput || !to.type.hasInput) return this
        if (reaches(toId, fromId)) return this
        val kept = connections.filterNot { it.fromNodeId == fromId || it.toNodeId == toId }
        return copy(connections = kept + NodeConnection(fromId, toId))
    }

    fun disconnectInput(nodeId: String): NodeGraph = copy(connections = connections.filterNot { it.toNodeId == nodeId })

    fun disconnectOutput(nodeId: String): NodeGraph = copy(connections = connections.filterNot { it.fromNodeId == nodeId })

    /** Adds a node without wiring it. */
    fun addNode(node: EffectNode): NodeGraph = copy(nodes = nodes + node)

    /**
     * Adds an effect of [type] just before OUTPUT on the active path, which is how the "+ effect"
     * shortcut works when the user does not want to wire nodes by hand.
     */
    fun appendEffect(type: NodeType, id: String): NodeGraph {
        require(type.isEffect) { "$type is not an effect node" }
        val out = output ?: return this
        val upstream = incoming(out.id)?.let { node(it.fromNodeId) } ?: source ?: return this
        val newNode = EffectNode(id, type, x = upstream.x + NODE_SPACING, y = upstream.y)
        // Keep OUTPUT to the right of the new node so the chain reads left to right.
        val outX = maxOf(out.x, newNode.x + NODE_SPACING)
        val base = copy(nodes = nodes.map { if (it.id == out.id) it.copy(x = outX, y = newNode.y) else it } + newNode)
        return base.connect(upstream.id, id).connect(id, out.id)
    }

    /** Removes a node, bridging its neighbours so the chain stays intact. SOURCE/OUTPUT are kept. */
    fun removeNode(id: String): NodeGraph {
        val target = node(id) ?: return this
        if (!target.type.isEffect) return this
        val upstream = incoming(id)?.fromNodeId
        val downstream = outgoing(id)?.toNodeId
        var g = copy(
            nodes = nodes.filterNot { it.id == id },
            connections = connections.filterNot { it.fromNodeId == id || it.toNodeId == id },
        )
        if (upstream != null && downstream != null) g = g.connect(upstream, downstream)
        return g
    }

    fun updateNode(id: String, block: (EffectNode) -> EffectNode): NodeGraph =
        copy(nodes = nodes.map { if (it.id == id) block(it) else it })

    fun moveNode(id: String, x: Float, y: Float): NodeGraph = updateNode(id) { it.copy(x = x, y = y) }

    fun setParam(id: String, key: String, value: Float): NodeGraph = updateNode(id) { it.copy(params = it.params + (key to value)) }

    /** Copies the graph with fresh node ids (used when duplicating or splitting clips). */
    fun withFreshIds(newId: () -> String): NodeGraph {
        val map = nodes.associate { it.id to newId() }
        return NodeGraph(
            nodes = nodes.map { it.copy(id = map.getValue(it.id)) },
            connections = connections.mapNotNull { c ->
                val f = map[c.fromNodeId] ?: return@mapNotNull null
                val t = map[c.toNodeId] ?: return@mapNotNull null
                NodeConnection(f, t)
            },
        )
    }

    /** True if following outputs from [fromId] reaches [targetId]. */
    private fun reaches(fromId: String, targetId: String): Boolean {
        var current: String? = fromId
        val seen = hashSetOf<String>()
        while (current != null && seen.add(current)) {
            if (current == targetId) return true
            current = outgoing(current)?.toNodeId
        }
        return false
    }

    companion object {
        const val NODE_SPACING = 170f

        fun default(newId: () -> String): NodeGraph {
            val src = EffectNode(newId(), NodeType.SOURCE, x = 24f, y = 60f)
            val out = EffectNode(newId(), NodeType.OUTPUT, x = 24f + 2 * NODE_SPACING, y = 60f)
            return NodeGraph(listOf(src, out), listOf(NodeConnection(src.id, out.id)))
        }
    }
}
