package com.myvideolibrary.app.data.repository

import java.io.File
import java.util.Locale

/** Pure matching policy for maintenance; it never copies files or mutates database rows. */
internal object RecoveryPathMatcher {
    data class Record(val id: Long, val fileName: String, val sizeBytes: Long)
    data class Candidate(val path: String, val fileName: String, val sizeBytes: Long)
    data class MatchResult(val matches: Map<Long, String>, val ambiguousIds: Set<Long>)

    fun match(
        records: List<Record>,
        candidates: List<Candidate>,
        occupiedPaths: Set<String>
    ): MatchResult {
        val occupied = occupiedPaths.map(::normalizePath).toSet()
        val available = candidates.filter {
            it.sizeBytes > 0 && normalizePath(it.path) !in occupied
        }
        val proposals = mutableMapOf<Long, String>()
        val ambiguous = mutableSetOf<Long>()

        for (record in records) {
            if (record.sizeBytes <= 0 || record.fileName.isBlank()) continue
            val matches = available.filter {
                it.sizeBytes == record.sizeBytes &&
                    it.fileName.equals(record.fileName, ignoreCase = true)
            }
            when (matches.size) {
                0 -> Unit
                1 -> proposals[record.id] = matches.single().path
                else -> ambiguous += record.id
            }
        }

        // Never attach one physical file to multiple library entries automatically.
        val contestedPaths = proposals.entries.groupBy { normalizePath(it.value) }
            .filterValues { it.size > 1 }.keys
        for ((id, path) in proposals) {
            if (normalizePath(path) in contestedPaths) ambiguous += id
        }

        val safeMatches = proposals.filterValues { normalizePath(it) !in contestedPaths }
            .filterKeys { it !in ambiguous }
        return MatchResult(safeMatches, ambiguous)
    }

    private fun normalizePath(path: String): String =
        runCatching { File(path).canonicalPath.lowercase(Locale.ROOT) }
            .getOrElse { File(path).absolutePath.lowercase(Locale.ROOT) }
}
