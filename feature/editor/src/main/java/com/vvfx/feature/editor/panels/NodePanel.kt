package com.vvfx.feature.editor.panels

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.widget.PopupMenu
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import com.vvfx.core.model.EffectClip
import com.vvfx.core.model.EffectNode
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.NodeGraph
import com.vvfx.core.model.NodeType
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.selectIndex
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel
import com.vvfx.feature.effects.ui.NodeGraphView

/**
 * Node Graph mode: the effect graph of the target clip on the left and an inspector for the
 * selected node on the right. Only nodes on the Source → Output path render.
 */
class NodePanel(context: Context, private val vm: EditorViewModel) : EditorPanel(context) {

    private val graphView = NodeGraphView(context)
    private val inspector = context.vertical().apply { setPadding(dp(10), dp(4), dp(10), dp(12)) }
    private val inspectorScroll = NestedScrollView(context)
    private val empty = context.bodyText("Select a video or adjustment clip, or move the playhead over a clip, to edit its effects.").apply {
        gravity = Gravity.CENTER
        setPadding(dp(24), 0, dp(24), 0)
    }
    private val body = context.horizontal().apply { gravity = Gravity.TOP }

    private var targetId: String? = null
    private var graph: NodeGraph = NodeGraph()
    private var selectedNode: String? = null
    private var inspectorFor: String? = null
    private var paramRows: Map<String, PropertyRowView> = emptyMap()

    init {
        addView(empty, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        inspectorScroll.addView(inspector, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(graphView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        body.addView(
            View(context).apply { setBackgroundColor(VvfxColors.BORDER) },
            LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT),
        )
        body.addView(inspectorScroll, LinearLayout.LayoutParams(dp(176), LinearLayout.LayoutParams.MATCH_PARENT))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        graphView.listener = object : NodeGraphView.Listener {
            override fun onNodeSelected(nodeId: String?) = vm.selectNode(nodeId)
            override fun onNodeMoved(nodeId: String, x: Float, y: Float) {
                targetId?.let { vm.moveNode(it, nodeId, x, y) }
            }
            override fun onConnect(fromId: String, toId: String) {
                targetId?.let { vm.connectNodes(it, fromId, toId) }
            }
            override fun onDisconnectInput(nodeId: String) {
                targetId?.let { vm.disconnectNodeInput(it, nodeId) }
            }
            override fun onNodeLongPress(nodeId: String) = showNodeMenu(graphView, nodeId)
        }
    }

    override fun bind(state: EditorState, positionUs: Long) {
        val target = vm.gradeTarget(state.project)
        val g = when (target) {
            is MediaClip -> target.graph
            is EffectClip -> target.graph
            else -> null
        }
        if (target == null || g == null) {
            targetId = null
            empty.visibility = View.VISIBLE
            body.visibility = View.GONE
            return
        }
        empty.visibility = View.GONE
        body.visibility = View.VISIBLE
        val newTarget = target.id != targetId
        targetId = target.id
        graph = g
        selectedNode = state.selectedNodeId?.takeIf { g.node(it) != null }
        graphView.setGraph(g, selectedNode)
        if (newTarget) graphView.post { graphView.fitToContent() }
        bindInspector(target.displayName)
    }

    private fun bindInspector(clipName: String) {
        val node = selectedNode?.let(graph::node)
        val key = node?.let { it.id + it.type } ?: "none:$targetId"
        if (key != inspectorFor) {
            inspectorFor = key
            inspector.removeAllViews()
            paramRows = emptyMap()
            buildInspector(clipName, node)
        }
        node?.let { n ->
            paramRows.forEach { (k, row) -> row.setValue(n.param(k)) }
            bypassGroup?.selectIndex(if (n.enabled) 0 else 1)
        }
    }

    private var bypassGroup: com.google.android.material.chip.ChipGroup? = null

    private fun buildInspector(clipName: String, node: EffectNode?) {
        val clipId = targetId ?: return
        val add = MaterialButton(context).apply {
            text = "Add node"
            setIconResource(UiR.drawable.ic_add)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            setOnClickListener { v -> showAddMenu(v) }
        }
        inspector.addView(add.withMargins(top = dp(6)))
        bypassGroup = null
        if (node == null || !node.type.isEffect) {
            inspector.addView(context.monoText(clipName).withMargins(top = dp(10)))
            inspector.addView(
                context.bodyText(
                    when (node?.type) {
                        NodeType.SOURCE -> "Source: the clip's graded frame."
                        NodeType.OUTPUT -> "Output: what you see. Nodes off the Source → Output path are bypassed."
                        else -> "Tap a node to edit it. Drag from an output port to an input port to wire nodes; drag a wire off an input to cut it."
                    },
                ).withMargins(top = dp(6)),
            )
            return
        }
        inspector.addView(context.titleText(node.type.label).withMargins(top = dp(10)))
        val (bypassRow, group) = context.chipRow(listOf("On", "Bypass"), if (node.enabled) 0 else 1) { vm.toggleNode(clipId, node.id) }
        bypassGroup = group
        inspector.addView(bypassRow)
        if (!graph.isOnActivePath(node.id)) {
            inspector.addView(context.bodyText("Not connected to Output", VvfxColors.AMBER).withMargins(top = dp(4)))
        }
        val rows = LinkedHashMap<String, PropertyRowView>()
        node.type.params.forEach { spec ->
            val format: (Float) -> String = if (spec.steps > 1) {
                { v -> if (node.type == NodeType.MIRROR) NodeType.mirrorModes.getOrElse(v.toInt()) { v.toInt().toString() } else v.toInt().toString() }
            } else {
                { v -> "%.2f".format(v) }
            }
            val row = context.propertyRow(spec.label, spec.min, spec.max, spec.default, spec.steps, format) { v, f ->
                vm.setNodeParam(clipId, node.id, spec.key, v, f)
            }
            rows[spec.key] = row
            inspector.addView(compactRow(row))
        }
        paramRows = rows
        val delete = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Delete node"
            setIconResource(UiR.drawable.ic_delete)
            setOnClickListener { vm.removeNode(clipId, node.id) }
        }
        inspector.addView(delete.withMargins(top = dp(10)))
    }

    /** Stacks label above slider so rows fit the narrow inspector. */
    private fun compactRow(row: PropertyRowView): View {
        row.orientation = LinearLayout.HORIZONTAL
        val label = row.getChildAt(0)
        (label.layoutParams as? LinearLayout.LayoutParams)?.width = dp(56)
        (row.getChildAt(2).layoutParams as? LinearLayout.LayoutParams)?.width = dp(40)
        return row
    }

    private fun showAddMenu(anchor: View) {
        val clipId = targetId ?: return
        val types = NodeType.entries.filter { it.isEffect }
        PopupMenu(context, anchor).apply {
            types.forEachIndexed { i, t -> menu.add(0, i, i, t.label) }
            setOnMenuItemClickListener { item ->
                vm.addNode(clipId, types[item.itemId])
                true
            }
        }.show()
    }

    private fun showNodeMenu(anchor: View, nodeId: String) {
        val clipId = targetId ?: return
        val node = graph.node(nodeId) ?: return
        if (!node.type.isEffect) return
        PopupMenu(context, anchor).apply {
            menu.add(0, 0, 0, if (node.enabled) "Bypass" else "Enable")
            menu.add(0, 1, 1, "Delete")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    0 -> vm.toggleNode(clipId, nodeId)
                    1 -> vm.removeNode(clipId, nodeId)
                }
                true
            }
        }.show()
    }
}
