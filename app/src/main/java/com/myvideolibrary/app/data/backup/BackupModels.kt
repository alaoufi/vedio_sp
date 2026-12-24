package com.myvideolibrary.app.data.backup

import com.myvideolibrary.app.data.local.entity.DownloadEntity
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import java.io.File

/**
 * Full-backup (format 2) data model.
 *
 * A format-2 backup is a ZIP archive (optionally wrapped in AES-256-GCM when a
 * password is supplied) containing:
 *  - `mvl-backup-header.txt` — internal tag identifying the file regardless of
 *    its name/extension, plus the ZIP archive comment carries the same tag.
 *  - `media/<videoId>.<ext>` — the media files themselves.
 *  - `covers/<videoId>.<ext>` — the cover/thumbnail files themselves.
 *  - `data.json` — every table: videos, folders, playlists, playlist
 *    membership, downloads, saved searches and settings.
 *  - `manifest.json` — [BackupManifest]: creation date, counts, sizes and a
 *    SHA-256 fingerprint for every stored entry.
 *
 * The public tier needs no password. Sensitive settings fields (PIN hash,
 * category/vault/manage passwords) are only written when a password encrypts
 * the whole archive; without a password they are omitted and a restore keeps
 * the device's current values untouched.
 */

/** Every table, as stored in `data.json`. */
data class BackupDataV2(
    val videos: List<VideoEntity> = emptyList(),
    val folders: List<FolderEntity> = emptyList(),
    val playlists: List<PlaylistEntity> = emptyList(),
    val playlistVideos: List<PlaylistVideoEntity> = emptyList(),
    val downloads: List<DownloadEntity> = emptyList(),
    val savedSearches: List<SavedSearchEntity> = emptyList(),
    val settings: SettingsEntity? = null
)

/** Row counts per table, recorded in the manifest and shown before restore. */
data class BackupCounts(
    val videos: Int = 0,
    val folders: Int = 0,
    val playlists: Int = 0,
    val playlistVideos: Int = 0,
    val downloads: Int = 0,
    val savedSearches: Int = 0,
    val mediaFiles: Int = 0,
    val coverFiles: Int = 0,
    val linkOnlyVideos: Int = 0,
    val missingMediaVideos: Int = 0
)

/** One stored archive entry with its size and SHA-256 fingerprint. */
data class BackupEntryRecord(
    /** Path inside the archive, e.g. `media/42.mp4`. */
    val path: String,
    /** `media`, `cover` or `data`. */
    val role: String,
    /** Owning video id for media/cover entries, null for `data.json`. */
    val videoId: Long? = null,
    val sizeBytes: Long = 0,
    /** Lowercase hex SHA-256 of the entry contents. */
    val sha256: String = "",
    /** Original on-device path/URI the entry was taken from, for reference. */
    val originalPath: String? = null
)

/** Contents of `manifest.json`; also synthesised for legacy format-1 files. */
data class BackupManifest(
    /** Internal tag; must equal [BackupArchive.TAG] for a valid backup. */
    val magic: String = BackupArchive.TAG,
    val formatVersion: Int = BackupArchive.FORMAT_VERSION,
    /** Random id of this backup, independent of the file name. */
    val backupId: String = "",
    /** Epoch millis when the backup was taken. */
    val createdAt: Long = 0,
    /** `manual`, `parallel`, `pre-restore` or `auto`. */
    val kind: String = "manual",
    val counts: BackupCounts = BackupCounts(),
    val totalMediaBytes: Long = 0,
    val totalCoverBytes: Long = 0,
    /** True when sensitive settings fields are inside (password-encrypted). */
    val sensitiveIncluded: Boolean = false,
    /** True for a legacy format-1 (metadata-only, password) backup. */
    val legacy: Boolean = false,
    val entries: List<BackupEntryRecord> = emptyList(),
    /** Video ids whose media file could not be read at backup time. */
    val missingMediaVideoIds: List<Long> = emptyList(),
    /** Video ids stored as links only (no local file by design). */
    val linkOnlyVideoIds: List<Long> = emptyList(),
    val warnings: List<String> = emptyList()
)

/**
 * Result of validating a backup file without touching any current data.
 * Pass it to [BackupManager.diff] to preview what a restore would change.
 */
class BackupInspection internal constructor(
    val manifest: BackupManifest,
    /** Non-fatal problems found while validating (missing covers, …). */
    val warnings: List<String>,
    internal val data: BackupDataV2?,
    internal val legacyData: BackupData?
) {
    val createdAt: Long get() = manifest.createdAt
    val counts: BackupCounts get() = manifest.counts
    val isLegacy: Boolean get() = manifest.legacy
}

/** Difference between a backup and the current library; read-only preview. */
data class BackupDiff(
    val backupCreatedAt: Long,
    val backup: BackupCounts,
    val current: BackupCounts,
    /** Videos in the backup not already present (by fingerprint/path). */
    val newVideos: Int,
    /** Videos already present; a restore will not duplicate them. */
    val alreadyPresentVideos: Int,
    val newFolders: Int,
    val newPlaylists: Int,
    val newMemberships: Int,
    val newDownloads: Int,
    val newSavedSearches: Int,
    /** Media bytes a restore would actually copy (new videos only). */
    val mediaBytesToRestore: Long,
    /** Backup videos whose media file is absent from the archive. */
    val missingMediaVideos: Int,
    val linkOnlyVideos: Int,
    val settingsInBackup: Boolean,
    val sensitiveIncluded: Boolean
)

/** Options for [BackupManager.restoreFull]. */
data class RestoreOptions(
    /**
     * Take a dated full backup of the current state first and abort the
     * restore if it fails. Keep this on; it is the rollback point.
     */
    val createPreRestoreBackup: Boolean = true,
    /**
     * Insert rows whose media file is missing from the archive as link-only
     * rows (metadata kept, no file). Off by default: they are skipped and
     * counted in [RestoreResult.skippedMissingMedia].
     */
    val restoreMissingMediaAsLinkOnly: Boolean = false,
    /** Apply the backup's settings (sensitive fields per manifest rules). */
    val applySettings: Boolean = true
)

/** One playlist membership added by a restore, for undo. */
data class AddedMembership(val playlistId: Long, val videoId: Long)

/**
 * Outcome of a restore, including everything [BackupManager.undoRestore]
 * needs to reverse it. Also journalled to disk so undo survives process
 * death (see [BackupManager.loadLastRestore]).
 */
data class RestoreResult(
    val restoredAt: Long = 0,
    val backupCreatedAt: Long = 0,
    /** Dated pre-restore backup file, or null if it was skipped. */
    val preRestoreBackupPath: String? = null,
    val insertedVideos: Int = 0,
    val alreadyPresentVideos: Int = 0,
    val skippedMissingMedia: Int = 0,
    val insertedFolders: Int = 0,
    val insertedPlaylists: Int = 0,
    val addedMemberships: Int = 0,
    val insertedDownloads: Int = 0,
    val insertedSavedSearches: Int = 0,
    val settingsApplied: Boolean = false,
    val insertedVideoIds: List<Long> = emptyList(),
    val insertedFolderIds: List<Long> = emptyList(),
    val insertedPlaylistIds: List<Long> = emptyList(),
    val insertedDownloadIds: List<Long> = emptyList(),
    val insertedSavedSearchIds: List<Long> = emptyList(),
    val membershipsAdded: List<AddedMembership> = emptyList(),
    /** Media/cover files copied into app storage by this restore. */
    val copiedFilePaths: List<String> = emptyList(),
    /** Settings as they were before the restore, for undo. */
    val previousSettings: SettingsEntity? = null
)

/** Result of writing a full backup to a file. */
data class ExportResult(
    val file: File,
    val manifest: BackupManifest
)

/** Coarse progress for long exports/restores; safe to ignore. */
data class BackupProgress(
    /** `export`, `inspect`, `pre-restore`, `extract` or `apply`. */
    val phase: String,
    val completedBytes: Long = 0,
    val totalBytes: Long = 0,
    val message: String = "",
    /** Items fully processed (inserted, already present, or skipped). */
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    /** Of [completedItems], how many already existed and were not duplicated. */
    val alreadyPresentItems: Int = 0,
    /** Human-readable current save/restore destination. */
    val destinationLabel: String = "",
    /** Clip/file being copied right now. */
    val currentName: String = "",
    /** 1-based number of [currentName], when known. */
    val currentItemNumber: Int = 0,
    val currentCompletedBytes: Long = 0,
    val currentTotalBytes: Long = 0
) {
    val percent: Int get() = when {
        totalItems > 0 -> (completedItems * 100 / totalItems).coerceIn(0, 100)
        totalBytes > 0 -> (completedBytes * 100 / totalBytes).toInt().coerceIn(0, 100)
        else -> 0
    }

    /** Counter shown in-app and in background notifications. */
    fun counterText(sizeFormatter: (Long) -> String): String {
        val lines = mutableListOf<String>()
        if (destinationLabel.isNotBlank()) lines += "مكان الحفظ: $destinationLabel"
        val current = currentName.ifBlank { message }
        if (current.isNotBlank() && current != "انتظر لحظات…") {
            val number = when {
                currentItemNumber > 0 && totalItems > 0 ->
                    " (رقم $currentItemNumber من $totalItems)"
                totalItems > 0 -> " (${completedItems.coerceAtMost(totalItems)} من $totalItems)"
                else -> ""
            }
            lines += "الآن: $current$number"
            if (currentTotalBytes > 0) {
                lines += "حجم الحالي: ${sizeFormatter(currentCompletedBytes)} من " +
                    sizeFormatter(currentTotalBytes)
            }
        }
        if (totalItems > 0) {
            lines += "العدد: $completedItems من $totalItems ($percent%)"
        }
        if (totalBytes > 0) {
            lines += "الحجم الإجمالي: ${sizeFormatter(completedBytes)} من " +
                sizeFormatter(totalBytes)
        }
        if (alreadyPresentItems > 0) {
            lines += "موجود أصلًا ولن يتكرر: $alreadyPresentItems"
        }
        return lines.ifEmpty { listOf("انتظر لحظات…") }.joinToString("\n")
    }
}

typealias BackupProgressCallback = (BackupProgress) -> Unit

/** A backup file is invalid, corrupt or not a backup at all. */
open class BackupException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** The backup is password-encrypted and no (or a wrong) password was given. */
class BackupPasswordRequiredException(
    message: String = "This backup is encrypted; a password is required"
) : BackupException(message)

/**
 * User-facing Arabic explanation for a backup/restore failure. Raw
 * exception text (e.g. "Failed to allocate a 276196760 byte allocation…")
 * is never shown: the user gets the cause in plain Arabic and the next
 * step. Also maps already-stored raw messages from older builds.
 */
fun arabicBackupError(e: Throwable?): String {
    if (e == null) return "سبب غير معروف. أعد المحاولة، وإن تكرر أخبرنا بما ظهر."
    var cur: Throwable? = e
    while (cur != null) {
        when (cur) {
            is OutOfMemoryError -> return "نفدت ذاكرة الجهاز أثناء النسخ لأن المكتبة كبيرة. " +
                "أغلق التطبيقات الأخرى ثم أعد المحاولة؛ النسخ الجديد يعمل ملفًا ملفًا دون تحميل المكتبة في الذاكرة."
            is BackupPasswordRequiredException ->
                return "النسخة مشفرة وكلمة المرور غير صحيحة أو مفقودة. تأكد من كلمة المرور ثم أعد المحاولة."
        }
        val msg = (cur.message ?: "").lowercase()
        when {
            "failed to allocate" in msg || "outofmemory" in msg || "out of memory" in msg ->
                return "نفدت ذاكرة الجهاز أثناء النسخ لأن المكتبة كبيرة. " +
                    "أغلق التطبيقات الأخرى ثم أعد المحاولة؛ النسخ الجديد يعمل ملفًا ملفًا دون تحميل المكتبة في الذاكرة."
            "no space" in msg || "enospc" in msg || "not enough space" in msg ->
                return "مساحة التخزين غير كافية لإكمال النسخة. حرّر مساحة على الجهاز أو في مجلد النسخ ثم أعد المحاولة."
            "permission" in msg || "eacces" in msg || "not writable" in msg ->
                return "لا توجد صلاحية كتابة في مجلد النسخ. اختر مجلد النسخ من جديد ثم أعد المحاولة."
            "no backup folder" in msg || "folder unavailable" in msg ->
                return "مجلد النسخ الاحتياطي غير متاح. اختر المجلد من جديد ثم أعد المحاولة."
            "library is empty" in msg ->
                return "المكتبة فارغة، فلا توجد بيانات لنسخها."
            "corrupt" in msg || "not a backup" in msg || "not a valid" in msg ||
                "fingerprint mismatch" in msg || "truncated" in msg ||
                "unsupported backup" in msg || "missing internal header" in msg ->
                return "ملف النسخة تالف أو ليس نسخة احتياطية صالحة. جرّب نسخة أخرى، ولا تحذف النسخة الحالية."
            "already running" in msg ->
                return "توجد عملية نسخ أو استعادة شغالة أصلًا. انتظر اكتمالها ثم أعد المحاولة."
            "cannot read backup" in msg || "missing or empty" in msg ->
                return "تعذر قراءة ملف النسخة أو أنه فارغ. تأكد أن الملف موجود كاملًا ثم أعد المحاولة."
            "cannot open backup destination" in msg || "could not create" in msg ->
                return "تعذر إنشاء ملف النسخة في المكان المختار. اختر مكانًا آخر أو مجلد النسخ من جديد."
        }
        cur = cur.cause
    }
    return "حدث خطأ غير متوقع أثناء العملية. أعد المحاولة، وإن تكرر جرّب نسخة أخرى ولا تحذف أي بيانات."
}

/** Arabic explanation for a stored raw error message from an older build. */
fun arabicBackupErrorText(raw: String?): String =
    if (raw.isNullOrBlank()) arabicBackupError(null)
    else arabicBackupError(RuntimeException(raw))
