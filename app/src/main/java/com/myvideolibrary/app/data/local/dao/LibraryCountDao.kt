package com.myvideolibrary.app.data.local.dao

import androidx.room.Dao
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.myvideolibrary.app.data.local.entity.VideoEntity
import kotlinx.coroutines.flow.Flow

/**
 * Executes the count/size/id queries built by
 * [com.myvideolibrary.app.data.repository.LibraryQuery], which share the
 * paged list's WHERE clause and arguments literally.
 *
 * Register in AppDatabase (`abstract fun libraryCountDao(): LibraryCountDao`)
 * and provide it in DI next to VideoDao. No schema change: this DAO adds no
 * table, so no database version bump or migration is needed.
 */
@Dao
interface LibraryCountDao {

    /** Live count for a `LibraryQuery.toCountQuery()`; re-emits on any videos change. */
    @RawQuery(observedEntities = [VideoEntity::class])
    fun observeCount(query: SupportSQLiteQuery): Flow<Int>

    /** One-shot count for a `LibraryQuery.toCountQuery()`. */
    @RawQuery(observedEntities = [VideoEntity::class])
    suspend fun countOnce(query: SupportSQLiteQuery): Int

    /** Live filtered size for a `LibraryQuery.toFilteredSizeQuery()`. */
    @RawQuery(observedEntities = [VideoEntity::class])
    fun observeFilteredSize(query: SupportSQLiteQuery): Flow<Long>

    /** One-shot filtered size for a `LibraryQuery.toFilteredSizeQuery()`. */
    @RawQuery(observedEntities = [VideoEntity::class])
    suspend fun filteredSizeOnce(query: SupportSQLiteQuery): Long

    /** Ids in list order for a `LibraryQuery.toIdsQuery()` (live test / health). */
    @RawQuery(observedEntities = [VideoEntity::class])
    suspend fun idsOnce(query: SupportSQLiteQuery): List<Long>
}
