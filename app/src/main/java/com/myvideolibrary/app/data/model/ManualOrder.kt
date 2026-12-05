package com.myvideolibrary.app.data.model

/** Stable comma-separated video-id order stored in settings and included in backups. */
object ManualOrder {
    fun parse(raw: String?): List<Long> = raw.orEmpty()
        .split(',')
        .mapNotNull { it.trim().toLongOrNull() }
        .distinct()
        .filter { it > 0L }

    fun encode(ids: List<Long>): String = ids
        .filter { it > 0L }
        .distinct()
        .joinToString(",")

    /** Map backup-local IDs to existing database IDs, dropping unmatched rows. */
    fun remap(raw: String?, sourceToTargetId: Map<Long, Long>): String =
        encode(parse(raw).mapNotNull { sourceToTargetId[it] })

    /** Keep saved order for existing rows, then append new rows in newest-first order. */
    fun reconcile(saved: List<Long>, existingIds: Set<Long>, newestFirstIds: List<Long>): List<Long> =
        (saved.filter { it in existingIds } + newestFirstIds.filter { it in existingIds && it !in saved })
            .distinct()
}
