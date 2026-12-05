package com.myvideolibrary.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Automatic, password-free backups written to a **user-chosen external folder** (a SAF
 * tree). Because the folder lives outside app-private storage, its backups survive
 * uninstalling or clearing the app — the failure mode that can otherwise wipe the
 * whole library. A daily [AutoBackupWorker] and an on-demand [backupNow] both write
 * a `.mvlbak` there, keeping the most recent [KEEP] files.
 *
 * Config (enabled flag, folder uri, last-run info) is kept in ordinary prefs; the
 * A legacy password, if present from an earlier version, is retained only to read
 * older encrypted backup files.
 */
@Singleton
class AutoBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val backupManager: BackupManager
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

    /** Turns on password-free automatic backups to [treeUri]. */
    fun enable(treeUri: Uri) {
        prefs.edit()
            .putBoolean(K_ENABLED, true)
            .putString(K_TREE, treeUri.toString())
            .apply()
        schedule()
    }

    fun disable() {
        prefs.edit().putBoolean(K_ENABLED, false).apply()
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK) }
    }

    private fun schedule() {
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    private fun password(): String? =
        runCatching { secure?.getString(K_PASSWORD, null) }.getOrNull()

    /** Returns the newest automatic backup and any legacy stored password. */
    suspend fun latestBackup(): LatestAutoBackup? = withContext(Dispatchers.IO) {
        val tree = folderUri ?: return@withContext null
        val dir = DocumentFile.fromTreeUri(context, tree) ?: return@withContext null
        val legacyPassword = password()
        val candidates = runCatching { dir.listFiles() }
            .getOrDefault(emptyArray())
            .filter { it.isFile && it.name?.endsWith(".mvlbak", ignoreCase = true) == true }
            .sortedByDescending { it.lastModified() }
        for (candidate in candidates) {
            if (runCatching { backupManager.inspect(candidate.uri, legacyPassword) }.isSuccess) {
                return@withContext LatestAutoBackup(candidate.uri, legacyPassword)
            }
        }
        null
    }

    /** Writes one unencrypted archive into the chosen folder, rotating only after success. */
    suspend fun backupNow(): kotlin.Result<BackupExportSummary> = kotlin.runCatching {
        val tree = folderUri ?: error("No backup folder chosen")
        val dir = DocumentFile.fromTreeUri(context, tree) ?: error("Backup folder unavailable")
        if (!dir.canWrite()) error("Backup folder is not writable")

        val name = "mvl_backup_${System.currentTimeMillis()}.mvlbak"
        val file = dir.createFile(MIME, name) ?: error("Could not create the backup file")
        val summary = try {
            val exported = context.contentResolver.openOutputStream(file.uri)?.use { output ->
                backupManager.writeBackup(output)
            } ?: error("Could not write the backup file")
            backupManager.inspect(file.uri)
            exported
        } catch (error: Throwable) {
            runCatching { file.delete() }
            throw error
        }

        rotate(dir)
        prefs.edit()
            .putLong(K_LAST, System.currentTimeMillis())
            .putString(
                K_RESULT,
                if (summary.missingVideoCount == 0) RESULT_OK else "incomplete:${summary.missingVideoCount}"
            )
            .apply()
        summary
    }.onFailure { e ->
        prefs.edit().putString(K_RESULT, e.message ?: "failed").apply()
    }

    /** Keeps only the newest [KEEP] backup files in [dir]. */
    private fun rotate(dir: DocumentFile) {
        dir.listFiles()
            .filter { it.name?.endsWith(".mvlbak") == true }
            .sortedByDescending { it.lastModified() }
            .drop(KEEP)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        const val RESULT_OK = "ok"
        private const val WORK = "auto_backup"
        private const val KEEP = 5
        private const val MIME = "application/zip"
        private const val PREFS = "mvl_backup_prefs"
        private const val SECURE_PREFS = "mvl_backup_secure"
        private const val K_ENABLED = "enabled"
        private const val K_TREE = "tree_uri"
        private const val K_LAST = "last_backup_at"
        private const val K_RESULT = "last_result"
        private const val K_PASSWORD = "password"
    }
}

data class LatestAutoBackup(val uri: Uri, val password: String?)
