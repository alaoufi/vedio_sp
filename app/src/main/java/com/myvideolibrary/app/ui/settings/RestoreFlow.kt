package com.myvideolibrary.app.ui.settings

import android.net.Uri
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.myvideolibrary.app.R
import com.myvideolibrary.app.data.backup.AutoBackupManager
import com.myvideolibrary.app.data.backup.BackupManager
import com.myvideolibrary.app.data.backup.BackupNaming
import com.myvideolibrary.app.data.backup.BackupSummary
import com.myvideolibrary.app.data.backup.RestoreResult
import com.myvideolibrary.app.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * The restore journey:
 *   source (manual / automatic / a file) → pick a backup (listed by date)
 *   → confirmation showing the backup's DATE and what it contains
 *   → restore → result (what came back, missing media) → app restart so
 *     theme, language and other preferences take effect everywhere.
 */
class RestoreFlow(
    private val activity: AppCompatActivity,
    private val backupManager: BackupManager,
    private val autoBackupManager: AutoBackupManager,
    private val pickFile: () -> Unit
) {

    fun start() {
        activity.lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { autoBackupManager.listBackups() }
            val manual = all.filter { it.kind != BackupNaming.Kind.AUTO }
            val auto = all.filter { it.kind == BackupNaming.Kind.AUTO }
            val labels = arrayOf(
                activity.getString(R.string.restore_source_manual, manual.size),
                activity.getString(R.string.restore_source_auto, auto.size),
                activity.getString(R.string.restore_source_file)
            )
            AlertDialog.Builder(activity)
                .setTitle(R.string.restore_title)
                .setItems(labels) { _, which ->
                    when (which) {
                        0 -> pickEntry(manual, R.string.restore_empty_manual)
                        1 -> pickEntry(auto, R.string.restore_empty_auto)
                        else -> pickFile()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun pickEntry(entries: List<AutoBackupManager.Entry>, emptyMsg: Int) {
        if (entries.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle(R.string.restore_title)
                .setMessage(emptyMsg)
                .setPositiveButton(R.string.restore_source_file) { _, _ -> pickFile() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        val labels = entries.map { e ->
            val tag = when (e.kind) {
                BackupNaming.Kind.SAFETY -> " · " + activity.getString(R.string.restore_tag_safety)
                BackupNaming.Kind.UPDATE -> " · " + activity.getString(R.string.restore_tag_update)
                else -> ""
            }
            formatDate(e.date) + " · " + Formatters.fileSize(e.size) + tag
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.restore_pick_title)
            .setItems(labels) { _, which -> confirm(entries[which].uri) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Reads the backup, then asks for confirmation showing its date and contents. */
    fun confirm(uri: Uri, password: String? = null) {
        activity.lifecycleScope.launch {
            val read = runCatching { backupManager.readSummary(uri, password) }
            if (read.exceptionOrNull() is com.myvideolibrary.app.data.backup.BackupPasswordRequiredException) {
                askPassword(uri, wrong = password != null)
                return@launch
            }
            val summary = read.getOrNull()
            if (summary == null) {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.restore_title)
                    .setMessage(R.string.backup_restore_failed)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.restore_confirm_title, formatDate(summary.exportedAt)))
                .setMessage(describe(summary) + "\n\n" + activity.getString(R.string.restore_confirm_note))
                .setPositiveButton(R.string.restore) { _, _ -> run(uri, password) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** An older backup protected by a password: ask for it (nothing is changed yet). */
    private fun askPassword(uri: Uri, wrong: Boolean) {
        val field = android.widget.EditText(activity).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = activity.getString(R.string.backup_password_hint)
        }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(activity).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        AlertDialog.Builder(activity)
            .setTitle(R.string.restore_password_title)
            .setMessage(if (wrong) R.string.restore_password_wrong else R.string.restore_password_message)
            .setView(box)
            .setPositiveButton(R.string.restore) { _, _ -> confirm(uri, field.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun run(uri: Uri, password: String? = null) {
        val progress = AlertDialog.Builder(activity)
            .setMessage(R.string.restore_running)
            .setCancelable(false)
            .show()
        activity.lifecycleScope.launch {
            val result = runCatching {
                val r = backupManager.restore(uri, password)
                // Bring back missing clip files from their copies in the backup folder.
                val back = if (r.missingFiles > 0) runCatching { autoBackupManager.recoverFromMirror() }.getOrDefault(0) else 0
                r.copy(missingFiles = (r.missingFiles - back).coerceAtLeast(0))
            }
            progress.dismiss()
            result.onSuccess { showResult(it) }.onFailure {
                AlertDialog.Builder(activity)
                    .setTitle(R.string.restore_title)
                    .setMessage(activity.getString(R.string.backup_restore_failed) +
                        "\n\n" + (it.message ?: it.javaClass.simpleName))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    private fun showResult(r: RestoreResult) {
        val sb = StringBuilder(describe(r.summary))
        if (r.keptNewer > 0) sb.append("\n\n").append(activity.getString(R.string.restore_kept_newer, r.keptNewer))
        if (r.missingFiles > 0) sb.append("\n\n").append(activity.getString(R.string.restore_missing_files, r.missingFiles))
        if (r.safetyBackup != null) sb.append("\n\n").append(activity.getString(R.string.restore_safety_saved))
        sb.append("\n\n").append(activity.getString(R.string.restore_restart_note))
        AlertDialog.Builder(activity)
            .setTitle(R.string.restore_done_title)
            .setMessage(sb.toString())
            .setCancelable(false)
            .setPositiveButton(R.string.restore_restart) { _, _ -> restartApp(r.appLocales) }
            .show()
    }

    private fun describe(s: BackupSummary): String = (if (s.archivedVideos > 0)
        activity.getString(R.string.restore_contents_media, s.archivedVideos) + "\n" else "") + activity.getString(
        R.string.restore_contents,
        formatDate(s.exportedAt), s.videos, s.categories, s.folders, s.playlists, s.savedSearches,
        activity.getString(if (s.hasSettings) R.string.yes else R.string.no),
        activity.getString(if (s.hasAppPrefs) R.string.yes else R.string.no)
    )

    private fun formatDate(ms: Long): String =
        if (ms <= 0) "—" else DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(Date(ms))

    /**
     * Applies the restored language, then cold-restarts the app so every screen
     * re-reads the restored data and preferences. The short delay lets AppCompat
     * persist the language before the process ends.
     */
    private fun restartApp(locales: String?) {
        backupManager.applyLocales(locales)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ doRestart() }, 700)
    }

    private fun doRestart() {
        val intent = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
            ?.addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
            )
        if (intent != null) activity.startActivity(intent)
        activity.finishAffinity()
        Runtime.getRuntime().exit(0)
    }
}
