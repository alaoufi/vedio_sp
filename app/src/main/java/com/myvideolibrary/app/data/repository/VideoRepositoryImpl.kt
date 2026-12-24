package com.myvideolibrary.app.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VideoRepositoryImpl @Inject constructor(
    private val videoDao: VideoDao
) : VideoRepository {

    override fun pagedVideos(query: LibraryQuery): Flow<PagingData<VideoEntity>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                prefetchDistance = PAGE_SIZE,
                enablePlaceholders = false,
                initialLoadSize = PAGE_SIZE * 2
            ),
            pagingSourceFactory = { videoDao.pagingSource(query.toSupportQuery()) }
        ).flow

    override fun observeVideo(id: Long): Flow<VideoEntity?> = videoDao.observeById(id)

    override suspend fun getVideo(id: Long): VideoEntity? = videoDao.getById(id)

    override suspend fun getAllVideos(): List<VideoEntity> = videoDao.getAllOnce()

    override suspend fun addVideo(video: VideoEntity): Long = videoDao.insert(video)

    override suspend fun addVideos(videos: List<VideoEntity>): List<Long> =
        videoDao.insertAll(videos)

    override suspend fun updateVideo(video: VideoEntity) = videoDao.update(video)

    override suspend fun deleteVideos(ids: List<Long>, alsoDeleteFiles: Boolean) {
        if (alsoDeleteFiles) {
            ids.forEach { id ->
                videoDao.getById(id)?.let { video ->
                    runCatching {
                        // Only delete files we own inside app storage; never touch
                        // arbitrary MediaStore content the user imported by reference.
                        if (!video.localPath.startsWith("content://")) {
                            File(video.localPath).takeIf { it.exists() }?.delete()
                        }
                        video.thumbnailPath?.let { File(it).takeIf(File::exists)?.delete() }
                    }
                }
            }
        }
        videoDao.deleteByIds(ids)
    }

    override suspend fun setFavorite(id: Long, favorite: Boolean) =
        videoDao.setFavorite(id, favorite)

    override suspend fun setLocked(id: Long, locked: Boolean) =
        videoDao.setLocked(id, locked)

    override suspend fun setPrivate(id: Long, isPrivate: Boolean) =
        videoDao.setPrivate(id, isPrivate)

    override suspend fun rename(id: Long, title: String) = videoDao.rename(id, title)

    override suspend fun updateInfo(id: Long, title: String, description: String?) =
        videoDao.updateInfo(id, title, description)

    override suspend fun setCategory(ids: List<Long>, category: String?) =
        videoDao.setCategory(ids, category?.trim()?.takeIf { it.isNotEmpty() })

    override suspend fun renameCategory(oldName: String, newName: String) {
        val clean = newName.trim()
        if (clean.isNotEmpty() && clean != oldName) videoDao.renameCategory(oldName, clean)
    }

    override suspend fun deleteCategory(name: String) = videoDao.clearCategory(name)

    override fun observeCategories(): Flow<List<String>> = videoDao.observeCategories()

    override suspend fun setTags(id: Long, rawTags: String?) =
        videoDao.setTags(id, TagFormat.normalise(rawTags))

    override fun observeTags(): Flow<List<String>> =
        videoDao.observeTagStrings().map { rows ->
            rows.flatMap { TagFormat.split(it) }
                .distinctBy { it.lowercase() }
                .sortedBy { it.lowercase() }
        }

    override suspend fun moveToFolder(ids: List<Long>, folderId: Long?) =
        videoDao.moveToFolder(ids, folderId)

    override suspend fun recordPlayback(id: Long, position: Long, countAsPlay: Boolean) {
        videoDao.updatePlayback(
            id = id,
            position = position,
            playedAt = System.currentTimeMillis(),
            incrementPlays = if (countAsPlay) 1 else 0
        )
    }

    override fun observeCount(): Flow<Int> = videoDao.observeCount()

    override fun observeTotalSize(): Flow<Long> = videoDao.observeTotalSize()

    override fun observeTotalDuration(): Flow<Long> = videoDao.observeTotalDuration()

    override fun observeTotalPlays(): Flow<Int> = videoDao.observeTotalPlays()

    override fun observeCategoryCounts(): Flow<List<com.myvideolibrary.app.data.local.dao.CategoryCount>> =
        videoDao.observeCategoryCounts()

    override fun observeSourceCounts(): Flow<List<com.myvideolibrary.app.data.local.dao.SourceCount>> =
        videoDao.observeSourceCounts()

    override fun observeMostPlayed(limit: Int): Flow<List<VideoEntity>> =
        videoDao.observeMostPlayed(limit)

    override fun observeFavorites(): Flow<List<VideoEntity>> = videoDao.observeFavorites()

    override fun observeRecentlyPlayed(limit: Int): Flow<List<VideoEntity>> =
        videoDao.observeRecentlyPlayed(limit)

    override fun observeRecentlyAdded(limit: Int): Flow<List<VideoEntity>> =
        videoDao.observeRecentlyAdded(limit)

    override fun observeNotWatched(limit: Int): Flow<List<VideoEntity>> =
        videoDao.observeNotWatched(limit)

    override suspend fun clipsForReorder(limit: Int): List<VideoEntity> =
        videoDao.getForReorder(limit)

    override suspend fun saveCustomOrder(orderedTopFirst: List<VideoEntity>) {
        // Anchor above any created_date-seeded value so the arranged clips keep their
        // exact order at the top; spacing lets later single moves slot between them.
        val base = System.currentTimeMillis()
        val updated = orderedTopFirst.mapIndexed { i, v ->
            v.copy(sortIndex = base + (orderedTopFirst.size - i).toLong())
        }
        videoDao.updateAll(updated)
    }

    override suspend fun findDuplicates(): List<List<VideoEntity>> =
        videoDao.findDuplicateGroups().mapNotNull { group ->
            videoDao.getByContentHash(group.contentHash).takeIf { it.size > 1 }
        }

    override suspend fun existsByPath(path: String): Boolean =
        videoDao.getByLocalPath(path) != null

    companion object {
        private const val PAGE_SIZE = 30
    }
}
