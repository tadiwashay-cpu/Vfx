package com.vvfx.core.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class ShapesAndTextAnimatorsTest {
    private var n = 0
    private val ids: () -> String = { "id${n++}" }

    private fun base(vararg seconds: Int): Project {
        val p = Project.create("Test", Canvas.LANDSCAPE_16_9, 0)
        val media = seconds.mapIndexed { i, s -> MediaInfo("content://m$i", "m$i", s * 1_000_000L, 1920, 1080, hasVideo = true, hasAudio = true) }
        return TimelineEditor.insertMedia(p, media, null, ids).first
    }

    private fun clusters(text: String) = IntArray(text.length) { it }

    // region Range selector

    @Test fun fullRangePicksEverything() {
        for (shape in listOf(SelectorShape.SQUARE)) {
            for (k in 0 until 4) assertEquals(1f, TextAnimators.rangeValue(k, 4, 0f, 100f, 0f, shape, 100f), 1e-5f)
        }
    }

    @Test fun squareStartSkipsTheFirstHalf() {
        val v = (0 until 4).map { TextAnimators.rangeValue(it, 4, 50f, 100f, 0f, SelectorShape.SQUARE, 0f) }
        assertEquals(listOf(0f, 0f, 1f, 1f), v)
        // Smooth: a unit half inside the range is half picked.
        assertEquals(0.5f, TextAnimators.rangeValue(1, 4, 37.5f, 100f, 0f, SelectorShape.SQUARE, 100f), 1e-4f)
    }

    @Test fun offsetMovesTheRange() {
        val v = (0 until 4).map { TextAnimators.rangeValue(it, 4, 0f, 25f, 50f, SelectorShape.SQUARE, 0f) }
        assertEquals(listOf(0f, 0f, 1f, 0f), v)
    }

    @Test fun shapesRiseAndPeakWhereTheyShould() {
        val up = (0 until 5).map { TextAnimators.rangeValue(it, 5, 0f, 100f, 0f, SelectorShape.RAMP_UP, 100f) }
        assertTrue(up.zipWithNext().all { (a, b) -> b > a })
        val down = (0 until 5).map { TextAnimators.rangeValue(it, 5, 0f, 100f, 0f, SelectorShape.RAMP_DOWN, 100f) }
        assertTrue(down.zipWithNext().all { (a, b) -> b < a })
        val tri = (0 until 5).map { TextAnimators.rangeValue(it, 5, 0f, 100f, 0f, SelectorShape.TRIANGLE, 100f) }
        assertEquals(1f, tri[2], 1e-5f)
        assertEquals(tri[1], tri[3], 1e-5f)
        val smooth = (0 until 5).map { TextAnimators.rangeValue(it, 5, 0f, 100f, 0f, SelectorShape.SMOOTH, 100f) }
        assertEquals(1f, smooth[2], 1e-5f)
    }

    @Test fun easeKeepsTheEnds() {
        assertEquals(0f, TextAnimators.ease(0f, 50f, 50f), 1e-4f)
        assertEquals(1f, TextAnimators.ease(1f, 50f, 50f), 1e-4f)
        assertEquals(0.5f, TextAnimators.ease(0.5f, 40f, 40f), 1e-3f)
        // Ease low holds values near zero lower.
        assertTrue(TextAnimators.ease(0.2f, 0f, 80f) < 0.2f)
    }

    @Test fun randomOrderIsAStablePermutation() {
        val a = TextAnimators.order(10, 3)
        assertEquals((0 until 10).toList(), a.sorted())
        assertArrayEquals(a, TextAnimators.order(10, 3))
        assertNotEquals(a.toList(), (0 until 10).toList())
    }

    @Test fun unitsByWordAndLine() {
        val text = "ab cd"
        val (words, count) = TextAnimators.units(text, clusters(text), IntArray(5), SelectorBasis.WORDS)
        assertEquals(2, count)
        assertEquals(listOf(0, 0, -1, 1, 1), words.toList())
        val (chars, c2) = TextAnimators.units(text, clusters(text), IntArray(5), SelectorBasis.NO_SPACES)
        assertEquals(4, c2)
        assertEquals(listOf(0, 1, -1, 2, 3), chars.toList())
        val (lines, c3) = TextAnimators.units(text, clusters(text), intArrayOf(0, 0, 0, 1, 1), SelectorBasis.LINES)
        assertEquals(2, c3)
        assertEquals(listOf(0, 0, 0, 1, 1), lines.toList())
    }

    // endregion

    // region Animators

    @Test fun typewriterRevealsLeftToRight() {
        val a = TextAnimators.preset(TextAnimators.Preset.TYPEWRITER, "a", "Animator 1", 4_000_000)
        val text = "abcd"
        fun opacities(us: Long) = TextAnimators.evaluate(listOf(a), text, clusters(text), IntArray(4), us).map { it.opacity }
        assertEquals(listOf(0f, 0f, 0f, 0f), opacities(0))
        assertEquals(listOf(1f, 1f, 1f, 1f), opacities(1_000_000))
        val mid = opacities(500_000)
        assertEquals(listOf(1f, 1f, 0f, 0f), mid)
    }

    @Test fun propertiesScaleWithTheSelection() {
        val a = TextAnimatorDef("a", props = listOf("posY", "scale", "rotation"), params = AnimParams(mapOf("posY" to 100f, "scale" to 200f, "rotation" to 90f, "start" to 50f)))
        val g = TextAnimators.evaluate(listOf(a), "ab", clusters("ab"), IntArray(2), 0)
        assertEquals(GlyphState.NONE, g[0])
        assertEquals(100f, g[1].dy, 1e-4f)
        assertEquals(2f, g[1].scale, 1e-4f)
        assertEquals(90f, g[1].rotationDeg, 1e-4f)
    }

    @Test fun animatorsAddUp() {
        val a = TextAnimatorDef("a", props = listOf("posX", "opacity"), params = AnimParams(mapOf("posX" to 10f, "opacity" to 50f)))
        val b = a.copy(id = "b")
        val g = TextAnimators.evaluate(listOf(a, b), "x", clusters("x"), IntArray(1), 0).single()
        assertEquals(20f, g.dx, 1e-4f)
        assertEquals(0.25f, g.opacity, 1e-4f)
        // A switched-off animator does nothing.
        val off = TextAnimators.evaluate(listOf(a.copy(enabled = false)), "x", clusters("x"), IntArray(1), 0).single()
        assertEquals(GlyphState.NONE, off)
    }

    @Test fun wigglyMovesOverTimeAndStaysInRange() {
        val a = TextAnimatorDef("a", props = listOf("posX"), params = AnimParams(mapOf("posX" to 10f, "wps" to 4f, "correlation" to 0f)), wiggly = true, seed = 5)
        val text = "abcdef"
        val t0 = TextAnimators.evaluate(listOf(a), text, clusters(text), IntArray(6), 0).map { it.dx }
        val t1 = TextAnimators.evaluate(listOf(a), text, clusters(text), IntArray(6), 330_000).map { it.dx }
        assertNotEquals(t0, t1)
        (t0 + t1).forEach { assertTrue(it in -10f..10f) }
    }

    @Test fun fillColourMixesIn() {
        val a = TextAnimatorDef("a", fillColor = 0xFFFF0000.toInt(), params = AnimParams(mapOf("amount" to 50f)))
        val g = TextAnimators.evaluate(listOf(a), "x", clusters("x"), IntArray(1), 0).single()
        assertEquals(0xFFFF0000.toInt(), g.color)
        assertEquals(0.5f, g.colorMix, 1e-4f)
    }

    @Test fun textAnimatorsFollowTrimAndSplit() {
        val p0 = base(4)
        val anim = TextAnimators.preset(TextAnimators.Preset.FADE, "an", "Animator 1", 3_000_000)
        val text = TextClip("t", 0, 3_000_000, "Hello", animators = listOf(anim))
        val p = TimelineEditor.addClip(p0, LayerType.TEXT, text, ids)
        val (split, rightId) = TimelineEditor.splitClip(p, "t", 500_000, ids)
        val right = split.allClips.first { it.id == rightId } as TextClip
        // The right half starts half way through the 1 s reveal: the key at 1 s is now at 0.5 s.
        val keys = right.animators.single().params.keys["start"]!!
        assertEquals(listOf(500_000L), keys.map { it.timeUs })
        assertNotEquals("an", right.animators.single().id)
        assertTrue(Clip::class.java.isInstance(right))
        assertTrue(right.keyframeTimes().isNotEmpty())
    }

    @Test fun textAnimatorsSaveAndLoad() {
        val anim = TextAnimators.preset(TextAnimators.Preset.WAVE, "an", "Animator 1", 3_000_000)
        val p = TimelineEditor.addClip(base(4), LayerType.TEXT, TextClip("t", 0, 3_000_000, "Hi", animators = listOf(anim)), ids)
        val back = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(p.allClips.first { it.id == "t" }, back.allClips.first { it.id == "t" })
        // Projects from before animators still open.
        val plain = ProjectJson.encode(TimelineEditor.addClip(base(4), LayerType.TEXT, TextClip("t", 0, 3_000_000, "Hi"), ids))
        val old = ProjectJson.decode(plain.replace(",\"animators\":[]", "")).allClips.first { it.id == "t" } as TextClip
        assertTrue(old.animators.isEmpty())
    }

    // endregion

    // region Shapes

    private fun poly(item: ShapeItem, at: Long = 0) = Shapes.resolveItem(item, at, 1920f, 1080f)

    private fun bounds(p: ShapePoly): FloatArray {
        val xs = (0 until p.size).map { p.points[it * 2] }
        val ys = (0 until p.size).map { p.points[it * 2 + 1] }
        return floatArrayOf(xs.min(), ys.min(), xs.max(), ys.max())
    }

    private fun length(p: ShapePoly): Float {
        var l = 0f
        val m = if (p.closed) p.size else p.size - 1
        for (i in 0 until m) {
            val j = (i + 1) % p.size
            l += hypot(p.points[j * 2] - p.points[i * 2], p.points[j * 2 + 1] - p.points[i * 2 + 1])
        }
        return l
    }

    @Test fun rectangleAndEllipseHaveTheirSize() {
        val rect = ShapeItem("r", "Rectangle 1", ShapeKind.RECTANGLE, params = AnimParams(mapOf("w" to 400f, "h" to 200f)))
        val b = bounds(poly(rect).single().polys.single())
        assertArrayEquals(floatArrayOf(-200f, -100f, 200f, 100f), b, 1e-3f)
        val ell = ShapeItem("e", "Ellipse 1", ShapeKind.ELLIPSE, params = AnimParams(mapOf("w" to 300f, "h" to 300f)))
        val pts = poly(ell).single().polys.single()
        for (i in 0 until pts.size) assertEquals(150f, hypot(pts.points[i * 2], pts.points[i * 2 + 1]), 1.5f)
    }

    @Test fun starAlternatesRadii() {
        val star = Shapes.polystar(5f, 100f, 40f, 0f, 0f, star = true)
        assertEquals(10, star.vertices.size)
        assertEquals(100f, hypot(star.vertices[0].x, star.vertices[0].y), 1e-3f)
        assertEquals(40f, hypot(star.vertices[1].x, star.vertices[1].y), 1e-3f)
        // Starts at the top.
        assertEquals(-100f, star.vertices[0].y, 1e-3f)
    }

    @Test fun trimKeepsThatShareOfTheLength() {
        val rect = ShapeItem("r", "R", ShapeKind.RECTANGLE, fill = false, stroke = true, params = AnimParams(mapOf("w" to 400f, "h" to 400f)))
        val full = length(poly(rect).single().polys.single())
        assertEquals(1600f, full, 1e-2f)
        val half = rect.copy(ops = listOf(ShapeOp("t", ShapeOpType.TRIM, AnimParams(mapOf("end" to 50f)))))
        val p = poly(half).single().polys.single()
        assertEquals(false, p.closed)
        assertEquals(800f, length(p), 0.5f)
        // An offset past the end wraps around a closed path in one piece.
        val wrapped = rect.copy(ops = listOf(ShapeOp("t", ShapeOpType.TRIM, AnimParams(mapOf("start" to 0f, "end" to 25f, "offset" to 300f)))))
        val w = poly(wrapped).single().polys
        assertEquals(1, w.size)
        assertEquals(400f, length(w.single()), 0.5f)
    }

    @Test fun repeaterMakesSpacedCopies() {
        val item = ShapeItem("r", "R", ShapeKind.RECTANGLE, params = AnimParams(mapOf("w" to 10f, "h" to 10f)), ops = listOf(ShapeOp("rep", ShapeOpType.REPEATER)))
        val out = poly(item)
        assertEquals(3, out.size)
        val centres = out.map { d -> bounds(d.polys.single()).let { (it[0] + it[2]) / 2f } }
        assertEquals(listOf(0f, 150f, 300f), centres.map { Math.round(it).toFloat() })
    }

    @Test fun itemTransformAndOpacity() {
        val item = ShapeItem("r", "R", ShapeKind.RECTANGLE, params = AnimParams(mapOf("w" to 100f, "h" to 100f, "x" to 50f, "scale" to 200f, "opacity" to 50f, "fillOpacity" to 50f)))
        val d = poly(item).single()
        assertArrayEquals(floatArrayOf(-50f, -100f, 150f, 100f), bounds(d.polys.single()), 1e-3f)
        assertEquals(0x40, (d.fill!! ushr 24) and 0xFF)
    }

    @Test fun drawnPathKeepsItsPlace() {
        val path = Masks.rectangle(0.1f, 0.1f, 0.3f, 0.3f)
        val item = ShapeItem("p", "Path 1", ShapeKind.PATH, path = path)
        val b = bounds(poly(item).single().polys.single())
        // 0.1..0.3 of 1920 x 1080, measured from the centre.
        assertEquals(-0.4f * 1920f, b[0], 0.5f)
        assertEquals(-0.2f * 1920f, b[2], 0.5f)
        assertEquals(-0.4f * 1080f, b[1], 0.5f)
    }

    @Test fun operatorsChangeTheOutline() {
        val rect = ShapeItem("r", "R", ShapeKind.RECTANGLE, params = AnimParams(mapOf("w" to 200f, "h" to 200f)))
        fun with(op: ShapeOpType, vararg v: Pair<String, Float>) = bounds(poly(rect.copy(ops = listOf(ShapeOp("o", op, AnimParams(mapOf(*v)))))).single().polys.single())
        // Offset grows the box, rounded corners stay inside it.
        assertArrayEquals(floatArrayOf(-120f, -120f, 120f, 120f), with(ShapeOpType.OFFSET, "amount" to 20f), 1e-2f)
        val rounded = poly(rect.copy(ops = listOf(ShapeOp("o", ShapeOpType.ROUND_CORNERS, AnimParams(mapOf("radius" to 40f)))))).single().polys.single()
        for (i in 0 until rounded.size) assertTrue(hypot(rounded.points[i * 2], rounded.points[i * 2 + 1]) < 141.3f)
        // Bloat pulls the corners in.
        val bloat = poly(rect.copy(ops = listOf(ShapeOp("o", ShapeOpType.PUCKER_BLOAT, AnimParams(mapOf("amount" to 50f)))))).single().polys.single()
        assertEquals(75f, bloat.points[0].let { kotlin.math.abs(it) }, 1e-2f)
        // Zig zag and wiggle reach past the plain outline.
        assertTrue(with(ShapeOpType.ZIG_ZAG, "size" to 10f, "ridges" to 4f)[2] > 100f)
        val w0 = poly(rect.copy(ops = listOf(ShapeOp("w", ShapeOpType.WIGGLE)))).single().polys.single()
        val w1 = poly(rect.copy(ops = listOf(ShapeOp("w", ShapeOpType.WIGGLE))), 400_000).single().polys.single()
        assertNotEquals(w0, w1)
    }

    @Test fun gradientsAndDashes() {
        val item = ShapeItem(
            "r", "R", ShapeKind.RECTANGLE, fillKind = FillKind.LINEAR, stroke = true,
            params = AnimParams(mapOf("w" to 200f, "h" to 100f, "gAngle" to 0f, "dash" to 20f, "gap" to 10f)),
        )
        val d = poly(item).single()
        val g = d.gradient!!
        assertTrue(g[0] < g[2])
        assertEquals(g[1], g[3], 1e-4f)
        assertArrayEquals(floatArrayOf(20f, 10f), d.dashes, 1e-4f)
    }

    private fun shapeProject(): Project {
        val clip = ShapeClip(
            "s", 0, 3_000_000, "Shape 1",
            items = listOf(
                ShapeItem(
                    "r", "R", ShapeKind.RECTANGLE,
                    params = AnimParams(mapOf("w" to 100f), mapOf("w" to listOf(Keyframe(0, 100f), Keyframe(2_000_000, 300f)))),
                    ops = listOf(ShapeOp("t", ShapeOpType.TRIM, AnimParams(mapOf("end" to 0f), mapOf("end" to listOf(Keyframe(500_000, 0f), Keyframe(1_500_000, 100f)))))),
                ),
            ),
        )
        return TimelineEditor.addClip(base(4), LayerType.SHAPE, clip, ids)
    }

    @Test fun shapeLayersDrawInLayerOrder() {
        var p = shapeProject()
        p = TimelineEditor.insertOverlays(p, listOf(MediaInfo("content://o", "o", 3_000_000, 1920, 1080, hasVideo = true, hasAudio = false)), 0, ids).first
        val frame = FrameRecipes.build(p, 1_000_000)
        assertEquals(2, frame.overlays.size)
        val shapeAt = frame.overlays.indexOfFirst { it.shape != null }
        val shapeLayer = p.layers.indexOfFirst { it.type == LayerType.SHAPE }
        val videoLayer = p.layers.indexOfFirst { it.type == LayerType.VIDEO && !it.isMain }
        // Layers are listed top first and drawn bottom first.
        assertEquals(if (shapeLayer < videoLayer) 1 else 0, shapeAt)
        assertTrue(frame.overlays[shapeAt].shape!!.items.isNotEmpty())
        assertTrue(frame.structureKey.contains('s'))
    }

    @Test fun shapeKeysFollowTrimSplitAndDuplicate() {
        val p = shapeProject()
        val trimmed = TimelineEditor.trimClip(p, "s", TrimEdge.START, 1_000_000)
        val t = trimmed.allClips.first { it.id == "s" } as ShapeClip
        assertEquals(1_000_000L, t.startUs)
        val w = t.items.single().params.keys["w"]!!
        assertEquals(listOf(1_000_000L), w.map { it.timeUs })
        assertEquals(300f, w.first().value, 1e-3f)

        val (split, rightId) = TimelineEditor.splitClip(p, "s", 1_000_000, ids)
        val right = split.allClips.first { it.id == rightId } as ShapeClip
        assertNotEquals("r", right.items.single().id)
        assertEquals(listOf(500_000L), right.items.single().ops.single().params.keys["end"]!!.map { it.timeUs })

        val (dup, dupId) = TimelineEditor.duplicateClip(p, "s", ids)
        val copy = dup.allClips.first { it.id == dupId } as ShapeClip
        assertNotEquals("r", copy.items.single().id)
        assertEquals(listOf(0L, 500_000L, 1_500_000L, 2_000_000L), (p.allClips.first { it.id == "s" }).keyframeTimes())

        val moved = p.allClips.first { it.id == "s" }.moveKeyframes(500_000, 700_000) as ShapeClip
        assertEquals(700_000L, moved.items.single().ops.single().params.keys["end"]!!.first().timeUs)
    }

    @Test fun shapesSaveAndLoad() {
        val p = shapeProject()
        val back = ProjectJson.decode(ProjectJson.encode(p))
        assertEquals(p.allClips.first { it.id == "s" }, back.allClips.first { it.id == "s" })
    }

    // endregion
}
