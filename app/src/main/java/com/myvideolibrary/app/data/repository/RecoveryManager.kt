package com.myvideolibrary.app.data.repository

import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.util.StorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repairs broken local paths for existing library rows. It never copies or creates
 * media files, and never inserts/deletes video rows. A path is changed only when an
 * existing file has the same filename and exact byte size and the match is unique.
 */
@Singleton
class RecoveryManager @Inject constructor(
    private val videoDao: VideoDao,
    private val storageManager: StorageManager
) {
    data class Result(
        val filesScanned: Int,
        val repaired: Int,
        val ambiguous: Int,
        val missing: Int,
        val alreadyAvailable: Int
    )

    suspend fun repairBrokenLinks(): Result = withContext(Dispatchers.IO) {
        val records = videoDao.getAllOnce()
        val files = storageManager.existingMediaDirs()
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile }
                .filter { it.length() > 0 && isSupportedMedia(it.name) }
                .toList()
            }
            .mapNotNull { file ->
                runCatching {
                    val canonical = file.canonicalFile
                    RecoveryPathMatcher.Candidate(
                        path = canonical.path,
                        fileName = canonical.name,
                        sizeBytes = canonical.length()
                    )
                }.getOrNull()
            }

        val existingPaths = records.mapNotNull { record ->
            localFile(record.localPath)?.takeIf { it.isFile && it.length() > 0 }
                ?.let { runCatching { it.canonicalPath }.getOrNull() }
        }.toSet()

        val repairable = records.filter { record ->
            !record.isLinkOnly && !record.localPath.startsWith("content://", ignoreCase = true) &&
                localFile(record.localPath)?.let { !it.isFile || it.length() <= 0 } == true
        }
        val matchRecords = repairable.mapNotNull { record ->
            val fileName = localFile(record.localPath)?.name?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            if (record.fileSize <= 0L) return@mapNotNull null
            RecoveryPathMatcher.Record(
                id = record.id,
                fileName = fileName,
                sizeBytes = record.fileSize
            )
        }
        val match = RecoveryPathMatcher.match(
            records = matchRecords,
            candidates = files,
            occupiedPaths = existingPaths
        )
        val byId: Map<Long, VideoEntity> = repairable.associateBy { it.id }
        var repaired = 0
        for ((id, path) in match.matches) {
            val record = byId[id] ?: continue
            // Preserve every other field: titles, categories, source, play state,
            // privacy flags, tags, playlists and all user metadata remain untouched.
            videoDao.update(record.copy(localPath = path))
            repaired++
        }

        val attemptedIds = repairable.map { it.id }.toSet()
        val namedIds = matchRecords.map { it.id }.toSet()
        val ambiguousIds = match.ambiguousIds.intersect(attemptedIds)
        val missing = (attemptedIds - namedIds) + (namedIds - match.ambiguousIds - match.matches.keys)
        Result(
            filesScanned = files.size,
            repaired = repaired,
            ambiguous = ambiguousIds.size,
            missing = missing.size,
            alreadyAvailable = records.count { record ->
                !record.isLinkOnly && localFile(record.localPath)?.let { it.isFile && it.length() > 0 } == true
            }
        )
    }

    private fun localFile(path: String): File? {
        if (path.isBlank() || path.startsWith("content://", ignoreCase = true) ||
            path.startsWith("http://", ignoreCase = true) ||
            path.startsWith("https://", ignoreCase = true)
        ) return null
        return File(if (path.startsWith("file://", ignoreCase = true)) path.substring(7) else path)
    }

    private fun isSupportedMedia(name: String): Boolean =
        when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv",
            "m4a", "mp3", "aac", "opus", "ogg", "oga", "wav", "flac",
            "jpg", "jpeg", "png", "webp", "gif", "bmp" -> true
            else -> false
        }
}
