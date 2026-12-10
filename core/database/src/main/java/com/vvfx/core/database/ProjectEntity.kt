package com.vvfx.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * One row per project. The timeline document is stored as JSON in [document]: it is a deeply
 * nested, always-loaded-together value, so normalizing it into tables would only add joins.
 * The other columns are denormalized for the home screen list.
 */
@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    val canvas: String,
    @ColumnInfo(name = "duration_us") val durationUs: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "thumbnail_uri") val thumbnailUri: String?,
    val document: String,
)

/** Projection without the (potentially large) document column. */
data class ProjectRow(
    val id: String,
    val name: String,
    val canvas: String,
    @ColumnInfo(name = "duration_us") val durationUs: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "thumbnail_uri") val thumbnailUri: String?,
)
