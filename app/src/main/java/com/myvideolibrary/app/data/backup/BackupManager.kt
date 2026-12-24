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
 * Parses an original/baseline-app backup payload. Delegates to
 * [BackupFormat.fromJson], which overlays every row on the CURRENT (DB v18)
 * entity defaults: fields a v15-era backup lacks (newer Video/Settings
 * columns) are filled with safe defaults instead of Gson nulls, and unknown
 * newer fields are ignored. The payload type itself is [BackupData] from
 * BackupFormat.kt — not redefined here.
 */
internal fun parseOriginalBackupData(gson: Gson, json: String): BackupData =
    BackupFormat.fromJson(gson, json)

/**
 * Outcome of the baseline EXACT restore ([BackupManager.restore]).
 * Distinct from [RestoreResult] (BackupModels.kt), which is the outcome of
 * the merge restore ([BackupManager.restoreFull]) with its undo journal.
 */
data class ExactRestoreResult(
    val summary: BackupSummary,
    /** Clips added after the backup was taken that were kept (not dropped). */
    val keptNewer: Int,
    /** Restored clips whose media file is not on this device (e.g. after a reinstall). */
    val missingFiles: Int,
    /** Name of the safety backup of the library as it was just before this restore. */
    val safetyBackup: String?,
    /**
     * App language to apply (BCP-47 tags, "" = system), or null to leave it. Applied
     * by the caller right before restarting: changing it mid-restore would recreate
     * the screen and lose the result dialog.
     */
    val appLocales: String? = null
)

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
 * Baseline compatibility: password-free MVLBAK01 / MVLPLN01 / bare-JSON and
 * the baseline full ZIP (metadata.json + media/<sha256>) all open with no
 * prompt (built-in passphrase, then a stored legacy auto-backup password,
 * then a user password only if none of those opens the file), and every
 * backup file in app storage / the external folder is listed for restore.
 * [restore] keeps the baseline exact semantics for baseline files and
 * dispatches format-2 archives to [restoreFull]; [readSummary] describes
 * both. Snapshots serialise the current entities whole, so every DB-v18
 * Video/Settings field is carried; readers overlay older rows on current
 * defaults (see [parseOriginalBackupData] and the format-2 data parser).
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
                    writeArchive(out, password, kind, onProgress?.let { callback ->
                        { p: BackupProgress ->
                            callback(p.copy(
                                destinationLabel = "داخل التطبيق/${dest.name}"
                            ))
                        }
                    })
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
            val label = runCatching {
                androidx.documentfile.provider.DocumentFile
                    .fromSingleUri(context, uri)?.name
            }.getOrNull() ?: uri.lastPathSegment ?: "المجلد المختار"
            out.use {
                writeArchive(it, password, kind, onProgress?.let { callback ->
                    { p: BackupProgress ->
                        callback(p.copy(destinationLabel = label))
                    }
                })
            }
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
            val label = runCatching {
                androidx.documentfile.provider.DocumentFile
                    .fromSingleUri(context, uri)?.name
            }.getOrNull() ?: uri.lastPathSegment ?: "المجلد المختار"
            out.use {
                writeArchive(it, password, kind, onProgress?.let { callback ->
                    { p: BackupProgress ->
                        callback(p.copy(destinationLabel = label))
                    }
                })
            }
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
     * Manual backup: a REAL full archive (media + covers + every table)
     * inside the app, named/rotated as a baseline manual backup so it is
     * listed and copied to the external folder exactly like before.
     * The default is the built-in passphrase: no prompt ever, the archive
     * is not plain text, and sensitive settings are included and restored
     * exactly as the baseline manual backup did. Pass "" for the plain
     * public tier (sensitive settings omitted, restore keeps the
     * device's), or a user password to encrypt with that instead.
     */
    suspend fun export(
        password: String = DEFAULT_PASSWORD,
        onProgress: BackupProgressCallback? = null
    ): File {
        val dest = File(
            storageManager.backupsDir,
            BackupNaming.name(BackupNaming.Kind.MANUAL, System.currentTimeMillis())
        )
        val file = exportFull(dest, password.ifEmpty { null }, "manual", onProgress).file
        rotateLocal(BackupNaming.Kind.MANUAL, KEEP_MANUAL_LOCAL)
        return file
    }
    /** Consistent snapshot of every table. */
    private suspend fun snapshotV2(): BackupDataV2 = database.withTransaction {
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
        val snap = snapshotV2()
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
        var doneItems = 0
        onProgress?.invoke(
            BackupProgress(
                "export", 0, approxTotal, "انتظر لحظات…",
                completedItems = 0, totalItems = data.videos.size
            )
        )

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
                        val baseBytes = doneBytes
                        val (size, hash) = input.use {
                            BackupArchive.copyWithHash(it, zip) { copied ->
                                // Counter moves inside one huge file too,
                                // not only between files.
                                onProgress?.invoke(
                                    BackupProgress(
                                        "export", baseBytes + copied,
                                        approxTotal, video.title,
                                        completedItems = doneItems,
                                        totalItems = data.videos.size,
                                        currentName = video.localPath
                                            ?.substringAfterLast('/')
                                            ?.takeIf { it.isNotBlank() }
                                            ?: video.title,
                                        currentItemNumber = doneItems + 1,
                                        currentCompletedBytes = copied,
                                        currentTotalBytes = video.fileSize
                                            .coerceAtLeast(copied)
                                    )
                                )
                            }
                        }
                        zip.closeEntry()
                        entries += BackupEntryRecord(
                            path, "media", video.id, size, hash, video.localPath
                        )
                        totalMedia += size
                        doneBytes += size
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
                doneItems++
                onProgress?.invoke(
                    BackupProgress(
                        "export", doneBytes, approxTotal, video.title,
                        completedItems = doneItems, totalItems = data.videos.size,
                        currentName = video.title,
                        currentItemNumber = doneItems,
                        currentCompletedBytes = video.fileSize,
                        currentTotalBytes = video.fileSize
                    )
                )
            }

            // data.json also carries the app preferences / language / version
            // the baseline payload held, so a format-2 restore brings back
            // theme, audio, boost, player boxes and subscriptions too.
            val dataJson = gson.toJsonTree(data).asJsonObject
            dataJson.add("prefs", gson.toJsonTree(currentPrefs()))
            currentAppLocales()?.let { dataJson.addProperty("appLocales", it) }
            dataJson.addProperty(
                "appVersion", com.myvideolibrary.app.BuildConfig.VERSION_NAME
            )
            dataJson.addProperty("kind", kind)
            zip.putNextEntry(entry(BackupArchive.DATA_ENTRY, createdAt))
            val counting = BackupArchive.CountingHashOutputStream(zip)
            val dataWriter = java.io.BufferedWriter(
                java.io.OutputStreamWriter(counting, Charsets.UTF_8)
            )
            gson.toJson(dataJson, dataWriter)
            dataWriter.flush() // never close: that would close the ZIP
            zip.closeEntry()
            entries += BackupEntryRecord(
                BackupArchive.DATA_ENTRY, "data", null,
                counting.size, counting.sha256, null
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
            val manifestWriter = java.io.BufferedWriter(
                java.io.OutputStreamWriter(zip, Charsets.UTF_8)
            )
            gson.toJson(manifest, manifestWriter)
            manifestWriter.flush() // never close: that would close the ZIP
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
                    FileInputStream(file).use { input ->
                        input.skip(BackupArchive.PLAIN_MAGIC.size.toLong())
                        inspectOriginalJson(
                            java.io.BufferedReader(
                                java.io.InputStreamReader(input, Charsets.UTF_8)
                            )
                        )
                    },
                    null,
                    emptyList()
                )
            magic.firstOrNull { !it.toInt().toChar().isWhitespace() } ==
                '{'.code.toByte() ->
                Prepared(
                    file.bufferedReader(Charsets.UTF_8).use {
                        inspectOriginalJson(it)
                    },
                    null, emptyList()
                )
            BackupArchive.isEncryptedFormat2(magic) -> {
                val plain = File(
                    storageManager.backupsDir,
                    ".inspect-" + UUID.randomUUID() + ".zip"
                )
                try {
                    BackupArchive.decryptToFile(file, password, plain)
                } catch (e: BackupPasswordRequiredException) {
                    // A file encrypted with the built-in passphrase (the old
                    // password-free default) opens with no prompt.
                    if (password == DEFAULT_PASSWORD) throw e
                    BackupArchive.decryptToFile(file, DEFAULT_PASSWORD, plain)
                }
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
        val plain = File(
            storageManager.backupsDir,
            ".legacy-" + UUID.randomUUID() + ".json"
        )
        try {
            try {
                BackupArchive.decryptLegacyToFile(file, password, plain)
            } catch (e: BackupPasswordRequiredException) {
                // A password an older version remembered for automatic backups.
                val stored = legacyAutoBackupPassword()
                if (stored.isNullOrEmpty() || stored == password) throw e
                BackupArchive.decryptLegacyToFile(file, stored, plain)
            }
            return plain.bufferedReader(Charsets.UTF_8).use {
                inspectOriginalJson(it)
            }
        } finally {
            plain.delete()
        }
    }

    /** Plain/bare-JSON original-app payload, parsed streaming from [reader]. */
    private fun inspectOriginalJson(reader: java.io.Reader): BackupInspection {
        val legacy = try {
            BackupFormat.fromJson(gson, reader)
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
                zip.getInputStream(metadataEntry).bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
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
            val baseBytes = doneBytes
            val (size, hash) = zip.getInputStream(zipEntry).use { input ->
                BackupArchive.copyWithHash(input, NullOutputStream) { copied ->
                    onProgress?.invoke(
                        BackupProgress(
                            "inspect", baseBytes + copied, totalBytes, record.path
                        )
                    )
                }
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
            val headerText = zip.getInputStream(headerEntry)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (!BackupArchive.isValidHeader(headerText)) {
                throw BackupException("Not a backup: internal tag mismatch")
            }
            val manifestEntry = zip.getEntry(BackupArchive.MANIFEST_ENTRY)
                ?: throw BackupException("Corrupt backup: missing manifest.json")
            val manifest = try {
                gson.fromJson(
                    zip.getInputStream(manifestEntry)
                        .bufferedReader(Charsets.UTF_8).use { it.readText() },
                    BackupManifest::class.java
                )
            } catch (e: Exception) {
                throw BackupException("Corrupt backup: unreadable manifest.json", e)
            } ?: throw BackupException("Corrupt backup: empty manifest.json")
            val normalized = manifest.copy(
                magic = manifest.magic ?: "",
                backupId = manifest.backupId ?: "",
                kind = manifest.kind ?: "manual",
                counts = manifest.counts ?: BackupCounts(),
                entries = manifest.entries.orEmptyList().map { e ->
                    e.copy(
                        path = e.path ?: "",
                        role = e.role ?: "",
                        sha256 = e.sha256 ?: ""
                    )
                },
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
            val (data, extras) = try {
                zip.getInputStream(dataEntry).bufferedReader(Charsets.UTF_8)
                    .use { parseBackupDataV2(it) }
            } catch (e: BackupException) {
                throw e
            } catch (e: Exception) {
                throw BackupException("Corrupt backup: unreadable data.json", e)
            }
            val normalizedData = data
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
            return BackupInspection(normalized, warnings, normalizedData, extras)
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
                FileOutputStream(tmp).use { out -> stream.copyTo(out, 128 * 1024) }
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
            val current = snapshotV2()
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
        val byPath = currentVideos.filter { it.localPath.isNotBlank() }
            .groupBy { it.localPath }
        val byNormPath = currentVideos.filter { it.localPath.isNotBlank() }
            .groupBy { RestorePlanner.normalizePath(it.localPath) }
            .filterValues { it.size == 1 }.mapValues { it.value.single() }
        val byLink = currentVideos.filter { it.localPath.isBlank() && it.sourceUrl != null }
            .groupBy { it.sourceUrl!!.lowercase() }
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
            var match: VideoEntity? = if (video.localPath.isNotBlank()) {
                byPath[video.localPath]?.firstOrNull { it.id !in consumed }
                    ?: byNormPath[RestorePlanner.normalizePath(video.localPath)]
                        ?.takeIf { it.id !in consumed }
            } else {
                video.sourceUrl?.let { byLink[it.lowercase()] }
                    ?.firstOrNull { it.id !in consumed }
            }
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
                val current = snapshotV2()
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
                fun emitProgress(
                    done: Int,
                    phase: String = "restore",
                    title: String = "",
                    video: VideoEntity? = null,
                    currentDone: Boolean = true
                ) = onProgress?.invoke(
                    BackupProgress(
                        phase, 0, 0, title,
                        completedItems = done.coerceAtMost(totalItems),
                        totalItems = totalItems,
                        alreadyPresentItems = matched.size + duplicatesInBackup,
                        destinationLabel = "مكتبة التطبيق الداخلية",
                        currentName = video?.localPath
                            ?.substringAfterLast('/')
                            ?.takeIf { it.isNotBlank() }
                            ?: video?.title ?: title,
                        currentItemNumber = if (video == null) 0 else
                            (done + if (currentDone) 0 else 1)
                                .coerceIn(1, totalItems.coerceAtLeast(1)),
                        currentCompletedBytes = if (currentDone)
                            video?.fileSize?.coerceAtLeast(0) ?: 0 else 0,
                        currentTotalBytes = video?.fileSize?.coerceAtLeast(0) ?: 0
                    )
                )
                emitProgress(matched.size)
                for (video in data.videos) {
                    if (video.id in matched) continue
                    // Same content listed twice in one backup inserts once.
                    val keys = restoreDedupeKeys(video, mediaByVideo[video.id]?.sha256)
                    if (keys.any { it in seenKeys }) { duplicatesInBackup++; continue }
                    seenKeys += keys
                    // Never skip here: a row whose media is not inside the
                    // archive (legacy metadata-only backup, or recorded
                    // missing at backup time) may still have its file on
                    // this device. Phase 4 locates it (exact path, shared
                    // folders, MediaStore) and only then counts it missing,
                    // so a metadata-only baseline backup never restores as
                    // a silently empty library.
                    toInsert += video
                }

                var processed = matched.size + skippedMissing + duplicatesInBackup
                emitProgress(processed)

                // 4) Media/covers for inserted rows: extract what the
                //    archive carries (hash-verified); for rows it does not,
                //    locate the file on this device and copy it in. Rows
                //    with no file anywhere are counted missing and skipped
                //    (unless link-only restore was requested).
                val mediaDest = mutableMapOf<Long, File>()
                val coverDest = mutableMapOf<Long, File>()
                val located = mutableListOf<VideoEntity>()
                val zip = prepared.plainZip?.let { ZipFile(it) }
                try {
                    for (video in toInsert) {
                        emitProgress(processed, "extract", video.title, video, false)
                        var hasFile = video.isLinkOnly ||
                            (video.localPath.isNotBlank() && mediaExists(video.localPath))
                        if (zip != null) {
                            mediaByVideo[video.id]?.let { record ->
                                val dest = extractEntry(
                                    zip, record, storageManager.videosDir, "restored"
                                )
                                if (dest.second) copiedFiles += dest.first
                                mediaDest[video.id] = dest.first
                                hasFile = true
                            }
                            coverByVideo[video.id]?.let { record ->
                                val dest = extractEntry(
                                    zip, record, storageManager.thumbnailsDir,
                                    "restored_cover"
                                )
                                if (dest.second) copiedFiles += dest.first
                                coverDest[video.id] = dest.first
                            }
                        }
                        if (!hasFile) {
                            val dest = locateAndCopyMedia(video)
                            if (dest != null) {
                                copiedFiles += dest
                                mediaDest[video.id] = dest
                                hasFile = true
                            }
                        }
                        if (hasFile || options.restoreMissingMediaAsLinkOnly) {
                            located += video
                        } else {
                            skippedMissing++
                        }
                        processed++
                        emitProgress(processed, "extract", video.title, video)
                    }
                } finally {
                    zip?.close()
                }
                toInsert.clear(); toInsert += located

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

                // App preferences carried by the backup (baseline payload
                // or format-2 data.json extras). The app language is not
                // applied here: changing it mid-restore would recreate the
                // screen; the exact-restore path returns it to its caller.
                inspection.legacyData?.let { restorePrefs(it) }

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
            input.use { ins -> FileOutputStream(tmp).use { ins.copyTo(it, 128 * 1024) } }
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
        // The save-folder permission belongs to the device it was granted
        // on; keep this device's choice unless the backup's folder is
        // usable here (baseline rule).
        val path = backup.storagePath?.takeIf(::hasFolderPermission)
            ?: current?.storagePath
        var merged = backup.copy(id = SettingsEntity.SINGLETON_ID, storagePath = path)
        if (current != null) {
            // A backup that left sensitive fields out (public tier, or an
            // archive from build 1.0.249) must not erase this phone's.
            merged = merged.copy(
                pinHash = if (sensitiveIncluded) merged.pinHash ?: current.pinHash
                    else current.pinHash,
                categoryPasswords = if (sensitiveIncluded)
                    merged.categoryPasswords ?: current.categoryPasswords
                    else current.categoryPasswords,
                manageCategoriesPassword = if (sensitiveIncluded)
                    merged.manageCategoriesPassword ?: current.manageCategoriesPassword
                    else current.manageCategoriesPassword,
                privateVaultPassword = if (sensitiveIncluded)
                    merged.privateVaultPassword ?: current.privateVaultPassword
                    else current.privateVaultPassword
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


    // ------------------------------------------------- baseline compatibility

    /** Whitelisted app preferences, typed, exactly as the baseline payload held them. */
    private fun currentPrefs(): Map<String, Map<String, PrefValue>> =
        BackupFormat.PREF_FILES.associateWith { name ->
            BackupFormat.encodePrefs(
                context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).all
            )
        }.filterValues { it.isNotEmpty() }

    private fun currentAppLocales(): String? = runCatching {
        androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().toLanguageTags()
    }.getOrNull()

    /** Snapshot of everything, ready to serialise. */
    private suspend fun snapshotData(kind: BackupNaming.Kind): BackupData =
        database.withTransaction { BackupData(
        exportedAt = System.currentTimeMillis(),
        videos = database.videoDao().getAllOnce(),
        folders = database.folderDao().getAllOnce(),
        settings = database.settingsDao().get(),
        playlists = database.playlistDao().getAllPlaylistsOnce(),
        playlistVideos = database.playlistDao().getAllRefsOnce(),
        savedSearches = database.savedSearchDao().getAllOnce(),
        prefs = currentPrefs(),
        appLocales = currentAppLocales(),
        kind = kind.name.lowercase(),
        appVersion = com.myvideolibrary.app.BuildConfig.VERSION_NAME
    ) }

    /**
     * Baseline encrypted payload (whole-library JSON, MVLBAK01, built-in
     * passphrase by default). Kept for safety/update copies and any caller
     * that needs bytes; manual/auto/parallel backups are full archives.
     */
    suspend fun exportBytes(
        kind: BackupNaming.Kind = BackupNaming.Kind.AUTO,
        password: String = DEFAULT_PASSWORD
    ): ByteArray = withContext(Dispatchers.IO) {
        BackupArchive.encryptLegacy(
            BackupFormat.toJson(gson, snapshotData(kind)).toByteArray(Charsets.UTF_8),
            password
        )
    }

    /**
     * Writes a safety copy of the current library inside the app. [kind] is
     * [BackupNaming.Kind.SAFETY] (before a restore) or [BackupNaming.Kind.UPDATE]
     * (before an app update); each kind rotates separately, so updates can never
     * push out the copy that undoes a restore. Returns null when it failed or the
     * library is empty (nothing to protect).
     */
    suspend fun safetyBackup(kind: BackupNaming.Kind = BackupNaming.Kind.SAFETY): File? =
        withContext(Dispatchers.IO) {
            if (isLibraryEmpty()) return@withContext null
            runCatching {
                val f = File(storageManager.backupsDir, BackupNaming.name(kind, System.currentTimeMillis()))
                // Streamed file-to-file: JSON to a temp file via a writer,
                // then chunked cipher updates — no whole-payload arrays.
                val plain = File(storageManager.backupsDir, ".safety-" + UUID.randomUUID() + ".json")
                val tmp = File(storageManager.backupsDir, f.name + ".tmp-" + UUID.randomUUID())
                try {
                    plain.bufferedWriter(Charsets.UTF_8).use { writer ->
                        gson.toJson(snapshotData(kind), writer)
                    }
                    FileOutputStream(tmp).use { out ->
                        BackupArchive.encryptLegacyFile(plain, out, DEFAULT_PASSWORD)
                    }
                    BackupArchive.fsync(tmp)
                    BackupArchive.atomicReplace(tmp, f)
                } finally {
                    plain.delete(); tmp.delete()
                }
                rotateLocal(kind, if (kind == BackupNaming.Kind.UPDATE) KEEP_UPDATE else KEEP_SAFETY)
                f
            }.getOrNull()
        }

    /** True only when there are no clips, folders, playlists or saved searches at all. */
    suspend fun isLibraryEmpty(): Boolean = withContext(Dispatchers.IO) {
        database.videoDao().getAllOnce().isEmpty() &&
            database.folderDao().getAllOnce().isEmpty() &&
            database.playlistDao().getAllPlaylistsOnce().isEmpty() &&
            database.savedSearchDao().getAllOnce().isEmpty()
    }

    /** Backups kept inside the app (manual + pre-restore safety copies). */
    fun localBackups(): List<File> =
        storageManager.backupsDir.listFiles()?.filter { it.isFile && it.name.endsWith(BackupNaming.EXT) }
            ?: emptyList()

    /**
     * Reads [uri] and describes it (date, counts) without changing
     * anything. Baseline files are read as before; format-2 archives are
     * fully inspected (hashes verified) and described from the manifest.
     * Throws [BackupPasswordRequiredException] only when no built-in/stored
     * password opens the file, so the screen asks only then.
     */
    suspend fun readSummary(uri: Uri, password: String? = null): BackupSummary =
        withContext(Dispatchers.IO) {
            if (isFormat2(uri)) {
                val inspection = inspect(uri, password)
                val data = inspection.data
                BackupSummary(
                    exportedAt = inspection.manifest.createdAt,
                    version = inspection.manifest.formatVersion,
                    videos = inspection.manifest.counts.videos,
                    categories = data?.videos.orEmpty()
                        .mapNotNull { it.category?.trim()?.lowercase()?.takeIf(String::isNotEmpty) }
                        .toSet().size,
                    folders = inspection.manifest.counts.folders,
                    playlists = inspection.manifest.counts.playlists,
                    savedSearches = inspection.manifest.counts.savedSearches,
                    hasSettings = data?.settings != null,
                    hasAppPrefs = inspection.legacyData?.prefs?.isNotEmpty() == true,
                    archivedVideos = inspection.manifest.counts.mediaFiles
                )
            } else {
                BackupFormat.summarize(read(uri, password))
            }
        }

    /** True for a format-2 archive (plain header entry, or MVLBAK2E encrypted). */
    private fun isFormat2(uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { raw ->
            val input = java.io.BufferedInputStream(raw)
            input.mark(8)
            val head = ByteArray(8)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
            if (BackupArchive.isEncryptedFormat2(head.copyOf(read))) return@use true
            input.reset()
            if (read >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) {
                java.util.zip.ZipInputStream(input).use { zip ->
                    zip.nextEntry?.name == BackupArchive.HEADER_ENTRY
                }
            } else false
        } ?: false
    }.getOrDefault(false)

    /**
     * Reads every backup format this app has ever written:
     * - a full ZIP archive (metadata.json first + media/…) — this app's "with videos"
     *   backup and the archives made by build 1.0.249;
     * - "MVLPLN01" + JSON (password-free, build 1.0.249);
     * - "MVLBAK01" encrypted — built-in key, then [password], then a password an older
     *   version remembered for automatic backups. Throws [BackupPasswordRequiredException]
     *   when none opens it, so the screen can ask for it;
     * - bare JSON.
     */
    private fun read(uri: Uri, password: String?): BackupData {
        // Materialise streaming to a temp file first, so no format ever
        // loads the whole backup into memory.
        val tmp = materialize(uri)
        try {
            val magic = BackupArchive.sniffMagic(tmp)
            return when {
                magic.size >= 2 && magic[0] == 'P'.code.toByte() &&
                    magic[1] == 'K'.code.toByte() -> ZipFile(tmp).use { zip ->
                    val entry = zip.getEntry(BackupArchive.ORIGINAL_METADATA_ENTRY)
                        ?: throw IllegalArgumentException(
                            "Backup archive has no ${BackupArchive.ORIGINAL_METADATA_ENTRY}"
                        )
                    zip.getInputStream(entry).bufferedReader(Charsets.UTF_8)
                        .use { BackupFormat.fromJson(gson, it) }
                }
                BackupArchive.isPlainFormat(magic) ->
                    FileInputStream(tmp).use { input ->
                        input.skip(BackupArchive.PLAIN_MAGIC.size.toLong())
                        BackupFormat.fromJson(
                            gson,
                            java.io.BufferedReader(
                                java.io.InputStreamReader(input, Charsets.UTF_8)
                            )
                        )
                    }
                BackupArchive.isLegacyFormat1(magic) -> {
                    val plain = File(
                        storageManager.backupsDir,
                        ".legacy-" + UUID.randomUUID() + ".json"
                    )
                    try {
                        try {
                            BackupArchive.decryptLegacyToFile(tmp, password, plain)
                        } catch (e: BackupPasswordRequiredException) {
                            val stored = legacyAutoBackupPassword()
                            if (stored.isNullOrEmpty() || stored == password) throw e
                            BackupArchive.decryptLegacyToFile(tmp, stored, plain)
                        }
                        plain.bufferedReader(Charsets.UTF_8).use {
                            BackupFormat.fromJson(gson, it)
                        }
                    } finally {
                        plain.delete()
                    }
                }
                magic.firstOrNull { !it.toInt().toChar().isWhitespace() } ==
                    '{'.code.toByte() ->
                    tmp.bufferedReader(Charsets.UTF_8).use {
                        BackupFormat.fromJson(gson, it)
                    }
                else -> throw IllegalArgumentException("Unsupported backup format")
            }
        } finally {
            tmp.delete()
        }
    }

    /** The password an older version stored for its encrypted automatic backups, if any. */
    private fun legacyAutoBackupPassword(): String? = runCatching {
        val master = androidx.security.crypto.MasterKey.Builder(context)
            .setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM).build()
        androidx.security.crypto.EncryptedSharedPreferences.create(
            context, "mvl_backup_secure", master,
            androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        ).getString("password", null)
    }.getOrNull()

    private fun ByteArray.startsWith(prefix: ByteArray) =
        size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)

    // ---- Full archive (data + the media files themselves) ----

    /** What a full archive contains. */
    data class ArchiveSummary(val videos: Int, val archivedVideos: Int, val missingVideos: Int, val mediaBytes: Long)

    /**
     * Streams a FULL backup — everything in a data backup plus the video files and
     * covers — as a ZIP into [output] (a file the user picked, so size isn't limited
     * by app storage). Restoring it on a new phone brings the clips back too.
     */
    suspend fun writeFullArchive(
        output: java.io.OutputStream,
        onProgress: BackupProgressCallback? = null
    ): ArchiveSummary = withContext(Dispatchers.IO) {
        val base = snapshotData(BackupNaming.Kind.MANUAL)
        val refs = LinkedHashMap<String, MediaRef>()
        val sourceByHash = LinkedHashMap<String, String>()
        var missing = 0
        fun add(key: String, path: String?, kind: String, countMissing: Boolean) {
            val p = path?.takeIf { it.isNotBlank() && !it.startsWith("http") }
            val hashed = p?.let { runCatching { hashSource(it) }.getOrNull() }
            if (hashed == null) { if (countMissing) missing++; return }
            val (size, sha) = hashed
            refs[key] = MediaRef("media/$sha", size, sha, p.substringAfterLast('/'), kind)
            sourceByHash.putIfAbsent(sha, p)
        }
        base.videos.forEach { v ->
            if (!v.isLinkOnly) add("video:${v.id}", v.localPath, "video", countMissing = true)
            add("thumbnail:${v.id}", v.thumbnailPath, "thumbnail", countMissing = false)
        }
        val data = base.copy(mediaFiles = refs)
        val totalBytes = refs.values.distinctBy { it.sha256 }.sumOf { it.size }
        var doneBytes = 0L
        var doneItems = 0
        onProgress?.invoke(
            BackupProgress(
                "export", 0, totalBytes, "انتظر لحظات…",
                completedItems = 0, totalItems = sourceByHash.size
            )
        )
        java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(output)).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.putNextEntry(java.util.zip.ZipEntry(BackupArchive.ORIGINAL_METADATA_ENTRY))
            val writer = java.io.BufferedWriter(
                java.io.OutputStreamWriter(zip, Charsets.UTF_8)
            )
            gson.toJson(data, writer)
            writer.flush()
            zip.closeEntry()
            for ((sha, path) in sourceByHash) {
                zip.putNextEntry(java.util.zip.ZipEntry("media/$sha"))
                val baseBytes = doneBytes
                openSource(path).use { input ->
                    val (size, _) = BackupArchive.copyWithHash(input, zip) { copied ->
                        onProgress?.invoke(
                            BackupProgress(
                                "export", baseBytes + copied, totalBytes,
                                path.substringAfterLast('/'),
                                completedItems = doneItems,
                                totalItems = sourceByHash.size,
                                currentName = path.substringAfterLast('/'),
                                currentItemNumber = doneItems + 1,
                                currentCompletedBytes = copied,
                                currentTotalBytes = refs.values
                                    .firstOrNull { it.sha256 == sha }?.size
                                    ?.coerceAtLeast(copied) ?: copied
                            )
                        )
                    }
                    doneBytes += size
                }
                zip.closeEntry()
                doneItems++
                onProgress?.invoke(
                    BackupProgress(
                        "export", doneBytes, totalBytes,
                        path.substringAfterLast('/'),
                        completedItems = doneItems,
                        totalItems = sourceByHash.size,
                        currentName = path.substringAfterLast('/'),
                        currentItemNumber = doneItems,
                        currentCompletedBytes = refs.values
                            .firstOrNull { it.sha256 == sha }?.size ?: 0,
                        currentTotalBytes = refs.values
                            .firstOrNull { it.sha256 == sha }?.size ?: 0
                    )
                )
            }
        }
        ArchiveSummary(
            videos = base.videos.size,
            archivedVideos = refs.keys.count { it.startsWith("video:") },
            missingVideos = missing,
            mediaBytes = refs.values.filter { it.kind == "video" }.distinctBy { it.sha256 }.sumOf { it.size }
        )
    }

    private fun openSource(path: String): java.io.InputStream =
        if (path.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(path)) ?: error("Cannot open $path")
        } else File(path.removePrefix("file://")).inputStream()

    private fun hashSource(path: String): Pair<Long, String> {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var size = 0L
        openSource(path).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf); if (n < 0) break
                md.update(buf, 0, n); size += n
            }
        }
        require(size > 0) { "empty" }
        return size to md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Pulls the media files the restored clips need out of a full archive: only for
     * clips whose file is NOT already on this device. Each file is checked (size +
     * SHA-256) and written under a fresh app-owned name; archive paths are never used
     * as file paths. On any failure every file written here is deleted and the
     * restore stops before the database is touched.
     * @return backup video/cover path → new local path.
     */
    private fun extractMedia(uri: Uri, data: BackupData): Map<String, String> {
        if (data.mediaFiles.isEmpty()) return emptyMap()
        // entryName → keys needing it
        val wanted = HashMap<String, MutableList<Pair<String, MediaRef>>>()
        for (v in data.videos) {
            if (!v.isLinkOnly && v.localPath.isNotBlank() && !mediaExists(v.localPath)) {
                data.mediaFiles["video:${v.id}"]?.let { wanted.getOrPut(it.entryName) { ArrayList() } += v.localPath to it }
            }
            val thumb = v.thumbnailPath
            if (thumb != null && thumb.startsWith("/") && !File(thumb).exists()) {
                data.mediaFiles["thumbnail:${v.id}"]?.let { wanted.getOrPut(it.entryName) { ArrayList() } += thumb to it }
            }
        }
        if (wanted.isEmpty()) return emptyMap()
        val written = ArrayList<File>()
        val result = HashMap<String, String>()
        try {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                java.util.zip.ZipInputStream(java.io.BufferedInputStream(raw)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val users = wanted[entry.name]
                        if (users != null) {
                            val ref = users.first().second
                            val ext = ref.originalName.substringAfterLast('.', "").take(5).lowercase()
                                .takeIf { it.matches(Regex("[a-z0-9]+")) } ?: if (ref.kind == "video") "mp4" else "jpg"
                            val dir = if (ref.kind == "thumbnail") storageManager.thumbnailsDir else storageManager.videosDir
                            val out = File(dir, "restored_${ref.sha256.take(16)}_${System.nanoTime()}.$ext")
                            written += out
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            var size = 0L
                            out.outputStream().use { o ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    val n = zip.read(buf); if (n < 0) break
                                    o.write(buf, 0, n); md.update(buf, 0, n); size += n
                                }
                            }
                            val sha = md.digest().joinToString("") { "%02x".format(it) }
                            check(size == ref.size && sha == ref.sha256) { "Damaged media in backup: ${ref.originalName}" }
                            users.forEach { (oldPath, _) -> result[oldPath] = out.absolutePath }
                        }
                        entry = zip.nextEntry
                    }
                }
            } ?: error("Cannot read backup file")
        } catch (t: Throwable) {
            written.forEach { runCatching { it.delete() } }
            throw t
        }
        return result
    }

    /**
     * Restores [uri] with the baseline EXACT semantics, whichever format
     * it is: original ids, one transaction, clips added after the backup
     * kept, safety copy first (refused if it cannot be written),
     * preferences and language carried back, no duplicates on a second
     * restore. Format-2 archives are validated (hashes verified) and
     * their media extracted/located the same way.
     *
     * The trial merge restore — diff preview, dated pre-restore full
     * backup, progress counter, background service, undo journal — is
     * [restoreFull]; the Settings restore journey uses that path.
     */
    suspend fun restore(
        uri: Uri,
        password: String? = null,
        makeSafetyBackup: Boolean = true,
        applyLocaleNow: Boolean = false
    ): ExactRestoreResult = withContext(Dispatchers.IO) {
        synchronized(this@BackupManager) {
            if (restoring) throw BackupException("A restore is already running")
            restoring = true
        }
        try {
            if (isFormat2(uri)) {
                restoreExactFormat2(uri, password, makeSafetyBackup, applyLocaleNow)
            } else {
                val data = read(uri, password)
                applyExactRestore(
                    data = data,
                    extracted = extractMedia(uri, data),
                    downloads = null,
                    sensitiveIncluded = true,
                    summary = BackupFormat.summarize(data),
                    makeSafetyBackup = makeSafetyBackup,
                    applyLocaleNow = applyLocaleNow
                )
            }
        } finally {
            synchronized(this@BackupManager) { restoring = false }
        }
    }

    /** Exact restore of a format-2 archive (validated before any touch). */
    private suspend fun restoreExactFormat2(
        uri: Uri,
        password: String?,
        makeSafetyBackup: Boolean,
        applyLocaleNow: Boolean
    ): ExactRestoreResult {
        val tmp = materialize(uri)
        val copiedFiles = mutableListOf<File>()
        try {
            return prepare(tmp, password, null).use { prepared ->
                val inspection = prepared.inspection
                val dataV2 = inspection.data
                    ?: throw BackupException("Backup carries no data")
                val extras = inspection.legacyData
                val data = BackupData(
                    version = inspection.manifest.formatVersion,
                    exportedAt = inspection.manifest.createdAt,
                    videos = dataV2.videos,
                    folders = dataV2.folders,
                    settings = dataV2.settings,
                    playlists = dataV2.playlists,
                    playlistVideos = dataV2.playlistVideos,
                    savedSearches = dataV2.savedSearches,
                    prefs = extras?.prefs ?: emptyMap(),
                    appLocales = extras?.appLocales,
                    kind = inspection.manifest.kind,
                    appVersion = extras?.appVersion
                )
                // Media the archive carries for clips whose file is not on
                // this device; rows it does not carry are located on the
                // device when possible, else kept and counted missing
                // (exact semantics: a row is never dropped for a lost file).
                val mediaByVideo = inspection.manifest.entries
                    .filter { it.role == "media" && it.videoId != null }
                    .associateBy { it.videoId!! }
                val coverByVideo = inspection.manifest.entries
                    .filter { it.role == "cover" && it.videoId != null }
                    .associateBy { it.videoId!! }
                val extracted = HashMap<String, String>()
                val zip = prepared.plainZip?.let { ZipFile(it) }
                try {
                    for (video in data.videos) {
                        if (!video.isLinkOnly && video.localPath.isNotBlank() &&
                            !mediaExists(video.localPath)
                        ) {
                            val record = mediaByVideo[video.id]
                            if (zip != null && record != null) {
                                val dest = extractEntry(
                                    zip, record, storageManager.videosDir, "restored"
                                )
                                if (dest.second) copiedFiles += dest.first
                                extracted[video.localPath] = dest.first.absolutePath
                            } else {
                                locateAndCopyMedia(video)?.let { dest ->
                                    copiedFiles += dest
                                    extracted[video.localPath] = dest.absolutePath
                                }
                            }
                        }
                        val thumb = video.thumbnailPath
                        if (thumb != null && thumb.startsWith("/") && !File(thumb).exists()) {
                            val record = coverByVideo[video.id]
                            if (zip != null && record != null) {
                                val dest = extractEntry(
                                    zip, record, storageManager.thumbnailsDir,
                                    "restored_cover"
                                )
                                if (dest.second) copiedFiles += dest.first
                                extracted[thumb] = dest.first.absolutePath
                            }
                        }
                    }
                } finally {
                    zip?.close()
                }
                applyExactRestore(
                    data = data,
                    extracted = extracted,
                    downloads = dataV2.downloads,
                    sensitiveIncluded = inspection.manifest.sensitiveIncluded,
                    summary = BackupSummary(
                        exportedAt = inspection.manifest.createdAt,
                        version = inspection.manifest.formatVersion,
                        videos = inspection.manifest.counts.videos,
                        categories = data.videos
                            .mapNotNull {
                                it.category?.trim()?.lowercase()
                                    ?.takeIf(String::isNotEmpty)
                            }
                            .toSet().size,
                        folders = inspection.manifest.counts.folders,
                        playlists = inspection.manifest.counts.playlists,
                        savedSearches = inspection.manifest.counts.savedSearches,
                        hasSettings = data.settings != null,
                        hasAppPrefs = data.prefs.isNotEmpty(),
                        archivedVideos = inspection.manifest.counts.mediaFiles
                    ),
                    makeSafetyBackup = makeSafetyBackup,
                    applyLocaleNow = applyLocaleNow
                )
            }
        } catch (e: Exception) {
            copiedFiles.forEach { runCatching { it.delete() } }
            throw e
        } finally {
            tmp.delete()
        }
    }

    /**
     * Applies an exact restore of already-read [data]. Never leaves a half-restored library: everything is
     * written in one transaction, the current state is saved first (the restore is
     * refused if that safety copy can't be written), and nothing created after the
     * backup is lost — see [RestorePlanner].
     */
    private suspend fun applyExactRestore(
        data: BackupData,
        extracted: Map<String, String>,
        downloads: List<DownloadEntity>?,
        sensitiveIncluded: Boolean,
        summary: BackupSummary,
        makeSafetyBackup: Boolean = true,
        applyLocaleNow: Boolean = false
    ): ExactRestoreResult = withContext(Dispatchers.IO) {
        // 1) Safety copy of what we're about to replace. If the library has anything
        //    in it and the copy can't be written, stop: never replace without undo.
        val safety = if (makeSafetyBackup && !isLibraryEmpty()) {
            safetyBackup(BackupNaming.Kind.SAFETY)?.name
                ?: throw IllegalStateException("Could not save a safety copy first — restore cancelled")
        } else null

        val current = database.videoDao().getAllOnce()
        val currentFolders = database.folderDao().getAllOnce()
        val currentPlaylists = database.playlistDao().getAllPlaylistsOnce()
        val currentRefs = database.playlistDao().getAllRefsOnce()
        val currentSearches = database.savedSearchDao().getAllOnce()
        val currentSettings = database.settingsDao().get()
        val rawPlan = RestorePlanner.plan(data, current, currentFolders, currentPlaylists, currentSearches)

        // Media extracted/located for clips whose file isn't on this device.
        val plan = if (extracted.isEmpty()) rawPlan else rawPlan.copy(videos = rawPlan.videos.map { v ->
            v.copy(
                localPath = extracted[v.localPath] ?: v.localPath,
                thumbnailPath = v.thumbnailPath?.let { extracted[it] ?: it }
            )
        })

        // 2) Replace + merge atomically.
        database.withTransaction {
            database.playlistDao().deleteAllRefs()
            database.playlistDao().deleteAllPlaylists()
            database.savedSearchDao().deleteAll()
            database.videoDao().deleteAll()
            database.folderDao().deleteAll()

            database.folderDao().insertAll(data.folders)
            val folderMap = HashMap<Long, Long>()
            for (f in plan.extraFolders) folderMap[f.id] = database.folderDao().insert(f.copy(id = 0))

            database.videoDao().insertAll(plan.videos)
            val videoMap = HashMap<Long, Long>(plan.backupVideoIdFor)
            for (c in plan.keptFromCurrent) {
                val folder = RestorePlanner.folderTarget(c.folderId, currentFolders, data.folders, folderMap)
                videoMap[c.id] = database.videoDao().insert(c.copy(id = 0, folderId = folder))
            }

            database.playlistDao().insertPlaylists(data.playlists)
            database.playlistDao().insertRefs(plan.playlistVideos)
            for (pl in plan.extraPlaylists) {
                val newId = database.playlistDao().insert(pl.copy(id = 0))
                val refs = currentRefs.filter { it.playlistId == pl.id }.mapNotNull { r ->
                    videoMap[r.videoId]?.let { r.copy(id = 0, playlistId = newId, videoId = it) }
                }
                database.playlistDao().insertRefs(refs)
            }

            database.savedSearchDao().insertAll(data.savedSearches)
            plan.extraSearches.forEach { database.savedSearchDao().insert(it.copy(id = 0)) }

            if (downloads == null) {
                // Baseline payloads carry no downloads: keep the current
                // history, following clips to their new ids.
                for (d in database.downloadDao().getAllOnce()) {
                    val old = d.videoId ?: continue
                    val now = videoMap[old]
                    if (now != old) database.downloadDao().setVideoId(d.id, now)
                }
            } else {
                // Format-2 payloads carry downloads: restore them exactly,
                // remapping clip ids (kept-newer clips keep their history
                // only through the backup's own rows, as with every table).
                for (d in database.downloadDao().getAllOnce()) {
                    database.downloadDao().delete(d)
                }
                val planVideoIds = plan.videos.map { it.id }.toSet()
                for (d in downloads) {
                    database.downloadDao().insert(
                        d.copy(
                            videoId = d.videoId?.let { id ->
                                videoMap[id] ?: id.takeIf { it in planVideoIds }
                            },
                            destPath = d.destPath?.let { extracted[it] ?: it }
                        )
                    )
                }
            }

            data.settings?.let { restored ->
                val row = mergeSettings(restored, currentSettings, sensitiveIncluded)
                database.settingsDao().insert(row)
                database.settingsDao().update(row)
            }
        }

        // 3) App preferences outside the database.
        restorePrefs(data)
        if (applyLocaleNow) applyLocales(data.appLocales)

        val missing = plan.videos.count { v -> !v.isLinkOnly && v.localPath.isNotBlank() && !mediaExists(v.localPath) }
        ExactRestoreResult(summary, plan.keptFromCurrent.size, missing, safety, data.appLocales)
    }


    /** Local paths and SAF content:// URIs (clips saved to a chosen folder) alike. */
    private fun mediaExists(path: String): Boolean = runCatching {
        if (path.startsWith("content://")) {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(context, Uri.parse(path))?.exists() == true
        } else File(path).exists()
    }.getOrDefault(true)

    /** Applies the app language (posted to the main thread). */
    fun applyLocales(tags: String?) {
        tags ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                    if (tags.isBlank()) androidx.core.os.LocaleListCompat.getEmptyLocaleList()
                    else androidx.core.os.LocaleListCompat.forLanguageTags(tags)
                )
            }
        }
    }

    private fun restorePrefs(data: BackupData) {
        for ((name, values) in data.prefs) {
            if (name !in BackupFormat.PREF_FILES) continue // never write outside the whitelist
            val editor = context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE)
                .edit().clear()
            for ((k, v) in BackupFormat.decodePrefs(values)) {
                @Suppress("UNCHECKED_CAST")
                when (v) {
                    is String -> editor.putString(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is Boolean -> editor.putBoolean(k, v)
                    is Set<*> -> editor.putStringSet(k, v as Set<String>)
                }
            }
            editor.commit()
        }
    }

    private fun hasFolderPermission(uri: String): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri.toString() == uri && it.isWritePermission
        }

    private fun rotateLocal(kind: BackupNaming.Kind, keep: Int) {
        // Only files this kind actually writes: BackupNaming.kindOf calls
        // every unknown in-app .mvlbak MANUAL, which would let manual
        // rotation delete the parallel / pre-restore / full backups.
        val prefixes = when (kind) {
            BackupNaming.Kind.MANUAL ->
                listOf(BackupNaming.MANUAL_PREFIX, BackupNaming.AUTO_PREFIX)
            BackupNaming.Kind.SAFETY -> listOf(BackupNaming.SAFETY_PREFIX)
            BackupNaming.Kind.UPDATE -> listOf(BackupNaming.UPDATE_PREFIX)
            BackupNaming.Kind.AUTO -> listOf(BackupNaming.AUTO_PREFIX)
        }
        val all = localBackups().map { it.name to it.lastModified() }
        val inApp = all.filter { (name, _) -> prefixes.any { name.startsWith(it) } }
        inApp.sortedByDescending { BackupNaming.timestampOf(it.first) ?: it.second }
            .drop(keep)
            .forEach { runCatching { File(storageManager.backupsDir, it.first).delete() } }
    }


    /**
     * Parses format-2 `data.json`, overlaying every row on the CURRENT
     * (DB v18) entity defaults exactly like [BackupFormat.fromJson] does
     * for baseline payloads: a backup written by the older trial (DB v15)
     * lacks newer Video/Settings columns, and Gson would leave those
     * non-null fields null. Also returns the preferences/language extras
     * as a [BackupData] carrier (null when the archive has none).
     */
    private fun parseBackupDataV2(reader: java.io.Reader): Pair<BackupDataV2, BackupData?> {
        val root = JsonParser.parseReader(reader).asJsonObject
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
        fixed.add("videos", list("videos", gson.toJsonTree(
            VideoEntity(title = "", localPath = "", source = "other", createdDate = 0)
        ).asJsonObject))
        fixed.add("folders", list("folders", gson.toJsonTree(
            FolderEntity(name = "", createdDate = 0)
        ).asJsonObject))
        fixed.add("playlists", list("playlists", gson.toJsonTree(
            PlaylistEntity(name = "", createdDate = 0)
        ).asJsonObject))
        fixed.add("playlistVideos", list("playlistVideos", gson.toJsonTree(
            PlaylistVideoEntity(playlistId = 0, videoId = 0, position = 0)
        ).asJsonObject))
        fixed.add("downloads", list("downloads", gson.toJsonTree(
            DownloadEntity(
                title = "", source = "", sourceUrl = "", status = "", downloadDate = 0
            )
        ).asJsonObject))
        fixed.add("savedSearches", list("savedSearches", gson.toJsonTree(
            SavedSearchEntity(name = "", createdDate = 0)
        ).asJsonObject))
        root.get("settings")?.takeIf { it.isJsonObject }?.let {
            fixed.add(
                "settings",
                overlay(gson.toJsonTree(SettingsEntity()).asJsonObject, it.asJsonObject)
            )
        }
        val data = gson.fromJson(fixed, BackupDataV2::class.java)
            ?: throw BackupException("Corrupt backup: empty data.json")
        val prefs = root.get("prefs")?.takeIf { it.isJsonObject }?.let {
            val type = object :
                com.google.gson.reflect.TypeToken<Map<String, Map<String, PrefValue>>>() {}.type
            runCatching { gson.fromJson<Map<String, Map<String, PrefValue>>>(it, type) }
                .getOrNull()
        } ?: emptyMap()
        val locales = root.get("appLocales")?.takeIf { it.isJsonPrimitive }?.asString
        val extras = if (prefs.isEmpty() && locales == null) null else BackupData(
            exportedAt = 0,
            videos = data.videos,
            folders = data.folders,
            settings = data.settings,
            playlists = data.playlists,
            playlistVideos = data.playlistVideos,
            savedSearches = data.savedSearches,
            prefs = prefs,
            appLocales = locales,
            kind = root.get("kind")?.takeIf { it.isJsonPrimitive }?.asString,
            appVersion = root.get("appVersion")?.takeIf { it.isJsonPrimitive }?.asString
        )
        return data to extras
    }

    companion object {
        const val PARALLEL_NAME = "parallel_backup.mvlbak"
        private const val JOURNAL_NAME = "last_restore_journal.json"

        /**
         * Built-in passphrase for password-free baseline backups. It keeps
         * the file from being plain text, but is not a secret from anyone
         * with the app — the point is convenience, not secrecy. Same value
         * as [BackupArchive.BUILTIN_PASSPHRASE].
         */
        const val DEFAULT_PASSWORD = "mvl-default-backup-key-v1"

        private const val KEEP_MANUAL_LOCAL = 10
        private const val KEEP_SAFETY = 3
        private const val KEEP_UPDATE = 2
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
