package com.myvideolibrary.app.data.backup

/** Access facts for one previously chosen backup folder. */
data class BackupFolderAccess(
    val uri: String,
    val persistedReadWrite: Boolean,
    val exists: Boolean,
    val canWrite: Boolean
) {
    val usable: Boolean get() = persistedReadWrite && exists && canWrite
}

sealed interface BackupFolderDecision {
    data class Use(val uri: String) : BackupFolderDecision
    data object ChooseFirst : BackupFolderDecision
    data class PermissionLost(val uri: String) : BackupFolderDecision
}

/**
 * A chosen backup folder is reused silently. The folder picker is opened
 * only for the first choice, an explicit change, or a real permission loss.
 */
object BackupFolderPolicy {
    fun resolve(candidates: List<BackupFolderAccess?>): BackupFolderDecision {
        val present = candidates.filterNotNull()
        present.firstOrNull { it.usable }?.let { return BackupFolderDecision.Use(it.uri) }
        return present.firstOrNull()
            ?.let { BackupFolderDecision.PermissionLost(it.uri) }
            ?: BackupFolderDecision.ChooseFirst
    }
}
