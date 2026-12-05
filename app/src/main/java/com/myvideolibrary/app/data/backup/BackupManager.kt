package com.myvideolibrary.app.data.backup

import android.net.Uri
import android.os.StatFs
import androidx.room.withTransaction
import com.google.gson.Gson
import com.myvideolibrary.app.data.local.AppDatabase
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.DownloadEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.audio.AudioBoostSettings
import com.myvideolibrary.app.audio.BoostLevel
import com.myvideolibrary.app.data.model.ManualOrder
import com.myvideolibrary.app.util.CategoryOrder
import com.myvideolibrary.app.util.StorageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.spec.KeySpec
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/** Serializable snapshot of the library's logical data. */
data class BackupMediaRef(
    val entryName: String,
    val size: Long,
    val sha256: String,
    val originalName: String,
    val kind: String
)

data class BackupData(
    val version: Int = 4,
    val archiveId: String? = null,
    val exportedAt: Long,
    val videos: List<VideoEntity>,
    val folders: List<FolderEntity>,
    val settings: SettingsEntity?,
    /** Added in payload v2; absent in v1 backups and treated as empty on import. */
    val downloads: List<DownloadEntity> = emptyList(),
    val playlists: List<PlaylistEntity> = emptyList(),
    val playlistVideos: List<PlaylistVideoEntity> = emptyList(),
    val savedSearches: List<SavedSearchEntity> = emptyList(),
    /** User-facing preferences stored outside Room; nullable for legacy backups. */
    val audioBoostLevel: String? = null,
    /** Hide-box normalized rectangles keyed by the source video id. */
    val hideBoxes: Map<String, String> = emptyMap(),
    /** Archive entry references, keyed as video:<id> or thumbnail:<id>. */
    val mediaFiles: Map<String, BackupMediaRef> = emptyMap()
)

data class BackupExportSummary(
    val videoCount: Int,
    val archivedVideoCount: Int,
    val missingVideoCount: Int,
    val mediaBytes: Long
)

data class BackupPreview(
    val videoCount: Int,
    val folderCount: Int,
    val categoryNames: List<String>,
    val categorizedVideoCount: Int,
    val playableMediaCount: Int,
    val linkOnlyCount: Int,
    val archivedVideoCount: Int = 0,
    val archivedMediaBytes: Long = 0,
    val isFullArchive: Boolean = false
) {
    val missingMediaCount: Int
        get() = (videoCount - playableMediaCount - linkOnlyCount).coerceAtLeast(0)
}

data class BackupRestoreResult(
    val added: Int,
    val merged: Int,
    val categoryNames: List<String>,
    val categorizedVideos: Int,
    val playableMedia: Int,
    val missingMedia: Int,
    val linkOnlyMedia: Int
)

class BackupPasswordRequiredException : IllegalArgumentException("This older backup is encrypted")

/**
 * Password-free streaming archive backup and compatibility restore.
 *
 * New backups contain library metadata and readable media bytes in an unencrypted ZIP.
 * Device-bound Keystore secrets and app/category password hashes are deliberately
 * excluded. Old metadata-only and encrypted files remain readable.
 */
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val database: AppDatabase,
    private val storageManager: StorageManager,
    private val gson: Gson
) {

    /** Streams a password-free ZIP archive to the chosen destination. */
    suspend fun writeBackup(output: OutputStream): BackupExportSummary = withContext(Dispatchers.IO) {
        val videos = database.videoDao().getAllOnce()
        val sourceByHash = linkedMapOf<String, String>()
        val refs = linkedMapOf<String, BackupMediaRef>()
        var missingVideos = 0

        fun addMedia(key: String, path: String?, kind: String, countMissing: Boolean = false) {
            if (path.isNullOrBlank()) {
                if (countMissing) missingVideos++
                return
            }
            val inspected = runCatching { inspectSource(path) }.getOrNull()
            if (inspected == null) {
                if (countMissing) missingVideos++
                return
            }
            val (size, hash) = inspected
            val entry = "media/$hash"
            refs[key] = BackupMediaRef(
                entryName = entry,
                size = size,
                sha256 = hash,
                originalName = mediaFileName(path).ifBlank { "$kind-$hash" },
                kind = kind
            )
            sourceByHash.putIfAbsent(hash, path)
        }

        videos.forEach { video ->
            if (!video.isLinkOnly) addMedia("video:${video.id}", video.localPath, "video", true)
            addMedia("thumbnail:${video.id}", video.thumbnailPath, "thumbnail")
        }

        val currentSettings = database.settingsDao().get()
        val safeSettings = currentSettings?.copy(
            storagePath = null,
            appLockEnabled = false,
            pinHash = null,
            biometricEnabled = false,
            hidePreviewInRecents = true,
            preventScreenshots = true,
            categoryPasswords = null,
            manageCategoriesPassword = null,
            privateVaultPassword = null
        )
        val data = BackupData(
            archiveId = UUID.randomUUID().toString(),
            exportedAt = System.currentTimeMillis(),
            videos = videos,
            folders = database.folderDao().getAllOnce(),
            settings = safeSettings,
            downloads = database.downloadDao().getAllOnce(),
            playlists = database.playlistDao().getAllOnce(),
            playlistVideos = database.playlistDao().getAllVideoRefsOnce(),
            savedSearches = database.savedSearchDao().getAllOnce(),
            audioBoostLevel = AudioBoostSettings.level(context).id,
            hideBoxes = readHideBoxes(),
            mediaFiles = refs
        )

        ZipOutputStream(BufferedOutputStream(output)).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(gson.toJson(data).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            sourceByHash.forEach { (expectedHash, sourcePath) ->
                val ref = refs.values.first { it.sha256 == expectedHash }
                zip.putNextEntry(ZipEntry(ref.entryName))
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                openMediaSource(sourcePath).use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        zip.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        copied += count
                    }
                }
                check(copied == ref.size && digest.digest().toHex() == expectedHash) {
                    "Media changed while the backup was being created: ${ref.originalName}"
                }
                zip.closeEntry()
            }
        }
        BackupExportSummary(
            videoCount = videos.size,
            archivedVideoCount = refs.keys.count { it.startsWith("video:") },
            missingVideoCount = missingVideos,
            mediaBytes = refs.values.filter { it.kind == "video" }.distinctBy { it.sha256 }.sumOf { it.size }
        )
    }

    /** Exports a full archive to app storage (used only by the optional share flow). */
    suspend fun export(): File = withContext(Dispatchers.IO) {
        val outFile = File(storageManager.backupsDir, "mvl_backup_${System.currentTimeMillis()}.mvlbak")
        outFile.outputStream().use { writeBackup(it) }
        outFile
    }

    /** Reads a backup without changing the database, for a safe pre-restore preview. */
    suspend fun inspect(uri: Uri, password: String? = null): BackupPreview = withContext(Dispatchers.IO) {
        val data = readBackup(uri, password)
        preview(data, buildMediaIndex())
    }

    /** Restores all Room metadata atomically; current security/playback state wins on conflicts. */
    suspend fun restore(
        uri: Uri,
        password: String? = null,
        metadataOnly: Boolean = false
    ): BackupRestoreResult = withContext(Dispatchers.IO) {
        val data = readBackup(uri, password)
        val mediaIndex = buildMediaIndex()
        val preview = preview(data, mediaIndex)
        val existingVideosBeforeRestore = database.videoDao().getAllOnce()
        val originPrefs = context.getSharedPreferences(RESTORE_ORIGINS_PREFS, android.content.Context.MODE_PRIVATE)
        val priorOriginIds = if (data.archiveId.isNullOrBlank()) emptyMap() else
            data.videos.mapNotNull { video ->
                originPrefs.getLong(originKey(data.archiveId, video.id), -1L)
                    .takeIf { id -> id >= 0 && existingVideosBeforeRestore.any { it.id == id } }
                    ?.let { video.id to it }
            }.toMap()
        val neededKeys = linkedSetOf<String>()
        data.videos.forEach { incoming ->
            val mediaRef = data.mediaFiles["video:${incoming.id}"]
            val priorId = priorOriginIds[incoming.id]
            val candidateIndex = priorId?.let { id -> existingVideosBeforeRestore.indexOfFirst { it.id == id } }
                ?.takeIf { it >= 0 }
                ?: findMatchingVideoIndex(
                    existingVideosBeforeRestore, incoming,
                    resolveLocalFile(incoming.localPath, incoming.fileSize, mediaIndex)?.absolutePath,
                    mediaRef
                )
            val existingPlayable = candidateIndex >= 0 && isMediaPathUsable(
                existingVideosBeforeRestore[candidateIndex].localPath,
                existingVideosBeforeRestore[candidateIndex].fileSize,
                mediaIndex
            )
            val incomingPlayable = canOpenContentUri(incoming.localPath) ||
                resolveLocalFile(incoming.localPath, incoming.fileSize, mediaIndex) != null
            if (mediaRef != null && !existingPlayable && !incomingPlayable) {
                neededKeys += "video:${incoming.id}"
            }
            val thumbRef = data.mediaFiles["thumbnail:${incoming.id}"]
            val existingThumb = candidateIndex >= 0 && isMediaPathUsable(
                existingVideosBeforeRestore[candidateIndex].thumbnailPath.orEmpty(), 0L, mediaIndex
            )
            val incomingThumb = !incoming.thumbnailPath.isNullOrBlank() &&
                isMediaPathUsable(incoming.thumbnailPath, 0L, mediaIndex)
            if (thumbRef != null && !existingThumb && !incomingThumb) {
                neededKeys += "thumbnail:${incoming.id}"
            }
        }
        val (restoredMediaPaths, createdMediaFiles) = stageArchiveMedia(uri, data, neededKeys)
        var added = 0
        var merged = 0
        val restoredHideBoxes = mutableMapOf<Long, String>()
        val videoIdMap = HashMap<Long, Long>()

        try {
        database.withTransaction {
            val folderIdMap = HashMap<Long, Long>()
            val knownFolders = database.folderDao().getAllOnce().toMutableList()
            data.folders.forEach { folder ->
                val existing = knownFolders.firstOrNull { it.name.equals(folder.name, ignoreCase = true) }
                val id = existing?.id ?: run {
                    database.folderDao().insert(folder.copy(id = 0)).also {
                        knownFolders += folder.copy(id = it)
                    }
                }
                if (id != null) folderIdMap[folder.id] = id
            }

            val knownVideos = database.videoDao().getAllOnce().toMutableList()
            val claimedVideoIds = HashSet<Long>()
            data.videos.forEach { incoming ->
                val restoredFolderId = incoming.folderId?.let { folderIdMap[it] }
                val mediaPath = restoredMediaPaths["video:${incoming.id}"]
                val restoredThumbnail = restoredMediaPaths["thumbnail:${incoming.id}"]
                val resolvedFile = if (incoming.isLinkOnly) null else {
                    mediaPath?.let(::File) ?: resolveLocalFile(incoming.localPath, incoming.fileSize, mediaIndex)
                }
                val resolvedPath = resolvedFile?.absolutePath
                val priorIndex = priorOriginIds[incoming.id]?.let { id -> knownVideos.indexOfFirst { it.id == id } }
                    ?.takeIf { it >= 0 }
                val candidateIndex = priorIndex ?: findMatchingVideoIndex(
                    knownVideos, incoming, resolvedPath, data.mediaFiles["video:${incoming.id}"]
                )
                val alreadyClaimed = candidateIndex >= 0 &&
                    knownVideos[candidateIndex].id in claimedVideoIds
                val existingIndex = if (candidateIndex >= 0 && !alreadyClaimed) candidateIndex else -1

                if (alreadyClaimed) {
                    videoIdMap[incoming.id] = knownVideos[candidateIndex].id
                } else if (existingIndex >= 0) {
                    val existing = knownVideos[existingIndex]
                    val currentPathIsUsable = existing.isLinkOnly ||
                        isMediaPathUsable(existing.localPath, existing.fileSize, mediaIndex)
                    val pathToKeep = if (currentPathIsUsable) existing.localPath
                        else resolvedPath ?: existing.localPath
                    val thumbnailToKeep = restoredThumbnail
                        ?: incoming.thumbnailPath?.takeIf { isMediaPathUsable(it, 0L, mediaIndex) }
                        ?: existing.thumbnailPath
                    val incomingToMerge = incoming.copy(thumbnailPath = thumbnailToKeep)
                    val updated = VideoBackupMerge.merge(
                        existing = existing,
                        incoming = incomingToMerge,
                        resolvedPath = pathToKeep,
                        restoredFolderId = restoredFolderId
                    )
                    database.videoDao().update(updated)
                    knownVideos[existingIndex] = updated
                    videoIdMap[incoming.id] = existing.id
                    claimedVideoIds += existing.id
                    merged++
                } else if (BackupRestorePolicy.shouldInsertUnmatched(
                        metadataOnly,
                        incoming.isLinkOnly || resolvedPath != null || canOpenContentUri(incoming.localPath)
                    ) && !hasPotentialDuplicate(knownVideos, incoming, resolvedPath)) {
                    val imported = incoming.copy(
                        id = 0,
                        localPath = resolvedPath ?: incoming.localPath,
                        thumbnailPath = restoredThumbnail ?: incoming.thumbnailPath,
                        folderId = restoredFolderId
                    )
                    val newId = database.videoDao().insert(imported)
                    knownVideos += imported.copy(id = newId)
                    videoIdMap[incoming.id] = newId
                    claimedVideoIds += newId
                    added++
                }
            }

            data.hideBoxes.forEach { (sourceId, rect) ->
                val oldId = sourceId.toLongOrNull() ?: return@forEach
                val targetId = videoIdMap[oldId] ?: return@forEach
                if (isValidHideBox(rect)) restoredHideBoxes[targetId] = rect
            }

            val playlistIdMap = HashMap<Long, Long>()
            val knownPlaylists = database.playlistDao().getAllOnce().toMutableList()
            data.playlists.forEach { incoming ->
                val existing = knownPlaylists.firstOrNull { it.name.equals(incoming.name, ignoreCase = true) }
                val id = existing?.id ?: database.playlistDao().insert(incoming.copy(id = 0)).also {
                    knownPlaylists += incoming.copy(id = it)
                }
                playlistIdMap[incoming.id] = id
            }
            data.playlistVideos.forEach { ref ->
                val targetPlaylist = playlistIdMap[ref.playlistId] ?: return@forEach
                val targetVideo = videoIdMap[ref.videoId] ?: return@forEach
                database.playlistDao().insertPlaylistVideo(
                    ref.copy(id = 0, playlistId = targetPlaylist, videoId = targetVideo)
                )
            }

            if (!metadataOnly) {
                val knownSearchNames = database.savedSearchDao().getAllOnce()
                    .map { it.name.lowercase() }.toMutableSet()
                data.savedSearches.forEach { search ->
                    if (knownSearchNames.add(search.name.lowercase())) {
                        database.savedSearchDao().insert(search.copy(id = 0))
                    }
                }

                // Download rows are metadata only; active work is imported paused because
                // partial download bytes are not part of an .mvlbak archive.
                val knownDownloads = database.downloadDao().getAllOnce()
                data.downloads.forEach { download ->
                    val duplicate = knownDownloads.any {
                        it.sourceUrl == download.sourceUrl && it.downloadDate == download.downloadDate
                    }
                    if (!duplicate) {
                        val active = download.status in setOf("waiting", "downloading", "processing", "paused")
                        database.downloadDao().insert(
                            if (active) download.copy(
                                id = 0,
                                status = "paused",
                                progress = 0,
                                downloadedBytes = 0,
                                downloadSpeed = 0,
                                errorMessage = "Restored metadata only; partial download data is not in the backup"
                            ) else download.copy(id = 0)
                        )
                    }
                }
            }

            data.settings?.let { incoming ->
                val current = database.settingsDao().get()
                val restoredOrder = ManualOrder.remap(incoming.manualOrder, videoIdMap)
                    .takeIf(String::isNotBlank)
                val mergedSettings = if (current == null) incoming.copy(
                    storagePath = null,
                    appLockEnabled = false,
                    pinHash = null,
                    biometricEnabled = false,
                    categoryPasswords = null,
                    manageCategoriesPassword = null,
                    privateVaultPassword = null,
                    manualOrder = restoredOrder
                ) else if (metadataOnly) current.copy(
                    sortOrder = incoming.sortOrder,
                    manualOrder = restoredOrder ?: current.manualOrder,
                    categoryOrder = incoming.categoryOrder?.takeIf { it.isNotBlank() }
                        ?: current.categoryOrder,
                    hiddenCategories = incoming.hiddenCategories ?: current.hiddenCategories
                ) else incoming.copy(
                    id = current.id,
                    // Keep device-local security credentials and protection policy.
                    appLockEnabled = current.appLockEnabled,
                    pinHash = current.pinHash,
                    biometricEnabled = current.biometricEnabled,
                    hidePreviewInRecents = current.hidePreviewInRecents,
                    preventScreenshots = current.preventScreenshots,
                    // SAF grants are device-local; keep the currently authorized folder.
                    storagePath = current.storagePath,
                    categoryPasswords = current.categoryPasswords,
                    manageCategoriesPassword = current.manageCategoriesPassword,
                    privateVaultPassword = current.privateVaultPassword,
                    categoryOrder = incoming.categoryOrder?.takeIf { it.isNotBlank() }
                        ?: current.categoryOrder,
                    hiddenCategories = incoming.hiddenCategories ?: current.hiddenCategories,
                    manualOrder = restoredOrder ?: current.manualOrder
                )
                database.settingsDao().insert(mergedSettings)
                database.settingsDao().update(mergedSettings)
            }
        }
        } catch (error: Throwable) {
            createdMediaFiles.forEach { runCatching { it.delete() } }
            throw error
        }

        if (!data.archiveId.isNullOrBlank() && videoIdMap.isNotEmpty()) {
            val edit = originPrefs.edit()
            videoIdMap.forEach { (sourceId, targetId) ->
                edit.putLong(originKey(data.archiveId, sourceId), targetId)
            }
            edit.apply()
        }

        if (restoredHideBoxes.isNotEmpty()) {
            val prefs = context.getSharedPreferences("hidebox", android.content.Context.MODE_PRIVATE)
            val edit = prefs.edit()
            restoredHideBoxes.forEach { (videoId, rect) ->
                val key = "v$videoId"
                if (!prefs.contains(key)) edit.putString(key, rect)
            }
            edit.apply()
        }
        if (!metadataOnly) data.audioBoostLevel?.let { levelId ->
            BoostLevel.entries.firstOrNull { it.id == levelId }?.let {
                AudioBoostSettings.setLevel(context, it)
            }
        }
        if (!metadataOnly) data.settings?.theme?.let { theme ->
            context.getSharedPreferences("mvl_theme", android.content.Context.MODE_PRIVATE)
                .edit().putString("app_theme", theme).apply()
        }

        BackupRestoreResult(
            added = added,
            merged = merged,
            categoryNames = preview.categoryNames,
            categorizedVideos = preview.categorizedVideoCount,
            playableMedia = preview.playableMediaCount,
            missingMedia = preview.missingMediaCount,
            linkOnlyMedia = preview.linkOnlyCount
        )
    }

    private suspend fun readBackup(uri: Uri, password: String?): BackupData {
        val raw = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Cannot read backup file")
        val fileBytes: ByteArray
        var archiveJson: ByteArray? = null
        BufferedInputStream(raw).use { buffered ->
            buffered.mark(8)
            val first = buffered.read()
            val second = buffered.read()
            buffered.reset()
            if (first == 'P'.code && second == 'K'.code) {
                ZipInputStream(buffered).use { zip ->
                    val entry = zip.nextEntry
                        ?: throw IllegalArgumentException("Empty backup archive")
                    require(entry.name == MANIFEST_ENTRY) { "Backup manifest is missing or misplaced" }
                    archiveJson = zip.readBytes()
                    zip.closeEntry()
                }
                fileBytes = ByteArray(0)
            } else {
                fileBytes = buffered.readBytes()
            }
        }
        if (archiveJson != null) {
            val parsed = BackupPayloadParser.parse(String(archiveJson!!, Charsets.UTF_8), gson)
            validateMediaManifest(parsed)
            return parsed
        }
        val plain = BackupFileFormat.plainPayload(fileBytes) ?: when {
            BackupFileFormat.isLegacyEncrypted(fileBytes) -> {
                if (password.isNullOrBlank()) throw BackupPasswordRequiredException()
                decrypt(fileBytes, password)
            }
            fileBytes.firstOrNull { !it.toInt().toChar().isWhitespace() } == '{'.code.toByte() -> fileBytes
            else -> throw IllegalArgumentException("Unsupported backup format")
        }
        val json = plain
        return BackupPayloadParser.parse(String(json, Charsets.UTF_8), gson)
    }

    private fun preview(data: BackupData, mediaIndex: MediaIndex): BackupPreview {
        val videoCategories = data.videos.mapNotNull { it.category?.trim()?.takeIf(String::isNotEmpty) }
        val labels = (CategoryOrder.parse(data.settings?.categoryOrder) + videoCategories)
            .distinctBy { it.lowercase() }
        val playable = data.videos.count { video ->
            !video.isLinkOnly && (
                data.mediaFiles.containsKey("video:${video.id}") ||
                    canOpenContentUri(video.localPath) ||
                    resolveLocalFile(video.localPath, video.fileSize, mediaIndex) != null
                )
        }
        val linkOnly = data.videos.count { it.isLinkOnly && !it.sourceUrl.isNullOrBlank() }
        val archivedRefs = data.mediaFiles.filterKeys { it.startsWith("video:") }.values
        return BackupPreview(
            videoCount = data.videos.size,
            folderCount = data.folders.size,
            categoryNames = labels,
            categorizedVideoCount = videoCategories.size,
            playableMediaCount = playable,
            linkOnlyCount = linkOnly,
            archivedVideoCount = data.mediaFiles.keys.count { it.startsWith("video:") },
            archivedMediaBytes = archivedRefs.distinctBy { it.sha256 }.sumOf { it.size },
            isFullArchive = !data.archiveId.isNullOrBlank()
        )
    }

    private fun validateMediaManifest(data: BackupData) {
        val ids = data.videos.map { it.id }.toSet()
        data.mediaFiles.forEach { (key, ref) ->
            require(key.startsWith("video:") || key.startsWith("thumbnail:")) {
                "Unsupported media reference"
            }
            val owner = key.substringAfter(':').toLongOrNull()
            require(owner != null && owner in ids) { "Media reference has no matching clip" }
            require(ref.entryName.matches(Regex("media/[a-f0-9]{64}")) &&
                ref.sha256.matches(Regex("[a-f0-9]{64}")) &&
                ref.entryName == "media/${ref.sha256}" && ref.size > 0L) {
                "Invalid media manifest entry"
            }
            require(ref.kind == if (key.startsWith("video:")) "video" else "thumbnail") {
                "Media kind does not match its reference"
            }
            require(ref.originalName.isNotBlank() && ref.originalName.none { it == '/' || it == '\\' }) {
                "Invalid media filename"
            }
        }
    }

    /** Opens app-readable local paths and content URIs; remote links are never fetched. */
    private fun openMediaSource(path: String): InputStream {
        if (path.startsWith("content://")) {
            return context.contentResolver.openInputStream(Uri.parse(path))
                ?: throw IllegalArgumentException("Media permission unavailable: ${mediaFileName(path)}")
        }
        require(!path.startsWith("http://") && !path.startsWith("https://")) {
            "Remote links do not contain local media bytes"
        }
        val rawPath = if (path.startsWith("file://")) Uri.parse(path).path
            ?: throw IllegalArgumentException("Invalid file URI") else path
        val file = File(rawPath)
        require(file.isFile && file.canRead()) { "Media file is unavailable: ${file.name}" }
        return file.inputStream()
    }

    private fun inspectSource(path: String): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        openMediaSource(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                size += count
            }
        }
        require(size > 0L) { "Empty media file" }
        return size to digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    /**
     * Extracts only media that cannot already be reused. Files are written to random
     * app-owned names after size/hash verification; archive paths are never used as
     * filesystem paths. Any failure rolls back all files created by this stage.
     */
    private fun stageArchiveMedia(
        uri: Uri,
        data: BackupData,
        neededKeys: Set<String>
    ): Pair<Map<String, String>, List<File>> {
        if (neededKeys.isEmpty()) return emptyMap<String, String>() to emptyList()
        require(!data.archiveId.isNullOrBlank()) { "This backup does not contain a media archive" }
        val neededRefs = data.mediaFiles.filterKeys { it in neededKeys }
        require(neededRefs.keys.containsAll(neededKeys)) { "Backup is missing referenced media" }
        val refsByEntry = neededRefs.entries.groupBy { it.value.entryName }
        val resolvedEntries = mutableMapOf<String, String>()
        val pending = mutableListOf<Pair<String, BackupMediaRef>>()
        refsByEntry.forEach { (entryName, entries) ->
            val ref = entries.first().value
            val existing = findFileWithHash(ref)
            if (existing != null) {
                resolvedEntries[entryName] = existing.absolutePath
            } else {
                pending += entryName to ref
            }
        }

        val bytesNeeded = pending.sumOf { it.second.size }
        val available = StatFs(storageManager.videosDir.absolutePath).availableBytes
        require(bytesNeeded <= available) {
            "Not enough free storage to restore media (${bytesNeeded} bytes needed)"
        }

        val created = mutableListOf<File>()
        try {
            val wanted = pending.associateBy { it.first }
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Cannot read selected backup")
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && resolvedEntries.size < refsByEntry.size) {
                    val target = wanted[entry.name]
                    if (target != null) {
                        require(!entry.isDirectory) { "Invalid media entry" }
                        val (entryName, ref) = target
                        val temp = File(context.cacheDir, "restore_${UUID.randomUUID()}.tmp")
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        try {
                            temp.outputStream().buffered().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val count = zip.read(buffer)
                                    if (count < 0) break
                                    copied += count
                                    require(copied <= ref.size) { "Backup media exceeds its declared size" }
                                    digest.update(buffer, 0, count)
                                    output.write(buffer, 0, count)
                                }
                            }
                            require(copied == ref.size && digest.digest().toHex() == ref.sha256) {
                                "Backup media failed integrity verification: ${ref.originalName}"
                            }
                            val directory = if (ref.kind == "thumbnail")
                                storageManager.thumbnailsDir else storageManager.videosDir
                            val ext = ref.originalName.substringAfterLast('.', "bin")
                                .takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "bin"
                            val destination = File(directory, "restored_${UUID.randomUUID()}.$ext")
                            check(temp.renameTo(destination) || temp.copyTo(destination, overwrite = false).let {
                                temp.delete(); true
                            }) { "Could not place restored media" }
                            created += destination
                            resolvedEntries[entryName] = destination.absolutePath
                        } finally {
                            if (temp.exists()) temp.delete()
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            require(resolvedEntries.size == refsByEntry.size) { "Backup is missing one or more media entries" }
            val paths = neededRefs.mapValues { (_, ref) ->
                resolvedEntries[ref.entryName] ?: error("Unresolved media reference")
            }
            return paths to created
        } catch (error: Throwable) {
            created.forEach { runCatching { it.delete() } }
            throw error
        }
    }

    private fun findFileWithHash(ref: BackupMediaRef): File? {
        val dirs = (storageManager.existingMediaDirs() + storageManager.thumbnailsDir)
            .distinctBy { it.absolutePath }
        return dirs.asSequence().filter { it.isDirectory }
            .flatMap { it.walkTopDown().filter(File::isFile) }
            .filter { it.length() == ref.size }
            .firstOrNull { file -> runCatching { hashFile(file) == ref.sha256 }.getOrDefault(false) }
    }

    private fun hashFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun readHideBoxes(): Map<String, String> =
        context.getSharedPreferences("hidebox", android.content.Context.MODE_PRIVATE)
            .all.entries.mapNotNull { (key, value) ->
                val match = Regex("^v([0-9]+)$").matchEntire(key)
                val rect = value as? String
                if (match != null && rect != null && isValidHideBox(rect)) {
                    match.groupValues[1] to rect
                } else null
            }.toMap()

    private fun originKey(archiveId: String, videoId: Long): String = "origin:$archiveId:$videoId"

    private fun isValidHideBox(value: String): Boolean {
        val parts = value.split(',').mapNotNull(String::toFloatOrNull)
        return parts.size == 4 && parts.all { it.isFinite() && it in 0f..1f }
    }

    private fun findMatchingVideoIndex(
        known: List<VideoEntity>,
        incoming: VideoEntity,
        resolvedPath: String?,
        mediaRef: BackupMediaRef? = null
    ): Int {
        val exactPathMatches = known.indices.filter { index ->
            val currentPath = known[index].localPath
            (incoming.localPath.isNotBlank() && samePath(currentPath, incoming.localPath)) ||
                (resolvedPath != null && samePath(currentPath, resolvedPath))
        }
        if (exactPathMatches.size == 1) return exactPathMatches.single()
        if (exactPathMatches.size > 1) return -1

        val expectedName = mediaRef?.originalName ?: mediaFileName(resolvedPath ?: incoming.localPath)
        if (expectedName.isNotBlank() && incoming.fileSize > 0L) {
            val nameAndSizeMatches = known.indices.filter { index ->
                mediaFileName(known[index].localPath).equals(expectedName, ignoreCase = true) &&
                    known[index].fileSize == incoming.fileSize
            }
            if (nameAndSizeMatches.size == 1) return nameAndSizeMatches.single()
            if (nameAndSizeMatches.size > 1) {
                val titleMatches = nameAndSizeMatches.filter {
                    known[it].title.equals(incoming.title, ignoreCase = true)
                }
                if (titleMatches.size == 1) return titleMatches.single()
                return -1
            }
        }

        if (mediaRef != null) {
            val contentMatches = known.indices.filter { index ->
                val candidate = known[index]
                val candidateSize = candidate.fileSize.takeIf { it > 0 } ?: 0L
                candidateSize == mediaRef.size &&
                    candidate.title.equals(incoming.title, ignoreCase = true) &&
                    runCatching { hashPath(candidate.localPath) == mediaRef.sha256 }.getOrDefault(false)
            }
            if (contentMatches.isNotEmpty()) return contentMatches.first()
        }

        // contentHash is a lightweight size+duration fingerprint, not a cryptographic
        // hash. Require title and both measurements too, and refuse ambiguous matches.
        if (!incoming.contentHash.isNullOrBlank() && incoming.fileSize > 0 && incoming.duration > 0) {
            val fingerprintMatches = known.indices.filter { index ->
                val candidate = known[index]
                candidate.contentHash == incoming.contentHash &&
                    candidate.fileSize == incoming.fileSize &&
                    candidate.duration == incoming.duration &&
                    candidate.title.equals(incoming.title, ignoreCase = true)
            }
            if (fingerprintMatches.size == 1) return fingerprintMatches.single()
        }
        return -1
    }

    private fun hasPotentialDuplicate(known: List<VideoEntity>, incoming: VideoEntity, resolvedPath: String?): Boolean {
        if (known.any { samePath(it.localPath, incoming.localPath) }) return true
        if (resolvedPath != null && known.any { samePath(it.localPath, resolvedPath) }) return true
        val name = mediaFileName(resolvedPath ?: incoming.localPath)
        if (name.isNotBlank() && incoming.fileSize > 0) {
            if (known.any { mediaFileName(it.localPath).equals(name, ignoreCase = true) && it.fileSize == incoming.fileSize }) {
                return true
            }
        }
        return !incoming.contentHash.isNullOrBlank() && known.any {
            it.contentHash == incoming.contentHash && it.fileSize == incoming.fileSize &&
                it.duration == incoming.duration && it.title.equals(incoming.title, ignoreCase = true)
        }
    }

    private fun isMediaPathUsable(path: String, size: Long, index: MediaIndex): Boolean =
        canOpenContentUri(path) || resolveLocalFile(path, size, index) != null

    private fun hashPath(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openMediaSource(path).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().toHex()
    }

    private fun mediaFileName(path: String): String {
        if (path.isBlank()) return ""
        val uriName = runCatching { Uri.parse(path).lastPathSegment }.getOrNull()
        return (uriName ?: File(path).name).substringAfterLast('/').trim()
    }

    private fun canOpenContentUri(path: String): Boolean {
        if (!path.startsWith("content://")) return false
        return runCatching {
            context.contentResolver.openFileDescriptor(Uri.parse(path), "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    private data class MediaIndex(val byCanonicalPath: Map<String, File>, val byName: Map<String, List<File>>)

    private fun buildMediaIndex(): MediaIndex {
        val files = listOf(storageManager.videosDir, storageManager.downloadsDir)
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.length() > 0 } }
            .filter { it.extension.lowercase() in MEDIA_EXTENSIONS }
        return MediaIndex(
            byCanonicalPath = files.associateBy { canonicalPath(it) },
            byName = files.groupBy { it.name }
        )
    }

    private fun resolveLocalFile(path: String, expectedSize: Long, index: MediaIndex): File? {
        if (path.isBlank() || path.startsWith("content://") || path.startsWith("http")) return null
        val rawPath = if (path.startsWith("file://")) Uri.parse(path).path ?: return null else path
        val direct = File(rawPath)
        if (direct.isFile && direct.length() > 0) return direct
        if (expectedSize <= 0) return null
        val candidates = index.byName[direct.name].orEmpty()
        val sizeMatches = candidates.filter { it.length() == expectedSize }
        return sizeMatches.singleOrNull()
    }

    private fun samePath(first: String, second: String): Boolean {
        if (first.startsWith("content://") || second.startsWith("content://") ||
            first.startsWith("http://") || first.startsWith("https://") ||
            second.startsWith("http://") || second.startsWith("https://")) return first == second
        return canonicalPathString(first) == canonicalPathString(second)
    }

    private fun canonicalPathString(path: String): String {
        val raw = if (path.startsWith("file://")) Uri.parse(path).path ?: path else path
        return runCatching { File(raw).canonicalPath }.getOrDefault(raw)
    }

    private fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    // ---- Crypto ----

    private fun decrypt(data: ByteArray, password: String): ByteArray {
        require(data.size > ENCRYPTED_MAGIC.size + SALT_LEN + IV_LEN) { "Corrupt backup" }
        require(data.copyOfRange(0, ENCRYPTED_MAGIC.size).contentEquals(ENCRYPTED_MAGIC)) { "Not a valid backup" }

        var offset = ENCRYPTED_MAGIC.size
        val salt = data.copyOfRange(offset, offset + SALT_LEN); offset += SALT_LEN
        val iv = data.copyOfRange(offset, offset + IV_LEN); offset += IV_LEN
        val cipherText = data.copyOfRange(offset, data.size)

        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(cipherText)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec: KeySpec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERS, KEY_BITS)
        val key = factory.generateSecret(spec).encoded
        return SecretKeySpec(key, "AES")
    }

    companion object {
        private const val MANIFEST_ENTRY = "metadata.json"
        private const val RESTORE_ORIGINS_PREFS = "backup_restore_origins"
        private val ENCRYPTED_MAGIC = "MVLBAK01".toByteArray(Charsets.US_ASCII)
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SALT_LEN = 16
        private const val IV_LEN = 12
        private const val TAG_BITS = 128
        private const val KEY_BITS = 256
        private const val PBKDF2_ITERS = 120_000
        private val MEDIA_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv",
            "m4a", "mp3", "aac", "opus", "ogg", "oga", "wav", "flac",
            "jpg", "jpeg", "png", "webp", "gif", "bmp"
        )
    }
}

/** Stable compatibility layer for v1 metadata-only backups and future optional fields. */
internal object BackupPayloadParser {
    fun parse(json: String, gson: Gson): BackupData {
        val root = com.google.gson.JsonParser.parseString(json)
            .takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IllegalArgumentException("Invalid backup payload")
        require(root.has("videos") && root.get("videos").isJsonArray) {
            "Backup is missing its video records"
        }
        if (!root.has("version")) root.addProperty("version", 1)
        if (!root.has("exportedAt")) root.addProperty("exportedAt", 0L)
        if (!root.has("folders") || root.get("folders").isJsonNull) {
            root.add("folders", com.google.gson.JsonArray())
        }
        if (!root.has("settings")) root.add("settings", com.google.gson.JsonNull.INSTANCE)
        listOf("downloads", "playlists", "playlistVideos", "savedSearches").forEach { key ->
            if (!root.has(key) || root.get(key).isJsonNull) root.add(key, com.google.gson.JsonArray())
        }
        if (!root.has("audioBoostLevel")) root.add("audioBoostLevel", com.google.gson.JsonNull.INSTANCE)
        if (!root.has("hideBoxes") || root.get("hideBoxes").isJsonNull) {
            root.add("hideBoxes", com.google.gson.JsonObject())
        }
        if (!root.has("mediaFiles") || root.get("mediaFiles").isJsonNull) {
            root.add("mediaFiles", com.google.gson.JsonObject())
        }
        val parsed = gson.fromJson(root, BackupData::class.java)
            ?: throw IllegalArgumentException("Empty backup")
        require(parsed.version in 1..4) { "Unsupported backup version: ${parsed.version}" }
        return parsed
    }
}

/** Centralized invariant for the no-new-video recovery mode. */
internal object BackupRestorePolicy {
    fun shouldInsertUnmatched(metadataOnly: Boolean, hasPlayableSource: Boolean = true): Boolean =
        !metadataOnly && hasPlayableSource
}
