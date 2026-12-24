package com.myvideolibrary.app.data.repository

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import com.myvideolibrary.app.data.model.SortOrder
import com.myvideolibrary.app.data.model.SourceFilter
import com.myvideolibrary.app.data.model.VideoSource

/**
 * Immutable description of the current library filter + sort.
 *
 * ONE where-clause builder ([whereClause]) feeds every derived query — the
 * paged list ([toSupportQuery]), the count ([toCountQuery]), the filtered
 * size ([toFilteredSizeQuery]) and the id list ([toIdsQuery]) — with the
 * identical SQL text and identical bound arguments. That is the guarantee
 * that a card/badge count can never disagree with the list it opens: there
 * is no second, hand-maintained copy of the filter conditions anywhere.
 * Never add a filter to one query only; add it to [whereClause].
 *
 * Search, category and tag matching are Arabic-normalised on BOTH sides via
 * [ArabicSearchNormalizer] (hamza/teh-marbuta/diacritics/whitespace), and
 * LIKE metacharacters in user input (`%`, `_`, `\`) are escaped so they
 * match literally.
 */
data class LibraryQuery(
    val search: String? = null,
    val folderId: Long? = null,
    val favoritesOnly: Boolean = false,
    /** Show only videos in any of these categories; empty means all categories. */
    val categories: Set<String> = emptySet(),
    /**
     * Categories hidden or password-protected: their videos are excluded from the
     * general view. Ignored when [categories] explicitly selects a category, so a
     * hidden/locked category can still be opened deliberately.
     */
    val excludedCategories: Set<String> = emptySet(),
    /** Show videos from any of these sources; empty (or ALL) means all sources. */
    val sourceFilters: Set<SourceFilter> = emptySet(),
    /**
     * Kept for source compatibility with existing callers/saved searches.
     * Deliberately NOT a filter: privacy is per-category, so `is_locked`
     * does not hide videos from the library (previous behaviour, preserved).
     * The count query ignores it too, exactly like the list.
     */
    val protectedOnly: Boolean = false,
    /** Any of "video"/"audio"/"image"; empty means all types. */
    val mediaTypes: Set<String> = emptySet(),
    /** Show videos carrying any of these tags; empty means no tag filter. */
    val tags: Set<String> = emptySet(),
    /** When true, show only in-progress clips (Continue watching), newest first. */
    val continueOnly: Boolean = false,
    val sortOrder: SortOrder = SortOrder.LAST_PLAYED_DESC,
    /** Only videos with no folder. Mutually exclusive with [folderId]. */
    val noFolderOnly: Boolean = false,
    /** Only uncategorised videos. Mutually exclusive with [categories]. */
    val uncategorizedOnly: Boolean = false
) {
    init {
        require(folderId == null || !noFolderOnly) {
            "folderId and noFolderOnly are mutually exclusive"
        }
        require(categories.isEmpty() || !uncategorizedOnly) {
            "categories and uncategorizedOnly are mutually exclusive"
        }
    }

    /** The shared WHERE sql (starting with "WHERE") and its bound arguments. */
    data class WhereClause(val sql: String, val args: List<Any>)

    /**
     * Builds the filter conditions once. Every query in this class embeds
     * this exact text with these exact arguments.
     */
    fun whereClause(): WhereClause {
        val args = mutableListOf<Any>()
        val where = StringBuilder("WHERE 1 = 1")

        // Arabic-normalised, LIKE-escaped substring search over title,
        // description and tags. A term that normalises to nothing (only
        // diacritics/spaces) is no filter at all.
        ArabicSearchNormalizer.containsPattern(search)?.let { pattern ->
            val title = ArabicSearchNormalizer.sqlNormalizedExpression("title")
            val description = ArabicSearchNormalizer.sqlNormalizedExpression("description")
            val tagsExpr = ArabicSearchNormalizer.sqlNormalizedExpression("tags")
            where.append(
                " AND ($title LIKE ? ESCAPE '\\'" +
                    " OR $description LIKE ? ESCAPE '\\'" +
                    " OR $tagsExpr LIKE ? ESCAPE '\\')"
            )
            args.add(pattern); args.add(pattern); args.add(pattern)
        }
        folderId?.let {
            where.append(" AND folder_id = ?")
            args.add(it)
        }
        if (noFolderOnly) {
            where.append(" AND folder_id IS NULL")
        }
        if (favoritesOnly) {
            where.append(" AND is_favorite = 1")
        }
        // Category matching is normalised on both sides (trim, hamza/teh
        // variants, ASCII case) for BOTH the included and the excluded set,
        // so a hidden category cannot leak back through a spelling variant
        // and a selected category matches its stored variants.
        val categoryExpr = ArabicSearchNormalizer.sqlNormalizedExpression("category")
        if (categories.isNotEmpty()) {
            val normalized = categories
                .map { ArabicSearchNormalizer.normalize(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            if (normalized.isNotEmpty()) {
                val placeholders = normalized.joinToString(", ") { "?" }
                where.append(" AND $categoryExpr IN ($placeholders)")
                normalized.forEach { args.add(it) }
            }
        } else {
            if (uncategorizedOnly) {
                where.append(" AND (category IS NULL OR TRIM(category) = '')")
            }
            val excluded = excludedCategories
                .map { ArabicSearchNormalizer.normalize(it) }
                .filter { it.isNotEmpty() }
                .distinct()
            if (excluded.isNotEmpty()) {
                // General view: drop videos in hidden/locked categories
                // (keep uncategorised ones).
                val placeholders = excluded.joinToString(", ") { "?" }
                where.append(
                    " AND (category IS NULL OR TRIM(category) = ''" +
                        " OR $categoryExpr NOT IN ($placeholders))"
                )
                excluded.forEach { args.add(it) }
            }
        }
        // Continue watching: only clips that were started but not (nearly) finished.
        if (continueOnly) {
            where.append(
                " AND media_type != 'image' AND last_played_position > 3000 " +
                    "AND (duration <= 0 OR last_played_position < duration * 95 / 100)"
            )
        }
        val cleanMediaTypes = mediaTypes
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (cleanMediaTypes.isNotEmpty()) {
            val placeholders = cleanMediaTypes.joinToString(", ") { "?" }
            where.append(" AND media_type IN ($placeholders)")
            cleanMediaTypes.forEach { args.add(it) }
        }
        // Tags are stored comma-joined; wrap the column in commas and match a
        // whole normalised tag so "kids" never matches "kids-party" and
        // "عائلة" matches a stored "عائله". LIKE metacharacters in the tag
        // itself are escaped. OR the chosen tags together.
        val cleanTags = tags
            .map { ArabicSearchNormalizer.normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (cleanTags.isNotEmpty()) {
            // Also drop spaces hugging the commas, so a stored "a, b" still
            // matches the whole tag "b".
            val normalizedWrapped = ArabicSearchNormalizer
                .sqlNormalizedExpression("(',' || COALESCE(tags, '') || ',')")
            val wrapped = "REPLACE(REPLACE($normalizedWrapped, ', ', ','), ' ,', ',')"
            val clauses = cleanTags.joinToString(" OR ") { "$wrapped LIKE ? ESCAPE '\\'" }
            where.append(" AND ($clauses)")
            cleanTags.forEach {
                args.add("%," + ArabicSearchNormalizer.escapeLike(it) + ",%")
            }
        }
        // Multi-select source: OR the chosen buckets together. Empty or ALL
        // means all sources.
        if (sourceFilters.isNotEmpty() && SourceFilter.ALL !in sourceFilters) {
            val clauses = mutableListOf<String>()
            if (SourceFilter.TIKTOK in sourceFilters) {
                clauses.add("source = ?"); args.add(VideoSource.TIKTOK.id)
            }
            if (SourceFilter.YOUTUBE in sourceFilters) {
                clauses.add("source = ?"); args.add(VideoSource.YOUTUBE.id)
            }
            if (SourceFilter.OTHER in sourceFilters) {
                clauses.add("source NOT IN (?, ?)")
                args.add(VideoSource.TIKTOK.id); args.add(VideoSource.YOUTUBE.id)
            }
            if (clauses.isNotEmpty()) {
                where.append(" AND (").append(clauses.joinToString(" OR ")).append(")")
            }
        }

        return WhereClause(where.toString(), args.toList())
    }

    /**
     * ORDER BY with a deterministic tie-breaker: `id ASC` is always the last
     * key, so equal titles/dates/durations/sizes have one stable order and
     * paging can neither repeat nor skip a row between pages.
     */
    private fun orderBy(): String {
        val primary = if (continueOnly) "last_played_date DESC" else when (sortOrder) {
            SortOrder.NAME_ASC -> "title COLLATE NOCASE ASC"
            SortOrder.NAME_DESC -> "title COLLATE NOCASE DESC"
            SortOrder.DATE_ADDED_DESC -> "created_date DESC"
            SortOrder.DATE_ADDED_ASC -> "created_date ASC"
            SortOrder.DURATION_DESC -> "duration DESC"
            SortOrder.DURATION_ASC -> "duration ASC"
            SortOrder.SIZE_DESC -> "file_size DESC"
            SortOrder.SIZE_ASC -> "file_size ASC"
            // Group by category (uncategorised last), then title within each group.
            SortOrder.CATEGORY_ASC ->
                "(category IS NULL OR TRIM(category) = '') ASC, " +
                    "category COLLATE NOCASE ASC, title COLLATE NOCASE ASC"
            // Rank by the most recent activity — the later of "last watched" and
            // "added" — so a recently-watched clip AND a freshly-downloaded one both
            // surface at the top; a never-watched new download no longer sinks.
            SortOrder.LAST_PLAYED_DESC ->
                "MAX(COALESCE(last_played_date, 0), created_date) DESC, created_date DESC"
            // User-defined drag order. Rows never arranged (sort_index 0, e.g. clips
            // added after the last arrange) fall back to their added-date so new
            // downloads still surface near the top instead of sinking to the bottom.
            SortOrder.CUSTOM ->
                "(CASE WHEN sort_index = 0 THEN created_date ELSE sort_index END) DESC, " +
                    "created_date DESC"
        }
        return "ORDER BY $primary, id ASC"
    }

    /** Builds a safe, parameter-bound query for [VideoDao.pagingSource]. */
    fun toSupportQuery(): SupportSQLiteQuery {
        val where = whereClause()
        return SimpleSQLiteQuery(
            "SELECT * FROM videos ${where.sql} ${orderBy()}",
            where.args.toTypedArray()
        )
    }

    /**
     * Count of exactly the rows [toSupportQuery] lists: same WHERE text,
     * same arguments, no ORDER BY. Use this for every card/badge/header
     * number that describes a filtered list.
     */
    fun toCountQuery(): SupportSQLiteQuery {
        val where = whereClause()
        return SimpleSQLiteQuery(
            "SELECT COUNT(*) FROM videos ${where.sql}",
            where.args.toTypedArray()
        )
    }

    /** Total file size of exactly the rows [toSupportQuery] lists. */
    fun toFilteredSizeQuery(): SupportSQLiteQuery {
        val where = whereClause()
        return SimpleSQLiteQuery(
            "SELECT COALESCE(SUM(file_size), 0) FROM videos ${where.sql}",
            where.args.toTypedArray()
        )
    }

    /** Ids of exactly the rows [toSupportQuery] lists, in list order. */
    fun toIdsQuery(): SupportSQLiteQuery {
        val where = whereClause()
        return SimpleSQLiteQuery(
            "SELECT id FROM videos ${where.sql} ${orderBy()}",
            where.args.toTypedArray()
        )
    }
}
