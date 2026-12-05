package com.myvideolibrary.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Automatic, encrypted backups written to a **user-chosen external folder** (a SAF
 * tree). Because the folder lives outside app-private storage, its backups survive
 * uninstalling or clearing the app — the failure mode that can otherwise wipe the
 * whole library. A daily [AutoBackupWorker] and an on-demand [backupNow] both write
 * an encrypted `.mvlbak` there, keeping the most recent [KEEP] files.
 *
 * Config (enabled flag, folder uri, last-run info) is kept in ordinary prefs; the
 * backup password is kept in [EncryptedSharedPreferences]. Losing the password only
 * means re-entering it — unlike the database key, it is never catastrophic.
 */
@Singleton
class AutoBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupManager: BackupManager,
    private val videoDao: com.myvideolibrary.app.data.local.dao.VideoDao
) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val isEnabled: Boolean get() = prefs.getBoolean(K_ENABLED, false)
    val folderUri: Uri? get() = prefs.getString(K_TREE, null)?.let(Uri::parse)
    val lastBackupAt: Long get() = prefs.getLong(K_LAST, 0L)
    val lastResult: String? get() = prefs.getString(K_RESULT, null)

    /** Turns on automatic backups to [treeUri]. No password: uses the built-in key. */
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
            backupManager.restore(newest.uri, makeSafetyBackup = false, applyLocaleNow = true)
                .summary.videos > 0
        }.getOrDefault(false)
    }

    /** Writes one encrypted backup into the chosen folder, rotating old ones. */
    suspend fun backupNow(): kotlin.Result<Unit> = kotlin.runCatching {
        val tree = folderUri ?: error("No backup folder chosen")
        val dir = DocumentFile.fromTreeUri(context, tree) ?: error("Backup folder unavailable")
        if (!dir.canWrite()) error("Backup folder is not writable")

        val bytes = backupManager.exportBytes(BackupNaming.Kind.AUTO)
        val name = BackupNaming.name(BackupNaming.Kind.AUTO, System.currentTimeMillis())
        val file = dir.createFile(MIME, name) ?: error("Could not create the backup file")
        context.contentResolver.openOutputStream(file.uri)?.use { it.write(bytes) }
            ?: error("Could not write the backup file")

        rotate(dir)
        prefs.edit()
            .putLong(K_LAST, System.currentTimeMillis())
            .putString(K_RESULT, RESULT_OK)
            .apply()
    }.onFailure { e ->
        prefs.edit().putString(K_RESULT, e.message ?: "failed").apply()
    }

    /**
     * Keeps only the newest [KEEP] AUTOMATIC backups in [dir]. Manual copies are
     * rotated separately (newest [KEEP_MANUAL]) — previously every .mvlbak was
     * counted together, so daily auto backups silently deleted manual ones.
     */
    private fun rotate(dir: DocumentFile) {
        val files = dir.listFiles().mapNotNull { f -> f.name?.let { it to f } }.toMap()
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
            file.inputStream().use { it.copyTo(out) }
        } ?: return false
        rotate(dir)
        true
    }.getOrDefault(false)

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
     * Every backup the app can restore from: manual + safety copies inside the app,
     * and automatic + manual copies in the external folder. Newest first; a manual
     * backup present in both places is listed once (the external copy).
     */
    fun listBackups(): List<Entry> {
        val out = LinkedHashMap<String, Entry>()
        folderUri?.let { tree ->
            runCatching {
                DocumentFile.fromTreeUri(context, tree)?.listFiles()?.forEach { f ->
                    val name = f.name ?: return@forEach
                    val kind = BackupNaming.kindOf(name, inAppStorage = false) ?: return@forEach
                    out[name] = Entry(
                        name, f.uri, kind,
                        BackupNaming.timestampOf(name) ?: f.lastModified(), f.length(), true
                    )
                }
            }
        }
        backupManager.localBackups().forEach { f ->
            val kind = BackupNaming.kindOf(f.name, inAppStorage = true) ?: return@forEach
            if (out.containsKey(f.name)) return@forEach
            out[f.name] = Entry(
                f.name, Uri.fromFile(f), kind,
                BackupNaming.timestampOf(f.name) ?: f.lastModified(), f.length(), false
            )
        }
        return out.values.sortedByDescending { it.date }
    }

    companion object {
        const val RESULT_OK = "ok"
        private const val WORK = "auto_backup"
        private const val KEEP = 5
        private const val KEEP_MANUAL = 10
        private const val MIME = "application/octet-stream"
        private const val PREFS = "mvl_backup_prefs"
        private const val K_ENABLED = "enabled"
        private const val K_TREE = "tree_uri"
        private const val K_LAST = "last_backup_at"
        private const val K_RESULT = "last_result"
    }
}
