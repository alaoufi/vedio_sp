package com.myvideolibrary.app.data.backup

import android.net.Uri
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.myvideolibrary.app.data.local.AppDatabase
import com.myvideolibrary.app.data.local.entity.DownloadEntity
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.util.StorageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Payload of the original app's backups. Version 1 held videos, folders and
 * settings only; the installed original writes version 2 with playlists,
 * memberships, saved searches and (in a full ZIP archive) [mediaFiles]
 * pointing at the media entries inside the archive.
 */
data class BackupData(
    val version: Int = 1,
    val exportedAt: Long,
    val videos: List<VideoEntity>,
    val folders: List<FolderEntity>,
    val settings: SettingsEntity?,
    val playlists: List<PlaylistEntity> = emptyList(),
    val playlistVideos: List<PlaylistVideoEntity> = emptyList(),
    val savedSearches: List<SavedSearchEntity> = emptyList(),
    /** "manual", "auto" or "safety" in original-app backups. */
    val kind: String? = null,
    val appVersion: String? = null,
    /** Media inside a full archive, keyed "video:<id>" / "thumbnail:<id>". */
    val mediaFiles: Map<String, OriginalMediaRef> = emptyMap()
)

/** One media file inside the original app's full ZIP archive. */
data class OriginalMediaRef(
    val entryName: String,
    val size: Long,
    val sha256: String,
    val originalName: String,
    val kind: String
)

/**
 * Parses an original-app backup payload, filling fields a backup may lack
 * (older versions, columns added since) with each entity's own default.
 * Without this Gson leaves such fields null even when Kotlin declares them
 * non-null, which crashed restores of older backups.
 */
internal fun parseOriginalBackupData(gson: Gson, json: String): BackupData {
    val root = JsonParser.parseString(json).asJsonObject
    fun overlay(template: JsonObject, obj: JsonObject): JsonObject {
        val out = template.deepCopy()
        for ((k, v) in obj.entrySet()) {
            val def: JsonElement? = template.get(k)
            if (!v.isJsonNull || def == null || def.isJsonNull) out.add(k, v)
        }
        return out
    }
    fun list(name: String, template: JsonObject): JsonArray {
        val out = JsonArray()
        root.get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
            if (el.isJsonObject) out.add(overlay(template, el.asJsonObject))
        }
        return out
    }
    val fixed = JsonObject()
    fixed.add("version", root.get("version") ?: com.google.gson.JsonPrimitive(1))
    fixed.add("exportedAt", root.get("exportedAt") ?: com.google.gson.JsonPrimitive(0L))
    fixed.add(
        "videos",
        list(
            "videos",
            gson.toJsonTree(
                VideoEntity(title = "", localPath = "", source = "other", createdDate = 0)
            ).asJsonObject
        )
    )
    fixed.add(
        "folders",
        list("folders", gson.toJsonTree(FolderEntity(name = "", createdDate = 0)).asJsonObject)
    )
    fixed.add(
        "playlists",
        list(
            "playlists",
            gson.toJsonTree(PlaylistEntity(name = "", createdDate = 0)).asJsonObject
        )
    )
    fixed.add(
        "playlistVideos",
        list(
            "playlistVideos",
            gson.toJsonTree(PlaylistVideoEntity(playlistId = 0, videoId = 0, position = 0))
                .asJsonObject
        )
    )
    fixed.add(
        "savedSearches",
        list(
            "savedSearches",
            gson.toJsonTree(SavedSearchEntity(name = "", createdDate = 0)).asJsonObject
        )
    )
    root.get("settings")?.takeIf { it.isJsonObject }?.let {
        fixed.add("settings", overlay(gson.toJsonTree(SettingsEntity()).asJsonObject, it.asJsonObject))
    }
    listOf("kind", "appVersion").forEach { k -> root.get(k)?.let { fixed.add(k, it) } }
    root.get("mediaFiles")?.takeIf { it.isJsonObject }?.let { fixed.add("mediaFiles", it) }
    if (!fixed.has("mediaFiles")) fixed.add("mediaFiles", JsonObject())
    return gson.fromJson(fixed, BackupData::class.java)
}

/**
 * Comprehensive backup and restore.
 *
 * Format 2 (see [BackupModels]) is a ZIP archive holding the media and cover
 * files themselves plus every table, identified by an internal tag in its
 * header entry, ZIP comment and `manifest.json` — never by file name. The
 * manifest records the date taken, counts, sizes and a SHA-256 fingerprint
 * per entry.
 *
 * Safety contract:
 *  - [inspect] and [diff] validate and preview without touching current data.
 *  - [restoreFull] re-validates, then takes a dated pre-restore full backup
 *    and aborts if that fails, then applies in one DB transaction. It never
 *    deletes current rows and never duplicates a video already present
 *    (matched by path, content hash or media fingerprint).
 *  - A restore is reversible via [undoRestore] (journalled to disk).
 *  - File exports are written to a temp file and atomically renamed over
 *    the destination, so the single parallel backup is never torn.
 *
 * No password is required for the public tier. With a password the whole
 * archive is AES-256-GCM encrypted and sensitive settings fields are
 * included; without one those fields are omitted and restore keeps the
 * device's current values.
 */
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val database: AppDatabase,
    private val storageManager: StorageManager,
    private val gson: Gson
) {

    private val exportMutex = Mutex()

    @Volatile
    private var restoring = false

    /** True while a restore is applying; parallel backup defers until done. */
    val isRestoring: Boolean get() = restoring

    // ---------------------------------------------------------------- export

    /**
     * Writes a full backup to [dest] atomically (temp file + rename over
     * [dest]). [password] null/empty = plain public tier.
     */
    suspend fun exportFull(
        dest: File,
        password: String? = null,
        kind: String = "manual",
        onProgress: BackupProgressCallback? = null
    ): ExportResult = withContext(Dispatchers.IO) {
        exportMutex.withLock {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".tmp-" + UUID.randomUUID())
            try {
                val manifest = FileOutputStream(tmp).use { out ->
                    writeArchive(out, password, kind, onProgress)
                }
                BackupArchive.fsync(tmp)
                BackupArchive.atomicReplace(tmp, dest)
                ExportResult(dest, manifest)
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }

    /**
     * Streams a full backup to a user-chosen document [uri] (SAF). Not
     * atomic — a failure can leave a partial file at the destination, which
     * the caller should delete; prefer [exportFull] for app-owned files.
     */
    suspend fun exportFullToUri(
        uri: Uri,
        password: String? = null,
        kind: String = "manual",
        onProgress: BackupProgressCallback? = null
    ): BackupManifest = withContext(Dispatchers.IO) {
        exportMutex.withLock {
            val out = runCatching {
                context.contentResolver.openOutputStream(uri, "wt")
            }.getOrNull() ?: context.contentResolver.openOutputStream(uri, "w")
                ?: throw BackupException("Cannot open backup destination")
            out.use { writeArchive(it, password, kind, onProgress) }
        }
    }

    /** Streams a full backup to [out] and closes it. */
    suspend fun exportFullToStream(
        out: OutputStream,
        password: String? = null,
        kind: String = "manual",
        onProgress: BackupProgressCallback? = null
    ): BackupManifest = withContext(Dispatchers.IO) {
        exportMutex.withLock {
            out.use { writeArchive(it, password, kind, onProgress) }
        }
    }

    /** The single parallel backup file, overwritten atomically each time. */
    fun parallelBackupFile(): File =
        File(storageManager.backupsDir, PARALLEL_NAME)

    /** Rewrites the single parallel backup in place, atomically. */
    suspend fun exportParallel(
        password: String? = null,
        onProgress: BackupProgressCallback? = null
    ): ExportResult = exportFull(parallelBackupFile(), password, "parallel", onProgress)

    /** Local backup files (manual, parallel, pre-restore), newest first. */
    fun listLocalBackups(): List<File> =
        storageManager.backupsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".mvlbak") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    /**
     * Compatibility shim for the old Settings flow: full backup into the
     * backups folder. A non-empty [password] encrypts the whole archive;
     * empty means the plain public tier.
     */
    suspend fun export(password: String): File {
        val name = "mvl_full_backup_" + timestamp() + ".mvlbak"
        return exportFull(
            File(storageManager.backupsDir, name),
            password.ifEmpty { null }
        ).file
    }

    /**
     * Deprecated legacy payload: metadata-only encrypted JSON, no media
     * files, no playlists/downloads/searches. Kept only so any old caller
     * still compiles; new code must use [exportFull].
     */
    @Deprecated("Metadata-only legacy format; use exportFull")
    suspend fun exportBytes(password: String): ByteArray = withContext(Dispatchers.IO) {
        val data = BackupData(
            exportedAt = System.currentTimeMillis(),
            videos = database.videoDao().getAllOnce(),
            folders = database.folderDao().getAllOnce(),
            settings = database.settingsDao().get()
        )
        BackupArchive.encryptLegacy(gson.toJson(data).toByteArray(Charsets.UTF_8), password)
    }

    /** Consistent snapshot of every table. */
    private suspend fun snapshot(): BackupDataV2 = database.withTransaction {
        BackupDataV2(
            videos = database.videoDao().getAllOnce(),
            folders = database.folderDao().getAllOnce(),
            playlists = database.playlistDao().getAllOnce(),
            playlistVideos = database.playlistDao().getAllMembershipsOnce(),
            downloads = database.downloadDao().getAllOnce(),
            savedSearches = database.savedSearchDao().getAllOnce(),
            settings = database.settingsDao().get()
        )
    }

    private suspend fun writeArchive(
        rawOut: OutputStream,
        password: String?,
        kind: String,
        onProgress: BackupProgressCallback?
    ): BackupManifest {
        val snap = snapshot()
        val sensitiveIncluded = !password.isNullOrEmpty()
        val settings = if (sensitiveIncluded) {
            snap.settings
        } else {
            snap.settings?.copy(
                pinHash = null,
                categoryPasswords = null,
                manageCategoriesPassword = null,
                privateVaultPassword = null
            )
        }
        val data = snap.copy(settings = settings)
        val backupId = UUID.randomUUID().toString()
        val createdAt = System.currentTimeMillis()

        val target = if (sensitiveIncluded) {
            BackupArchive.encryptingStream(rawOut, requireNotNull(password) { "password required for sensitive backup" })
        } else {
            rawOut
        }
        val entries = mutableListOf<BackupEntryRecord>()
        val warnings = mutableListOf<String>()
        val missingMedia = mutableListOf<Long>()
        val linkOnly = mutableListOf<Long>()
        var totalMedia = 0L
        var totalCover = 0L
        val approxTotal = data.videos.sumOf { it.fileSize.coerceAtLeast(0) }
        var doneBytes = 0L

        ZipOutputStream(BufferedOutputStream(target)).use { zip ->
            // Media is already compressed; storing avoids burning CPU/battery.
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.setComment(BackupArchive.TAG)

            zip.putNextEntry(entry(BackupArchive.HEADER_ENTRY, createdAt))
            zip.write(
                BackupArchive.headerText(backupId, createdAt, kind)
                    .toByteArray(Charsets.UTF_8)
            )
            zip.closeEntry()

            for (video in data.videos) {
                if (video.isLinkOnly) {
                    linkOnly += video.id
                } else {
                    val input = openInput(video.localPath)
                    if (input == null) {
                        missingMedia += video.id
                        warnings += "Media file missing for video ${video.id} (${video.title})"
                    } else {
                        val ext = BackupArchive.extensionOf(video.localPath, "mp4")
                        val path = "media/${video.id}.$ext"
                        zip.putNextEntry(entry(path, createdAt))
                        val (size, hash) = input.use { BackupArchive.copyWithHash(it, zip) }
                        zip.closeEntry()
                        entries += BackupEntryRecord(
                            path, "media", video.id, size, hash, video.localPath
                        )
                        totalMedia += size
                        doneBytes += size
                        onProgress?.invoke(
                            BackupProgress("export", doneBytes, approxTotal, video.title)
                        )
                    }
                }
                val coverPath = video.thumbnailPath
                if (!coverPath.isNullOrBlank()) {
                    val coverInput = openInput(coverPath)
                    if (coverInput == null) {
                        warnings += "Cover missing for video ${video.id} (${video.title})"
                    } else {
                        val ext = BackupArchive.extensionOf(coverPath, "jpg")
                        val path = "covers/${video.id}.$ext"
                        zip.putNextEntry(entry(path, createdAt))
                        val (size, hash) = coverInput.use {
                            BackupArchive.copyWithHash(it, zip)
                        }
                        zip.closeEntry()
                        entries += BackupEntryRecord(
                            path, "cover", video.id, size, hash, coverPath
                        )
                        totalCover += size
                    }
                }
            }

            val dataBytes = gson.toJson(data).toByteArray(Charsets.UTF_8)
            zip.putNextEntry(entry(BackupArchive.DATA_ENTRY, createdAt))
            zip.write(dataBytes)
            zip.closeEntry()
            entries += BackupEntryRecord(
                BackupArchive.DATA_ENTRY, "data", null,
                dataBytes.size.toLong(), BackupArchive.sha256(dataBytes), null
            )

            val manifest = BackupManifest(
                backupId = backupId,
                createdAt = createdAt,
                kind = kind,
                counts = BackupCounts(
                    videos = data.videos.size,
                    folders = data.folders.size,
                    playlists = data.playlists.size,
                    playlistVideos = data.playlistVideos.size,
                    downloads = data.downloads.size,
                    savedSearches = data.savedSearches.size,
                    mediaFiles = entries.count { it.role == "media" },
                    coverFiles = entries.count { it.role == "cover" },
                    linkOnlyVideos = linkOnly.size,
                    missingMediaVideos = missingMedia.size
                ),
                totalMediaBytes = totalMedia,
                totalCoverBytes = totalCover,
                sensitiveIncluded = sensitiveIncluded,
                legacy = false,
                entries = entries,
                missingMediaVideoIds = missingMedia,
                linkOnlyVideoIds = linkOnly,
                warnings = warnings
            )
            zip.putNextEntry(entry(BackupArchive.MANIFEST_ENTRY, createdAt))
            zip.write(gson.toJson(manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.finish()
            return manifest
        }
    }

    private fun entry(path: String, time: Long): ZipEntry =
        ZipEntry(path).apply { this.time = time }

    /** Opens a local path or content URI; null for remote/missing sources. */
    private fun openInput(path: String?): InputStream? {
        if (path.isNullOrBlank()) return null
        return when {
            path.startsWith("content://") || path.startsWith("file://") ->
                runCatching {
                    context.contentResolver.openInputStream(Uri.parse(path))
                }.getOrNull()
            path.startsWith("http://") || path.startsWith("https://") -> null
            else -> File(path).takeIf { it.isFile }?.let {
                runCatching { FileInputStream(it) }.getOrNull()
            }
        }
    }

    // --------------------------------------------------------------- inspect

    /**
     * Validates a backup document (header tag, manifest, every entry's size
     * and fingerprint, table counts) without touching current data.
     * Throws [BackupPasswordRequiredException] for an encrypted backup when
     * [password] is missing/wrong, [BackupException] when corrupt.
     */
    suspend fun inspect(
        uri: Uri,
        password: String? = null,
        onProgress: BackupProgressCallback? = null
    ): BackupInspection = withContext(Dispatchers.IO) {
        val tmp = materialize(uri)
        try {
            prepare(tmp, password, onProgress).use { it.inspection }
        } finally {
            tmp.delete()
        }
    }

    /** [inspect] for a local file (e.g. the parallel or a pre-restore file). */
    suspend fun inspect(
        file: File,
        password: String? = null,
        onProgress: BackupProgressCallback? = null
    ): BackupInspection = withContext(Dispatchers.IO) {
        prepare(file, password, onProgress).use { it.inspection }
    }

    /** A validated backup plus the plain ZIP to extract from, if any. */
    private class Prepared(
        val inspection: BackupInspection,
        val plainZip: File?,
        private val tempFiles: List<File>
    ) : AutoCloseable {
        override fun close() {
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    private fun prepare(
        file: File,
        password: String?,
        onProgress: BackupProgressCallback?
    ): Prepared {
        if (!file.isFile || file.length() == 0L) {
            throw BackupException("Backup file is missing or empty")
        }
        val magic = BackupArchive.sniffMagic(file)
        return when {
            BackupArchive.isLegacyFormat1(magic) ->
                Prepared(inspectLegacy(file, password), null, emptyList())
            BackupArchive.isPlainFormat(magic) ->
                Prepared(
                    inspectOriginalJson(
                        file.readBytes()
                            .copyOfRange(BackupArchive.PLAIN_MAGIC.size, file.length().toInt())
                    ),
                    null,
                    emptyList()
                )
            magic.firstOrNull { !it.toInt().toChar().isWhitespace() } ==
                '{'.code.toByte() ->
                Prepared(inspectOriginalJson(file.readBytes()), null, emptyList())
            BackupArchive.isEncryptedFormat2(magic) -> {
                val plain = File(
                    storageManager.backupsDir,
                    ".inspect-" + UUID.randomUUID() + ".zip"
                )
                BackupArchive.decryptToFile(file, password, plain)
                try {
                    Prepared(inspectZip(plain, onProgress), plain, listOf(plain))
                } catch (e: Exception) {
                    plain.delete()
                    throw e
                }
            }
            else -> Prepared(inspectZip(file, onProgress), file, emptyList())
        }
    }

    /**
     * Original-app backup (MVLBAK01). The installed original encrypts with a
     * built-in passphrase, so no password is asked; a file only a user
     * password opens still asks for it via [BackupPasswordRequiredException].
     */
    private fun inspectLegacy(file: File, password: String?): BackupInspection {
        val json = BackupArchive.decryptLegacy(file.readBytes(), password)
        return inspectOriginalJson(json)
    }

    /** Plain/bare-JSON original-app payload. */
    private fun inspectOriginalJson(json: ByteArray): BackupInspection {
        val legacy = try {
            parseOriginalBackupData(gson, String(json, Charsets.UTF_8))
        } catch (e: Exception) {
            throw BackupException("Corrupt legacy backup", e)
        }
        return buildOriginalInspection(legacy, emptyList())
    }

    /**
     * The original app's full ZIP archive: `metadata.json` (the same payload
     * as above) plus `media/<sha256>` entries referenced by `mediaFiles`.
     * Every referenced entry is size- and fingerprint-verified, exactly as
     * for format-2 archives, so restore can extract from [file] directly.
     */
    private fun inspectOriginalArchive(
        zip: ZipFile,
        onProgress: BackupProgressCallback?
    ): BackupInspection {
        val metadataEntry = zip.getEntry(BackupArchive.ORIGINAL_METADATA_ENTRY)
            ?: throw BackupException("Not a backup: missing internal header")
        val legacy = try {
            parseOriginalBackupData(
                gson,
                zip.getInputStream(metadataEntry).use {
                    it.readBytes().toString(Charsets.UTF_8)
                }
            )
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("Corrupt backup: unreadable metadata.json", e)
        }
        val entries = legacy.mediaFiles.mapNotNull { (key, ref) ->
            val videoId = key.substringAfter(':', "").toLongOrNull()
                ?: return@mapNotNull null
            BackupEntryRecord(
                path = ref.entryName,
                role = if (key.startsWith("thumbnail:")) "cover" else "media",
                videoId = videoId,
                sizeBytes = ref.size,
                sha256 = ref.sha256,
                originalPath = ref.originalName
            )
        }
        val totalBytes = entries.sumOf { it.sizeBytes }
        var doneBytes = 0L
        for (record in entries) {
            val zipEntry = zip.getEntry(record.path)
                ?: throw BackupException("Corrupt backup: missing ${record.path}")
            val (size, hash) = zip.getInputStream(zipEntry).use { input ->
                BackupArchive.copyWithHash(input, NullOutputStream)
            }
            if (size != record.sizeBytes || hash != record.sha256) {
                throw BackupException(
                    "Corrupt backup: fingerprint mismatch for ${record.path}"
                )
            }
            doneBytes += size
            onProgress?.invoke(BackupProgress("inspect", doneBytes, totalBytes, record.path))
        }
        return buildOriginalInspection(legacy, entries)
    }

    /** Inspection + diff data for an original-app payload. */
    private fun buildOriginalInspection(
        legacy: BackupData,
        entries: List<BackupEntryRecord>
    ): BackupInspection {
        val videos = legacy.videos.orEmptyList()
        val folders = legacy.folders.orEmptyList()
        val playlists = legacy.playlists.orEmptyList()
        val playlistVideos = legacy.playlistVideos.orEmptyList()
        val savedSearches = legacy.savedSearches.orEmptyList()
        val mediaVideoIds = entries.filter { it.role == "media" }
            .mapNotNull { it.videoId }.toSet()
        val missing = videos.filter { !it.isLinkOnly && it.id !in mediaVideoIds }
            .map { it.id }
        val warnings = mutableListOf<String>()
        if (entries.isEmpty()) {
            warnings += "Original-app backup: metadata only, no media files " +
                "inside; rows restore only where their file already exists " +
                "on this device"
        }
        val manifest = BackupManifest(
            formatVersion = legacy.version,
            backupId = "",
            createdAt = legacy.exportedAt,
            kind = legacy.kind ?: "legacy",
            counts = BackupCounts(
                videos = videos.size,
                folders = folders.size,
                playlists = playlists.size,
                playlistVideos = playlistVideos.size,
                savedSearches = savedSearches.size,
                mediaFiles = entries.count { it.role == "media" },
                coverFiles = entries.count { it.role == "cover" },
                linkOnlyVideos = videos.count { it.isLinkOnly },
                missingMediaVideos = missing.size
            ),
            totalMediaBytes = entries.filter { it.role == "media" }
                .sumOf { it.sizeBytes },
            totalCoverBytes = entries.filter { it.role == "cover" }
                .sumOf { it.sizeBytes },
            sensitiveIncluded = true,
            legacy = true,
            entries = entries,
            missingMediaVideoIds = missing,
            linkOnlyVideoIds = videos.filter { it.isLinkOnly }.map { it.id },
            warnings = warnings
        )
        val data = BackupDataV2(
            videos = videos,
            folders = folders,
            playlists = playlists,
            playlistVideos = playlistVideos,
            savedSearches = savedSearches,
            settings = legacy.settings
        )
        return BackupInspection(manifest, warnings, data, legacy)
    }

    private fun inspectZip(
        file: File,
        onProgress: BackupProgressCallback?
    ): BackupInspection {
        val zip = try {
            ZipFile(file)
        } catch (e: Exception) {
            throw BackupException("Not a valid backup archive", e)
        }
        zip.use {
            val names = zip.entries().toList().map { it.name }
            if (names.size != names.toSet().size) {
                throw BackupException("Corrupt backup: duplicate entries")
            }
            if (names.any { !BackupArchive.isSafeEntryPath(it) }) {
                throw BackupException("Corrupt backup: unsafe entry path")
            }
            val headerEntry = zip.getEntry(BackupArchive.HEADER_ENTRY)
            if (headerEntry == null) {
                // The original app's full archive has metadata.json instead
                // of the format-2 header/manifest pair.
                if (zip.getEntry(BackupArchive.ORIGINAL_METADATA_ENTRY) != null) {
                    return inspectOriginalArchive(zip, onProgress)
                }
                throw BackupException("Not a backup: missing internal header")
            }
            val headerText = zip.getInputStream(headerEntry).use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            if (!BackupArchive.isValidHeader(headerText)) {
                throw BackupException("Not a backup: internal tag mismatch")
            }
            val manifestEntry = zip.getEntry(BackupArchive.MANIFEST_ENTRY)
                ?: throw BackupException("Corrupt backup: missing manifest.json")
            val manifest = try {
                gson.fromJson(
                    zip.getInputStream(manifestEntry).use {
                        it.readBytes().toString(Charsets.UTF_8)
                    },
                    BackupManifest::class.java
                )
            } catch (e: Exception) {
                throw BackupException("Corrupt backup: unreadable manifest.json", e)
            } ?: throw BackupException("Corrupt backup: empty manifest.json")
            val normalized = manifest.copy(
                counts = manifest.counts ?: BackupCounts(),
                entries = manifest.entries.orEmptyList(),
                missingMediaVideoIds = manifest.missingMediaVideoIds.orEmptyList(),
                linkOnlyVideoIds = manifest.linkOnlyVideoIds.orEmptyList(),
                warnings = manifest.warnings.orEmptyList()
            )
            if (normalized.magic != BackupArchive.TAG) {
                throw BackupException("Not a backup: manifest tag mismatch")
            }
            if (normalized.formatVersion > BackupArchive.FORMAT_VERSION) {
                throw BackupException(
                    "Backup format ${normalized.formatVersion} is newer than this app"
                )
            }

            // Verify every recorded entry: presence, size and fingerprint.
            val totalBytes = normalized.entries.sumOf { it.sizeBytes }
            var doneBytes = 0L
            for (record in normalized.entries) {
                val zipEntry = zip.getEntry(record.path)
                    ?: throw BackupException("Corrupt backup: missing ${record.path}")
                val (size, hash) = zip.getInputStream(zipEntry).use { input ->
                    BackupArchive.copyWithHash(input, NullOutputStream)
                }
                if (size != record.sizeBytes || hash != record.sha256) {
                    throw BackupException(
                        "Corrupt backup: fingerprint mismatch for ${record.path}"
                    )
                }
                doneBytes += size
                onProgress?.invoke(BackupProgress("inspect", doneBytes, totalBytes, record.path))
            }

            val dataEntry = zip.getEntry(BackupArchive.DATA_ENTRY)
                ?: throw BackupException("Corrupt backup: missing data.json")
            val data = try {
                gson.fromJson(
                    zip.getInputStream(dataEntry).use {
                        it.readBytes().toString(Charsets.UTF_8)
                    },
                    BackupDataV2::class.java
                )
            } catch (e: Exception) {
                throw BackupException("Corrupt backup: unreadable data.json", e)
            } ?: throw BackupException("Corrupt backup: empty data.json")
            val normalizedData = data.copy(
                videos = data.videos.orEmptyList(),
                folders = data.folders.orEmptyList(),
                playlists = data.playlists.orEmptyList(),
                playlistVideos = data.playlistVideos.orEmptyList(),
                downloads = data.downloads.orEmptyList(),
                savedSearches = data.savedSearches.orEmptyList()
            )
            val counts = normalized.counts
            if (counts.videos != normalizedData.videos.size ||
                counts.folders != normalizedData.folders.size ||
                counts.playlists != normalizedData.playlists.size ||
                counts.playlistVideos != normalizedData.playlistVideos.size ||
                counts.downloads != normalizedData.downloads.size ||
                counts.savedSearches != normalizedData.savedSearches.size ||
                counts.mediaFiles != normalized.entries.count { it.role == "media" } ||
                counts.coverFiles != normalized.entries.count { it.role == "cover" }
            ) {
                throw BackupException("Corrupt backup: manifest counts do not match data")
            }

            val warnings = normalized.warnings.toMutableList()
            val folderIds = normalizedData.folders.map { it.id }.toSet()
            val orphanFolders = normalizedData.videos.count {
                it.folderId != null && it.folderId !in folderIds
            }
            if (orphanFolders > 0) {
                warnings += "$orphanFolders videos reference a missing folder; " +
                    "they will be restored without a folder"
            }
            val playlistIds = normalizedData.playlists.map { it.id }.toSet()
            val videoIds = normalizedData.videos.map { it.id }.toSet()
            val badMemberships = normalizedData.playlistVideos.count {
                it.playlistId !in playlistIds || it.videoId !in videoIds
            }
            if (badMemberships > 0) {
                warnings += "$badMemberships playlist memberships reference " +
                    "missing rows and will be skipped"
            }
            val mediaVideoIds = normalized.entries
                .filter { it.role == "media" }
                .mapNotNull { it.videoId }
                .toSet()
            val unaccounted = normalizedData.videos.count {
                !it.isLinkOnly && it.id !in mediaVideoIds &&
                    it.id !in normalized.missingMediaVideoIds
            }
            if (unaccounted > 0) {
                warnings += "$unaccounted videos have no media file in the " +
                    "archive and are not marked missing"
            }
            val extra = names.toSet() - normalized.entries.map { it.path }.toSet() -
                setOf(BackupArchive.HEADER_ENTRY, BackupArchive.MANIFEST_ENTRY)
            if (extra.isNotEmpty()) {
                warnings += "Ignored ${extra.size} unlisted archive entries"
            }
            return BackupInspection(normalized, warnings, normalizedData, null)
        }
    }

    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private fun materialize(uri: Uri): File {
        val tmp = File(
            context.cacheDir,
            "backup_inspect_" + UUID.randomUUID() + ".tmp"
        )
        val input = context.contentResolver.openInputStream(uri)
            ?: throw BackupException("Cannot read backup file")
        try {
            input.use { stream ->
                FileOutputStream(tmp).use { out -> stream.copyTo(out) }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw BackupException("Cannot read backup file", e)
        }
        return tmp
    }

    // ------------------------------------------------------------------ diff

    /**
     * Read-only comparison of a validated [inspection] against the current
     * library: what is new, what is already present, and how many media
     * bytes a restore would copy. Touches nothing.
     */
    suspend fun diff(inspection: BackupInspection): BackupDiff =
        withContext(Dispatchers.IO) {
            val data = inspection.data
                ?: throw BackupException("Inspection carries no data")
            val current = snapshot()
            val mediaByVideo = inspection.manifest.entries
                .filter { it.role == "media" && it.videoId != null }
                .associateBy { it.videoId!! }
            val matched = matchVideos(data.videos, current.videos, mediaByVideo)

            val currentFolderNames = current.folders.map { it.name.lowercase() }.toSet()
            val currentPlaylistByName = current.playlists
                .associateBy { it.name.lowercase() }
            val existingMemberships = current.playlistVideos
                .map { it.playlistId to it.videoId }.toSet()
            var newMemberships = 0
            for (membership in data.playlistVideos) {
                val playlist = data.playlists.firstOrNull { it.id == membership.playlistId }
                    ?: continue
                if (data.videos.none { it.id == membership.videoId }) continue
                val mappedPlaylist = currentPlaylistByName[playlist.name.lowercase()]?.id
                val mappedVideo = matched[membership.videoId]
                if (mappedPlaylist == null || mappedVideo == null ||
                    (mappedPlaylist to mappedVideo) !in existingMemberships
                ) {
                    newMemberships++
                }
            }
            val currentDownloadKeys = current.downloads.map { downloadKey(it) }.toSet()
            val currentSearchNames = current.savedSearches
                .map { it.name.lowercase() }.toSet()

            BackupDiff(
                backupCreatedAt = inspection.manifest.createdAt,
                backup = inspection.manifest.counts,
                current = BackupCounts(
                    videos = current.videos.size,
                    folders = current.folders.size,
                    playlists = current.playlists.size,
                    playlistVideos = current.playlistVideos.size,
                    downloads = current.downloads.size,
                    savedSearches = current.savedSearches.size,
                    mediaFiles = current.videos.count { !it.isLinkOnly },
                    coverFiles = current.videos.count { !it.thumbnailPath.isNullOrBlank() },
                    linkOnlyVideos = current.videos.count { it.isLinkOnly }
                ),
                newVideos = data.videos.size - matched.size,
                alreadyPresentVideos = matched.size,
                newFolders = data.folders.count {
                    it.name.lowercase() !in currentFolderNames
                },
                newPlaylists = data.playlists.count {
                    it.name.lowercase() !in currentPlaylistByName
                },
                newMemberships = newMemberships,
                newDownloads = data.downloads.count {
                    downloadKey(it) !in currentDownloadKeys
                },
                newSavedSearches = data.savedSearches.count {
                    it.name.lowercase() !in currentSearchNames
                },
                mediaBytesToRestore = data.videos
                    .filter { it.id !in matched }
                    .sumOf { mediaByVideo[it.id]?.sizeBytes ?: 0L },
                missingMediaVideos = inspection.manifest.counts.missingMediaVideos,
                linkOnlyVideos = inspection.manifest.counts.linkOnlyVideos,
                settingsInBackup = data.settings != null,
                sensitiveIncluded = inspection.manifest.sensitiveIncluded
            )
        }

    private fun downloadKey(download: DownloadEntity): String =
        download.sourceUrl.lowercase() + "|" + download.kind + "|" +
            download.title.lowercase()

    /**
     * Matches backup videos to current rows so a restore never duplicates:
     * exact local path first, then content hash + size, then the media
     * fingerprint from the manifest against the current file's SHA-256
     * (only same-size candidates are hashed). Each current row matches at
     * most once, so intentional duplicates in the backup stay duplicates.
     * Returns backup video id -> current video id.
     */
    private fun matchVideos(
        backupVideos: List<VideoEntity>,
        currentVideos: List<VideoEntity>,
        mediaByVideo: Map<Long, BackupEntryRecord>
    ): Map<Long, Long> {
        val consumed = mutableSetOf<Long>()
        val result = mutableMapOf<Long, Long>()
        val byPath = currentVideos.groupBy { it.localPath }
        val byContentHash = currentVideos
            .filter { !it.contentHash.isNullOrBlank() }
            .groupBy { it.contentHash!! + "|" + it.fileSize }
        val bySize = currentVideos.groupBy { it.fileSize }
        val hashCache = mutableMapOf<String, String?>()

        fun currentFileHash(video: VideoEntity): String? =
            hashCache.getOrPut(video.localPath) {
                val file = File(video.localPath)
                if (file.isFile) runCatching { BackupArchive.sha256(file) }.getOrNull()
                else null
            }

        for (video in backupVideos) {
            var match: VideoEntity? = byPath[video.localPath]
                ?.firstOrNull { it.id !in consumed }
            if (match == null && !video.contentHash.isNullOrBlank()) {
                match = byContentHash[video.contentHash + "|" + video.fileSize]
                    ?.firstOrNull { it.id !in consumed }
            }
            if (match == null) {
                val record = mediaByVideo[video.id]
                if (record != null) {
                    match = bySize[record.sizeBytes]
                        ?.filter { it.id !in consumed && !it.isLinkOnly }
                        ?.firstOrNull { currentFileHash(it) == record.sha256 }
                }
            }
            if (match != null) {
                consumed += match.id
                result[video.id] = match.id
            }
        }
        return result
    }

    // --------------------------------------------------------------- restore

    /**
     * Restores a backup document. Validates first (no touch on failure),
     * takes a dated pre-restore backup unless [RestoreOptions] disables it,
     * copies only media that is not already present, and applies all rows
     * in one transaction. Current rows are never deleted. Legacy format-1
     * backups restore their metadata the same way.
     */
    suspend fun restoreFull(
        uri: Uri,
        password: String? = null,
        options: RestoreOptions = RestoreOptions(),
        onProgress: BackupProgressCallback? = null
    ): RestoreResult = withContext(Dispatchers.IO) {
        val tmp = materialize(uri)
        try {
            restoreFromFile(tmp, password, options, onProgress)
        } finally {
            tmp.delete()
        }
    }

    /** [restoreFull] for a local file (parallel / pre-restore / manual). */
    suspend fun restoreFull(
        file: File,
        password: String? = null,
        options: RestoreOptions = RestoreOptions(),
        onProgress: BackupProgressCallback? = null
    ): RestoreResult = withContext(Dispatchers.IO) {
        restoreFromFile(file, password, options, onProgress)
    }

    /**
     * Compatibility shim for the old Settings flow. Returns how many backup
     * videos are present after the restore (inserted + already present).
     */
    suspend fun restore(uri: Uri, password: String): Int {
        val result = restoreFull(uri, password.ifEmpty { null })
        return result.insertedVideos + result.alreadyPresentVideos
    }

    private suspend fun restoreFromFile(
        file: File,
        password: String?,
        options: RestoreOptions,
        onProgress: BackupProgressCallback?
    ): RestoreResult {
        synchronized(this) {
            if (restoring) throw BackupException("A restore is already running")
            restoring = true
        }
        val copiedFiles = mutableListOf<File>()
        try {
            // 1) Validate everything before touching current data.
            return prepare(file, password, onProgress).use { prepared ->
                val inspection = prepared.inspection
                val data = inspection.data
                    ?: throw BackupException("Backup carries no data")
                val manifest = inspection.manifest

                // 2) Dated pre-restore backup; failure aborts the restore.
                var preRestorePath: String? = null
                if (options.createPreRestoreBackup) {
                    onProgress?.invoke(BackupProgress("pre-restore"))
                    val preFile = File(
                        storageManager.backupsDir,
                        "pre_restore_" + timestamp() + ".mvlbak"
                    )
                    preRestorePath = exportFull(preFile, null, "pre-restore").file.absolutePath
                }

                // 3) Plan against the current snapshot (no duplicates).
                val current = snapshot()
                val mediaByVideo = manifest.entries
                    .filter { it.role == "media" && it.videoId != null }
                    .associateBy { it.videoId!! }
                val coverByVideo = manifest.entries
                    .filter { it.role == "cover" && it.videoId != null }
                    .associateBy { it.videoId!! }
                val matched = matchVideos(data.videos, current.videos, mediaByVideo)
                val missingIds = manifest.missingMediaVideoIds.toSet()

                val toInsert = mutableListOf<VideoEntity>()
                var skippedMissing = 0
                var duplicatesInBackup = 0
                val seenKeys = mutableSetOf<String>()
                val totalItems = data.videos.size
                fun emitProgress(done: Int, phase: String = "restore", title: String = "") =
                    onProgress?.invoke(
                        BackupProgress(
                            phase, 0, 0, title,
                            completedItems = done.coerceAtMost(totalItems),
                            totalItems = totalItems,
                            alreadyPresentItems = matched.size + duplicatesInBackup
                        )
                    )
                emitProgress(matched.size)
                for (video in data.videos) {
                    if (video.id in matched) continue
                    // Same content listed twice in one backup inserts once.
                    val keys = restoreDedupeKeys(video, mediaByVideo[video.id]?.sha256)
                    if (keys.any { it in seenKeys }) { duplicatesInBackup++; continue }
                    seenKeys += keys
                    val hasMedia = video.id in mediaByVideo
                    if (!video.isLinkOnly && !hasMedia && video.id in missingIds &&
                        !options.restoreMissingMediaAsLinkOnly
                    ) {
                        skippedMissing++
                        continue
                    }
                    // Legacy/original backup: metadata only, no media inside.
                    // Keep the row; phase 4 locates the file on this device
                    // (exact path, shared folders, MediaStore) and copies it
                    // into trial storage, or counts it missing with a clear
                    // reason instead of silently restoring an empty library.
                    toInsert += video
                }

                var processed = matched.size + skippedMissing + duplicatesInBackup
                emitProgress(processed)

                // 4) Extract media/covers for inserted rows (hash-verified).
                val mediaDest = mutableMapOf<Long, File>()
                val coverDest = mutableMapOf<Long, File>()
                if (prepared.plainZip != null) {
                    ZipFile(prepared.plainZip).use { zip ->
                        val total = toInsert.sumOf {
                            mediaByVideo[it.id]?.sizeBytes ?: 0L
                        }
                        var done = 0L
                        for (video in toInsert) {
                            mediaByVideo[video.id]?.let { record ->
                                val dest = extractEntry(
                                    zip, record, storageManager.videosDir, "restored"
                                )
                                if (dest.second) copiedFiles += dest.first
                                mediaDest[video.id] = dest.first
                                done += record.sizeBytes
                            }
                            coverByVideo[video.id]?.let { record ->
                                val dest = extractEntry(
                                    zip, record, storageManager.thumbnailsDir,
                                    "restored_cover"
                                )
                                if (dest.second) copiedFiles += dest.first
                                coverDest[video.id] = dest.first
                            }
                            processed++
                            emitProgress(processed, "extract", video.title)
                        }
                    }
                } else {
                    val located = mutableListOf<VideoEntity>()
                    for (video in toInsert) {
                        if (video.isLinkOnly || File(video.localPath).isFile) {
                            located += video
                        } else {
                            val dest = locateAndCopyMedia(video)
                            if (dest != null) {
                                copiedFiles += dest
                                mediaDest[video.id] = dest
                                located += video
                            } else {
                                skippedMissing++
                            }
                        }
                        processed++
                        emitProgress(processed, "restore", video.title)
                    }
                    toInsert.clear(); toInsert += located
                }

                // 5) Apply all rows in one transaction.
                emitProgress(totalItems, "apply")
                val insertedVideoIds = mutableListOf<Long>()
                val insertedFolderIds = mutableListOf<Long>()
                val insertedPlaylistIds = mutableListOf<Long>()
                val insertedDownloadIds = mutableListOf<Long>()
                val insertedSearchIds = mutableListOf<Long>()
                val membershipsAdded = mutableListOf<AddedMembership>()
                var settingsApplied = false
                try {
                    database.withTransaction {
                        val folderIdMap = mutableMapOf<Long, Long>()
                        val currentFolderByName = current.folders
                            .associateBy { it.name.lowercase() }
                        for (folder in data.folders) {
                            val existing = currentFolderByName[folder.name.lowercase()]
                            if (existing != null) {
                                folderIdMap[folder.id] = existing.id
                            } else {
                                val newId = database.folderDao()
                                    .insert(folder.copy(id = 0))
                                folderIdMap[folder.id] = newId
                                insertedFolderIds += newId
                            }
                        }

                        val videoIdMap = matched.toMutableMap()
                        for (video in toInsert) {
                            val mediaFile = mediaDest[video.id]
                            val localPath = mediaFile?.absolutePath ?: video.localPath
                            val thumbnail = coverDest[video.id]?.absolutePath
                                ?: video.thumbnailPath?.takeIf {
                                    it.startsWith("content://") || File(it).isFile
                                }
                            val newId = database.videoDao().insert(
                                video.copy(
                                    id = 0,
                                    localPath = localPath,
                                    thumbnailPath = thumbnail,
                                    folderId = video.folderId?.let { folderIdMap[it] },
                                    fileSize = mediaByVideo[video.id]?.sizeBytes
                                        ?: video.fileSize,
                                    isLinkOnly = video.isLinkOnly ||
                                        (mediaFile == null && video.id in missingIds)
                                )
                            )
                            videoIdMap[video.id] = newId
                            insertedVideoIds += newId
                        }

                        val playlistIdMap = mutableMapOf<Long, Long>()
                        val currentPlaylistByName = current.playlists
                            .associateBy { it.name.lowercase() }
                        for (playlist in data.playlists) {
                            val existing =
                                currentPlaylistByName[playlist.name.lowercase()]
                            if (existing != null) {
                                playlistIdMap[playlist.id] = existing.id
                            } else {
                                val newId = database.playlistDao()
                                    .insert(playlist.copy(id = 0))
                                playlistIdMap[playlist.id] = newId
                                insertedPlaylistIds += newId
                            }
                        }

                        val existingMemberships = current.playlistVideos
                            .map { it.playlistId to it.videoId }.toMutableSet()
                        for (membership in data.playlistVideos) {
                            val playlistId = playlistIdMap[membership.playlistId]
                                ?: continue
                            val videoId = videoIdMap[membership.videoId] ?: continue
                            if ((playlistId to videoId) in existingMemberships) continue
                            database.playlistDao().addVideo(
                                PlaylistVideoEntity(
                                    id = 0,
                                    playlistId = playlistId,
                                    videoId = videoId,
                                    position = membership.position
                                )
                            )
                            existingMemberships += playlistId to videoId
                            membershipsAdded += AddedMembership(playlistId, videoId)
                        }

                        val currentDownloadKeys = current.downloads
                            .map { downloadKey(it) }.toMutableSet()
                        for (download in data.downloads) {
                            val key = downloadKey(download)
                            if (key in currentDownloadKeys) continue
                            val mappedVideoId = download.videoId?.let { videoIdMap[it] }
                            val mappedPath = mappedVideoId?.let { id ->
                                data.videos.firstOrNull { videoIdMap[it.id] == id }
                                    ?.let { mediaDest[it.id]?.absolutePath }
                            }
                            val destPath = mappedPath
                                ?: download.destPath?.takeIf { File(it).isFile }
                            val newId = database.downloadDao().insert(
                                download.copy(
                                    id = 0,
                                    videoId = mappedVideoId,
                                    destPath = destPath
                                )
                            )
                            currentDownloadKeys += key
                            insertedDownloadIds += newId
                        }

                        val currentSearchNames = current.savedSearches
                            .map { it.name.lowercase() }.toMutableSet()
                        for (search in data.savedSearches) {
                            if (search.name.lowercase() in currentSearchNames) continue
                            val newId = database.savedSearchDao()
                                .insert(search.copy(id = 0))
                            currentSearchNames += search.name.lowercase()
                            insertedSearchIds += newId
                        }

                        if (options.applySettings && data.settings != null) {
                            val merged = mergeSettings(
                                backup = data.settings,
                                current = current.settings,
                                sensitiveIncluded = manifest.sensitiveIncluded
                            )
                            database.settingsDao().insert(merged)
                            database.settingsDao().update(merged)
                            settingsApplied = true
                        }
                    }
                } catch (e: Exception) {
                    // DB rolled back; remove files this restore copied.
                    copiedFiles.forEach { runCatching { it.delete() } }
                    throw BackupException(
                        "Restore failed and was rolled back; current data is " +
                            "unchanged" + (preRestorePath?.let {
                            " (pre-restore backup: $it)"
                        } ?: ""),
                        e
                    )
                }

                val result = RestoreResult(
                    restoredAt = System.currentTimeMillis(),
                    backupCreatedAt = manifest.createdAt,
                    preRestoreBackupPath = preRestorePath,
                    insertedVideos = insertedVideoIds.size,
                    alreadyPresentVideos = matched.size + duplicatesInBackup,
                    skippedMissingMedia = skippedMissing,
                    insertedFolders = insertedFolderIds.size,
                    insertedPlaylists = insertedPlaylistIds.size,
                    addedMemberships = membershipsAdded.size,
                    insertedDownloads = insertedDownloadIds.size,
                    insertedSavedSearches = insertedSearchIds.size,
                    settingsApplied = settingsApplied,
                    insertedVideoIds = insertedVideoIds,
                    insertedFolderIds = insertedFolderIds,
                    insertedPlaylistIds = insertedPlaylistIds,
                    insertedDownloadIds = insertedDownloadIds,
                    insertedSavedSearchIds = insertedSearchIds,
                    membershipsAdded = membershipsAdded,
                    copiedFilePaths = copiedFiles.map { it.absolutePath },
                    previousSettings = current.settings
                )
                writeJournal(result)
                result
            }
        } catch (e: Exception) {
            // Any failure before a successful result: no orphan copied files.
            copiedFiles.forEach { runCatching { it.delete() } }
            throw e
        } finally {
            synchronized(this) { restoring = false }
        }
    }

    /**
     * Finds a metadata-only backup's media on this device and copies it into
     * trial storage: shared public folders first, then MediaStore by name
     * and size. Files private to the original app are unreachable under
     * scoped storage; those return null and are counted missing so the UI
     * can say so plainly and offer a full archive instead.
     */
    private fun locateAndCopyMedia(video: VideoEntity): File? {
        val name = File(video.localPath).name
        if (name.isBlank()) return null
        val dest = File(storageManager.videosDir, "restored_" + name)
        fun copyFrom(input: InputStream): File? = runCatching {
            val tmp = File(dest.parentFile, dest.name + ".tmp-" + UUID.randomUUID())
            input.use { ins -> FileOutputStream(tmp).use { ins.copyTo(it) } }
            if (video.fileSize > 0 && tmp.length() != video.fileSize) {
                tmp.delete(); return null
            }
            BackupArchive.fsync(tmp)
            BackupArchive.atomicReplace(tmp, dest)
            dest
        }.getOrNull()

        val roots = listOf(
            android.os.Environment.DIRECTORY_DOWNLOADS,
            android.os.Environment.DIRECTORY_MOVIES,
            android.os.Environment.DIRECTORY_DCIM,
            android.os.Environment.DIRECTORY_PICTURES,
            android.os.Environment.DIRECTORY_DOCUMENTS
        ).mapNotNull {
            runCatching { android.os.Environment.getExternalStoragePublicDirectory(it) }
                .getOrNull()
        }
        for (rootDir in roots) {
            val found = runCatching {
                rootDir.walkTopDown().maxDepth(4)
                    .firstOrNull {
                        it.isFile && it.name == name &&
                            (video.fileSize <= 0 || it.length() == video.fileSize)
                    }
            }.getOrNull()
            if (found != null) {
                copyFrom(FileInputStream(found))?.let { return it }
            }
        }
        // MediaStore (shared media the user granted this app access to).
        runCatching {
            val uri = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(android.provider.MediaStore.Video.Media._ID)
            val selection = android.provider.MediaStore.Video.Media.DISPLAY_NAME + "=?" +
                if (video.fileSize > 0)
                    " AND " + android.provider.MediaStore.Video.Media.SIZE + "=?"
                else ""
            val args = if (video.fileSize > 0)
                arrayOf(name, video.fileSize.toString()) else arrayOf(name)
            context.contentResolver.query(uri, projection, selection, args, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val itemUri = android.content.ContentUris.withAppendedId(uri, id)
                        context.contentResolver.openInputStream(itemUri)
                            ?.let { copyFrom(it) }
                    } else null
                }
        }.getOrNull()?.let { return it }
        return null
    }

    /**
     * Extracts one verified entry into [dir] under a fingerprint-derived
     * name. Returns the file and whether it was newly copied (an identical
     * file already there is reused, not rewritten).
     */
    private fun extractEntry(
        zip: ZipFile,
        record: BackupEntryRecord,
        dir: File,
        prefix: String
    ): Pair<File, Boolean> {
        val ext = BackupArchive.extensionOf(record.path, "bin")
        val dest = File(
            dir,
            prefix + "_" + record.sha256.take(16) + "_" +
                (record.videoId ?: 0) + "." + ext
        )
        if (dest.isFile && dest.length() == record.sizeBytes &&
            runCatching { BackupArchive.sha256(dest) }.getOrNull() == record.sha256
        ) {
            return dest to false
        }
        val zipEntry = zip.getEntry(record.path)
            ?: throw BackupException("Corrupt backup: missing ${record.path}")
        val tmp = File(dir, dest.name + ".tmp-" + UUID.randomUUID())
        try {
            val (size, hash) = zip.getInputStream(zipEntry).use { input ->
                FileOutputStream(tmp).use { out ->
                    BackupArchive.copyWithHash(input, out)
                }
            }
            if (size != record.sizeBytes || hash != record.sha256) {
                throw BackupException(
                    "Corrupt backup: fingerprint mismatch for ${record.path}"
                )
            }
            BackupArchive.fsync(tmp)
            BackupArchive.atomicReplace(tmp, dest)
            return dest to true
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /**
     * Settings merge: backup values win, except the storage path (device
     * specific) and — when the backup carried no sensitive fields — the
     * current PIN/category/vault hashes, which are never wiped by a restore.
     */
    private fun mergeSettings(
        backup: SettingsEntity,
        current: SettingsEntity?,
        sensitiveIncluded: Boolean
    ): SettingsEntity {
        var merged = backup.copy(
            id = SettingsEntity.SINGLETON_ID,
            storagePath = current?.storagePath ?: backup.storagePath
        )
        if (!sensitiveIncluded && current != null) {
            merged = merged.copy(
                pinHash = current.pinHash,
                categoryPasswords = current.categoryPasswords,
                manageCategoriesPassword = current.manageCategoriesPassword,
                privateVaultPassword = current.privateVaultPassword
            )
        }
        return merged
    }

    // ------------------------------------------------------------------ undo

    /**
     * Reverses a restore: deletes exactly the rows and copied files it
     * added and puts the previous settings back. Rows that existed before
     * (including matched ones) are untouched. Copied files still referenced
     * by a remaining row are kept.
     */
    suspend fun undoRestore(result: RestoreResult): Unit =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                for (membership in result.membershipsAdded) {
                    database.playlistDao()
                        .removeVideo(membership.playlistId, membership.videoId)
                }
                for (id in result.insertedDownloadIds) {
                    database.downloadDao().getById(id)?.let {
                        database.downloadDao().delete(it)
                    }
                }
                for (id in result.insertedSavedSearchIds) {
                    database.savedSearchDao().deleteById(id)
                }
                if (result.insertedVideoIds.isNotEmpty()) {
                    database.videoDao().deleteByIds(result.insertedVideoIds)
                }
                for (id in result.insertedPlaylistIds) {
                    database.playlistDao().clearVideos(id)
                    database.playlistDao().delete(id)
                }
                for (id in result.insertedFolderIds) {
                    database.folderDao().getById(id)?.let {
                        database.folderDao().delete(it)
                    }
                }
                result.previousSettings?.let { previous ->
                    // Journalled settings carry no sensitive hashes; keep the
                    // current ones rather than wiping them on undo.
                    val currentSettings = database.settingsDao().get()
                    val restored = previous.copy(
                        pinHash = previous.pinHash ?: currentSettings?.pinHash,
                        categoryPasswords = previous.categoryPasswords
                            ?: currentSettings?.categoryPasswords,
                        manageCategoriesPassword = previous.manageCategoriesPassword
                            ?: currentSettings?.manageCategoriesPassword,
                        privateVaultPassword = previous.privateVaultPassword
                            ?: currentSettings?.privateVaultPassword
                    )
                    database.settingsDao().insert(restored)
                    database.settingsDao().update(restored)
                }
            }
            val remaining = database.videoDao().getAllOnce()
            val referenced = remaining.flatMap {
                listOfNotNull(it.localPath, it.thumbnailPath)
            }.toSet()
            result.copiedFilePaths
                .filter { it !in referenced }
                .forEach { runCatching { File(it).delete() } }
            clearRestoreJournal()
        }

    /** The journalled last restore, if undo is still available. */
    fun loadLastRestore(): RestoreResult? {
        val journal = File(storageManager.backupsDir, JOURNAL_NAME)
        if (!journal.isFile) return null
        return runCatching {
            gson.fromJson(journal.readText(Charsets.UTF_8), RestoreResult::class.java)
        }.getOrNull()
    }

    fun clearRestoreJournal() {
        runCatching { File(storageManager.backupsDir, JOURNAL_NAME).delete() }
    }

    private fun writeJournal(result: RestoreResult) {
        runCatching {
            // Never journal sensitive hashes in plain text; undo keeps the
            // then-current sensitive values when the journal has none.
            val safe = result.copy(
                previousSettings = result.previousSettings?.copy(
                    pinHash = null,
                    categoryPasswords = null,
                    manageCategoriesPassword = null,
                    privateVaultPassword = null
                )
            )
            val journal = File(storageManager.backupsDir, JOURNAL_NAME)
            val tmp = File(journal.parentFile, journal.name + ".tmp")
            tmp.writeText(gson.toJson(safe), Charsets.UTF_8)
            BackupArchive.atomicReplace(tmp, journal)
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    companion object {
        const val PARALLEL_NAME = "parallel_backup.mvlbak"
        private const val JOURNAL_NAME = "last_restore_journal.json"
    }
}

/**
 * Identity keys for a backup video, strongest first: media fingerprint,
 * stored content hash + size, then exact local path. A repeated restore
 * matches existing rows by these (see matchVideos), and duplicates inside
 * one backup collapse to a single insert.
 */
internal fun restoreDedupeKeys(
    video: VideoEntity,
    mediaSha256: String?
): List<String> = buildList {
    if (!mediaSha256.isNullOrBlank()) add("sha:$mediaSha256")
    if (!video.contentHash.isNullOrBlank()) add("hash:${video.contentHash}|${video.fileSize}")
    if (video.localPath.isNotBlank()) add("path:${video.localPath}")
    if (!video.sourceUrl.isNullOrBlank()) add("url:${video.sourceUrl.lowercase()}")
}

private fun <T> List<T>?.orEmptyList(): List<T> = this ?: emptyList()
