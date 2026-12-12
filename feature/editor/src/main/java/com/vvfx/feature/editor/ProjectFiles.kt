package com.vvfx.feature.editor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.vvfx.core.model.Ids
import com.vvfx.core.model.MediaClip
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectJson
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.VfxFile
import com.vvfx.core.model.VfxRelink
import com.vvfx.feature.effects.lut.LutStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import javax.inject.Inject

/**
 * Saves projects as .vfx files and opens them. Media stays out of the file, so a project opened on
 * another phone asks for its videos and finds them again by file name ([VfxRelink]). What a project
 * still misses is remembered with the names from its file, so it can be relinked later.
 */
class ProjectFiles @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: ProjectRepository,
    private val probe: MediaProbe,
) {
    private val lutStore = LutStore.get(context)
    private val missingDir = File(context.filesDir, "relink").apply { mkdirs() }

    /** A .vfx that was opened: the new project's id, and the media files this phone doesn't have. */
    class Opened(val projectId: String, val name: String, val missing: List<VfxFile.Media>)

    /** Relinking: how many media files were found, and which are still missing. */
    class Relinked(val linked: Int, val missing: List<VfxFile.Media>)

    // region Saving -----------------------------------------------------------------------------------

    /** Writes [projectId] as a .vfx to [target]. Returns the project's name. */
    suspend fun save(projectId: String, target: Uri): String = withContext(Dispatchers.IO) {
        val project = repository.load(projectId) ?: error("The project no longer exists")
        val out = context.contentResolver.openOutputStream(target, "wt") ?: error("Couldn't write the file")
        out.use { write(project, it) }
        project.name
    }

    /** Writes [projectId] as a .vfx in the app's share folder, ready to send. */
    suspend fun saveForSharing(projectId: String): File = withContext(Dispatchers.IO) {
        val project = repository.load(projectId) ?: error("The project no longer exists")
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, fileName(project.name))
        file.outputStream().use { write(project, it) }
        file
    }

    /** A safe file name for a project's .vfx. */
    fun fileName(projectName: String): String =
        projectName.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifBlank { "Project" } + "." + VfxFile.EXTENSION

    private fun write(project: Project, out: java.io.OutputStream) {
        val remembered = remembered(project.id).associateBy { it.uri }
        val media = VfxFile.media(project) { uri -> displayName(Uri.parse(uri)) ?: remembered[uri]?.fileName }
        val luts = VfxFile.lutRefs(project).mapNotNull { ref ->
            lutStore.text(ref)?.let { VfxFile.LutFile(ref, lutStore.label(ref) ?: "LUT", it) }
        }
        VfxFile.write(out, project, media, luts)
    }

    // endregion

    // region Opening ----------------------------------------------------------------------------------

    /** Reads a .vfx and adds it as a new project. Throws [VfxFile.FormatException] for other files. */
    suspend fun open(source: Uri): Opened = withContext(Dispatchers.IO) {
        val contents = context.contentResolver.openInputStream(source)?.use { VfxFile.read(it) }
            ?: throw VfxFile.FormatException("Couldn't read the file")
        // LUTs get new ids on this phone; one that won't load leaves its grades without a LUT.
        val luts = contents.manifest.luts.associate { l ->
            l.ref to contents.lutTexts[l.ref]?.let { text -> runCatching { lutStore.importText(text, l.name).ref }.getOrNull() }
        }
        val now = System.currentTimeMillis()
        val project = VfxFile.remap(contents.project, emptyMap(), luts)
            .copy(id = Ids.new(), createdAt = now, updatedAt = now)
        val missing = contents.manifest.media.filterNot { readable(it) }
        repository.save(project, thumbnail(project, missing))
        remember(project.id, missing)
        Opened(project.id, project.name, missing)
    }

    /** Media files of [projectId] this phone can't read. */
    suspend fun missingMedia(projectId: String): List<VfxFile.Media> = withContext(Dispatchers.IO) {
        val project = repository.load(projectId) ?: return@withContext emptyList()
        val remembered = remembered(projectId).associateBy { it.uri }
        VfxFile.media(project) { uri -> remembered[uri]?.fileName ?: displayName(Uri.parse(uri)) }
            .filterNot { readable(it, checkLength = false) }
    }

    /** Drops what is remembered about a deleted project. */
    fun forget(projectId: String) {
        missingFile(projectId).delete()
    }

    /** Links the files the user picked to [projectId]'s missing media and saves the project. */
    suspend fun relink(projectId: String, picked: List<Uri>): Relinked = withContext(Dispatchers.IO) {
        val missing = missingMedia(projectId)
        if (missing.isEmpty() || picked.isEmpty()) return@withContext Relinked(0, missing)
        val files = picked.map { uri ->
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            VfxRelink.Picked(uri.toString(), displayName(uri) ?: uri.lastPathSegment.orEmpty(), probe.probe(uri)?.durationUs ?: 0)
        }
        val links = VfxRelink.match(missing, files)
        val project = repository.load(projectId) ?: return@withContext Relinked(0, missing)
        val relinked = VfxFile.remap(project, links).copy(updatedAt = System.currentTimeMillis())
        val still = missing.filter { it.uri !in links }
        repository.save(relinked, thumbnail(relinked, still))
        remember(projectId, still)
        Relinked(links.size, still)
    }

    /** True if this phone can read [m] (and, when asked, it is as long as the file it stands for). */
    private suspend fun readable(m: VfxFile.Media, checkLength: Boolean = true): Boolean {
        val uri = Uri.parse(m.uri)
        val opens = runCatching {
            if (uri.scheme == "file") File(uri.path.orEmpty()).canRead()
            else context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
        if (!opens || !checkLength || m.durationUs <= 0) return opens
        // Media ids repeat between phones: the same reference may be a different video here.
        val length = probe.probe(uri)?.durationUs ?: return false
        return kotlin.math.abs(length - m.durationUs) <= LENGTH_TOLERANCE_US
    }

    private fun thumbnail(project: Project, missing: List<VfxFile.Media>): String? {
        val gone = missing.map { it.uri }.toSet()
        return VfxFile.clips(project).filterIsInstance<MediaClip>().map { it.uri }.firstOrNull { it !in gone }
    }

    // endregion

    // region Names --------------------------------------------------------------------------------------

    private fun displayName(uri: Uri): String? = when (uri.scheme) {
        "file" -> uri.lastPathSegment
        else -> runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }?.takeIf { it.isNotBlank() }

    private val mediaList = ListSerializer(VfxFile.Media.serializer())

    private fun missingFile(projectId: String) = File(missingDir, "$projectId.json")

    private fun remember(projectId: String, missing: List<VfxFile.Media>) {
        val f = missingFile(projectId)
        if (missing.isEmpty()) f.delete() else f.writeText(ProjectJson.json.encodeToString(mediaList, missing))
    }

    private fun remembered(projectId: String): List<VfxFile.Media> = runCatching {
        missingFile(projectId).takeIf { it.exists() }?.readText()?.let { ProjectJson.json.decodeFromString(mediaList, it) }
    }.getOrNull().orEmpty()

    // endregion

    companion object {
        /** Folder under the app's cache that the file provider shares. */
        const val SHARE_DIR = "shared"
        private const val LENGTH_TOLERANCE_US = 100_000L
    }
}
