package com.vvfx.home

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.ProjectSummary
import com.vvfx.core.model.VfxFile
import com.vvfx.feature.editor.ProjectFiles
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/** Project list for the home screen. `null` while the first query is still loading. */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: ProjectRepository,
    private val files: ProjectFiles,
) : ViewModel() {

    /** One-shot things the home screen shows for project files. */
    sealed interface FileEvent {
        class Message(val text: String) : FileEvent
        class Share(val file: File, val projectName: String) : FileEvent

        /**
         * A project needs media this phone doesn't have. [linked] is how many files the last pick
         * found; null before the first pick.
         */
        class NeedsMedia(val projectId: String, val name: String, val missing: List<VfxFile.Media>, val linked: Int?) : FileEvent
    }

    val projects: StateFlow<List<ProjectSummary>?> = repository.observeProjects()
        .map<List<ProjectSummary>, List<ProjectSummary>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val openEvents = Channel<String>(Channel.BUFFERED)
    private val fileEvents = Channel<FileEvent>(Channel.BUFFERED)

    /** Emits the id of a project to open in the editor (one-shot). */
    val open = openEvents.receiveAsFlow()

    val fileUpdates = fileEvents.receiveAsFlow()

    fun create(name: String, canvas: Canvas, fps: Int) {
        viewModelScope.launch {
            val project = Project.create(name.trim().ifBlank { defaultName() }, canvas, System.currentTimeMillis(), fps)
            repository.save(project)
            openEvents.send(project.id)
        }
    }

    fun rename(id: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch { repository.rename(id, trimmed) }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            repository.delete(id)
            files.forget(id)
        }
    }

    fun defaultName(): String = "Project ${(projects.value?.size ?: 0) + 1}"

    // region .vfx files -------------------------------------------------------------------------------

    fun fileName(project: ProjectSummary): String = files.fileName(project.name)

    fun share(project: ProjectSummary) {
        viewModelScope.launch {
            runCatching { files.saveForSharing(project.id) }
                .onSuccess { fileEvents.send(FileEvent.Share(it, project.name)) }
                .onFailure { fileEvents.send(FileEvent.Message("Couldn't make the project file: ${it.message}")) }
        }
    }

    fun saveTo(projectId: String, target: Uri) {
        viewModelScope.launch {
            runCatching { files.save(projectId, target) }
                .onSuccess { fileEvents.send(FileEvent.Message("Saved \"$it\" as a .vfx file")) }
                .onFailure { fileEvents.send(FileEvent.Message("Couldn't save the project file: ${it.message}")) }
        }
    }

    /** Adds the project in a .vfx, then opens it, or first asks for the media this phone doesn't have. */
    fun openFile(source: Uri) {
        viewModelScope.launch {
            runCatching { files.open(source) }
                .onSuccess { opened ->
                    if (opened.missing.isEmpty()) openEvents.send(opened.projectId)
                    else fileEvents.send(FileEvent.NeedsMedia(opened.projectId, opened.name, opened.missing, null))
                }
                .onFailure { e ->
                    val text = (e as? VfxFile.FormatException)?.message ?: "Couldn't open the file: ${e.message}"
                    fileEvents.send(FileEvent.Message(text))
                }
        }
    }

    /** From the project menu: asks for any media the project can't find. */
    fun checkMedia(project: ProjectSummary) {
        viewModelScope.launch {
            val missing = files.missingMedia(project.id)
            if (missing.isEmpty()) fileEvents.send(FileEvent.Message("All media in \"${project.name}\" is linked"))
            else fileEvents.send(FileEvent.NeedsMedia(project.id, project.name, missing, null))
        }
    }

    /** Matches the picked files to a project's missing media; opens it once nothing is missing. */
    fun relink(projectId: String, name: String, picked: List<Uri>) {
        if (picked.isEmpty()) return
        viewModelScope.launch {
            val result = runCatching { files.relink(projectId, picked) }.getOrElse {
                fileEvents.send(FileEvent.Message("Couldn't link the files: ${it.message}"))
                return@launch
            }
            if (result.missing.isEmpty()) {
                fileEvents.send(FileEvent.Message(if (result.linked == 1) "Linked 1 file" else "Linked ${result.linked} files"))
                openEvents.send(projectId)
            } else {
                fileEvents.send(FileEvent.NeedsMedia(projectId, name, result.missing, result.linked))
            }
        }
    }

    // endregion
}
