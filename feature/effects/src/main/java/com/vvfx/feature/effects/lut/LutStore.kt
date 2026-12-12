package com.vvfx.feature.effects.lut

import android.content.Context
import android.net.Uri
import android.util.LruCache
import com.vvfx.core.model.BuiltInLut
import com.vvfx.core.model.CubeLut
import com.vvfx.core.model.Ids
import com.vvfx.core.model.LutParseException
import com.vvfx.core.model.LutRef
import java.io.File

/** An imported LUT file as listed in the color panel. */
data class ImportedLut(val ref: String, val name: String)

/**
 * Resolves LUT references. Built-ins are generated on first use; imported `.cube` files are copied
 * into app storage so they survive the source file being moved or deleted.
 */
class LutStore private constructor(context: Context) {
    private val dir = File(context.filesDir, "luts").apply { mkdirs() }
    private val cache = LruCache<String, CubeLut>(8)

    fun get(ref: String?): CubeLut? {
        if (ref == null) return null
        cache.get(ref)?.let { return it }
        val lut = LutRef.builtinOf(ref)?.generate(BUILTIN_SIZE)
            ?: LutRef.fileIdOf(ref)?.let { id -> File(dir, "$id.cube").takeIf { it.exists() }?.let { f -> runCatching { CubeLut.parse(f.readText()) }.getOrNull() } }
            ?: return null
        cache.put(ref, lut)
        return lut
    }

    /** Validates and copies a .cube file. Throws [LutParseException] for invalid files. */
    fun import(context: Context, uri: Uri, displayName: String): ImportedLut {
        val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
            ?: throw LutParseException("Could not read the file")
        return importText(text, displayName)
    }

    /** Validates and stores `.cube` [text] as a new imported LUT. Throws [LutParseException] for invalid text. */
    fun importText(text: String, displayName: String): ImportedLut {
        val lut = CubeLut.parse(text)
        if (lut.size > MAX_SIZE) throw LutParseException("LUTs larger than $MAX_SIZE³ are not supported")
        val id = Ids.new()
        File(dir, "$id.cube").writeText(text)
        File(dir, "$id.name").writeText(displayName.removeSuffix(".cube").removeSuffix(".CUBE").ifBlank { lut.title.ifBlank { "LUT" } })
        return ImportedLut(LutRef.file(id), File(dir, "$id.name").readText())
    }

    /** The `.cube` text of an imported LUT, or null for built-ins and LUTs whose file is gone. */
    fun text(ref: String?): String? =
        LutRef.fileIdOf(ref)?.let { id -> File(dir, "$id.cube").takeIf { it.exists() }?.readText() }

    fun imported(): List<ImportedLut> = dir.listFiles { f -> f.extension == "cube" }.orEmpty()
        .sortedBy { it.lastModified() }
        .map { f ->
            val id = f.nameWithoutExtension
            ImportedLut(LutRef.file(id), File(dir, "$id.name").takeIf { it.exists() }?.readText() ?: id.take(6))
        }

    fun label(ref: String?): String? =
        LutRef.builtinOf(ref)?.label ?: LutRef.fileIdOf(ref)?.let { id -> File(dir, "$id.name").takeIf { it.exists() }?.readText() ?: "LUT" }

    companion object {
        const val BUILTIN_SIZE = 33
        /** 65³ packs into a 4225x65 texture, within GLES 2 limits on all supported devices. */
        const val MAX_SIZE = 65

        @Volatile private var instance: LutStore? = null

        fun get(context: Context): LutStore =
            instance ?: synchronized(this) { instance ?: LutStore(context.applicationContext).also { instance = it } }

        val builtins: List<BuiltInLut> get() = BuiltInLut.entries
    }
}
