package com.myvideolibrary.app.data.health

import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.repository.LibraryCounter
import com.myvideolibrary.app.data.repository.LibraryQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Whether a row's local file is actually there. */
enum class FilePresence { PRESENT, MISSING, UNKNOWN, LINK_ONLY }

/**
 * Default presence probe: link-only rows have no file by design; content://
 * and remote URIs cannot be stat'ed as plain files, so they are UNKNOWN
 * (never reported missing); a blank or absent plain path is MISSING.
 */
fun defaultFilePresence(video: VideoEntity): FilePresence = when {
    video.isLinkOnly -> FilePresence.LINK_ONLY
    video.localPath.isBlank() -> FilePresence.MISSING
    video.localPath.startsWith("content://") ||
        video.localPath.startsWith("http://") ||
        video.localPath.startsWith("https://") -> FilePresence.UNKNOWN
    File(video.localPath).isFile -> FilePresence.PRESENT
    else -> FilePresence.MISSING
}

/**
 * Gathers a [LibraryHealthReport] from the real library: counts via
 * [LibraryCounter] (same WHERE as the lists), missing files by probing each
 * row's local path, duplicates by content_hash, backup age and vessel sizes
 * from caller-supplied providers (the backup/storage modules own those
 * locations; this class invents no paths).
 *
 * Read-only: it never writes, deletes or opens a backup file.
 */
class LibraryHealthCollector(
    private val videoDao: VideoDao,
    private val counter: LibraryCounter,
    private val probe: (VideoEntity) -> FilePresence = ::defaultFilePresence,
    private val vesselsProvider: () -> List<VesselSize> = { emptyList() },
    private val lastBackupProvider: suspend () -> Long? = { null }
) {

    /**
     * @param base the current library view (filters + hidden-category
     *   exclusion); its breakdown must reconcile with its own total.
     * @param visibleCategories visible category names for the breakdown
     *   (hidden ones already removed by the caller).
     * @param folderIds existing folder ids for the breakdown.
     */
    suspend fun collect(
        base: LibraryQuery,
        visibleCategories: List<String> = emptyList(),
        folderIds: List<Long> = emptyList(),
        nowMillis: Long = System.currentTimeMillis()
    ): LibraryHealthReport = withContext(Dispatchers.IO) {
        val breakdown = counter.breakdown(base, visibleCategories, folderIds)
        val totalVideos = counter.count(LibraryQuery())
        val all = videoDao.getAllOnce()

        val missing = mutableListOf<MissingFile>()
        var unknown = 0
        for (video in all) {
            when (probe(video)) {
                FilePresence.MISSING ->
                    missing += MissingFile(video.id, video.title, video.localPath)
                FilePresence.UNKNOWN -> unknown++
                FilePresence.PRESENT, FilePresence.LINK_ONLY -> Unit
            }
        }

        val duplicateGroups = videoDao.findDuplicateGroups()
        val duplicates = DuplicateSummary(
            groups = duplicateGroups.size,
            videosInvolved = duplicateGroups.sumOf { it.copies },
            extraCopies = duplicateGroups.sumOf { (it.copies - 1).coerceAtLeast(0) }
        )

        LibraryHealth.evaluate(
            LibraryHealthInput(
                totalVideos = totalVideos,
                filteredVideos = breakdown.total,
                // A bucket sum only reconciles with the base total when that
                // dimension is unselected in the base; otherwise pass null
                // (check skipped) instead of reporting a false mismatch.
                categoryBucketsSum = breakdown.categoryBucketsSum
                    .takeIf { base.categories.isEmpty() && !base.uncategorizedOnly },
                sourceBucketsSum = breakdown.sourceBucketsSum
                    .takeIf {
                        base.sourceFilters.isEmpty() ||
                            com.myvideolibrary.app.data.model.SourceFilter.ALL in base.sourceFilters
                    },
                folderBucketsSum = breakdown.folderBucketsSum
                    .takeIf { base.folderId == null && !base.noFolderOnly },
                breakdownTotal = breakdown.total,
                missingFiles = missing,
                unknownPresenceCount = unknown,
                duplicates = duplicates,
                lastBackupAtMillis = lastBackupProvider(),
                nowMillis = nowMillis,
                vessels = vesselsProvider()
            )
        )
    }
}
