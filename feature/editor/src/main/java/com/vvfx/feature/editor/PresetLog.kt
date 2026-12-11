package com.vvfx.feature.editor

import android.content.Context
import com.vvfx.core.model.PresetConversion
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The import log: every After Effects preset that asked for something VVFX doesn't have yet.
 * Kept in app storage so the list of effects still to make survives restarts, and can be copied
 * or shared from the Effects panel.
 */
class PresetLog(context: Context) {
    private val file = File(context.filesDir, "preset-import-log.txt")

    /** Adds one entry for [presetName] if its conversion has anything to report. */
    fun record(presetName: String, conversion: PresetConversion) {
        if (conversion.notes.isEmpty()) return
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val text = buildString {
            append(stamp).append(" · ").append(presetName).append('\n')
            conversion.notes.filter { it.missing }.forEach { append("  Missing  ").append(it.effect).append(" — ").append(it.message).append('\n') }
            conversion.notes.filterNot { it.missing }.forEach { append("  Partial  ").append(it.effect).append(" — ").append(it.message).append('\n') }
            append('\n')
        }
        runCatching { file.appendText(text) }
    }

    fun read(): String = runCatching { file.readText() }.getOrDefault("")

    /** Effects that are missing, most often asked for first, e.g. "Magic Bullet Looks ×3". */
    fun missingTally(): List<Pair<String, Int>> = read().lineSequence()
        .filter { it.startsWith("  Missing  ") }
        .map { it.removePrefix("  Missing  ").substringBefore(" — ") }
        .groupingBy { it }.eachCount()
        .entries.sortedByDescending { it.value }.map { it.key to it.value }

    fun clear() {
        runCatching { file.delete() }
    }
}
