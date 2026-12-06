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
import kotlinx.coroutines.launch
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
    /** Clips stored inside the app that already have a copy in the backup folder / all of them. */
    val mediaSafe: Int get() = prefs.getInt(K_MEDIA_SAFE, -1)
    val mediaTotal: Int get() = prefs.getInt(K_MEDIA_TOTAL, -1)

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
            val restored = backupManager.restore(newest.uri, makeSafetyBackup = false, applyLocaleNow = true)
                .summary.videos > 0
            runCatching { recoverFromMirror() }
            restored
        }.getOrDefault(false)
    }

    /** Writes one encrypted backup into the chosen folder, rotating old ones. */
    suspend fun backupNow(mirrorInline: Boolean = true): kotlin.Result<Unit> = kotlin.runCatching {
        val tree = folderUri ?: error("No backup folder chosen")
        val dir = DocumentFile.fromTreeUri(context, tree) ?: error("Backup folder unavailable")
        if (!dir.canWrite()) error("Backup folder is not writable")
        // Never let an empty library (e.g. right after a reinstall) replace a real backup.
        if (backupManager.isLibraryEmpty()) error("The library is empty — nothing to back up")

        val bytes = backupManager.exportBytes(BackupNaming.Kind.AUTO)
        val now = System.currentTimeMillis()
        val name = BackupNaming.name(BackupNaming.Kind.AUTO, now)
        val file = dir.createFile(MIME, name) ?: error("Could not create the backup file")
        context.contentResolver.openOutputStream(file.uri)?.use { it.write(bytes) }
            ?: error("Could not write the backup file")

        // One automatic backup per day, always the latest state of that day: the app
        // backs up every time it is closed, and this keeps those frequent copies from
        // pushing the older days (the history) out of the rotation.
        dir.listFiles().forEach { f ->
            val n = f.name ?: return@forEach
            if (n == name || BackupNaming.kindOf(n, inAppStorage = false) != BackupNaming.Kind.AUTO) return@forEach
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
    suspend fun mirrorMedia(): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val dir = mirrorDir(create = true) ?: return@withContext 0
        val have = dir.listFiles().mapNotNull { f -> f.name?.let { it to f } }.toMap()
        var copied = 0
        val clips = videoDao.getAllOnce()
        val inside = clips.filter { appRelative(it.localPath) != null && java.io.File(it.localPath).isFile }
        var safe = 0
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
                        src.inputStream().use { it.copyTo(out) }
                    } != null
                }.getOrDefault(false)
                if (ok && target.length() == src.length()) {
                    copied++
                    if (path == v.localPath) safe++
                } else runCatching { target.delete() }
            }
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
                    tmp.outputStream().use { input.copyTo(it) }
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
            try { runCatching { mirrorMedia() } } finally { mirroring = false }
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
    }
}
