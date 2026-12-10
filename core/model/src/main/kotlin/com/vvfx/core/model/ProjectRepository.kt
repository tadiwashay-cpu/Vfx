package com.vvfx.core.model

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

/** Persistence boundary for projects; implemented by `:core:database`. */
interface ProjectRepository {
    fun observeProjects(): Flow<List<ProjectSummary>>
    suspend fun load(id: String): Project?
    suspend fun save(project: Project, thumbnailUri: String? = null)
    suspend fun rename(id: String, name: String)
    suspend fun delete(id: String)
}

/** JSON codec for project documents. Unknown keys are ignored so older apps can open newer files. */
object ProjectJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        classDiscriminator = "kind"
    }

    fun encode(project: Project): String = json.encodeToString(Project.serializer(), project)

    fun decode(text: String): Project = json.decodeFromString(Project.serializer(), text)
}
