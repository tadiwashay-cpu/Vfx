package com.vvfx.core.database

import android.content.Context
import androidx.room.Room
import com.vvfx.core.model.ProjectRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): VvfxDatabase =
        Room.databaseBuilder(context, VvfxDatabase::class.java, "vvfx.db").build()

    @Provides
    fun provideProjectDao(db: VvfxDatabase): ProjectDao = db.projectDao()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds
    @Singleton
    abstract fun bindProjectRepository(impl: RoomProjectRepository): ProjectRepository
}
