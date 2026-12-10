package com.vvfx.core.database

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(entities = [ProjectEntity::class], version = 1, exportSchema = true)
abstract class VvfxDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao
}
