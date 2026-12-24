package com.myvideolibrary.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.InvalidationTracker
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.myvideolibrary.app.data.local.AppDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Singleton

/**
 * Automatic backups, in three independent layers:
 *
 * 1. **Parallel backup** — one single full archive
 *    ([BackupManager.parallelBackupFile]) in app-private storage, rewritten
 *    atomically over itself after every data change. [startParallelWatch]
 *    observes all tables through Room's invalidation tracker, so any edit
 *    schedules a rewrite; [onDataChanged] is the manual hook for non-DB
 *    changes. Writes are debounced and coalesced, and defer while a
 *    restore is applying. Plain public tier (no sensitive fields) because
 *    it never leaves app-private storage; Settings can turn it off with
 *    [setParallelEnabled].
 *
 * 2. **External folder backup** — a daily [AutoBackupWorker], an on-demand
 *    [backupNow] and a shortly-after-close [scheduleSoon] write a REAL full
 *    archive (media files included) to a **user-chosen external folder**
 *    (SAF tree), which survives uninstalling or clearing the app. No
 *    password is required; when one is set the archive is AES-256-GCM
 *    encrypted and includes sensitive settings. One automatic backup per
 *    day (latest state wins), newest [KEEP] kept, manual copies rotated
 *    separately. An empty library never replaces a real backup, and
 *    [autoRestoreIfEmpty] self-heals a wiped library from the newest
 *    backup in the folder.
 *
 * 3. **Media mirror** — copies of the clip files themselves in the folder's
 *    [MIRROR_DIR], so a reinstall can bring them back ([recoverFromMirror])
 *    even from a metadata-only baseline backup.
 *
 * Config lives in ordinary prefs; the optional password in
 * [EncryptedSharedPreferences]. Losing it only means re-entering it.
 */
@Singleton
class AutoBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupManager: BackupManager,
    private val videoDao: com.myvideolibrary.app.data.local.dao.VideoDao,
    private val database: AppDatabase
) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val secure by lazy {
        runCatching {
            val master = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                context, SECURE_PREFS, master,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrNull()
    }

    val isEnabled: Boolean get() = prefs.getBoolean(K_ENABLED, false)
    val folderUri: Uri? get() = prefs.getString(K_TREE, null)?.let(Uri::parse)
    val lastBackupAt: Long get() = prefs.getLong(K_LAST, 0L)
    val lastResult: String? get() = prefs.getString(K_RESULT, null)
    /** Clips stored inside the app that already have a copy in the backup folder / all of them. */
    val mediaSafe: Int get() = prefs.getInt(K_MEDIA_SAFE, -1)
    val mediaTotal: Int get() = prefs.getInt(K_MEDIA_TOTAL, -1)
    /** True when external backups are encrypted with a user password. */
    val hasPassword: Boolean get() = !password().isNullOrEmpty()

    // ---- parallel backup state ----
    val isParallelEnabled: Boolean get() = prefs.getBoolean(K_PARALLEL, true)
    val parallelBackupFile: File get() = backupManager.parallelBackupFile()
    val lastParallelAt: Long
        get() = parallelBackupFile.takeIf { it.isFile }?.lastModified() ?: 0L
    val lastParallelResult: String? get() = prefs.getString(K_PARALLEL_RESULT, null)

    /** Live counter for the external-folder backup (in-app + background). */
    private val _backupProgress = MutableStateFlow<BackupProgress?>(null)
    val backupProgress: StateFlow<BackupProgress?> = _backupProgress.asStateFlow()

    /** Live counter for the single parallel backup rewrite. */
    private val _parallelProgress = MutableStateFlow<BackupProgress?>(null)
    val parallelProgress: StateFlow<BackupProgress?> =
        _parallelProgress.asStateFlow()

    @Volatile
    private var backupRunning = false
    val isBackupRunning: Boolean get() = backupRunning

    private val parallelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val parallelMutex = Mutex()

    @Volatile
    private var parallelPending = false

    @Volatile
    private var debounceJob: Job? = null

    private var observer: InvalidationTracker.Observer? = null

    /**
     * Starts watching every table; any change rewrites the parallel backup.
     * Call once from `Application.onCreate`. Safe to call repeatedly.
     * Creates the parallel backup immediately if none exists yet.
     */
    fun startParallelWatch() {
        if (observer != null) return
        val obs = object : InvalidationTracker.Observer(
            "videos", "folders", "playlists", "playlist_videos",
            "downloads", "saved_searches", "settings"
        ) {
            override fun onInvalidated(tables: Set<String>) {
                onDataChanged()
            }
        }
        observer = obs
        database.invalidationTracker.addObserver(obs)
        if (isParallelEnabled && !parallelBackupFile.isFile) {
            onDataChanged()
        }
    }

    fun stopParallelWatch() {
        observer?.let { database.invalidationTracker.removeObserver(it) }
        observer = null
        debounceJob?.cancel()
        debounceJob = null
    }

    /** Turns the parallel backup on/off. Turning it on rewrites it now. */
    fun setParallelEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(K_PARALLEL, enabled).apply()
        if (enabled) onDataChanged() else debounceJob?.cancel()
    }

    /**
     * Manual hook: call after any change the DB watcher cannot see (e.g. a
     * media file replaced in place). Debounced and coalesced like DB edits.
     */
    fun onDataChanged() {
        if (!isParallelEnabled) return
        parallelPending = true
        debounceJob?.cancel()
        debounceJob = parallelScope.launch {
            delay(DEBOUNCE_MS)
            rewriteParallel()
        }
    }

    /** Rewrites the parallel backup now (still coalesced with pending edits). */
    suspend fun backupParallelNow(): kotlin.Result<File> {
        parallelPending = true
        return rewriteParallel()
    }

    private suspend fun rewriteParallel(): kotlin.Result<File> =
        parallelMutex.withLock {
            var result: kotlin.Result<File> =
                kotlin.Result.success(parallelBackupFile)
            // Loop so edits that landed during a rewrite get one more pass,
            // and no edit is ever lost.
            while (parallelPending) {
                parallelPending = false
                if (backupManager.isRestoring) {
                    // Wait for the restore to settle; its own table changes
                    // re-trigger us, but do not rely on that alone.
                    parallelPending = true
                    delay(DEBOUNCE_MS)
                    continue
                }
                result = kotlin.runCatching {
                    backupManager.exportParallel { progress ->
                        _parallelProgress.value = progress
                    }.file
                }.onSuccess {
                    prefs.edit()
                        .putString(K_PARALLEL_RESULT, RESULT_OK)
                        .apply()
                }.onFailure { e ->
                    prefs.edit()
                        .putString(K_PARALLEL_RESULT, arabicBackupError(e))
                        .apply()
                }
                _parallelProgress.value = null
                if (result.isFailure) break
            }
            result
        }

    private fun password(): String? =
        runCatching { secure?.getString(K_PASSWORD, null) }.getOrNull()

    /** Turns on automatic backups to [treeUri], keeping any stored password. */
    fun enable(treeUri: Uri) {
        // commit() (synchronous) rather than apply(): on OEMs that kill the process
        // aggressively an async write can be lost before it flushes, so the flag would
        // read back false and the toggle would appear to "turn itself off".
        prefs.edit()
            .putBoolean(K_ENABLED, true)
            .putString(K_TREE, treeUri.toString())
            .commit()
        // Scheduling must never be able to undo the enable: if WorkManager throws, the
        // setting still persists and the daily job is (re)scheduled on next launch.
        runCatching { schedule() }
    }

    /**
     * Turns on automatic backups to [treeUri] with a [password]: empty =
     * plain public tier (and clears any stored password); non-empty
     * encrypts the whole archive and includes sensitive settings fields.
     * Plain [enable] without a password leaves a stored password untouched.
     */
    fun enable(treeUri: Uri, password: String) {
        runCatching {
            if (password.isEmpty()) {
                secure?.edit()?.remove(K_PASSWORD)?.apply()
            } else {
                secure?.edit()?.putString(K_PASSWORD, password)?.apply()
            }
        }
        enable(treeUri)
    }

    fun disable() {
        prefs.edit().putBoolean(K_ENABLED, false).commit()
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
    }

    /**
     * Re-arms the periodic job on launch when the setting is on. Cheap and idempotent
     * ([ExistingPeriodicWorkPolicy.UPDATE]); it recovers from a WorkManager failure that
     * happened during [enable] and from OEMs that drop scheduled work on app update.
     */
    fun ensureScheduledIfEnabled() {
        if (isEnabled) runCatching { schedule() }
    }

    private fun schedule() {
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    /**
     * Self-heal after a wipe: if auto-backup is on and the library is EMPTY but the
     * external folder still holds a backup, restore the newest one automatically so
     * categories, titles and settings come back without the user doing anything.
     * A no-op when data is present or the backup can't be read. Returns true if it
     * restored something.
     */
    suspend fun autoRestoreIfEmpty(): Boolean {
        if (!isEnabled) return false
        val tree = folderUri ?: return false
        return runCatching {
            // Only a truly empty library (no clips, folders, playlists or saved
            // searches) is "wiped" — never replace a library the user is rebuilding.
            if (!backupManager.isLibraryEmpty()) return@runCatching false
            val dir = DocumentFile.fromTreeUri(context, tree) ?: return@runCatching false
            val newest = dir.listFiles()
                .filter { it.isFile && it.name?.endsWith(BackupNaming.EXT) == true }
                .maxByOrNull { f -> BackupNaming.timestampOf(f.name ?: "") ?: f.lastModified() }
                ?: return@runCatching false
            val restored = backupManager.restore(newest.uri, makeSafetyBackup = false, applyLocaleNow = true)
                .summary.videos > 0
            runCatching { recoverFromMirror() }
            restored
        }.getOrDefault(false)
    }

    /**
     * Writes one REAL full backup (media included) into the chosen folder,
     * rotating old ones. Encrypted with the stored password, or the
     * built-in passphrase when none is set (never plain, never a prompt).
     */
    /**
     * Starts [backupNow] in the manager's own scope so leaving the screen
     * (background) never cancels it; progress is on [backupProgress].
     * False when one is already running.
     */
    fun startBackupNow(): Boolean {
        if (backupRunning) return false
        backupRunning = true
        _backupProgress.value = BackupProgress("export", 0, 0, "انتظر لحظات…")
        appScope.launch {
            try {
                backupNow(mirrorInline = false)
            } finally {
                backupRunning = false
            }
        }
        return true
    }

    suspend fun backupNow(
        mirrorInline: Boolean = true,
        onProgress: BackupProgressCallback? = null
    ): kotlin.Result<Unit> = kotlin.runCatching {
        val destination = folderUri?.let { tree ->
            runCatching {
                DocumentFile.fromTreeUri(context, tree)?.name
            }.getOrNull() ?: tree.lastPathSegment
        } ?: "مجلد النسخ"
        val emit: BackupProgressCallback = { progress ->
            val enriched = progress.copy(
                destinationLabel = progress.destinationLabel
                    .ifBlank { destination }
            )
            _backupProgress.value = enriched
            onProgress?.invoke(enriched)
        }
        emit(BackupProgress("export", 0, 0, "انتظر لحظات…"))
        val tree = folderUri ?: error("No backup folder chosen")
        val dir = DocumentFile.fromTreeUri(context, tree) ?: error("Backup folder unavailable")
        if (!dir.canWrite()) error("Backup folder is not writable")
        // Never let an empty library (e.g. right after a reinstall) replace a real backup.
        if (backupManager.isLibraryEmpty()) error("The library is empty — nothing to back up")

        val now = System.currentTimeMillis()
        val name = BackupNaming.name(BackupNaming.Kind.AUTO, now)
        val file = dir.createFile(MIME, name) ?: error("Could not create the backup file")
        try {
            backupManager.exportFullToUri(
                file.uri,
                // Stored user password, else the built-in passphrase: the
                // external folder copy is never plain text and opens with
                // no prompt, exactly like the baseline automatic backup.
                password()?.takeIf { it.isNotEmpty() }
                    ?: BackupManager.DEFAULT_PASSWORD,
                kind = "auto",
                onProgress = emit
            )
        } catch (e: Exception) {
            runCatching { file.delete() }
            throw e
        }

        // One automatic backup per day, always the latest state of that day: the app
        // backs up every time it is closed, and this keeps those frequent copies from
        // pushing the older days (the history) out of the rotation.
        dir.listFiles().forEach { f ->
            val n = f.name ?: return@forEach
            if (n == name || !n.startsWith(BackupNaming.AUTO_PREFIX)) return@forEach
            val ts = BackupNaming.timestampOf(n) ?: return@forEach
            if (sameDay(ts, now)) runCatching { f.delete() }
        }
        rotate(dir)
        // Copies of the clip files themselves, so a reinstall can bring them back.
        if (mirrorInline) runCatching { mirrorMedia() } else mirrorInBackground()
        prefs.edit()
            .putLong(K_LAST, System.currentTimeMillis())
            .putString(K_RESULT, RESULT_OK)
            .apply()
    }.onSuccess {
        _backupProgress.value = null
    }.onFailure { e ->
        _backupProgress.value = null
        prefs.edit().putString(K_RESULT, arabicBackupError(e)).apply()
    }

    /**
     * Keeps only the newest [KEEP] AUTOMATIC backups in [dir]. Manual copies are
     * rotated separately (newest [KEEP_MANUAL]) — previously every .mvlbak was
     * counted together, so daily auto backups silently deleted manual ones.
     */
    private fun rotate(dir: DocumentFile) {
        val files = dir.listFiles().mapNotNull { f -> f.name?.let { it to f } }
            .filter { (name, _) ->
                name.startsWith(BackupNaming.AUTO_PREFIX) ||
                    name.startsWith(BackupNaming.MANUAL_PREFIX)
            }
            .toMap()
        val meta = files.map { (name, f) -> name to f.lastModified() }
        (BackupNaming.toRotate(meta, BackupNaming.Kind.AUTO, KEEP) +
            BackupNaming.toRotate(meta, BackupNaming.Kind.MANUAL, KEEP_MANUAL))
            .forEach { runCatching { files[it]?.delete() } }
    }

    /**
     * Copies a manual backup into the external backup folder (when one is set) so
     * it survives uninstalling the app. Returns true when copied.
     */
    fun copyToFolder(file: java.io.File): Boolean = runCatching {
        val tree = folderUri ?: return false
        val dir = DocumentFile.fromTreeUri(context, tree) ?: return false
        if (!dir.canWrite()) return false
        val target = dir.findFile(file.name) ?: dir.createFile(MIME, file.name) ?: return false
        context.contentResolver.openOutputStream(target.uri, "wt")?.use { out ->
            file.inputStream().use { it.copyTo(out, 128 * 1024) }
        } ?: return false
        rotate(dir)
        true
    }.getOrDefault(false)

    private fun sameDay(a: Long, b: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
            ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }

    // ---- Copies of the clip files (they live inside the app for speed) ----

    private fun mirrorDir(create: Boolean): DocumentFile? {
        val tree = folderUri ?: return null
        val root = DocumentFile.fromTreeUri(context, tree) ?: return null
        root.findFile(MIRROR_DIR)?.takeIf { it.isDirectory }?.let { return it }
        return if (create && root.canWrite()) root.createDirectory(MIRROR_DIR) else null
    }

    /** "files/videos/x.mp4" for a path inside this app's private files (any spelling). */
    private fun appRelative(path: String?): String? {
        if (path.isNullOrBlank() || path.startsWith("content://")) return null
        val marker = "/" + context.packageName + "/files/"
        val i = path.indexOf(marker)
        return if (i >= 0) path.substring(i + marker.length) else null
    }

    /**
     * Copies every clip (and thumbnail) stored inside the app into the backup
     * folder's [MIRROR_DIR], skipping files already copied with the same size.
     * Clips stay inside the app (fast); the copy is what survives an uninstall.
     * Never deletes anything. Returns the number of files copied.
     */
    suspend fun mirrorMedia(
        onProgress: BackupProgressCallback? = null
    ): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val dir = mirrorDir(create = true) ?: return@withContext 0
        val have = dir.listFiles().mapNotNull { f -> f.name?.let { it to f } }.toMap()
        var copied = 0
        val clips = videoDao.getAllOnce()
        val inside = clips.filter { appRelative(it.localPath) != null && java.io.File(it.localPath).isFile }
        var safe = 0
        var doneClips = 0
        for (v in clips) {
            for (path in listOf(v.localPath, v.thumbnailPath)) {
                appRelative(path) ?: continue
                val src = java.io.File(path!!)
                if (!src.isFile || src.length() == 0L) continue
                val existing = have[src.name]
                if (existing != null && existing.length() == src.length()) {
                    if (path == v.localPath) safe++
                    continue
                }
                existing?.delete()
                val target = dir.createFile(MIME, src.name) ?: continue
                val ok = runCatching {
                    context.contentResolver.openOutputStream(target.uri, "w")?.use { out ->
                        src.inputStream().use { it.copyTo(out, 128 * 1024) }
                    } != null
                }.getOrDefault(false)
                if (ok && target.length() == src.length()) {
                    copied++
                    if (path == v.localPath) safe++
                } else runCatching { target.delete() }
            }
            doneClips++
            val progress = BackupProgress(
                "mirror", 0, 0, v.title,
                completedItems = doneClips, totalItems = clips.size,
                destinationLabel = (folderUri?.let { tree ->
                    runCatching {
                        DocumentFile.fromTreeUri(context, tree)?.name
                    }.getOrNull()
                } ?: "مجلد النسخ") + "/$MIRROR_DIR",
                currentName = v.localPath?.substringAfterLast('/')
                    ?.takeIf { it.isNotBlank() } ?: v.title,
                currentItemNumber = doneClips,
                currentCompletedBytes = v.fileSize.coerceAtLeast(0),
                currentTotalBytes = v.fileSize.coerceAtLeast(0)
            )
            _backupProgress.value = progress
            onProgress?.invoke(progress)
            prefs.edit().putInt(K_MEDIA_SAFE, safe).putInt(K_MEDIA_TOTAL, inside.size).apply()
        }
        prefs.edit().putInt(K_MEDIA_SAFE, safe).putInt(K_MEDIA_TOTAL, inside.size).apply()
        copied
    }

    /**
     * After a reinstall / restore: brings back, from the copies in the backup folder,
     * every clip and thumbnail whose file is missing inside the app, and points the
     * library at it. Returns the number of clips whose video file came back.
     */
    suspend fun recoverFromMirror(): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val dir = mirrorDir(create = false) ?: return@withContext 0
        val have = dir.listFiles().mapNotNull { f -> f.name?.let { it to f } }.toMap()
        fun bringBack(path: String?): String? {
            val rel = appRelative(path) ?: return null
            if (java.io.File(path!!).isFile) return null
            val copy = have[rel.substringAfterLast('/')] ?: return null
            val dest = java.io.File(context.filesDir, rel)
            dest.parentFile?.mkdirs()
            val tmp = java.io.File(dest.parentFile, dest.name + ".part")
            val ok = runCatching {
                context.contentResolver.openInputStream(copy.uri)?.use { input ->
                    tmp.outputStream().use { input.copyTo(it, 128 * 1024) }
                } != null
            }.getOrDefault(false)
            if (!ok || tmp.length() != copy.length() || !tmp.renameTo(dest)) { tmp.delete(); return null }
            return dest.absolutePath
        }
        var recovered = 0
        for (v in videoDao.getAllOnce()) {
            val video = bringBack(v.localPath)
            val thumb = bringBack(v.thumbnailPath)
            if (video != null || thumb != null) {
                videoDao.update(v.copy(localPath = video ?: v.localPath, thumbnailPath = thumb ?: v.thumbnailPath))
                if (video != null) recovered++
            }
        }
        recovered
    }

    private val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    @Volatile private var mirroring = false
    val isMirroring: Boolean get() = mirroring

    /** Copies the clip files without tying the work to the screen that asked for it. */
    fun mirrorInBackground() {
        if (mirroring) return
        mirroring = true
        appScope.launch {
            try {
                runCatching { mirrorMedia() }
            } finally {
                mirroring = false
                if (!backupRunning) _backupProgress.value = null
            }
        }
    }

    /** One restorable backup, wherever it lives. */
    data class Entry(
        val name: String,
        val uri: Uri,
        val kind: BackupNaming.Kind,
        /** Best known creation time (from the name, else the file date). */
        val date: Long,
        val size: Long,
        val inExternalFolder: Boolean
    )

    /**
     * Every backup the app can restore from: manual, safety, pre-restore,
     * full and the single parallel copy inside the app, and automatic +
     * manual copies in the external folder. Baseline files are listed
     * exactly as before. Newest first; a backup present in both places is
     * listed once (the external copy).
     */
    private fun kindFor(name: String, inAppStorage: Boolean): BackupNaming.Kind? {
        if (!name.endsWith(BackupNaming.EXT)) return null
        return when {
            name == BackupManager.PARALLEL_NAME -> BackupNaming.Kind.AUTO
            name.startsWith("pre_restore_") -> BackupNaming.Kind.SAFETY
            name.startsWith("mvl_full_backup_") -> BackupNaming.Kind.MANUAL
            else -> BackupNaming.kindOf(name, inAppStorage)
        }
    }
    fun listBackups(): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        folderUri?.let { tree ->
            runCatching {
                DocumentFile.fromTreeUri(context, tree)?.listFiles()?.forEach { f ->
                    val name = f.name ?: return@forEach
                    val kind = kindFor(name, inAppStorage = false) ?: return@forEach
                    out[name] = Entry(
                        name, f.uri, kind,
                        BackupNaming.timestampOf(name) ?: f.lastModified(), f.length(), true
                    )
                }
            }
        }
        backupManager.localBackups().forEach { f ->
            val kind = kindFor(f.name, inAppStorage = true) ?: return@forEach
            if (out.containsKey(f.name)) return@forEach
            out[f.name] = Entry(
                f.name, Uri.fromFile(f), kind,
                BackupNaming.timestampOf(f.name) ?: f.lastModified(), f.length(), false
            )
        }
        return out.values.sortedByDescending { it.date }
    }

    companion object {
        /**
         * Backs up a couple of minutes after the app is closed or a download
         * finishes, so the copy outside the app is always recent — Android gives an
         * app no chance to run anything while it is being uninstalled.
         */
        fun scheduleSoon(context: Context) {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean(K_ENABLED, false)) return
            runCatching {
                val req = androidx.work.OneTimeWorkRequestBuilder<AutoBackupWorker>()
                    .setInitialDelay(2, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(WORK_SOON, androidx.work.ExistingWorkPolicy.REPLACE, req)
            }
        }

        const val RESULT_OK = "ok"
        const val MIRROR_DIR = "mvl_media"
        private const val WORK_SOON = "auto_backup_soon"
        private const val WORK = "auto_backup"
        private const val KEEP = 5
        private const val KEEP_MANUAL = 10
        private const val MIME = "application/octet-stream"
        private const val PREFS = "mvl_backup_prefs"
        private const val K_ENABLED = "enabled"
        private const val K_TREE = "tree_uri"
        private const val K_LAST = "last_backup_at"
        private const val K_RESULT = "last_result"
        private const val K_MEDIA_SAFE = "media_safe"
        private const val K_MEDIA_TOTAL = "media_total"
        private const val DEBOUNCE_MS = 3_000L
        private const val SECURE_PREFS = "mvl_backup_secure"
        private const val K_PARALLEL = "parallel_enabled"
        private const val K_PARALLEL_RESULT = "parallel_last_result"
        // Same key older versions used, so a password saved by an earlier
        // build is still found instead of reading as "no password set".
        private const val K_PASSWORD = "password"
    }
}
