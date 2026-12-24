package com.myvideolibrary.app.data.repository

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.model.MediaType
import com.myvideolibrary.app.data.model.VideoSource
import com.myvideolibrary.app.util.StorageManager
import com.myvideolibrary.app.util.ThumbnailGenerator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Rebuilds the library from the media files still on disk, and cleans up broken
 * entries.
 *
 * Files are re-added from two places: the user's chosen **save folder** (a SAF
 * tree — where finished downloads are copied under readable names) and the app's
 * private video/download folders. If the database is ever reset while the files
 * survive, this brings the clips back. It imports any file that isn't a leftover
 * interrupted download (a ".parts" marker); metadata/thumbnails are best-effort,
 * because MediaMetadataRetriever fails on perfectly playable files on some OEMs
 * (e.g. Huawei) and rejecting those would drop real videos. Same-size files are
 * imported once, so the internal + external copies of one clip don't duplicate.
 */
@Singleton
class RecoveryManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val videoDao: VideoDao,
    private val settingsRepository: SettingsRepository,
    private val storageManager: StorageManager,
    private val thumbnailGenerator: ThumbnailGenerator
) {

    data class Result(
        /** New rows added for media files the library didn't know. */
        val recovered: Int,
        /** Existing clips whose broken path was re-attached to their file (all info kept). */
        val relinked: Int,
        /** Clips whose file is still missing — KEPT, never deleted. */
        val stillMissing: Int,
        val alreadyPresent: Int,
        val filesScanned: Int,
        /** Total video rows in the database after this run — tells display-bug from loss. */
        val libraryCount: Int
    )

    private data class Found(
        val path: String, val name: String, val size: Long, val type: MediaType, val lastModified: Long
    )

    /**
     * Safe library repair, in this order:
     * 1. RE-LINK: a clip whose file is missing gets its path re-attached to a file with
     *    the same name and exact size (unique match only) — title, category, tags,
     *    playlists, playback state etc. all kept.
     * 2. IMPORT: media files that belong to no clip are added as new rows.
     * Nothing is ever deleted: a clip whose file can't be found stays in the library
     * (previously such rows were purged, losing their categories and info forever).
     *
     * @param folderUri optional SAF tree the user just picked (e.g. their vedio_sp
     * folder). Falls back to the saved save-location. Both are scanned along with
     * the app's private folders.
     */
    suspend fun recoverFromStorage(folderUri: String? = null): Result = withContext(Dispatchers.IO) {
        val all = videoDao.getAllOnce()

        // ---- Collect every media file we can see ----
        val found = ArrayList<Found>()
        val externalTrees = listOfNotNull(folderUri, settingsRepository.getSettings().storagePath)
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        for (treeUri in externalTrees) {
            runCatching {
                DocumentFile.fromTreeUri(context, Uri.parse(treeUri))?.listFiles()?.forEach { doc ->
                    val name = doc.name ?: return@forEach
                    val type = mediaType(name) ?: return@forEach
                    if (doc.isFile && doc.length() > 0) {
                        found += Found(doc.uri.toString(), name, doc.length(), type, doc.lastModified())
                    }
                }
            }
        }
        storageManager.existingMediaDirs()
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile } }
            .filter { it.length() > 0 && mediaType(it.name) != null && !isIncomplete(it) }
            .forEach { f -> found += Found(f.absolutePath, f.name, f.length(), mediaType(f.name)!!, f.lastModified()) }

        // ---- 1) Re-link clips whose local file is missing ----
        fun missing(v: VideoEntity): Boolean {
            if (v.isLinkOnly || !v.localPath.startsWith("/")) return false
            val f = File(v.localPath)
            return !f.exists() || f.length() == 0L
        }
        val broken = all.filter(::missing)
        val usedPaths = all.filterNot(::missing).map { it.localPath }.toSet()
        val match = RecoveryPathMatcher.match(
            records = broken.filter { it.fileSize > 0 }.map {
                RecoveryPathMatcher.Record(it.id, File(it.localPath).name, it.fileSize)
            },
            candidates = found.map { RecoveryPathMatcher.Candidate(it.path, it.name, it.size) },
            occupiedPaths = usedPaths.filter { it.startsWith("/") }.toSet()
        )
        var relinked = 0
        val byId = broken.associateBy { it.id }
        for ((id, path) in match.matches) {
            val v = byId[id] ?: continue
            if (runCatching { videoDao.update(v.copy(localPath = path)) }.isSuccess) relinked++
        }

        // ---- 2) Import files that belong to no clip ----
        val known = HashSet<String>(usedPaths).apply { addAll(match.matches.values) }
        val knownSizes = HashSet<Long>()
        var recovered = 0
        var already = 0
        for (f in found) {
            if (f.path in known) { already++; knownSizes.add(f.size); continue }
            if (f.size in knownSizes) continue // same clip from the other copy — skip
            val meta = if (f.type != MediaType.IMAGE) {
                runCatching { thumbnailGenerator.readMetadata(f.path) }.getOrNull()
            } else null
            val thumb = when (f.type) {
                MediaType.VIDEO -> runCatching { thumbnailGenerator.generateThumbnail(f.path) }.getOrNull()
                MediaType.IMAGE -> f.path
                else -> null
            }
            val entity = VideoEntity(
                title = f.name.substringBeforeLast('.').ifBlank { f.name },
                localPath = f.path,
                source = VideoSource.LOCAL_IMPORT.id,
                mediaType = f.type.id,
                thumbnailPath = thumb,
                fileSize = f.size,
                duration = meta?.durationMs ?: 0L,
                width = meta?.width ?: 0,
                height = meta?.height ?: 0,
                quality = meta?.qualityLabel,
                createdDate = f.lastModified.takeIf { it > 0 } ?: System.currentTimeMillis(),
                contentHash = "${f.size}_${meta?.durationMs ?: 0L}"
            )
            if (runCatching { videoDao.insert(entity) }.isSuccess) {
                recovered++
                knownSizes.add(f.size)
                known.add(f.path)
            }
        }

        Result(
            recovered = recovered,
            relinked = relinked,
            stillMissing = broken.size - relinked,
            alreadyPresent = already,
            filesScanned = found.size,
            libraryCount = all.size + recovered
        )
    }

    /**
     * Re-adds voice-isolated clips whose file was saved but whose library row
     * never landed (process killed in between): the worker leaves a
     * ".voiceonly" marker with the title beside the file until the row is
     * verified. Runs on every library open; normally finds nothing.
     */
    suspend fun recoverVoiceOnlyMarkers(): Int = withContext(Dispatchers.IO) {
        var added = 0
        val knownPaths = videoDao.getAllOnce().map { it.localPath }.toHashSet()
        for (dir in storageManager.existingMediaDirs()) {
            val markers = dir.listFiles { f -> f.name.endsWith(MARKER_SUFFIX) } ?: continue
            for (marker in markers) {
                val media = File(marker.absolutePath.removeSuffix(MARKER_SUFFIX))
                if (!media.isFile || media.length() == 0L) { marker.delete(); continue }
                if (media.absolutePath in knownPaths) { marker.delete(); continue }
                val type = mediaType(media.name) ?: continue
                val title = runCatching { marker.readText().trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() } ?: "صوت فقط"
                val meta = runCatching { thumbnailGenerator.readMetadata(media.absolutePath) }.getOrNull()
                val now = System.currentTimeMillis()
                val entity = VideoEntity(
                    title = title,
                    localPath = media.absolutePath,
                    source = VideoSource.LOCAL_IMPORT.id,
                    mediaType = type.id,
                    thumbnailPath = if (type == MediaType.VIDEO)
                        runCatching { thumbnailGenerator.generateThumbnail(media.absolutePath) }.getOrNull() else null,
                    fileSize = media.length(),
                    duration = meta?.durationMs ?: 0L,
                    width = meta?.width ?: 0,
                    height = meta?.height ?: 0,
                    quality = meta?.qualityLabel,
                    createdDate = now,
                    lastPlayedDate = now,
                    sortIndex = now,
                    tags = com.myvideolibrary.app.util.VoiceOnlyMarker.TAG,
                    contentHash = "${media.length()}_${meta?.durationMs ?: 0L}"
                )
                if (runCatching { videoDao.insert(entity) }.isSuccess) {
                    added++; knownPaths.add(media.absolutePath); marker.delete()
                }
            }
        }
        added
    }

    /** True when a full-size file is really an interrupted parallel download. */
    private fun isIncomplete(file: File): Boolean =
        File(file.absolutePath + PARTS_SUFFIX).exists()

    private fun mediaType(name: String): MediaType? =
        when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv" -> MediaType.VIDEO
            "m4a", "mp3", "aac", "opus", "ogg", "oga", "wav", "flac" -> MediaType.AUDIO
            "jpg", "jpeg", "png", "webp", "gif", "bmp" -> MediaType.IMAGE
            else -> null
        }

    private companion object {
        const val PARTS_SUFFIX = ".parts"
        const val MARKER_SUFFIX = ".voiceonly"
    }
}
