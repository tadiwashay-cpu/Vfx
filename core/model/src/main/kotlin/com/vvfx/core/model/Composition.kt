package com.vvfx.core.model

import kotlinx.serialization.Serializable

/**
 * A composition made by precomposing: its own layers and length, shown in a parent timeline by
 * [CompClip]s. It uses the project's canvas and frame rate. Like a project it always has a main
 * layer, which is magnetic.
 */
@Serializable
data class Composition(
    val id: String,
    val name: String,
    val layers: List<Layer>,
    val durationUs: Long,
    val bookmarks: List<Bookmark> = emptyList(),
    val motionBlur: MotionBlurSettings = MotionBlurSettings(),
)

/**
 * Opening, editing and tidying compositions.
 *
 * A composition is edited through a *view*: a [Project] holding its layers, bookmarks and length,
 * with the parent's canvas, frame rate and composition list. Every editing operation works on a
 * view unchanged, and [withView] writes it back. Compositions open inside one another along a
 * path of compound clip ids, outermost first.
 */
object Compositions {
    /** Deepest nesting drawn or opened; deeper compound clips show nothing. */
    const val MAX_DEPTH = 8

    /** [compId] as an editable project, or null if it no longer exists. */
    fun view(parent: Project, compId: String): Project? {
        val c = parent.composition(compId) ?: return null
        return Project(
            id = c.id,
            name = c.name,
            canvas = parent.canvas,
            fps = parent.fps,
            layers = c.layers,
            masterVolume = 1f,
            bookmarks = c.bookmarks,
            motionBlur = c.motionBlur,
            createdAt = parent.createdAt,
            updatedAt = parent.updatedAt,
            compositions = parent.compositions,
            viewDurationUs = c.durationUs.coerceAtLeast(1),
        )
    }

    /**
     * Writes an edited [view] back into [parent]. A composition grows to fit its main layer, and
     * every compound clip showing it learns its new length.
     */
    fun withView(parent: Project, view: Project): Project {
        val duration = maxOf(view.viewDurationUs, view.mainEndUs, 1)
        val updated = Composition(view.id, view.name, view.layers, duration, view.bookmarks, view.motionBlur)
        val comps = view.compositions.map { if (it.id == view.id) updated else it }
        return syncDurations(parent.copy(compositions = comps))
    }

    /** The views along [path] (compound clip ids), starting with [root]; stops where the path breaks. */
    fun views(root: Project, path: List<String>): List<Project> {
        val out = mutableListOf(root)
        for (id in path.take(MAX_DEPTH)) {
            val clip = out.last().clip(id) as? CompClip ?: break
            out += view(out.last(), clip.compId) ?: break
        }
        return out
    }

    /** The composition open at the end of [path], or [root]. */
    fun resolve(root: Project, path: List<String>): Project = views(root, path).last()

    /** The part of [path] that still resolves in [root]. */
    fun validPath(root: Project, path: List<String>): List<String> = path.take(views(root, path).size - 1)

    /**
     * Applies [block] to the composition open at the end of [path] and writes the result back up
     * to the root. Null when [block] returns null.
     */
    fun edit(root: Project, path: List<String>, block: (Project) -> Project?): Project? {
        val views = views(root, path)
        var child = block(views.last()) ?: return null
        for (i in views.size - 2 downTo 0) child = withView(views[i], child)
        return child
    }

    /** Converts a time in the parent of compound clip [clip] to the composition's time, and back. */
    fun toCompTime(clip: CompClip, parentUs: Long): Long = clip.trimInUs + (parentUs - clip.startUs)

    fun toParentTime(clip: CompClip, compUs: Long): Long = clip.startUs + (compUs - clip.trimInUs)

    /** Ids of compositions shown, directly or through others, by the layers of [project]. */
    fun used(project: Project): Set<String> {
        val seen = LinkedHashSet<String>()
        fun visit(layers: List<Layer>, depth: Int) {
            if (depth > MAX_DEPTH) return
            layers.forEach { l ->
                l.clips.forEach { c ->
                    if (c is CompClip && seen.add(c.compId)) project.composition(c.compId)?.let { visit(it.layers, depth + 1) }
                }
            }
        }
        visit(project.layers, 0)
        return seen
    }

    /** Drops compositions nothing shows any more (they come back with undo). */
    fun prune(project: Project): Project {
        if (project.compositions.isEmpty()) return project
        val used = used(project)
        return if (project.compositions.all { it.id in used }) project else project.copy(compositions = project.compositions.filter { it.id in used })
    }

    /** True if [compId] shows [otherId], directly or through other compositions (or is it). */
    fun contains(project: Project, compId: String, otherId: String): Boolean {
        if (compId == otherId) return true
        val c = project.composition(compId) ?: return false
        val view = Project(id = c.id, name = c.name, layers = c.layers, compositions = project.compositions)
        return otherId in used(view)
    }

    /** Renames the compound clips showing [compId] that still carry its [oldName]. */
    fun renameClips(project: Project, compId: String, oldName: String, newName: String): Project {
        fun fix(layers: List<Layer>): List<Layer> = layers.map { l ->
            if (l.clips.none { it is CompClip && it.compId == compId && it.name == oldName }) {
                l
            } else {
                l.copy(clips = l.clips.map { c -> if (c is CompClip && c.compId == compId && c.name == oldName) c.copy(name = newName) else c })
            }
        }
        return project.copy(layers = fix(project.layers), compositions = project.compositions.map { it.copy(layers = fix(it.layers)) })
    }

    /** "Precomp 1", "Precomp 2" ...: the first name no composition has. */
    fun nextName(project: Project): String {
        val names = project.compositions.map { it.name }.toSet()
        return generateSequence(1) { it + 1 }.map { "Precomp $it" }.first { it !in names }
    }

    /**
     * Sets every compound clip's [CompClip.sourceDurationUs] to its composition's current length.
     * A shorter composition cuts the compound clips showing it (a main layer closes up behind
     * them); a longer one leaves them as they are, ready to be trimmed out further.
     */
    fun syncDurations(project: Project): Project {
        if (project.compositions.isEmpty()) return project
        val lengths = project.compositions.associate { it.id to it.durationUs }
        fun fitted(c: CompClip, length: Long): CompClip {
            val outUs = c.trimOutUs.coerceAtMost(length)
            val inUs = c.trimInUs.coerceAtMost((outUs - MIN_CLIP_US).coerceAtLeast(0))
            return c.copy(sourceDurationUs = length, trimInUs = inUs, trimOutUs = outUs.coerceAtLeast(inUs + 1))
        }
        fun fix(layers: List<Layer>): List<Layer> = layers.map { l ->
            if (l.clips.none { it is CompClip && lengths[it.compId] != null && lengths[it.compId] != it.sourceDurationUs }) {
                l
            } else {
                val clips = l.clips.map { c -> if (c is CompClip) lengths[c.compId]?.let { fitted(c, it) } ?: c else c }
                if (!l.isMain) {
                    l.copy(clips = clips)
                } else {
                    var t = 0L
                    l.copy(clips = clips.sortedBy { it.startUs }.map { c -> c.withStart(t).also { t += c.durationUs } })
                }
            }
        }
        return project.copy(layers = fix(project.layers), compositions = project.compositions.map { it.copy(layers = fix(it.layers)) })
    }
}
