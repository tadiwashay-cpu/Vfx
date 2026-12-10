package com.vvfx.core.model

import kotlin.math.cos
import kotlin.math.sin

/**
 * Layer parenting. A clip with a `parentId` is drawn with its own transform applied inside its
 * parent null's transform, so moving, scaling or rotating the null carries the child along.
 *
 * Positions are fractions of the canvas (x of its width, y of its height, y down), so the math
 * works in "aspect units" where the canvas is `aspect` wide and 1 tall. Rotation is clockwise on
 * screen, matching the renderer and the preview overlay. A parent's opacity does not affect its
 * children, as with nulls in a compositor.
 */
object Parenting {
    private const val MAX_DEPTH = 8

    /** The null this clip is parented to, if it still exists. */
    fun parentOf(project: Project, clip: Clip): NullClip? =
        clip.parentIdOrNull?.let { project.clip(it) as? NullClip }

    /** Clip-local time used to evaluate a clip's own keyframes at [timelineUs]. */
    fun localTime(clip: Clip, timelineUs: Long): Long = (timelineUs - clip.startUs).coerceIn(0, clip.durationUs)

    /** The clip's own (unparented) transform at [timelineUs]. */
    fun local(clip: Clip, timelineUs: Long): TransformValues =
        clip.transformOrNull?.evaluate(localTime(clip, timelineUs)) ?: TransformValues.IDENTITY

    /** Combined transform of every ancestor of [clip] at [timelineUs], or null when unparented. */
    fun parentWorld(project: Project, clip: Clip, timelineUs: Long): TransformValues? {
        val parent = parentOf(project, clip) ?: return null
        return world(project, parent, timelineUs)
    }

    /** Transform the clip is drawn with: its own transform inside all of its ancestors'. */
    fun world(project: Project, clip: Clip, timelineUs: Long): TransformValues = world(project, clip, timelineUs, 0)

    private fun world(project: Project, clip: Clip, timelineUs: Long, depth: Int): TransformValues {
        val own = local(clip, timelineUs)
        if (depth >= MAX_DEPTH) return own
        val parent = parentOf(project, clip) ?: return own
        return compose(world(project, parent, timelineUs, depth + 1), own, project.canvas.aspect)
    }

    /** Applies [local] inside [parent]. */
    fun compose(parent: TransformValues, local: TransformValues, aspect: Float): TransformValues {
        val rad = Math.toRadians(parent.rotationDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val lx = local.x * aspect
        val ly = local.y
        val wx = parent.x * aspect + parent.scale * (c * lx - s * ly)
        val wy = parent.y + parent.scale * (s * lx + c * ly)
        return TransformValues(
            x = wx / aspect,
            y = wy,
            scale = parent.scale * local.scale,
            rotationDeg = parent.rotationDeg + local.rotationDeg,
            opacity = local.opacity,
        )
    }

    /** Inverse of [compose]: the local transform that shows as [world] inside [parent]. */
    fun decompose(parent: TransformValues, world: TransformValues, aspect: Float): TransformValues {
        val ps = if (kotlin.math.abs(parent.scale) < 1e-4f) 1e-4f else parent.scale
        val rad = Math.toRadians(-parent.rotationDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val dx = (world.x - parent.x) * aspect
        val dy = world.y - parent.y
        val lx = (c * dx - s * dy) / ps
        val ly = (s * dx + c * dy) / ps
        return TransformValues(
            x = lx / aspect,
            y = ly,
            scale = world.scale / ps,
            rotationDeg = world.rotationDeg - parent.rotationDeg,
            opacity = world.opacity,
        )
    }

    /** Nulls [clipId] can be parented to without creating a loop. */
    fun candidates(project: Project, clipId: String): List<NullClip> =
        project.allClips.filterIsInstance<NullClip>().filter { canParent(project, clipId, it.id) }.toList()

    /** True if making [parentId] the parent of [childId] keeps the hierarchy loop-free. */
    fun canParent(project: Project, childId: String, parentId: String): Boolean {
        if (childId == parentId) return false
        var current: Clip? = project.clip(parentId) as? NullClip ?: return false
        var depth = 0
        while (current != null && depth < MAX_DEPTH) {
            if (current.id == childId) return false
            current = parentOf(project, current)
            depth++
        }
        return depth < MAX_DEPTH
    }

    /** Ids of clips whose parent is [nullId]. */
    fun children(project: Project, nullId: String): List<Clip> = project.allClips.filter { it.parentIdOrNull == nullId }.toList()
}
