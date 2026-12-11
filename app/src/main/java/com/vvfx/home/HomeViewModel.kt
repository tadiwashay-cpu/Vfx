package com.vvfx.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.ProjectSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Project list for the home screen. `null` while the first query is still loading. */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: ProjectRepository,
) : ViewModel() {

    val projects: StateFlow<List<ProjectSummary>?> = repository.observeProjects()
        .map<List<ProjectSummary>, List<ProjectSummary>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val openEvents = Channel<String>(Channel.BUFFERED)

    /** Emits the id of a project to open in the editor (one-shot). */
    val open = openEvents.receiveAsFlow()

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
        viewModelScope.launch { repository.delete(id) }
    }

    fun defaultName(): String = "Project ${(projects.value?.size ?: 0) + 1}"
}
