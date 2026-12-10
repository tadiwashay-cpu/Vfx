package com.vvfx.core.database

import com.vvfx.core.model.Canvas
import com.vvfx.core.model.Project
import com.vvfx.core.model.ProjectJson
import com.vvfx.core.model.ProjectRepository
import com.vvfx.core.model.ProjectSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RoomProjectRepository @Inject constructor(
    private val dao: ProjectDao,
) : ProjectRepository {

    override fun observeProjects(): Flow<List<ProjectSummary>> = dao.observeRows().map { rows ->
        rows.map { r ->
            ProjectSummary(
                id = r.id,
                name = r.name,
                canvas = runCatching { Canvas.valueOf(r.canvas) }.getOrDefault(Canvas.PORTRAIT_9_16),
                durationUs = r.durationUs,
                updatedAt = r.updatedAt,
                thumbnailUri = r.thumbnailUri,
            )
        }
    }

    override suspend fun load(id: String): Project? = withContext(Dispatchers.IO) {
        dao.get(id)?.let { ProjectJson.decode(it.document) }
    }

    override suspend fun save(project: Project, thumbnailUri: String?) = withContext(Dispatchers.IO) {
        val existing = dao.get(project.id)
        dao.upsert(
            ProjectEntity(
                id = project.id,
                name = project.name,
                canvas = project.canvas.name,
                durationUs = project.durationUs,
                createdAt = existing?.createdAt ?: project.createdAt,
                updatedAt = project.updatedAt,
                thumbnailUri = thumbnailUri ?: existing?.thumbnailUri,
                document = ProjectJson.encode(project),
            ),
        )
    }

    override suspend fun rename(id: String, name: String) = withContext(Dispatchers.IO) {
        val entity = dao.get(id) ?: return@withContext
        val now = System.currentTimeMillis()
        val project = ProjectJson.decode(entity.document).copy(name = name, updatedAt = now)
        dao.upsert(entity.copy(name = name, updatedAt = now, document = ProjectJson.encode(project)))
    }

    override suspend fun delete(id: String) = withContext(Dispatchers.IO) { dao.delete(id) }
}
