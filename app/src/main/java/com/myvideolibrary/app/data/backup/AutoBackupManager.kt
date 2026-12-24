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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Automatic backups, in two independent layers:
 *
 * 1. **Parallel backup** — one single full archive
 *    ([BackupManager.parallelBackupFile]) in app-private storage, rewritten
 *    atomically over itself after every data change. [startParallelWatch]
 *    observes all tables through Room's invalidation tracker, so any edit
 *    (add/rename/delete/favourite/settings/…) schedules a rewrite;
 *    [onDataChanged] is the manual hook for non-DB changes. Writes are
 *    debounced and coalesced: a burst of edits produces one rewrite, and an
 *    edit during a rewrite produces exactly one more. It is plain (public
 *    tier, no sensitive fields) because it never leaves app-private storage;
 *    note a full archive includes media, so a rewrite copies the library —
 *    the debounce keeps that to once per quiet period, and Settings can
 *    turn it off with [setParallelEnabled].
 *
 * 2. **External folder backup** — a daily [AutoBackupWorker] plus on-demand
 *    [backupNow] write a full archive to a **user-chosen external folder**
 *    (SAF tree), which survives uninstall/clear-data. No password is
 *    required; when one is set the archive is AES-256-GCM encrypted and
 *    includes sensitive settings. The newest [KEEP] files are kept.
 *
 * Config lives in ordinary prefs; the optional password in
 * [EncryptedSharedPreferences]. Losing it only means re-entering it.
 */
@Singleton
class AutoBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupManager: BackupManager,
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

    // ---- external folder (SAF) state ----
    val isEnabled: Boolean get() = prefs.getBoolean(K_ENABLED, false)
    val folderUri: Uri? get() = prefs.getString(K_TREE, null)?.let(Uri::parse)
    val lastBackupAt: Long get() = prefs.getLong(K_LAST, 0L)
    val lastResult: String? get() = prefs.getString(K_RESULT, null)
    val hasPassword: Boolean get() = !password().isNullOrEmpty()

    // ---- parallel backup state ----
    val isParallelEnabled: Boolean get() = prefs.getBoolean(K_PARALLEL, true)
    val parallelBackupFile: File get() = backupManager.parallelBackupFile()
    val lastParallelAt: Long
        get() = parallelBackupFile.takeIf { it.isFile }?.lastModified() ?: 0L
    val lastParallelResult: String? get() = prefs.getString(K_PARALLEL_RESULT, null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        debounceJob = scope.launch {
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
                    backupManager.exportParallel().file
                }.onSuccess {
                    prefs.edit()
                        .putString(K_PARALLEL_RESULT, RESULT_OK)
                        .apply()
                }.onFailure { e ->
                    prefs.edit()
                        .putString(K_PARALLEL_RESULT, e.message ?: "failed")
                        .apply()
                }
                if (result.isFailure) break
            }
            result
        }

    // ---- external folder (SAF) ----

    /** Turns on automatic backups to [treeUri] without a password. */
    fun enable(treeUri: Uri) = enable(treeUri, "")

    /**
     * Turns on automatic backups to [treeUri]. An empty [password] means the
     * plain public tier; a non-empty one encrypts the whole archive and
     * includes sensitive settings fields.
     */
    fun enable(treeUri: Uri, password: String) {
        prefs.edit()
            .putBoolean(K_ENABLED, true)
            .putString(K_TREE, treeUri.toString())
            .apply()
        runCatching {
            if (password.isEmpty()) {
                secure?.edit()?.remove(K_PASSWORD)?.apply()
            } else {
                secure?.edit()?.putString(K_PASSWORD, password)?.apply()
            }
        }
        schedule()
    }

    fun disable() {
        prefs.edit().putBoolean(K_ENABLED, false).apply()
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
    }

    private fun schedule() {
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.DAYS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private fun password(): String? =
        runCatching { secure?.getString(K_PASSWORD, null) }.getOrNull()

    /**
     * Writes one full backup into the chosen folder, rotating old ones.
     * Works with or without a stored password.
     */
    suspend fun backupNow(): kotlin.Result<Unit> = kotlin.runCatching {
        val tree = folderUri ?: error("No backup folder chosen")
        val dir = DocumentFile.fromTreeUri(context, tree)
            ?: error("Backup folder unavailable")
        if (!dir.canWrite()) error("Backup folder is not writable")

        val name = "mvl_backup_" + System.currentTimeMillis() + ".mvlbak"
        val file = dir.createFile(MIME, name)
            ?: error("Could not create the backup file")
        try {
            backupManager.exportFullToUri(
                file.uri,
                password()?.ifEmpty { null },
                kind = "auto"
            )
        } catch (e: Exception) {
            runCatching { file.delete() }
            throw e
        }

        rotate(dir)
        prefs.edit()
            .putLong(K_LAST, System.currentTimeMillis())
            .putString(K_RESULT, RESULT_OK)
            .apply()
    }.onFailure { e ->
        prefs.edit().putString(K_RESULT, e.message ?: "failed").apply()
    }

    /** Keeps only the newest [KEEP] dated backup files in [dir]. */
    private fun rotate(dir: DocumentFile) {
        dir.listFiles()
            .filter {
                val name = it.name ?: return@filter false
                name.startsWith("mvl_backup_") && name.endsWith(".mvlbak")
            }
            .sortedByDescending { it.lastModified() }
            .drop(KEEP)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        const val RESULT_OK = "ok"
        private const val WORK = "auto_backup"
        private const val KEEP = 5
        private const val MIME = "application/octet-stream"
        private const val DEBOUNCE_MS = 3_000L
        private const val PREFS = "mvl_backup_prefs"
        private const val SECURE_PREFS = "mvl_backup_secure"
        private const val K_ENABLED = "enabled"
        private const val K_TREE = "tree_uri"
        private const val K_LAST = "last_backup_at"
        private const val K_RESULT = "last_result"
        private const val K_PARALLEL = "parallel_enabled"
        private const val K_PARALLEL_RESULT = "parallel_last_result"
        // Same key the pre-trial AutoBackupManager used ("password"), so a
        // password saved by the current build is still found after updating
        // instead of silently reading as "no password set".
        private const val K_PASSWORD = "password"
    }
}
