package com.myvideolibrary.app.data.backup

import android.net.Uri
import com.google.gson.Gson
import com.myvideolibrary.app.data.local.AppDatabase
import androidx.room.withTransaction
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.util.StorageManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.security.spec.KeySpec
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/** An encrypted backup that none of the known passwords opens — ask the user. */
class BackupPasswordRequiredException : IllegalArgumentException("This backup is protected by a password")

/** Outcome of a restore, shown to the user. */
data class RestoreResult(
    val summary: BackupSummary,
    /** Clips added after the backup was taken that were kept (not dropped). */
    val keptNewer: Int,
    /** Restored clips whose media file is not on this device (e.g. after a reinstall). */
    val missingFiles: Int,
    /** A backup of the library as it was just before this restore. */
    val safetyBackup: String?,
    /**
     * App language to apply (BCP-47 tags, "" = system), or null to leave it. Applied
     * by the caller right before restarting: changing it mid-restore would recreate
     * the screen and lose the result dialog.
     */
    val appLocales: String? = null
)

/**
 * Local backup and restore of the WHOLE library (see [BackupData]).
 *
 * The payload is JSON encrypted with AES-256-GCM. No password is asked: a fixed
 * built-in passphrase keeps the file from being plain text while backup and
 * restore stay one tap. Files made with a custom password by older versions are
 * still opened when that password is given.
 *
 * Restore is EXACT and SAFE:
 * - the backup replaces the library inside one database transaction (all or
 *   nothing) with the original ids, so folders, playlists and categories link up
 *   exactly as they were — no duplicates when restoring twice;
 * - clips added after the backup are kept, not dropped ([RestorePlanner]);
 * - a safety backup of the current state is written first, so a restore can
 *   itself be undone;
 * - app preferences (theme, audio, boost, player, subscriptions) and the app
 *   language come back too.
 */
@Singleton
class BackupManager @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val database: AppDatabase,
    private val storageManager: StorageManager,
    private val gson: Gson
) {

    /** Snapshot of everything, ready to serialise. */
    private suspend fun snapshot(kind: BackupNaming.Kind): BackupData = BackupData(
        exportedAt = System.currentTimeMillis(),
        videos = database.videoDao().getAllOnce(),
        folders = database.folderDao().getAllOnce(),
        settings = database.settingsDao().get(),
        playlists = database.playlistDao().getAllPlaylistsOnce(),
        playlistVideos = database.playlistDao().getAllRefsOnce(),
        savedSearches = database.savedSearchDao().getAllOnce(),
        prefs = BackupFormat.PREF_FILES.associateWith { name ->
            BackupFormat.encodePrefs(
                context.getSharedPreferences(name, android.content.Context.MODE_PRIVATE).all
            )
        }.filterValues { it.isNotEmpty() },
        appLocales = runCatching {
            androidx.appcompat.app.AppCompatDelegate.getApplicationLocales().toLanguageTags()
        }.getOrNull(),
        kind = kind.name.lowercase(),
        appVersion = com.myvideolibrary.app.BuildConfig.VERSION_NAME
    )

    /** Builds the encrypted backup payload (used for both file and folder exports). */
    suspend fun exportBytes(
        kind: BackupNaming.Kind = BackupNaming.Kind.AUTO,
        password: String = DEFAULT_PASSWORD
    ): ByteArray = withContext(Dispatchers.IO) {
        encrypt(BackupFormat.toJson(gson, snapshot(kind)).toByteArray(Charsets.UTF_8), password)
    }

    /** Writes a manual backup into the app's backups folder and returns it. */
    suspend fun export(password: String = DEFAULT_PASSWORD): File = withContext(Dispatchers.IO) {
        val encrypted = exportBytes(BackupNaming.Kind.MANUAL, password)
        val outFile = File(
            storageManager.backupsDir,
            BackupNaming.name(BackupNaming.Kind.MANUAL, System.currentTimeMillis())
        )
        outFile.writeBytes(encrypted)
        rotateLocal(BackupNaming.Kind.MANUAL, KEEP_MANUAL_LOCAL)
        outFile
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
                f.writeBytes(exportBytes(kind))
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

    /** Reads [uri] and describes it (date, counts) without changing anything. */
    suspend fun readSummary(uri: Uri, password: String? = null): BackupSummary =
        withContext(Dispatchers.IO) { BackupFormat.summarize(read(uri, password)) }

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
        context.contentResolver.openInputStream(uri)?.use { raw ->
            val input = java.io.BufferedInputStream(raw)
            input.mark(8)
            val first = input.read(); val second = input.read()
            input.reset()
            if (first == 'P'.code && second == 'K'.code) {
                java.util.zip.ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null && entry.name != MANIFEST_ENTRY) entry = zip.nextEntry
                    entry ?: throw IllegalArgumentException("Backup archive has no $MANIFEST_ENTRY")
                    return BackupFormat.fromJson(gson, String(zip.readBytes(), Charsets.UTF_8))
                }
            }
            val bytes = input.readBytes()
            val json: ByteArray = when {
                bytes.startsWith(PLAIN_MAGIC) -> bytes.copyOfRange(PLAIN_MAGIC.size, bytes.size)
                bytes.startsWith(MAGIC) -> {
                    val candidates = listOfNotNull(DEFAULT_PASSWORD, password, legacyAutoBackupPassword())
                        .distinct()
                    candidates.firstNotNullOfOrNull { pw -> runCatching { decrypt(bytes, pw) }.getOrNull() }
                        ?: throw BackupPasswordRequiredException()
                }
                bytes.firstOrNull { !it.toInt().toChar().isWhitespace() } == '{'.code.toByte() -> bytes
                else -> throw IllegalArgumentException("Unsupported backup format")
            }
            return BackupFormat.fromJson(gson, String(json, Charsets.UTF_8))
        } ?: throw IllegalArgumentException("Cannot read backup file")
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
    suspend fun writeFullArchive(output: java.io.OutputStream): ArchiveSummary = withContext(Dispatchers.IO) {
        val base = snapshot(BackupNaming.Kind.MANUAL)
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
        java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(output)).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry(MANIFEST_ENTRY))
            zip.write(BackupFormat.toJson(gson, data).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for ((sha, path) in sourceByHash) {
                zip.putNextEntry(java.util.zip.ZipEntry("media/$sha"))
                openSource(path).use { it.copyTo(zip, 256 * 1024) }
                zip.closeEntry()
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
     * Restores [uri] exactly. Never leaves a half-restored library: everything is
     * written in one transaction, the current state is saved first (the restore is
     * refused if that safety copy can't be written), and nothing created after the
     * backup is lost — see [RestorePlanner].
     */
    suspend fun restore(
        uri: Uri,
        password: String? = null,
        makeSafetyBackup: Boolean = true,
        applyLocaleNow: Boolean = false
    ): RestoreResult = withContext(Dispatchers.IO) {
        val data = read(uri, password)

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

        // Media inside a full archive for clips whose file isn't on this device.
        val extracted = extractMedia(uri, data)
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

            // Download history points at clip ids: follow the clips to their new ids.
            for (d in database.downloadDao().getAllOnce()) {
                val old = d.videoId ?: continue
                val now = videoMap[old]
                if (now != old) database.downloadDao().setVideoId(d.id, now)
            }

            data.settings?.let { restored ->
                // The save-folder permission belongs to the device it was granted on;
                // keep this device's choice unless the backup's folder is usable here.
                val path = restored.storagePath?.takeIf(::hasFolderPermission)
                    ?: currentSettings?.storagePath
                // A backup that left security secrets out (e.g. archives from build
                // 1.0.249 omit category passwords) must not erase the ones on this phone.
                val row = restored.copy(
                    id = SettingsEntity.SINGLETON_ID,
                    storagePath = path,
                    categoryPasswords = restored.categoryPasswords ?: currentSettings?.categoryPasswords,
                    manageCategoriesPassword = restored.manageCategoriesPassword
                        ?: currentSettings?.manageCategoriesPassword,
                    privateVaultPassword = restored.privateVaultPassword ?: currentSettings?.privateVaultPassword
                )
                database.settingsDao().insert(row)
                database.settingsDao().update(row)
            }
        }

        // 3) App preferences outside the database.
        restorePrefs(data)
        if (applyLocaleNow) applyLocales(data.appLocales)

        val missing = plan.videos.count { v -> !v.isLinkOnly && v.localPath.isNotBlank() && !mediaExists(v.localPath) }
        RestoreResult(BackupFormat.summarize(data), plan.keptFromCurrent.size, missing, safety, data.appLocales)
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
        val all = localBackups().map { it.name to it.lastModified() }
        val inApp = all.filter { BackupNaming.kindOf(it.first, inAppStorage = true) == kind }
        inApp.sortedByDescending { BackupNaming.timestampOf(it.first) ?: it.second }
            .drop(keep)
            .forEach { runCatching { File(storageManager.backupsDir, it.first).delete() } }
    }

    // ---- Crypto ----

    private fun encrypt(plain: ByteArray, password: String): ByteArray {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val cipherText = cipher.doFinal(plain)

        // Layout: MAGIC | salt | iv | cipherText
        return MAGIC + salt + iv + cipherText
    }

    private fun decrypt(data: ByteArray, password: String): ByteArray {
        require(data.size > MAGIC.size + SALT_LEN + IV_LEN) { "Corrupt backup" }
        require(data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "Not a valid backup" }

        var offset = MAGIC.size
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
        /**
         * Built-in passphrase for password-free backups. It keeps the backup file
         * from being plain text (and keeps the format unchanged), but is not a
         * secret from anyone with the app — the point is convenience, not secrecy.
         */
        const val DEFAULT_PASSWORD = "mvl-default-backup-key-v1"

        private const val KEEP_MANUAL_LOCAL = 10
        private const val KEEP_SAFETY = 3
        private const val KEEP_UPDATE = 2

        private const val MANIFEST_ENTRY = "metadata.json"
        private val PLAIN_MAGIC = "MVLPLN01".toByteArray(Charsets.US_ASCII)

        private val MAGIC = "MVLBAK01".toByteArray(Charsets.US_ASCII)
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val SALT_LEN = 16
        private const val IV_LEN = 12
        private const val TAG_BITS = 128
        private const val KEY_BITS = 256
        private const val PBKDF2_ITERS = 120_000
    }
}
