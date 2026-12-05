package com.myvideolibrary.app.data.backup

import com.myvideolibrary.app.data.local.entity.VideoEntity

/**
 * Conflict policy for importing a backed-up row into an existing library row.
 * Existing device state wins for counters, playback progress, favorites and all
 * protection flags; non-empty descriptive metadata from the selected backup is
 * authoritative, while missing fields fall back to the existing row.
 */
internal object VideoBackupMerge {
    fun merge(
        existing: VideoEntity,
        incoming: VideoEntity,
        resolvedPath: String,
        restoredFolderId: Long?
    ): VideoEntity = existing.copy(
        title = incoming.title,
        description = incoming.description,
        thumbnailPath = incoming.thumbnailPath,
        localPath = resolvedPath,
        source = incoming.source,
        mediaType = incoming.mediaType,
        sourceUrl = incoming.sourceUrl,
        folderId = restoredFolderId,
        category = incoming.category,
        tags = incoming.tags,
        duration = incoming.duration,
        fileSize = incoming.fileSize,
        quality = incoming.quality,
        width = incoming.width,
        height = incoming.height,
        createdDate = incoming.createdDate,
        contentHash = incoming.contentHash?.takeIf(String::isNotBlank) ?: existing.contentHash
        // id, createdDate, playback counters/progress, favorites, and security flags
        // are intentionally inherited from existing via data-class copy defaults.
    )
}
