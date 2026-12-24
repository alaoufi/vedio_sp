package com.myvideolibrary.app.data.repository

import com.myvideolibrary.app.data.local.dao.LibraryCountDao
import com.myvideolibrary.app.data.model.SourceFilter
import kotlinx.coroutines.flow.Flow

/**
 * Counts that are guaranteed to match the lists they label.
 *
 * Every number here is `count(base.copy(<one bucket selected>))` using the
 * same [LibraryQuery.whereClause] as the paged list, with all other active
 * filters (search, hidden-category exclusion, folder, …) kept from [base].
 * So tapping a category/source/folder/type/tag card opens a list whose size
 * is exactly the number on the card, under the filters active at that moment.
 *
 * Do NOT replace these with GROUP BY aggregates (the old
 * `observeCategoryCounts` / `observeFolderCounts` / `observeSourceCounts`):
 * those ignore the active filters and the hidden-category exclusion, group
 * by the raw stored label (so "أطفال" and "اطفال" split into two rows), and
 * therefore disagree with the visible list.
 */
class LibraryCounter(private val dao: LibraryCountDao) {

    suspend fun count(query: LibraryQuery): Int = dao.countOnce(query.toCountQuery())

    fun observeCount(query: LibraryQuery): Flow<Int> = dao.observeCount(query.toCountQuery())

    suspend fun filteredSize(query: LibraryQuery): Long =
        dao.filteredSizeOnce(query.toFilteredSizeQuery())

    fun observeFilteredSize(query: LibraryQuery): Flow<Long> =
        dao.observeFilteredSize(query.toFilteredSizeQuery())

    /** Ids the list would show for [query], in list order. */
    suspend fun ids(query: LibraryQuery): List<Long> = dao.idsOnce(query.toIdsQuery())

    /**
     * Full breakdown of [base] for cards/statistics/health.
     *
     * [categories] should be the VISIBLE category names (hidden ones already
     * removed by the caller, as LibraryViewModel does); [folderIds] the
     * existing folders; [tags] the tags in use. Bucket semantics:
     *  - byCategory[c] = base with only category c selected (other filters kept).
     *  - uncategorized / noFolder keep [base]'s exclusions.
     *  - bySource / byMediaType replace that dimension's selection.
     *  - byTag[t] = base with only tag t selected. Tags overlap (a video can
     *    carry several), so tag buckets do NOT sum to the total.
     *
     * Reconciliation invariants (checked by the health card and live test):
     * when [base] has no category selection, sum(byCategory.values) +
     * uncategorized == total, provided [categories] lists every visible
     * category present; when [base] has no source selection,
     * sum(bySource.values) == total; when [base] has no folder selection,
     * sum(byFolder.values) + noFolder == total.
     */
    suspend fun breakdown(
        base: LibraryQuery,
        categories: List<String> = emptyList(),
        folderIds: List<Long> = emptyList(),
        tags: List<String> = emptyList()
    ): LibraryBreakdown {
        val total = count(base)
        return LibraryBreakdown(
            total = total,
            filteredSize = filteredSize(base),
            favorites = count(base.copy(favoritesOnly = true)),
            uncategorized = count(
                base.copy(categories = emptySet(), uncategorizedOnly = true)
            ),
            noFolder = count(base.copy(folderId = null, noFolderOnly = true)),
            byCategory = categories.distinct().associateWith { category ->
                count(base.copy(categories = setOf(category), uncategorizedOnly = false))
            },
            bySource = listOf(SourceFilter.TIKTOK, SourceFilter.YOUTUBE, SourceFilter.OTHER)
                .associateWith { source -> count(base.copy(sourceFilters = setOf(source))) },
            byMediaType = listOf("video", "audio", "image")
                .associateWith { type -> count(base.copy(mediaTypes = setOf(type))) },
            byFolder = folderIds.distinct().associateWith { folderId ->
                count(base.copy(folderId = folderId, noFolderOnly = false))
            },
            byTag = tags.distinct().associateWith { tag ->
                count(base.copy(tags = setOf(tag)))
            }
        )
    }
}

/** See [LibraryCounter.breakdown] for bucket semantics and invariants. */
data class LibraryBreakdown(
    val total: Int,
    val filteredSize: Long,
    val favorites: Int,
    val uncategorized: Int,
    val noFolder: Int,
    val byCategory: Map<String, Int>,
    val bySource: Map<SourceFilter, Int>,
    val byMediaType: Map<String, Int>,
    val byFolder: Map<Long, Int>,
    val byTag: Map<String, Int>
) {
    /** sum(category buckets) + uncategorized; equals [total] under the documented precondition. */
    val categoryBucketsSum: Int get() = byCategory.values.sum() + uncategorized

    /** sum(source buckets); equals [total] when the base had no source selection. */
    val sourceBucketsSum: Int get() = bySource.values.sum()

    /** sum(media-type buckets); equals [total] if every row is video/audio/image. */
    val mediaTypeBucketsSum: Int get() = byMediaType.values.sum()

    /** sum(folder buckets) + noFolder; equals [total] under the documented precondition. */
    val folderBucketsSum: Int get() = byFolder.values.sum() + noFolder
}
