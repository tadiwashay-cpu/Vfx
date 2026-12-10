package com.vvfx.core.model

/** Immutable undo/redo stack of snapshots. */
data class History<T>(
    val past: List<T> = emptyList(),
    val present: T,
    val future: List<T> = emptyList(),
    val capacity: Int = 100,
) {
    val canUndo: Boolean get() = past.isNotEmpty()
    val canRedo: Boolean get() = future.isNotEmpty()

    /** Records [state] as the new present. Pushing an equal state is a no-op. */
    fun push(state: T): History<T> {
        if (state == present) return this
        return copy(past = (past + present).takeLast(capacity), present = state, future = emptyList())
    }

    /** Replaces the present without creating an undo step (used while a slider is being dragged). */
    fun replace(state: T): History<T> = copy(present = state)

    fun undo(): History<T> = if (!canUndo) this else copy(past = past.dropLast(1), present = past.last(), future = listOf(present) + future)

    fun redo(): History<T> = if (!canRedo) this else copy(past = past + present, present = future.first(), future = future.drop(1))
}

object TimeFormat {
    /** `MM:SS:FF` timecode, or `H:MM:SS:FF` past an hour. */
    fun timecode(us: Long, fps: Int): String {
        val totalFrames = (us.coerceAtLeast(0) * fps / 1_000_000L)
        val frames = totalFrames % fps
        val totalSeconds = totalFrames / fps
        val s = totalSeconds % 60
        val m = (totalSeconds / 60) % 60
        val h = totalSeconds / 3600
        return if (h > 0) "%d:%02d:%02d:%02d".format(h, m, s, frames) else "%02d:%02d:%02d".format(m, s, frames)
    }

    /** Short duration like `4.2s` or `1:05`. */
    fun short(us: Long): String {
        val seconds = us / 1_000_000.0
        return if (seconds < 60) "%.1fs".format(seconds) else "%d:%02d".format((seconds / 60).toInt(), (seconds % 60).toInt())
    }

    fun frameUs(fps: Int): Long = 1_000_000L / fps

    /** Rounds [us] to the nearest frame boundary. */
    fun snapToFrame(us: Long, fps: Int): Long {
        val f = frameUs(fps)
        return ((us + f / 2) / f) * f
    }
}
