package com.vvfx.feature.editor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** An After Effects preset kept in the app. */
data class SavedPreset(val id: String, val name: String, val addedAt: Long)

/**
 * The presets the user imported, kept as their original .ffx files so they can be applied again
 * later with full fidelity. The same file imported twice is kept once (ids are content hashes).
 */
class PresetLibrary(context: Context) {
    private val dir = File(context.filesDir, "presets").apply { mkdirs() }
    private val index = File(dir, "index.json")

    @Synchronized
    fun list(): List<SavedPreset> {
        if (!index.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(index.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                SavedPreset(o.getString("id"), o.getString("name"), o.getLong("addedAt"))
            }.filter { file(it.id).exists() }
        }.getOrDefault(emptyList())
    }

    /** Keeps [bytes] under [name]; returns the saved entry (the existing one if already kept). */
    @Synchronized
    fun add(name: String, bytes: ByteArray, now: Long = System.currentTimeMillis()): SavedPreset {
        val id = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val all = list()
        all.firstOrNull { it.id == id }?.let { return it }
        file(id).writeBytes(bytes)
        val entry = SavedPreset(id, name.removeSuffix(".ffx").ifBlank { "Preset" }, now)
        write(listOf(entry) + all)
        return entry
    }

    fun bytes(id: String): ByteArray = file(id).readBytes()

    @Synchronized
    fun rename(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        write(list().map { if (it.id == id) it.copy(name = trimmed) else it })
    }

    @Synchronized
    fun delete(id: String) {
        file(id).delete()
        write(list().filter { it.id != id })
    }

    private fun file(id: String) = File(dir, "$id.ffx")

    private fun write(entries: List<SavedPreset>) {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("addedAt", it.addedAt)) }
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(index)
    }
}
