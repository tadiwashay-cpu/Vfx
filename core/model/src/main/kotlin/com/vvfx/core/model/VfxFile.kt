package com.vvfx.core.model

import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * VVFX project files (.vfx): a zip holding `vvfx.json` (the format, and each media file the project
 * uses with its file name), `project.json` (the edit itself) and `luts/` (imported LUTs its grades
 * use). The media files stay out of it. On another phone each one is found again by its file name
 * ([VfxRelink]); on the phone that saved it the clips are usually still readable as they are.
 */
object VfxFile {
    const val EXTENSION = "vfx"
    const val MIME = "application/octet-stream"
    const val FORMAT = 1

    private const val MANIFEST = "vvfx.json"
    private const val PROJECT = "project.json"
    private const val LUT_DIR = "luts/"
    private const val MAX_JSON_BYTES = 32 shl 20
    private const val MAX_LUT_BYTES = 16 shl 20
    private const val MAX_LUTS = 64

    /** A media file the project uses. */
    @Serializable
    data class Media(
        /** The reference the clips hold on the phone that saved the file. */
        val uri: String,
        /** File name there, e.g. "IMG_2041.mp4": how it is found again. */
        val fileName: String,
        val durationUs: Long = 0,
        /** False for sound-only files (music, voice-over). */
        val video: Boolean = true,
    )

    /** An imported LUT a grade uses, stored at [entry] in the zip. */
    @Serializable
    data class Lut(val ref: String, val name: String, val entry: String)

    @Serializable
    data class Manifest(
        val format: Int = FORMAT,
        val app: String = "VVFX",
        val name: String = "",
        val media: List<Media> = emptyList(),
        val luts: List<Lut> = emptyList(),
    )

    /** What a .vfx holds once read: [lutTexts] maps each LUT's ref to its `.cube` text. */
    class Contents(val manifest: Manifest, val project: Project, val lutTexts: Map<String, String>)

    class FormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

    // region Saving ------------------------------------------------------------------------------------

    /** Every clip of the project, inside compositions too. */
    fun clips(project: Project): Sequence<Clip> =
        (project.layers.asSequence() + project.compositions.asSequence().flatMap { it.layers.asSequence() })
            .flatMap { it.clips.asSequence() }

    /**
     * The media files the project uses, once each. [fileNameOf] gives a reference's file name on this
     * phone; without one the last part of the reference, or the clip's name, stands in.
     */
    fun media(project: Project, fileNameOf: (String) -> String? = { null }): List<Media> {
        val out = LinkedHashMap<String, Media>()
        clips(project).forEach { c ->
            val (uri, duration, video, name) = when (c) {
                is MediaClip -> Quad(c.uri, c.sourceDurationUs, true, c.name)
                is AudioClip -> Quad(c.uri, c.sourceDurationUs, false, c.name)
                else -> return@forEach
            }
            val known = out[uri]
            if (known != null) {
                // A video's extracted sound uses the same file: it still counts as video.
                if (video && !known.video) out[uri] = known.copy(video = true)
                return@forEach
            }
            val fileName = fileNameOf(uri)?.takeIf { it.isNotBlank() }
                ?: uri.substringAfterLast('/').substringAfterLast("%2F").takeIf { it.contains('.') }
                ?: name
            out[uri] = Media(uri, fileName, duration, video)
        }
        return out.values.toList()
    }

    private data class Quad(val uri: String, val duration: Long, val video: Boolean, val name: String)

    /** Imported LUTs (not built-ins) the project's grades use, once each. */
    fun lutRefs(project: Project): List<String> =
        clips(project).mapNotNull { it.gradeOrNull?.lutId }.filter { LutRef.fileIdOf(it) != null }.distinct().toList()

    /** An imported LUT to save: its reference, name and `.cube` text. */
    class LutFile(val ref: String, val name: String, val text: String)

    /**
     * Writes a .vfx of [project]. A LUT left out of [luts] (its file is gone) leaves the grade
     * without a LUT on the other phone.
     */
    fun write(out: OutputStream, project: Project, media: List<Media>, luts: List<LutFile> = emptyList()) {
        val lutEntries = luts.mapIndexed { i, l -> Lut(l.ref, l.name, "${LUT_DIR}lut$i.cube") }
        val manifest = Manifest(name = project.name, media = media, luts = lutEntries)
        ZipOutputStream(out).apply {
            putNextEntry(ZipEntry(MANIFEST))
            write(ProjectJson.json.encodeToString(Manifest.serializer(), manifest).toByteArray())
            closeEntry()
            putNextEntry(ZipEntry(PROJECT))
            write(ProjectJson.encode(project).toByteArray())
            closeEntry()
            lutEntries.forEachIndexed { i, e ->
                putNextEntry(ZipEntry(e.entry))
                write(luts[i].text.toByteArray())
                closeEntry()
            }
            finish()
        }
        out.flush()
    }

    // endregion

    // region Opening -----------------------------------------------------------------------------------

    /** Reads a .vfx. Throws [FormatException] for anything that isn't one. */
    fun read(input: InputStream): Contents {
        var manifestText: String? = null
        var projectText: String? = null
        val lutFiles = HashMap<String, String>()
        try {
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    when {
                        entry.isDirectory -> Unit
                        entry.name == MANIFEST -> manifestText = zip.readCapped(MAX_JSON_BYTES)
                        entry.name == PROJECT -> projectText = zip.readCapped(MAX_JSON_BYTES)
                        entry.name.startsWith(LUT_DIR) && lutFiles.size < MAX_LUTS -> lutFiles[entry.name] = zip.readCapped(MAX_LUT_BYTES)
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: FormatException) {
            throw e
        } catch (e: Exception) {
            throw FormatException("This file isn't a VVFX project", e)
        }
        val m = manifestText ?: throw FormatException("This file isn't a VVFX project")
        val p = projectText ?: throw FormatException("The project inside this file is missing")
        val manifest = runCatching { ProjectJson.json.decodeFromString(Manifest.serializer(), m) }
            .getOrElse { throw FormatException("This file isn't a VVFX project", it) }
        val project = runCatching { ProjectJson.decode(p) }.getOrElse {
            val newer = manifest.format > FORMAT
            throw FormatException(if (newer) "This project was saved by a newer VVFX. Update the app to open it." else "The project inside this file is damaged", it)
        }
        if (project.layers.none { it.isMain }) throw FormatException("The project inside this file is damaged")
        val texts = manifest.luts.mapNotNull { l -> lutFiles[l.entry]?.let { l.ref to it } }.toMap()
        return Contents(manifest, project, texts)
    }

    private fun ZipInputStream.readCapped(max: Int): String {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(1 shl 16)
        while (true) {
            val n = read(chunk)
            if (n < 0) break
            buf.write(chunk, 0, n)
            if (buf.size() > max) throw FormatException("This file is too large to be a VVFX project")
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    /**
     * [project] with its media references swapped through [uris] (old to new; others kept) and its
     * LUT references through [luts] (old to new, or to null when the LUT couldn't be added).
     */
    fun remap(project: Project, uris: Map<String, String>, luts: Map<String, String?> = emptyMap()): Project {
        if (uris.isEmpty() && luts.isEmpty()) return project
        fun clip(c: Clip): Clip {
            val moved = when (c) {
                is MediaClip -> uris[c.uri]?.let { c.copy(uri = it) } ?: c
                is AudioClip -> uris[c.uri]?.let { c.copy(uri = it) } ?: c
                else -> c
            }
            val grade = moved.gradeOrNull ?: return moved
            val ref = grade.lutId ?: return moved
            if (!luts.containsKey(ref)) return moved
            return moved.withGrade(grade.copy(lutId = luts[ref]))
        }
        fun layers(ls: List<Layer>) = ls.map { l -> l.copy(clips = l.clips.map(::clip)) }
        return project.copy(
            layers = layers(project.layers),
            compositions = project.compositions.map { it.copy(layers = layers(it.layers)) },
        )
    }

    // endregion
}

/** Finding a .vfx project's media again among files the user picks. */
object VfxRelink {
    /** A file the user picked: its reference on this phone, file name and length (0 if unknown). */
    data class Picked(val uri: String, val fileName: String, val durationUs: Long = 0)

    /** Durations this close are taken as the same file. */
    private const val SAME_LENGTH_US = 60_000L

    /**
     * Which picked file stands in for each missing media file (old reference to new). A picked file
     * is used once. Matching goes by file name first (ignoring case, extension and copy suffixes
     * such as " (1)"), with the length to choose between files of the same name; then by length
     * alone when only one picked file is that long; and a single file left on each side is matched
     * when it is long enough to hold what the clips use.
     */
    fun match(missing: List<VfxFile.Media>, picked: List<Picked>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val free = picked.toMutableList()
        fun take(m: VfxFile.Media, p: Picked) {
            out[m.uri] = p.uri
            free.remove(p)
        }
        fun closest(m: VfxFile.Media, ps: List<Picked>): Picked? =
            ps.minByOrNull { if (it.durationUs > 0 && m.durationUs > 0) kotlin.math.abs(it.durationUs - m.durationUs) else Long.MAX_VALUE / 2 }

        // 1. Exact file name.
        missing.forEach { m ->
            val same = free.filter { it.fileName.equals(m.fileName, ignoreCase = true) }
            closest(m, same)?.let { take(m, it) }
        }
        // 2. Same name once extensions and copy suffixes are set aside.
        missing.filter { it.uri !in out }.forEach { m ->
            val key = stem(m.fileName)
            val same = free.filter { stem(it.fileName) == key }
            closest(m, same)?.let { take(m, it) }
        }
        // 3. Same length, when only one picked file has it.
        missing.filter { it.uri !in out && it.durationUs > 0 }.forEach { m ->
            val same = free.filter { it.durationUs > 0 && kotlin.math.abs(it.durationUs - m.durationUs) <= SAME_LENGTH_US }
            if (same.size == 1) take(m, same.single())
        }
        // 4. One left on each side.
        val left = missing.filter { it.uri !in out }
        if (left.size == 1 && free.size == 1) {
            val m = left.single()
            val p = free.single()
            if (p.durationUs == 0L || m.durationUs == 0L || p.durationUs >= m.durationUs * 95 / 100) take(m, p)
        }
        return out
    }

    /** "IMG_2041 (1).MP4" and "img_2041.mov" both become "img_2041". */
    fun stem(fileName: String): String = fileName.trim().lowercase()
        .let { n -> if (n.contains('.')) n.substringBeforeLast('.') else n }
        .replace(Regex("""\s*\(\d+\)$"""), "")
        .replace(Regex("""\s*-\s*copy$"""), "")
        .trim()
}
