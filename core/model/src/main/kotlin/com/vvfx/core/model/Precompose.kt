package com.vvfx.core.model

/**
 * Moves clips or whole layers into a new [Composition] and shows it with one [CompClip] in their
 * place, as precomposing does in a compositor. Timing is kept: the composition starts where the
 * earliest moved clip starts.
 *
 * Two ways, as in a compositor:
 * - **Move all attributes** (always available): the clips go inside as they are, with their
 *   transforms, effects and fades; the compound clip starts plain.
 * - **Leave all attributes** (one video or text clip only): the clip goes inside plain, filling
 *   the frame, and its transform, grade, effects, fades, blend mode, parent and sound level stay
 *   outside on the compound clip.
 */
object Precompose {

    sealed interface Result {
        data class Done(val project: Project, val compId: String, val clipId: String) : Result
        data class Refused(val reason: String) : Result
    }

    /**
     * The clips that precomposing [clipIds] and the whole layers [layerIds] moves. Picks on the main
     * layer take the clips between them too, so the main layer stays continuous.
     */
    fun targets(project: Project, clipIds: Set<String>, layerIds: Set<String>): List<Clip> {
        val ids = LinkedHashSet<String>()
        layerIds.forEach { id -> project.layer(id)?.clips?.forEach { ids += it.id } }
        clipIds.filter { project.clip(it) != null }.forEach { ids += it }
        val main = project.mainLayer.clips.sortedBy { it.startUs }
        val picked = main.indices.filter { main[it].id in ids }
        if (picked.isNotEmpty()) (picked.first()..picked.last()).forEach { ids += main[it].id }
        return ids.mapNotNull(project::clip)
    }

    /** "Leave all attributes" needs exactly one video or text clip, as a compositor needs exactly one layer. */
    fun canLeaveAttributes(project: Project, clipIds: Set<String>, layerIds: Set<String>): Boolean =
        targets(project, clipIds, layerIds).singleOrNull().let { it is MediaClip || it is TextClip }

    fun precompose(
        project: Project,
        clipIds: Set<String>,
        layerIds: Set<String>,
        name: String,
        leaveAttributes: Boolean,
        newId: () -> String = Ids::new,
    ): Result {
        val picked = targets(project, clipIds, layerIds)
        if (picked.isEmpty()) return Result.Refused("Select clips or layers to precompose")
        val itemIds = picked.map { it.id }.toSet()
        if (project.layers.any { l -> l.locked && l.clips.any { it.id in itemIds } }) return Result.Refused("Unlock the layers first")
        val single = picked.singleOrNull()
        val leave = leaveAttributes && (single is MediaClip || single is TextClip)

        // Parenting can't reach into or out of a composition: clips on either side of the
        // boundary are unparented, keeping where they are on screen (a left-outside clip keeps
        // its parent on the compound clip instead).
        var p = project
        for (c in project.allClips.toList()) {
            val parent = c.parentIdOrNull ?: continue
            if (leave && c.id == single?.id) continue
            if ((c.id in itemIds) != (parent in itemIds)) p = TimelineEditor.setParent(p, c.id, null, c.startUs)
        }

        val main = p.mainLayer
        val moved = itemIds.mapNotNull(p::clip)
        val mainItems = moved.filter { m -> main.clips.any { it.id == m.id } }.sortedBy { it.startUs }
        val others = moved.filter { m -> mainItems.none { it.id == m.id } }
        val runStart = mainItems.firstOrNull()?.startUs
        val runEnd = mainItems.lastOrNull()?.endUs
        if (runStart != null && others.any { it.startUs < runStart }) {
            return Result.Refused("Clips that start before the main-track clips can't share their precomp. Precompose them separately.")
        }
        val t0 = runStart ?: moved.minOf { it.startUs }
        val duration = (maxOf(runEnd ?: 0L, moved.maxOf { it.endUs }) - t0).coerceAtLeast(MIN_CLIP_US)

        // The layer that will hold the compound clip, when it is one of the source layers.
        val sourceLayers = p.layers.filter { l -> l.clips.any { it.id in itemIds } }
        val host: Layer? = when {
            runStart != null -> main
            single is TextClip -> null
            else -> sourceLayers.firstOrNull { it.type == LayerType.VIDEO && !it.isMain }
        }

        // Layers inside the composition, in the same stacking order.
        val compId = newId()
        val compLayers = mutableListOf<Layer>()
        fun neutralSound(l: Layer) = l.copy(volume = 1f, pan = 0f, muted = false)
        if (leave && single != null) {
            val bare = bare(single).withStart(0)
            val src = sourceLayers.first()
            compLayers += if (bare is MediaClip) {
                Layer(newId(), "Main", LayerType.VIDEO, clips = listOf(bare), isMain = true, frameBlend = src.frameBlend)
            } else {
                Layer(newId(), src.name, LayerType.TEXT, clips = listOf(bare))
            }
        } else {
            for (l in sourceLayers) {
                val mine = l.clips.filter { it.id in itemIds }
                val copy = if (l.isMain) {
                    var t = 0L
                    l.copy(id = newId(), name = "Main", clips = mine.sortedBy { it.startUs }.map { c -> c.withStart(t).also { t += c.durationUs } })
                } else {
                    l.copy(id = newId(), isMain = false, clips = mine.map { it.withStart(it.startUs - t0) })
                }.copy(solo = false, locked = false)
                compLayers += if (l.id == host?.id) neutralSound(copy) else copy
            }
        }
        if (compLayers.none { it.isMain }) {
            val emptyMain = Layer(newId(), "Main", LayerType.VIDEO, isMain = true)
            val firstAudio = compLayers.indexOfFirst { it.type == LayerType.AUDIO }
            if (firstAudio < 0) compLayers += emptyMain else compLayers.add(firstAudio, emptyMain)
        }
        val comp = Composition(compId, name, compLayers, duration, motionBlur = p.motionBlur)

        val compClip = if (leave && single != null) {
            CompClip(
                id = newId(),
                compId = compId,
                name = name,
                startUs = single.startUs,
                sourceDurationUs = duration,
                volume = (single as? MediaClip)?.volume ?: 1f,
                muted = (single as? MediaClip)?.muted ?: false,
                fadeInUs = (single as? MediaClip)?.fadeInUs ?: 0L,
                fadeOutUs = (single as? MediaClip)?.fadeOutUs ?: 0L,
                transform = single.transformOrNull ?: Transform(),
                grade = (single as? MediaClip)?.grade ?: ColorGrade(),
                effects = (single as? MediaClip)?.effects.orEmpty(),
                parentId = single.parentIdOrNull,
                blendMode = (single as? MediaClip)?.blendMode ?: BlendMode.NORMAL,
                masks = (single as? MediaClip)?.masks.orEmpty(),
            )
        } else {
            CompClip(
                id = newId(),
                compId = compId,
                name = name,
                startUs = t0,
                sourceDurationUs = duration,
                trimOutUs = if (runEnd != null) runEnd - t0 else duration,
            )
        }

        // Take the clips out and put the compound clip in their place.
        var q = p.copy(layers = p.layers.map { l -> if (l.clips.any { it.id in itemIds }) l.copy(clips = l.clips.filter { it.id !in itemIds }) else l })
        val hostNow = host?.let { q.layer(it.id) }?.takeIf { it.isMain || it.isFree(compClip.startUs, compClip.endUs) }
        q = if (hostNow != null) {
            val withClip = TimelineEditor.updateLayer(q, hostNow.id) { l -> l.copy(clips = (l.clips + compClip).sortedBy { it.startUs }) }
            if (hostNow.isMain) TimelineEditor.repackMain(withClip) else withClip
        } else {
            val newLayer = Layer(newId(), name, LayerType.VIDEO, clips = listOf(compClip), motionBlur = sourceLayers.firstOrNull()?.motionBlur ?: false)
            val above = sourceLayers.firstOrNull { it.type == LayerType.VIDEO }?.let { s -> q.layers.indexOfFirst { it.id == s.id } } ?: -1
            val at = if (above >= 0) above else q.layers.indexOfFirst { it.type == LayerType.VIDEO }.let { if (it < 0) q.layers.size else it }
            q.copy(layers = q.layers.toMutableList().apply { add(at, newLayer) })
        }
        q = TimelineEditor.removeEmptyLayers(q).copy(compositions = q.compositions + comp)
        return Result.Done(q, compId, compClip.id)
    }

    /** A clip without what "Leave all attributes" keeps outside: it fills the frame, plain. */
    private fun bare(c: Clip): Clip = when (c) {
        is MediaClip -> c.copy(
            transform = Transform(),
            grade = ColorGrade(),
            effects = emptyList(),
            masks = emptyList(),
            fadeInUs = 0,
            fadeOutUs = 0,
            blendMode = BlendMode.NORMAL,
            parentId = null,
            volume = 1f,
            muted = false,
        )
        is TextClip -> c.copy(transform = Transform(), parentId = null)
        else -> c
    }
}
