package com.vvfx.core.model

import kotlin.math.abs

enum class TrimEdge { START, END }

/**
 * Pure editing operations on a [Project]. Every function returns a new project (or the same
 * instance when the edit is not possible) so the editor can keep an undo history of snapshots.
 */
object TimelineEditor {

    // region Main layer ---------------------------------------------------------------------------

    /** Re-lays main-layer clips back to back from zero, keeping their order. */
    fun repackMain(project: Project): Project = updateLayer(project, project.mainLayer.id) { layer ->
        var t = 0L
        layer.copy(
            clips = layer.clips.sortedBy { it.startUs }.map { c ->
                val moved = c.withStart(t)
                t += c.durationUs
                moved
            },
        )
    }

    /**
     * Inserts media on the main layer at the clip boundary nearest [atUs] (the end when null).
     * Returns the project and the ids of the inserted clips.
     */
    fun insertMedia(project: Project, media: List<MediaInfo>, atUs: Long?, newId: () -> String = Ids::new): Pair<Project, List<String>> {
        if (media.isEmpty()) return project to emptyList()
        val main = project.mainLayer
        val sorted = main.clips.sortedBy { it.startUs }
        val insertIndex = if (atUs == null) sorted.size else boundaryIndex(sorted, atUs)
        val ids = mutableListOf<String>()
        val newClips = media.map { m ->
            val id = newId()
            ids += id
            MediaClip(
                id = id,
                uri = m.uri,
                name = m.name,
                startUs = 0,
                sourceDurationUs = m.durationUs,
                width = m.width,
                height = m.height,
                hasAudio = m.hasAudio,
            )
        }
        val combined = sorted.toMutableList().apply { addAll(insertIndex, newClips) }
        // Encode order into start times so repack keeps it.
        var t = 0L
        val ordered = combined.map { c -> c.withStart(t).also { t += c.durationUs } }
        return repackMain(updateLayer(project, main.id) { it.copy(clips = ordered) }) to ids
    }

    /** Index of the clip boundary closest to [timeUs]. */
    private fun boundaryIndex(sorted: List<Clip>, timeUs: Long): Int {
        if (sorted.isEmpty()) return 0
        var best = 0
        var bestDist = Long.MAX_VALUE
        for (i in 0..sorted.size) {
            val edge = if (i < sorted.size) sorted[i].startUs else sorted.last().endUs
            val d = abs(edge - timeUs)
            if (d < bestDist) { best = i; bestDist = d }
        }
        return best
    }

    // endregion

    // region Adding clips to free layers ----------------------------------------------------------

    /**
     * Places [clip] on a layer of [type], using the first layer with room at the clip's time range
     * and creating a new layer above the others when every existing one is occupied.
     */
    fun addClip(project: Project, type: LayerType, clip: Clip, newId: () -> String = Ids::new): Project {
        if (type == LayerType.VIDEO) {
            require(clip is MediaClip || clip is CompClip) { "Only video and compound clips go on video layers" }
            return addOverlay(project, clip, newId)
        }
        val target = project.layers.firstOrNull { it.type == type && !it.locked && it.isFree(clip.startUs, clip.endUs) }
        if (target != null) {
            return updateLayer(project, target.id) { it.copy(clips = (it.clips + clip).sortedBy { c -> c.startUs }) }
        }
        val count = project.layers.count { it.type == type } + 1
        val layer = Layer(newId(), "${type.label} $count", type, clips = listOf(clip))
        return project.copy(layers = insertLayerOrdered(project.layers, layer))
    }

    /**
     * Places a video on an overlay layer above the main one: the topmost overlay layer with room
     * at its time range, or a new layer on top of the video layers.
     */
    fun addOverlay(project: Project, clip: Clip, newId: () -> String = Ids::new): Project {
        val target = project.layers.firstOrNull {
            it.type == LayerType.VIDEO && !it.isMain && !it.locked && it.isFree(clip.startUs, clip.endUs)
        }
        if (target != null) {
            return updateLayer(project, target.id) { it.copy(clips = (it.clips + clip).sortedBy { c -> c.startUs }) }
        }
        val count = project.layers.count { it.type == LayerType.VIDEO && !it.isMain } + 1
        val layer = Layer(newId(), "Overlay $count", LayerType.VIDEO, clips = listOf(clip))
        val top = project.layers.indexOfFirst { it.type == LayerType.VIDEO }.let { if (it < 0) project.layers.size else it }
        return project.copy(layers = project.layers.toMutableList().apply { add(top, layer) })
    }

    /**
     * Adds media as overlays starting at [atUs], one after another, each shown picture-in-picture
     * (half size, upper right). Returns the project and the new clip ids.
     */
    fun insertOverlays(project: Project, media: List<MediaInfo>, atUs: Long, newId: () -> String = Ids::new): Pair<Project, List<String>> {
        var p = project
        var t = atUs.coerceAtLeast(0)
        val ids = mutableListOf<String>()
        for (m in media) {
            val clip = MediaClip(
                id = newId(),
                uri = m.uri,
                name = m.name,
                startUs = t,
                sourceDurationUs = m.durationUs,
                width = m.width,
                height = m.height,
                hasAudio = m.hasAudio,
                transform = Transform.static(OVERLAY_PLACEMENT),
            )
            p = addOverlay(p, clip, newId)
            ids += clip.id
            t = clip.endUs
        }
        return p to ids
    }

    /** Where a new overlay appears: half size, in the upper right. */
    val OVERLAY_PLACEMENT = TransformValues(x = 0.22f, y = -0.2f, scale = 0.5f)

    /** Keeps the conventional stacking: nulls, text, FX, video, audio (top to bottom). */
    private fun insertLayerOrdered(layers: List<Layer>, layer: Layer): List<Layer> {
        val order = listOf(LayerType.NULL, LayerType.TEXT, LayerType.EFFECT, LayerType.SHAPE, LayerType.VIDEO, LayerType.AUDIO)
        val rank = order.indexOf(layer.type)
        val idx = layers.indexOfLast { order.indexOf(it.type) <= rank }
        return layers.toMutableList().apply { add(idx + 1, layer) }
    }

    // endregion

    // region Moving -------------------------------------------------------------------------------

    /**
     * Moves a clip to [targetLayerId] (or its own layer). Dropped on the main layer, the clip is
     * slotted in by where its centre lands; on other layers it is placed at [newStartUs] if that
     * span is free. Videos can move between the main layer and overlay layers.
     * Returns null when the drop is not allowed so the UI can snap back.
     */
    fun moveClip(project: Project, clipId: String, newStartUs: Long, targetLayerId: String? = null): Project? {
        val source = project.layerOf(clipId) ?: return null
        if (source.locked) return null
        val clip = source.clips.first { it.id == clipId }
        val target = targetLayerId?.let(project::layer) ?: source
        if (target.locked || target.type != source.type) return null
        if (target.isMain) {
            val others = target.clips.filter { it.id != clipId }.sortedBy { it.startUs }
            val centre = newStartUs + clip.durationUs / 2
            val index = others.indexOfFirst { centre < it.startUs + it.durationUs / 2 }.let { if (it < 0) others.size else it }
            val reordered = others.toMutableList().apply { add(index, clip) }
            var t = 0L
            var p = if (source.id != target.id) updateLayer(project, source.id) { l -> l.copy(clips = l.clips.filter { it.id != clipId }) } else project
            p = updateLayer(p, target.id) { l -> l.copy(clips = reordered.map { c -> c.withStart(t).also { t += c.durationUs } }) }
            return removeEmptyLayers(p)
        }
        val start = newStartUs.coerceAtLeast(0)
        if (!target.isFree(start, start + clip.durationUs, ignoreId = clipId)) return null
        val moved = clip.withStart(start)
        var p = updateLayer(project, source.id) { l -> l.copy(clips = l.clips.filter { it.id != clipId }) }
        if (source.isMain && source.id != target.id) p = repackMain(p)
        p = updateLayer(p, target.id) { l -> l.copy(clips = (l.clips + moved).sortedBy { it.startUs }) }
        return removeEmptyLayers(p)
    }

    // endregion

    // region Trimming -----------------------------------------------------------------------------

    /**
     * Moves a clip edge to [edgeTimelineUs]. Media clips are limited by their source length.
     * Main-layer trims ripple the following clips; other layers must stay free of overlaps.
     */
    fun trimClip(project: Project, clipId: String, edge: TrimEdge, edgeTimelineUs: Long): Project {
        val layer = project.layerOf(clipId) ?: return project
        if (layer.locked) return project
        val clip = layer.clips.first { it.id == clipId }
        val neighbours = layer.clips.filter { it.id != clipId }
        val trimmed: Clip = when (clip) {
            is MediaClip -> trimSource(clip, edge, edgeTimelineUs, clip.sourceDurationUs, ripple = layer.isMain).let { (inUs, outUs, start) ->
                // Keyframes live in timeline time: shift them by the trim converted at the clip's speed.
                val deltaIn = Speed.timelineSpan(inUs - clip.trimInUs, clip.speed)
                val newDuration = Speed.timelineSpan(outUs - inUs, clip.speed)
                clip.copy(
                    trimInUs = inUs,
                    trimOutUs = outUs,
                    startUs = start,
                    transform = clip.transform.map { it.shiftedAndClipped(-deltaIn, newDuration) },
                    effects = EffectStack.shiftedAndClipped(clip.effects, -deltaIn, newDuration),
                    masks = Masks.shiftedAndClipped(clip.masks, -deltaIn, newDuration),
                )
            }
            is AudioClip -> trimSource(clip, edge, edgeTimelineUs, clip.sourceDurationUs, ripple = false).let { (inUs, outUs, start) ->
                clip.copy(trimInUs = inUs, trimOutUs = outUs, startUs = start)
            }
            is CompClip -> trimSource(clip, edge, edgeTimelineUs, clip.sourceDurationUs, ripple = layer.isMain).let { (inUs, outUs, start) ->
                val deltaIn = inUs - clip.trimInUs
                val newDuration = outUs - inUs
                clip.copy(
                    trimInUs = inUs,
                    trimOutUs = outUs,
                    startUs = start,
                    transform = clip.transform.map { it.shiftedAndClipped(-deltaIn, newDuration) },
                    effects = EffectStack.shiftedAndClipped(clip.effects, -deltaIn, newDuration),
                    masks = Masks.shiftedAndClipped(clip.masks, -deltaIn, newDuration),
                )
            }
            is TextClip -> trimFree(clip, edge, edgeTimelineUs).let { (start, dur) ->
                val delta = start - clip.startUs
                ClipContents.shiftedAndClipped(clip.copy(startUs = start, durationUs = dur, transform = clip.transform.map { it.shiftedAndClipped(-delta, dur) }), -delta, dur)
            }
            is ShapeClip -> trimFree(clip, edge, edgeTimelineUs).let { (start, dur) ->
                val delta = start - clip.startUs
                ClipContents.shiftedAndClipped(
                    clip.copy(
                        startUs = start,
                        durationUs = dur,
                        transform = clip.transform.map { it.shiftedAndClipped(-delta, dur) },
                        effects = EffectStack.shiftedAndClipped(clip.effects, -delta, dur),
                        masks = Masks.shiftedAndClipped(clip.masks, -delta, dur),
                    ),
                    -delta, dur,
                )
            }
            is EffectClip -> trimFree(clip, edge, edgeTimelineUs).let { (start, dur) ->
                clip.copy(
                    startUs = start,
                    durationUs = dur,
                    effects = EffectStack.shiftedAndClipped(clip.effects, -(start - clip.startUs), dur),
                    masks = Masks.shiftedAndClipped(clip.masks, -(start - clip.startUs), dur),
                )
            }
            is NullClip -> trimFree(clip, edge, edgeTimelineUs).let { (start, dur) ->
                val delta = start - clip.startUs
                clip.copy(startUs = start, durationUs = dur, transform = clip.transform.map { it.shiftedAndClipped(-delta, dur) })
            }
        }
        if (!layer.isMain) {
            // Clamp against neighbours instead of overlapping them.
            val prevEnd = neighbours.filter { it.endUs <= clip.startUs }.maxOfOrNull { it.endUs } ?: 0L
            val nextStart = neighbours.filter { it.startUs >= clip.endUs }.minOfOrNull { it.startUs } ?: Long.MAX_VALUE
            if (trimmed.startUs < prevEnd || trimmed.endUs > nextStart) {
                val clampedEdge = if (edge == TrimEdge.START) maxOf(edgeTimelineUs, prevEnd) else minOf(edgeTimelineUs, nextStart)
                if (clampedEdge == edgeTimelineUs) return project
                return trimClip(project, clipId, edge, clampedEdge)
            }
        }
        val p = updateLayer(project, layer.id) { l -> l.copy(clips = l.clips.map { if (it.id == clipId) trimmed else it }) }
        return if (layer.isMain) repackMain(p) else p
    }

    private data class SourceTrim(val inUs: Long, val outUs: Long, val startUs: Long)

    /** Trims in source time: timeline moves of the edge are converted at the clip's speed. */
    private fun trimSource(clip: Clip, edge: TrimEdge, edgeUs: Long, sourceDur: Long, ripple: Boolean): SourceTrim {
        val inUs = when (clip) { is MediaClip -> clip.trimInUs; is AudioClip -> clip.trimInUs; is CompClip -> clip.trimInUs; else -> 0 }
        val outUs = when (clip) { is MediaClip -> clip.trimOutUs; is AudioClip -> clip.trimOutUs; is CompClip -> clip.trimOutUs; else -> clip.durationUs }
        val speed = (clip as? Retimed)?.speed ?: 1f
        val minSource = Speed.sourceSpan(MIN_CLIP_US, speed).coerceAtLeast(1)
        return when (edge) {
            TrimEdge.START -> {
                val delta = Speed.sourceSpan(edgeUs - clip.startUs, speed)
                val newIn = (inUs + delta).coerceIn(0, maxOf(0, outUs - minSource))
                val start = if (ripple) clip.startUs else (clip.startUs + Speed.timelineSpan(newIn - inUs, speed)).coerceAtLeast(0)
                SourceTrim(newIn, outUs, start)
            }
            TrimEdge.END -> {
                val newOut = (outUs + Speed.sourceSpan(edgeUs - clip.endUs, speed)).coerceIn(minOf(inUs + minSource, sourceDur), sourceDur)
                SourceTrim(inUs, newOut, clip.startUs)
            }
        }
    }

    private fun trimFree(clip: Clip, edge: TrimEdge, edgeUs: Long): Pair<Long, Long> = when (edge) {
        TrimEdge.START -> {
            val start = edgeUs.coerceIn(0, clip.endUs - MIN_CLIP_US)
            start to clip.endUs - start
        }
        TrimEdge.END -> clip.startUs to (edgeUs - clip.startUs).coerceAtLeast(MIN_CLIP_US)
    }

    // endregion

    // region Speed ----------------------------------------------------------------------------------

    /**
     * Plays a video or audio clip at [speed] (clamped to [Speed.MIN]..[Speed.MAX]). Its timeline
     * length changes and its keyframes stretch with it, so animation stays on the same source frames.
     * The main layer closes up; on other layers, clips after it move later if it would now overlap them.
     */
    fun setSpeed(project: Project, clipId: String, speed: Float): Project {
        val layer = project.layerOf(clipId) ?: return project
        if (layer.locked) return project
        val clip = layer.clips.first { it.id == clipId }
        val s = Speed.clamp(speed)
        val updated: Clip = when (clip) {
            is MediaClip -> {
                if (clip.speed == s) return project
                val factor = clip.speed.toDouble() / s
                val c = clip.copy(speed = s)
                val dur = c.durationUs
                c.copy(
                    transform = clip.transform.map { it.timeScaled(factor, dur) },
                    effects = EffectStack.timeScaled(clip.effects, factor, dur),
                    masks = Masks.timeScaled(clip.masks, factor, dur),
                    fadeInUs = clip.fadeInUs.coerceAtMost(dur),
                    fadeOutUs = clip.fadeOutUs.coerceAtMost(dur),
                )
            }
            is AudioClip -> {
                if (clip.speed == s) return project
                val c = clip.copy(speed = s)
                c.copy(fadeInUs = clip.fadeInUs.coerceAtMost(c.durationUs), fadeOutUs = clip.fadeOutUs.coerceAtMost(c.durationUs))
            }
            else -> return project
        }
        if (layer.isMain) return updateClip(project, clipId) { updated }
        val nextStart = layer.clips.filter { it.id != clipId && it.startUs >= clip.endUs }.minOfOrNull { it.startUs }
        val push = if (nextStart != null && updated.endUs > nextStart) updated.endUs - nextStart else 0L
        return updateLayer(project, layer.id) { l ->
            l.copy(
                clips = l.clips.map { c ->
                    when {
                        c.id == clipId -> updated
                        push > 0 && c.startUs >= clip.endUs -> c.withStart(c.startUs + push)
                        else -> c
                    }
                },
            )
        }
    }

    /** Keeps the sound's pitch at a changed speed, or lets it follow the speed like tape. */
    fun setKeepPitch(project: Project, clipId: String, keep: Boolean): Project = updateClip(project, clipId) { c ->
        when (c) {
            is MediaClip -> c.copy(keepPitch = keep)
            is AudioClip -> c.copy(keepPitch = keep)
            else -> c
        }
    }

    // endregion

    // region Split / delete / duplicate -------------------------------------------------------------

    /**
     * Splits the clip under [atUs] into two. Returns the project and the id of the right half.
     * Nulls are not split: their children would lose their parent for the second half.
     */
    fun splitClip(project: Project, clipId: String, atUs: Long, newId: () -> String = Ids::new): Pair<Project, String?> {
        val layer = project.layerOf(clipId) ?: return project to null
        if (layer.locked) return project to null
        val clip = layer.clips.first { it.id == clipId }
        if (clip is NullClip) return project to null
        val offset = atUs - clip.startUs
        if (offset < MIN_CLIP_US || clip.durationUs - offset < MIN_CLIP_US) return project to null
        val rightId = newId()
        val (left, right) = when (clip) {
            is MediaClip -> clip.copy(
                trimOutUs = clip.trimInUs + Speed.sourceSpan(offset, clip.speed),
                fadeOutUs = 0,
                transform = clip.transform.map { it.shiftedAndClipped(0, offset) },
                effects = EffectStack.shiftedAndClipped(clip.effects, 0, offset),
                masks = Masks.shiftedAndClipped(clip.masks, 0, offset),
            ) to clip.copy(
                id = rightId,
                startUs = atUs,
                trimInUs = clip.trimInUs + Speed.sourceSpan(offset, clip.speed),
                fadeInUs = 0,
                transform = clip.transform.map { it.shiftedAndClipped(-offset, clip.durationUs - offset) },
                effects = EffectStack.withFreshIds(EffectStack.shiftedAndClipped(clip.effects, -offset, clip.durationUs - offset), newId),
                masks = Masks.withFreshIds(Masks.shiftedAndClipped(clip.masks, -offset, clip.durationUs - offset), newId),
            )
            is AudioClip -> clip.copy(trimOutUs = clip.trimInUs + Speed.sourceSpan(offset, clip.speed), fadeOutUs = 0) to
                clip.copy(id = rightId, startUs = atUs, trimInUs = clip.trimInUs + Speed.sourceSpan(offset, clip.speed), fadeInUs = 0)
            is CompClip -> clip.copy(
                trimOutUs = clip.trimInUs + offset,
                fadeOutUs = 0,
                transform = clip.transform.map { it.shiftedAndClipped(0, offset) },
                effects = EffectStack.shiftedAndClipped(clip.effects, 0, offset),
                masks = Masks.shiftedAndClipped(clip.masks, 0, offset),
            ) to clip.copy(
                id = rightId,
                startUs = atUs,
                trimInUs = clip.trimInUs + offset,
                fadeInUs = 0,
                transform = clip.transform.map { it.shiftedAndClipped(-offset, clip.durationUs - offset) },
                effects = EffectStack.withFreshIds(EffectStack.shiftedAndClipped(clip.effects, -offset, clip.durationUs - offset), newId),
                masks = Masks.withFreshIds(Masks.shiftedAndClipped(clip.masks, -offset, clip.durationUs - offset), newId),
            )
            is TextClip -> ClipContents.shiftedAndClipped(clip.copy(durationUs = offset, transform = clip.transform.map { it.shiftedAndClipped(0, offset) }), 0, offset) to
                ClipContents.withFreshIds(
                    ClipContents.shiftedAndClipped(
                        clip.copy(id = rightId, startUs = atUs, durationUs = clip.durationUs - offset, transform = clip.transform.map { it.shiftedAndClipped(-offset, clip.durationUs - offset) }),
                        -offset, clip.durationUs - offset,
                    ),
                    newId,
                )
            is ShapeClip -> ClipContents.shiftedAndClipped(
                clip.copy(
                    durationUs = offset,
                    transform = clip.transform.map { it.shiftedAndClipped(0, offset) },
                    effects = EffectStack.shiftedAndClipped(clip.effects, 0, offset),
                    masks = Masks.shiftedAndClipped(clip.masks, 0, offset),
                ),
                0, offset,
            ) to ClipContents.withFreshIds(
                ClipContents.shiftedAndClipped(
                    clip.copy(
                        id = rightId,
                        startUs = atUs,
                        durationUs = clip.durationUs - offset,
                        transform = clip.transform.map { it.shiftedAndClipped(-offset, clip.durationUs - offset) },
                        effects = EffectStack.withFreshIds(EffectStack.shiftedAndClipped(clip.effects, -offset, clip.durationUs - offset), newId),
                        masks = Masks.withFreshIds(Masks.shiftedAndClipped(clip.masks, -offset, clip.durationUs - offset), newId),
                    ),
                    -offset, clip.durationUs - offset,
                ),
                newId,
            )
            is EffectClip -> clip.copy(
                durationUs = offset,
                effects = EffectStack.shiftedAndClipped(clip.effects, 0, offset),
                masks = Masks.shiftedAndClipped(clip.masks, 0, offset),
            ) to
                clip.copy(
                    id = rightId,
                    startUs = atUs,
                    durationUs = clip.durationUs - offset,
                    effects = EffectStack.withFreshIds(EffectStack.shiftedAndClipped(clip.effects, -offset, clip.durationUs - offset), newId),
                    masks = Masks.withFreshIds(Masks.shiftedAndClipped(clip.masks, -offset, clip.durationUs - offset), newId),
                )
            is NullClip -> return project to null
        }
        val p = updateLayer(project, layer.id) { l ->
            l.copy(clips = l.clips.flatMap { if (it.id == clipId) listOf(left, right) else listOf(it) }.sortedBy { it.startUs })
        }
        return p to rightId
    }

    fun deleteClip(project: Project, clipId: String): Project {
        val layer = project.layerOf(clipId) ?: return project
        if (layer.locked) return project
        var p = updateLayer(project, layer.id) { l -> l.copy(clips = l.clips.filter { it.id != clipId }) }
        if (layer.isMain) p = repackMain(p)
        // Children of a deleted null fall back to their own transforms.
        val orphans = p.allClips.filter { it.parentIdOrNull == clipId }.map { it.id }.toSet()
        if (orphans.isNotEmpty()) {
            p = p.copy(layers = p.layers.map { l -> l.copy(clips = l.clips.map { if (it.id in orphans) it.withParentId(null) else it }) })
        }
        return removeEmptyLayers(p)
    }

    /** Duplicates a clip right after itself (main layer) or on a free layer. Returns the new id. */
    fun duplicateClip(project: Project, clipId: String, newId: () -> String = Ids::new): Pair<Project, String?> {
        val layer = project.layerOf(clipId) ?: return project to null
        val clip = layer.clips.first { it.id == clipId }
        val id = newId()
        val copy: Clip = when (clip) {
            is MediaClip -> clip.copy(id = id, startUs = clip.endUs, effects = EffectStack.withFreshIds(clip.effects, newId), masks = Masks.withFreshIds(clip.masks, newId))
            is AudioClip -> clip.copy(id = id, startUs = clip.endUs)
            is TextClip -> ClipContents.withFreshIds(clip.copy(id = id, startUs = clip.endUs), newId)
            is ShapeClip -> ClipContents.withFreshIds(
                clip.copy(id = id, startUs = clip.endUs, effects = EffectStack.withFreshIds(clip.effects, newId), masks = Masks.withFreshIds(clip.masks, newId)),
                newId,
            )
            is EffectClip -> clip.copy(id = id, startUs = clip.endUs, effects = EffectStack.withFreshIds(clip.effects, newId), masks = Masks.withFreshIds(clip.masks, newId))
            is NullClip -> clip.copy(id = id, startUs = clip.endUs, name = "${clip.name} copy")
            is CompClip -> clip.copy(id = id, startUs = clip.endUs, effects = EffectStack.withFreshIds(clip.effects, newId), masks = Masks.withFreshIds(clip.masks, newId))
        }
        if (layer.isMain) {
            val sorted = layer.clips.sortedBy { it.startUs }.toMutableList()
            sorted.add(sorted.indexOfFirst { it.id == clipId } + 1, copy)
            var t = 0L
            return updateLayer(project, layer.id) { l -> l.copy(clips = sorted.map { c -> c.withStart(t).also { t += c.durationUs } }) } to id
        }
        val p = if (layer.isFree(copy.startUs, copy.endUs)) {
            updateLayer(project, layer.id) { l -> l.copy(clips = (l.clips + copy).sortedBy { it.startUs }) }
        } else {
            addClip(project, layer.type, copy, newId)
        }
        return p to id
    }

    /**
     * Moves a video clip's sound onto its own audio layer, lined up with the picture, and mutes the
     * original. Returns the project and the new audio clip's id (null when the clip has no sound).
     */
    fun extractAudio(project: Project, clipId: String, newId: () -> String = Ids::new): Pair<Project, String?> {
        val clip = project.clip(clipId) as? MediaClip ?: return project to null
        if (!clip.hasAudio) return project to null
        val audio = AudioClip(
            id = newId(),
            uri = clip.uri,
            name = "${clip.name} audio",
            startUs = clip.startUs,
            sourceDurationUs = clip.sourceDurationUs,
            trimInUs = clip.trimInUs,
            trimOutUs = clip.trimOutUs,
            volume = if (clip.muted) 1f else clip.volume,
            fadeInUs = clip.fadeInUs,
            fadeOutUs = clip.fadeOutUs,
            speed = clip.speed,
            keepPitch = clip.keepPitch,
        )
        val muted = updateClip(project, clipId) { (it as MediaClip).copy(muted = true) }
        return addClip(muted, LayerType.AUDIO, audio, newId) to audio.id
    }

    // endregion

    // region Parenting ----------------------------------------------------------------------------------

    /**
     * Sets or clears the parent null of [clipId]. A clip without keyframes keeps its on-screen
     * placement at [atUs] (its values are converted into or out of the parent's space); an animated
     * clip keeps its own keyframes and moves with the parent from now on.
     */
    fun setParent(project: Project, clipId: String, parentId: String?, atUs: Long): Project {
        val clip = project.clip(clipId) ?: return project
        val transform = clip.transformOrNull ?: return project
        if (parentId != null && !Parenting.canParent(project, clipId, parentId)) return project
        if (clip.parentIdOrNull == parentId) return project
        val aspect = project.canvas.aspect
        val world = Parenting.world(project, clip, atUs)
        val reparented = updateClip(project, clipId) { it.withParentId(parentId) }
        if (transform.isAnimated) return reparented
        val newParent = parentId?.let { reparented.clip(it) }?.let { Parenting.world(reparented, it, atUs) }
        val local = if (newParent == null) world else Parenting.decompose(newParent, world, aspect)
        return updateClip(reparented, clipId) { it.withTransform(Transform.static(local)) }
    }

    // endregion

    // region Bookmarks ----------------------------------------------------------------------------------

    fun addBookmark(project: Project, timeUs: Long, id: String, name: String = "", color: Int = BookmarkColors.palette.first()): Project =
        project.copy(bookmarks = (project.bookmarks + Bookmark(id, timeUs.coerceAtLeast(0), name, color)).sortedBy { it.timeUs })

    fun updateBookmark(project: Project, id: String, block: (Bookmark) -> Bookmark): Project =
        project.copy(
            bookmarks = project.bookmarks
                .map { if (it.id == id) block(it).let { b -> b.copy(timeUs = b.timeUs.coerceAtLeast(0)) } else it }
                .sortedBy { it.timeUs },
        )

    fun moveBookmark(project: Project, id: String, timeUs: Long): Project = updateBookmark(project, id) { it.copy(timeUs = timeUs) }

    fun deleteBookmark(project: Project, id: String): Project = project.copy(bookmarks = project.bookmarks.filterNot { it.id == id })

    /** The bookmark within [toleranceUs] of [timeUs], if any. */
    fun bookmarkNear(project: Project, timeUs: Long, toleranceUs: Long): Bookmark? =
        project.bookmarks.filter { abs(it.timeUs - timeUs) <= toleranceUs }.minByOrNull { abs(it.timeUs - timeUs) }

    // endregion

    // region Compositions -----------------------------------------------------------------------------

    /** Sets the length of a composition opened for editing ([project] is its view). */
    fun setCompDuration(project: Project, durationUs: Long): Project =
        if (!project.isCompView) project else project.copy(viewDurationUs = durationUs.coerceAtLeast(MIN_CLIP_US))

    // endregion

    // region Generic updates --------------------------------------------------------------------------

    fun updateLayer(project: Project, layerId: String, block: (Layer) -> Layer): Project =
        project.copy(layers = project.layers.map { if (it.id == layerId) block(it) else it })

    fun updateClip(project: Project, clipId: String, block: (Clip) -> Clip): Project {
        val layer = project.layerOf(clipId) ?: return project
        val p = updateLayer(project, layer.id) { l -> l.copy(clips = l.clips.map { if (it.id == clipId) block(it) else it }) }
        return if (layer.isMain) repackMain(p) else p
    }

    fun removeEmptyLayers(project: Project): Project =
        project.copy(layers = project.layers.filter { it.isMain || it.clips.isNotEmpty() })

    fun deleteLayer(project: Project, layerId: String): Project {
        val layer = project.layer(layerId) ?: return project
        if (layer.isMain) return project
        return project.copy(layers = project.layers.filter { it.id != layerId })
    }

    // endregion

    // region Snapping ---------------------------------------------------------------------------------

    /** Clip edges (excluding [excludeClipId]), bookmarks, zero and the playhead are snap targets. */
    fun snapPoints(project: Project, excludeClipId: String?, playheadUs: Long): List<Long> {
        val points = mutableListOf(0L, playheadUs)
        project.allClips.filter { it.id != excludeClipId }.forEach { points += it.startUs; points += it.endUs }
        project.bookmarks.forEach { points += it.timeUs }
        return points.distinct()
    }

    /** Returns the snapped time, or [timeUs] when nothing is within [toleranceUs]. */
    fun snap(timeUs: Long, points: List<Long>, toleranceUs: Long): Long {
        val nearest = points.minByOrNull { abs(it - timeUs) } ?: return timeUs
        return if (abs(nearest - timeUs) <= toleranceUs) nearest else timeUs
    }

    // endregion
}
