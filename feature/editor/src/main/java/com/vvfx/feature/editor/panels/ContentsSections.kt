package com.vvfx.feature.editor.panels

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.vvfx.core.model.AnimatableProperty
import com.vvfx.core.model.Clip
import com.vvfx.core.model.FillKind
import com.vvfx.core.model.LineCap
import com.vvfx.core.model.LineJoin
import com.vvfx.core.model.ParamSpec
import com.vvfx.core.model.SelectorBasis
import com.vvfx.core.model.SelectorShape
import com.vvfx.core.model.ShapeClip
import com.vvfx.core.model.ShapeItem
import com.vvfx.core.model.ShapeKind
import com.vvfx.core.model.ShapeOp
import com.vvfx.core.model.ShapeOpType
import com.vvfx.core.model.Shapes
import com.vvfx.core.model.TextAnimatorDef
import com.vvfx.core.model.TextAnimators
import com.vvfx.core.model.TextClip
import com.vvfx.core.ui.PropertyRowView
import com.vvfx.core.ui.R as UiR
import com.vvfx.core.ui.VvfxColors
import com.vvfx.core.ui.dp
import com.vvfx.core.ui.pressScale
import com.vvfx.core.ui.selectIndex
import com.vvfx.feature.editor.EditorState
import com.vvfx.feature.editor.EditorViewModel

internal typealias PanelUpdater = (EditorState, Clip?, Long) -> Unit

/**
 * Properties panel sections for a shape layer's contents and a text clip's animators. Each list
 * is rebuilt only when its entries (or their operators) are added, removed or reordered; values
 * refresh through the updaters as the playhead moves. Cards open and close by tapping their name
 * and keep their open state and tab across rebuilds.
 */
internal class ContentsSections(private val context: Context, private val vm: EditorViewModel) {

    private val expanded = mutableSetOf<String>()
    private val tabs = mutableMapOf<String, Int>()

    // region Shape layer contents --------------------------------------------------------------------

    fun shapeContents(content: LinearLayout, updaters: MutableList<PanelUpdater>, clipId: String) {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Contents"), LinearLayout.LayoutParams(0, WRAP, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_shape_rect, "Add rectangle") { vm.addShapeItem(clipId, ShapeKind.RECTANGLE) })
        head.addView(context.iconButton(UiR.drawable.ic_shape_ellipse, "Add ellipse") { vm.addShapeItem(clipId, ShapeKind.ELLIPSE) })
        head.addView(context.iconButton(UiR.drawable.ic_polygon, "Add polygon") { vm.addShapeItem(clipId, ShapeKind.POLYGON) })
        head.addView(context.iconButton(UiR.drawable.ic_star, "Add star") { vm.addShapeItem(clipId, ShapeKind.STAR) })
        head.addView(context.iconButton(UiR.drawable.ic_pen, "Draw a path with the pen") { vm.addShapeItem(clipId, ShapeKind.PATH) })
        compact(head, 1)
        content.addView(head)
        val hint = context.bodyText()
        content.addView(hint)
        val list = context.vertical()
        content.addView(list)

        var key: List<String>? = null
        var known: Set<String>? = null
        val cardUpdaters = mutableListOf<(EditorState, List<ShapeItem>, Long) -> Unit>()
        updaters += { s, c, pos ->
            val items = (c as? ShapeClip)?.items.orEmpty()
            val k = items.map { item -> item.id + ":" + item.ops.joinToString(",") { it.id } }
            if (k != key) {
                key = k
                val ids = items.map { it.id }.toSet()
                val before = known
                // The first time the top item opens; later, each new item opens.
                if (before == null) items.firstOrNull()?.let { expanded += it.id } else expanded += ids - before
                known = ids
                list.removeAllViews()
                cardUpdaters.clear()
                items.forEachIndexed { i, item -> shapeCard(list, clipId, item, i, items.size, cardUpdaters) }
            }
            val local = c?.let { (pos - it.startUs).coerceIn(0, it.durationUs) } ?: 0L
            cardUpdaters.forEach { it(s, items, local) }
            val editing = s.maskShapeItem && items.any { it.id == s.maskId }
            hint.text = when {
                editing && s.maskPen -> "Tap the preview to add points; drag as you tap to round them. Tap the first point to close the shape, or the tick to leave it open."
                editing -> "Drag points to reshape, or inside to move. Tap an edge to add a point, double-tap a point to round it, long-press to remove it."
                items.isEmpty() -> "Add a shape with the buttons above."
                else -> ""
            }
            hint.visibility = if (hint.text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun shapeCard(
        list: LinearLayout,
        clipId: String,
        first: ShapeItem,
        index: Int,
        count: Int,
        cardUpdaters: MutableList<(EditorState, List<ShapeItem>, Long) -> Unit>,
    ) {
        val itemId = first.id
        val kind = first.kind
        val block = card(list)
        val body = context.vertical()

        // Name row: tap the name to open or close the card.
        val top = context.horizontal()
        val name = context.titleText().apply { textSize = 15f }
        top.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
        val edit = if (kind == ShapeKind.PATH) {
            context.iconButton(UiR.drawable.ic_edit, "Edit the path on the preview") {
                val s = vm.state.value
                vm.editShapePath(if (s.maskShapeItem && s.maskId == itemId) null else itemId)
            }.also { top.addView(it) }
        } else {
            null
        }
        val pathKey = if (kind == ShapeKind.PATH) {
            context.iconButton(UiR.drawable.ic_keyframe, "Path keyframe") { vm.toggleShapePathKey(clipId, itemId) }.also { top.addView(it) }
        } else {
            null
        }
        val eye = context.iconButton(UiR.drawable.ic_eye, "Show or hide") {
            vm.updateShapeItem(clipId, itemId) { it.copy(visible = !it.visible) }
        }
        top.addView(eye)
        val chevron = context.iconButton(UiR.drawable.ic_chevron_down, "Show settings") {}
        top.addView(chevron)
        compact(top, 1)
        block.addView(top)
        block.addView(body)
        fun applyOpen() {
            val open = itemId in expanded
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.setImageResource(if (open) UiR.drawable.ic_chevron_up else UiR.drawable.ic_chevron_down)
            chevron.contentDescription = if (open) "Hide settings" else "Show settings"
        }
        val toggle = View.OnClickListener {
            if (!expanded.remove(itemId)) expanded += itemId
            applyOpen()
        }
        name.setOnClickListener(toggle)
        chevron.setOnClickListener(toggle)
        applyOpen()

        // Tabs.
        val tabNames = listOf(if (kind == ShapeKind.PATH) "Path" else "Shape", "Fill", "Stroke", "Transform", opsLabel(first.ops.size))
        val pages = tabNames.map { context.vertical() }
        val tab = tabs[itemId] ?: 0
        val (tabRow, _) = context.chipRow(tabNames, tab) { i ->
            tabs[itemId] = i
            pages.forEachIndexed { j, p -> p.visibility = if (j == i) View.VISIBLE else View.GONE }
        }
        body.addView(tabRow)
        pages.forEachIndexed { j, p ->
            p.visibility = if (j == tab) View.VISIBLE else View.GONE
            body.addView(p)
        }

        val rows = mutableMapOf<String, PropertyRowView>()
        fun addRow(page: LinearLayout, spec: ParamSpec) {
            rows[spec.key] = paramRow(spec, Shapes.unit(spec.key), { v, f -> vm.setShapeParam(clipId, itemId, spec.key, v, f) }) {
                vm.toggleShapeParamKey(clipId, itemId, spec.key)
            }.also { page.addView(it) }
        }

        // Shape / Path.
        val shapePage = pages[0]
        var closedGroup: ChipGroup? = null
        if (kind == ShapeKind.PATH) {
            val (row, group) = context.chipRow(listOf("Closed", "Open"), 0) { i -> vm.setShapePathClosed(clipId, itemId, i == 0) }
            shapePage.addView(row)
            closedGroup = group
            shapePage.addView(
                MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Edit points on the preview"
                    setIconResource(UiR.drawable.ic_pen)
                    setOnClickListener { vm.editShapePath(itemId) }
                }.withMargins(top = context.dp(4)),
            )
        } else {
            Shapes.geometry(kind).forEach { addRow(shapePage, it) }
        }

        // Fill.
        val fillPage = pages[1]
        val fillKinds = FillKind.entries
        val (fillRow, fillGroup) = context.chipRow(listOf("None") + fillKinds.map { it.label }, 0) { i ->
            vm.updateShapeItem(clipId, itemId) { if (i == 0) it.copy(fill = false) else it.copy(fill = true, fillKind = fillKinds[i - 1]) }
        }
        fillPage.addView(fillRow)
        val fillColorLabel = context.sectionLabel("Color")
        val fillSwatches = SwatchRow(context, SWATCHES) { color -> vm.updateShapeItem(clipId, itemId) { it.copy(fillColor = color, fill = true) } }
        val endLabel = context.sectionLabel("End color")
        val endSwatches = SwatchRow(context, SWATCHES) { color -> vm.updateShapeItem(clipId, itemId) { it.copy(fillColor2 = color) } }
        fillPage.addView(fillColorLabel)
        fillPage.addView(scrolling(fillSwatches))
        fillPage.addView(endLabel)
        val endScroll = scrolling(endSwatches)
        fillPage.addView(endScroll)
        Shapes.FILL.forEach { addRow(fillPage, it) }

        // Stroke.
        val strokePage = pages[2]
        val (strokeRow, strokeGroup) = context.chipRow(listOf("None", "Stroke"), 0) { i ->
            vm.updateShapeItem(clipId, itemId) { it.copy(stroke = i == 1) }
        }
        strokePage.addView(strokeRow)
        strokePage.addView(context.sectionLabel("Color"))
        val strokeSwatches = SwatchRow(context, SWATCHES) { color -> vm.updateShapeItem(clipId, itemId) { it.copy(strokeColor = color, stroke = true) } }
        strokePage.addView(scrolling(strokeSwatches))
        Shapes.STROKE.forEach { addRow(strokePage, it) }
        strokePage.addView(context.sectionLabel("Line cap"))
        val caps = LineCap.entries
        val (capRow, capGroup) = context.chipRow(caps.map { it.label }, 0) { i -> vm.updateShapeItem(clipId, itemId) { it.copy(cap = caps[i]) } }
        strokePage.addView(capRow)
        strokePage.addView(context.sectionLabel("Line join"))
        val joins = LineJoin.entries
        val (joinRow, joinGroup) = context.chipRow(joins.map { it.label }, 0) { i -> vm.updateShapeItem(clipId, itemId) { it.copy(join = joins[i]) } }
        strokePage.addView(joinRow)

        // Transform.
        Shapes.TRANSFORM.forEach { addRow(pages[3], it) }

        // Operators: add any number, applied top to bottom.
        val opsPage = pages[4]
        opsPage.addView(
            actionChips(ShapeOpType.entries.map { it.label }) { i -> vm.addShapeOp(clipId, itemId, ShapeOpType.entries[i]) },
        )
        val opUpdaters = mutableListOf<(ShapeItem, Long) -> Unit>()
        first.ops.forEachIndexed { j, op -> opCard(opsPage, clipId, itemId, op, j, first.ops.size, opUpdaters) }

        // Order and delete.
        val actions = context.horizontal()
        actions.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        if (index > 0) actions.addView(context.iconButton(UiR.drawable.ic_chevron_up, "Move up") { vm.moveShapeItem(clipId, itemId, -1) })
        if (index < count - 1) actions.addView(context.iconButton(UiR.drawable.ic_chevron_down, "Move down") { vm.moveShapeItem(clipId, itemId, 1) })
        actions.addView(context.iconButton(UiR.drawable.ic_duplicate, "Duplicate") { vm.duplicateShapeItem(clipId, itemId) })
        actions.addView(context.iconButton(UiR.drawable.ic_delete, "Delete") { vm.deleteShapeItem(clipId, itemId) })
        compact(actions, 1)
        body.addView(actions)

        cardUpdaters += { s, items, local ->
            items.firstOrNull { it.id == itemId }?.let { item ->
                val editing = s.maskShapeItem && s.maskId == itemId
                name.text = item.name
                name.setTextColor(
                    when {
                        editing -> VvfxColors.KEYFRAME
                        item.visible -> VvfxColors.TEXT_PRIMARY
                        else -> VvfxColors.TEXT_DISABLED
                    },
                )
                eye.setImageResource(if (item.visible) UiR.drawable.ic_eye else UiR.drawable.ic_eye_off)
                edit?.apply {
                    setImageResource(if (editing) UiR.drawable.ic_check else UiR.drawable.ic_edit)
                    contentDescription = if (editing) "Done editing the path" else "Edit the path on the preview"
                }
                pathKey?.apply {
                    setImageResource(if (item.pathKeyNear(local) != null) UiR.drawable.ic_keyframe_filled else UiR.drawable.ic_keyframe)
                    imageTintList = ColorStateList.valueOf(if (item.pathKeys.isNotEmpty()) VvfxColors.KEYFRAME else VvfxColors.TEXT_SECONDARY)
                }
                closedGroup?.selectIndex(if (item.path?.closed != false) 0 else 1)

                fillGroup.selectIndex(if (!item.fill) 0 else 1 + item.fillKind.ordinal)
                fillSwatches.select(item.fillColor)
                endSwatches.select(item.fillColor2)
                val gradient = item.fill && item.fillKind != FillKind.SOLID
                fillColorLabel.text = if (gradient) "Start color" else "Color"
                endLabel.visibility = if (gradient) View.VISIBLE else View.GONE
                endScroll.visibility = endLabel.visibility
                rows["gAngle"]?.visibility = if (item.fill && item.fillKind == FillKind.LINEAR) View.VISIBLE else View.GONE
                rows["gLength"]?.visibility = if (gradient) View.VISIBLE else View.GONE

                strokeGroup.selectIndex(if (item.stroke) 1 else 0)
                strokeSwatches.select(item.strokeColor)
                capGroup.selectIndex(item.cap.ordinal)
                joinGroup.selectIndex(item.join.ordinal)

                rows.forEach { (key, row) -> bindRow(row, item.spec(key), item.property(key), local) }
                opUpdaters.forEach { it(item, local) }
            }
        }
    }

    private fun opCard(
        page: LinearLayout,
        clipId: String,
        itemId: String,
        op: ShapeOp,
        index: Int,
        count: Int,
        opUpdaters: MutableList<(ShapeItem, Long) -> Unit>,
    ) {
        val opId = op.id
        val block = context.vertical().apply {
            background = GradientDrawable().apply {
                cornerRadius = context.dp(10).toFloat()
                setColor(VvfxColors.BG_SURFACE)
                setStroke(context.dp(1), VvfxColors.BORDER)
            }
            setPadding(context.dp(10), 0, context.dp(2), context.dp(6))
        }
        page.addView(block, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
        val top = context.horizontal()
        val title = context.bodyText(op.type.label, VvfxColors.TEXT_PRIMARY)
        top.addView(title, LinearLayout.LayoutParams(0, WRAP, 1f))
        val eye = context.iconButton(UiR.drawable.ic_eye, "Turn on or off") {
            vm.updateShapeOp(clipId, itemId, opId) { it.copy(enabled = !it.enabled) }
        }
        top.addView(eye)
        if (index > 0) top.addView(context.iconButton(UiR.drawable.ic_chevron_up, "Move up") { vm.moveShapeOp(clipId, itemId, opId, -1) })
        if (index < count - 1) top.addView(context.iconButton(UiR.drawable.ic_chevron_down, "Move down") { vm.moveShapeOp(clipId, itemId, opId, 1) })
        top.addView(context.iconButton(UiR.drawable.ic_delete, "Remove") { vm.deleteShapeOp(clipId, itemId, opId) })
        compact(top, 1)
        block.addView(top)
        val rows = op.type.params.associate { spec ->
            spec.key to paramRow(spec, Shapes.unit(spec.key), { v, f -> vm.setShapeOpParam(clipId, itemId, opId, spec.key, v, f) }) {
                vm.toggleShapeOpKey(clipId, itemId, opId, spec.key)
            }.also { block.addView(it) }
        }
        opUpdaters += { item, local ->
            item.ops.firstOrNull { it.id == opId }?.let { o ->
                title.setTextColor(if (o.enabled) VvfxColors.TEXT_PRIMARY else VvfxColors.TEXT_DISABLED)
                eye.setImageResource(if (o.enabled) UiR.drawable.ic_eye else UiR.drawable.ic_eye_off)
                rows.forEach { (key, row) -> bindRow(row, o.spec(key), o.property(key), local) }
            }
        }
    }

    private fun opsLabel(n: Int) = if (n == 0) "Operators" else "Operators ($n)"

    // endregion

    // region Text animators ------------------------------------------------------------------------

    fun textAnimators(content: LinearLayout, updaters: MutableList<PanelUpdater>, clipId: String) {
        val head = context.horizontal()
        head.addView(context.sectionLabel("Animators"), LinearLayout.LayoutParams(0, WRAP, 1f))
        head.addView(context.iconButton(UiR.drawable.ic_add, "Add an empty animator") { vm.addTextAnimator(clipId, null) })
        compact(head, 1)
        content.addView(head)
        val presets = TextAnimators.Preset.entries
        content.addView(actionChips(presets.map { it.label }) { i -> vm.addTextAnimator(clipId, presets[i]) })
        val list = context.vertical()
        content.addView(list)

        var key: List<String>? = null
        var known: Set<String>? = null
        val cardUpdaters = mutableListOf<(List<TextAnimatorDef>, Long) -> Unit>()
        updaters += { _, c, pos ->
            val animators = (c as? TextClip)?.animators.orEmpty()
            val k = animators.map { it.id }
            if (k != key) {
                key = k
                val ids = k.toSet()
                val before = known
                // Only animators added while the panel is open start open.
                if (before != null) expanded += ids - before
                known = ids
                list.removeAllViews()
                cardUpdaters.clear()
                animators.forEachIndexed { i, a -> animatorCard(list, clipId, a, i, animators.size, cardUpdaters) }
            }
            val local = c?.let { (pos - it.startUs).coerceIn(0, it.durationUs) } ?: 0L
            cardUpdaters.forEach { it(animators, local) }
        }
    }

    private fun animatorCard(
        list: LinearLayout,
        clipId: String,
        first: TextAnimatorDef,
        index: Int,
        count: Int,
        cardUpdaters: MutableList<(List<TextAnimatorDef>, Long) -> Unit>,
    ) {
        val id = first.id
        val block = card(list)
        val body = context.vertical()
        val top = context.horizontal()
        val name = context.titleText().apply { textSize = 15f }
        top.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
        val eye = context.iconButton(UiR.drawable.ic_eye, "Turn on or off") {
            vm.updateTextAnimator(clipId, id) { it.copy(enabled = !it.enabled) }
        }
        top.addView(eye)
        val chevron = context.iconButton(UiR.drawable.ic_chevron_down, "Show settings") {}
        top.addView(chevron)
        compact(top, 1)
        block.addView(top)
        block.addView(body)
        fun applyOpen() {
            val open = id in expanded
            body.visibility = if (open) View.VISIBLE else View.GONE
            chevron.setImageResource(if (open) UiR.drawable.ic_chevron_up else UiR.drawable.ic_chevron_down)
            chevron.contentDescription = if (open) "Hide settings" else "Show settings"
        }
        val toggle = View.OnClickListener {
            if (!expanded.remove(id)) expanded += id
            applyOpen()
        }
        name.setOnClickListener(toggle)
        chevron.setOnClickListener(toggle)
        applyOpen()

        val tabNames = listOf("Properties", "Range", "Wiggly")
        val pages = tabNames.map { context.vertical() }
        val tab = tabs[id] ?: 0
        val (tabRow, _) = context.chipRow(tabNames, tab) { i ->
            tabs[id] = i
            pages.forEachIndexed { j, p -> p.visibility = if (j == i) View.VISIBLE else View.GONE }
        }
        body.addView(tabRow)
        pages.forEachIndexed { j, p ->
            p.visibility = if (j == tab) View.VISIBLE else View.GONE
            body.addView(p)
        }

        val rows = mutableMapOf<String, PropertyRowView>()
        fun addRow(page: LinearLayout, spec: ParamSpec) {
            rows[spec.key] = paramRow(spec, TextAnimators.unit(spec.key), { v, f -> vm.setTextAnimatorParam(clipId, id, spec.key, v, f) }) {
                vm.toggleTextAnimatorKey(clipId, id, spec.key)
            }.also { page.addView(it) }
        }

        // Properties: pick what the selected characters get, then their values.
        val propsPage = pages[0]
        val propKeys = TextAnimators.PROPERTIES.map { it.key } + TextAnimators.FILL
        val propLabels = TextAnimators.PROPERTIES.map { it.label } + "Fill color"
        val propChips = ChipGroup(context).apply { chipSpacingHorizontal = context.dp(6) }
        propKeys.forEachIndexed { i, k ->
            propChips.addView(
                Chip(context).apply {
                    text = propLabels[i]
                    isCheckable = true
                    pressScale()
                    setOnClickListener { vm.toggleTextAnimatorProp(clipId, id, k) }
                },
            )
        }
        propsPage.addView(propChips)
        TextAnimators.PROPERTIES.forEach { addRow(propsPage, it) }
        val fillLabel = context.sectionLabel("Fill color")
        val fillSwatches = SwatchRow(context, SWATCHES) { color -> vm.updateTextAnimator(clipId, id) { it.copy(fillColor = color) } }
        val fillScroll = scrolling(fillSwatches)
        propsPage.addView(fillLabel)
        propsPage.addView(fillScroll)

        // Range selector.
        val rangePage = pages[1]
        rangePage.addView(context.sectionLabel("Based on"))
        val bases = SelectorBasis.entries
        val (basisRow, basisGroup) = context.chipRow(bases.map { it.label }, 0) { i -> vm.updateTextAnimator(clipId, id) { it.copy(basis = bases[i]) } }
        rangePage.addView(basisRow)
        rangePage.addView(context.sectionLabel("Shape"))
        val shapes = SelectorShape.entries
        val (shapeRow, shapeGroup) = context.chipRow(shapes.map { it.label }, 0) { i -> vm.updateTextAnimator(clipId, id) { it.copy(shape = shapes[i]) } }
        rangePage.addView(shapeRow)
        val (orderRow, orderGroup) = context.chipRow(listOf("In order", "Random order"), 0) { i ->
            vm.updateTextAnimator(clipId, id) { it.copy(randomize = i == 1) }
        }
        rangePage.addView(orderRow.withMargins(top = context.dp(6)))
        TextAnimators.SELECTOR.forEach { addRow(rangePage, it) }

        // Wiggly selector.
        val wigglyPage = pages[2]
        val (wigglyRow, wigglyGroup) = context.chipRow(listOf("Off", "On"), 0) { i -> vm.updateTextAnimator(clipId, id) { it.copy(wiggly = i == 1) } }
        wigglyPage.addView(wigglyRow)
        TextAnimators.WIGGLY.forEach { addRow(wigglyPage, it) }

        val actions = context.horizontal()
        actions.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        if (index > 0) actions.addView(context.iconButton(UiR.drawable.ic_chevron_up, "Move up") { vm.moveTextAnimator(clipId, id, -1) })
        if (index < count - 1) actions.addView(context.iconButton(UiR.drawable.ic_chevron_down, "Move down") { vm.moveTextAnimator(clipId, id, 1) })
        actions.addView(context.iconButton(UiR.drawable.ic_delete, "Delete") { vm.deleteTextAnimator(clipId, id) })
        compact(actions, 1)
        body.addView(actions)

        cardUpdaters += { animators, local ->
            animators.firstOrNull { it.id == id }?.let { a ->
                name.text = a.name
                name.setTextColor(if (a.enabled) VvfxColors.TEXT_PRIMARY else VvfxColors.TEXT_DISABLED)
                eye.setImageResource(if (a.enabled) UiR.drawable.ic_eye else UiR.drawable.ic_eye_off)
                propKeys.forEachIndexed { i, k ->
                    val on = if (k == TextAnimators.FILL) a.fillColor != null else k in a.props
                    (propChips.getChildAt(i) as? Chip)?.let { if (it.isChecked != on) it.isChecked = on }
                }
                TextAnimators.PROPERTIES.forEach { spec -> rows[spec.key]?.visibility = if (spec.key in a.props) View.VISIBLE else View.GONE }
                val fillOn = a.fillColor != null
                fillLabel.visibility = if (fillOn) View.VISIBLE else View.GONE
                fillScroll.visibility = fillLabel.visibility
                fillSwatches.select(a.fillColor)
                basisGroup.selectIndex(a.basis.ordinal)
                shapeGroup.selectIndex(a.shape.ordinal)
                orderGroup.selectIndex(if (a.randomize) 1 else 0)
                wigglyGroup.selectIndex(if (a.wiggly) 1 else 0)
                TextAnimators.WIGGLY.forEach { spec -> rows[spec.key]?.visibility = if (a.wiggly) View.VISIBLE else View.GONE }
                rows.forEach { (key, row) -> bindRow(row, TextAnimators.spec(key), a.property(key), local) }
            }
        }
    }

    // endregion

    // region Helpers -------------------------------------------------------------------------------

    private fun card(list: LinearLayout): LinearLayout {
        val block = context.vertical().apply {
            background = GradientDrawable().apply {
                cornerRadius = context.dp(12).toFloat()
                setColor(VvfxColors.BG_ELEVATED)
                setStroke(context.dp(1), VvfxColors.BORDER)
            }
            setPadding(context.dp(10), context.dp(2), context.dp(4), context.dp(8))
        }
        list.addView(block, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = context.dp(8) })
        return block
    }

    /** Smaller icon buttons from [from] on, so a name keeps room next to them on a phone. */
    private fun compact(row: LinearLayout, from: Int) {
        for (i in from until row.childCount) {
            (row.getChildAt(i) as? ImageButton)?.apply {
                layoutParams = LinearLayout.LayoutParams(context.dp(38), context.dp(40))
                setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
            }
        }
    }

    private fun scrolling(view: View): HorizontalScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(view)
    }

    /** A row of chips that each do something once (they don't stay selected). */
    private fun actionChips(labels: List<String>, onTap: (Int) -> Unit): View {
        val group = ChipGroup(context).apply {
            isSingleLine = true
            chipSpacingHorizontal = context.dp(6)
        }
        labels.forEachIndexed { i, label ->
            group.addView(
                Chip(context).apply {
                    text = label
                    isCheckable = false
                    isChipIconVisible = true
                    chipIcon = androidx.core.content.ContextCompat.getDrawable(context, UiR.drawable.ic_add)
                    chipIconSize = context.dp(16).toFloat()
                    chipIconTint = ColorStateList.valueOf(VvfxColors.TEXT_SECONDARY)
                    pressScale()
                    setOnClickListener { onTap(i) }
                },
            )
        }
        return scrolling(group)
    }

    private fun paramRow(spec: ParamSpec, unit: String, onChange: (Float, Boolean) -> Unit, onKey: () -> Unit): PropertyRowView =
        context.propertyRow(spec.label, spec.min, spec.max, spec.default, steps = spec.steps, format = formatter(spec, unit), onChange = onChange)
            .also { it.onKeyframeClick = onKey }

    private fun formatter(spec: ParamSpec, unit: String): (Float) -> String = when {
        spec.steps == 2 && spec.key == "smooth" -> { v -> if (v >= 0.5f) "Smooth" else "Corner" }
        spec.max - spec.min <= 60f && spec.steps == 0 -> { v -> "%.1f%s".format(v, unit) }
        else -> { v -> "%.0f%s".format(v, unit) }
    }

    private fun bindRow(row: PropertyRowView, spec: ParamSpec, ap: AnimatableProperty, local: Long) {
        val v = ap.valueAt(local)
        row.setValue(v)
        row.setHighlighted(ap.isAnimated || v != spec.default)
        row.setKeyframeState(
            when {
                !spec.animatable -> PropertyRowView.KeyframeState.HIDDEN
                ap.keyframeNear(local) != null -> PropertyRowView.KeyframeState.ON_KEYFRAME
                ap.isAnimated -> PropertyRowView.KeyframeState.ANIMATED
                else -> PropertyRowView.KeyframeState.STATIC
            },
        )
    }

    // endregion

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val SWATCHES = listOf(
            0xFFFFFFFF.toInt(),
            0xFF101010.toInt(),
            0xFFFFB020.toInt(),
            0xFFFF6B5A.toInt(),
            0xFFFF4FA3.toInt(),
            0xFFB07CFF.toInt(),
            0xFF5AB4FF.toInt(),
            0xFF00E5FF.toInt(),
            0xFF5AE0A8.toInt(),
        )
    }
}
