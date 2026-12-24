package com.myvideolibrary.app.data.repository

import com.myvideolibrary.app.data.model.SortOrder
import com.myvideolibrary.app.data.model.SourceFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The count/list guarantee: one WHERE builder feeds both, so the SQL text
 * and bound arguments are identical by construction. These tests pin that
 * down so a future edit cannot reintroduce a second copy of the conditions.
 */
class LibraryQueryCountTest {

    private val fullQuery = LibraryQuery(
        search = "أَحْمَد 100%_",
        folderId = 7,
        favoritesOnly = true,
        categories = setOf("أطفال", "رياضة"),
        excludedCategories = setOf("مخفي"),
        sourceFilters = setOf(SourceFilter.TIKTOK, SourceFilter.OTHER),
        mediaTypes = setOf("video", "IMAGE"),
        tags = setOf("عائلة", "تعليم"),
        sortOrder = SortOrder.NAME_ASC
    )

    @Test
    fun `count size and ids embed the identical where and args as the list`() {
        val where = fullQuery.whereClause()
        val listSql = fullQuery.toSupportQuery().sql
        val countSql = fullQuery.toCountQuery().sql
        val sizeSql = fullQuery.toFilteredSizeQuery().sql
        val idsSql = fullQuery.toIdsQuery().sql

        assertTrue(listSql.startsWith("SELECT * FROM videos ${where.sql} ORDER BY"))
        assertEquals("SELECT COUNT(*) FROM videos ${where.sql}", countSql)
        assertEquals(
            "SELECT COALESCE(SUM(file_size), 0) FROM videos ${where.sql}", sizeSql
        )
        assertTrue(idsSql.startsWith("SELECT id FROM videos ${where.sql} ORDER BY"))
        assertFalse(countSql.contains("ORDER BY"))

        val argCount = where.args.size
        assertEquals(argCount, fullQuery.toSupportQuery().argCount)
        assertEquals(argCount, fullQuery.toCountQuery().argCount)
        assertEquals(argCount, fullQuery.toFilteredSizeQuery().argCount)
        assertEquals(argCount, fullQuery.toIdsQuery().argCount)
    }

    @Test
    fun `search argument is normalised and like-escaped`() {
        val args = fullQuery.whereClause().args
        // First three args are the title/description/tags LIKE patterns.
        assertEquals("%احمد 100\\%\\_%", args[0])
        assertEquals(args[0], args[1])
        assertEquals(args[0], args[2])
        assertTrue(fullQuery.whereClause().sql.contains("ESCAPE '\\'"))
    }

    @Test
    fun `category tag and media arguments are normalised`() {
        val args = fullQuery.whereClause().args
        assertTrue(args.contains("اطفال")) // أطفال folded
        assertTrue(args.contains("رياضه")) // رياضة folded
        assertTrue(args.contains("%,عايله,%")) // whole-tag عائلة folded (ئ->ي, ة->ه)
        assertTrue(args.contains("image")) // media type lower-cased
        // Explicit categories win over exclusions (deliberate open).
        assertFalse(args.contains("مخفي"))
    }

    @Test
    fun `excluded categories keep uncategorised rows`() {
        val query = LibraryQuery(excludedCategories = setOf("مخفي"))
        val sql = query.whereClause().sql
        assertTrue(sql.contains("category IS NULL OR TRIM(category) = ''"))
        assertTrue(sql.contains("NOT IN (?)"))
        assertEquals(listOf<Any>("مخفي"), query.whereClause().args)
    }

    @Test
    fun `uncategorised and no-folder buckets are expressible`() {
        val query = LibraryQuery(uncategorizedOnly = true, noFolderOnly = true)
        val sql = query.whereClause().sql
        assertTrue(sql.contains("category IS NULL OR TRIM(category) = ''"))
        assertTrue(sql.contains("folder_id IS NULL"))
    }

    @Test
    fun `protectedOnly stays a non-filter exactly like the list`() {
        val on = LibraryQuery(protectedOnly = true).whereClause()
        val off = LibraryQuery(protectedOnly = false).whereClause()
        assertEquals(off.sql, on.sql)
        assertFalse(on.sql.contains("is_locked"))
    }

    @Test
    fun `source ALL means all sources`() {
        val sql = LibraryQuery(
            sourceFilters = setOf(SourceFilter.ALL, SourceFilter.TIKTOK)
        ).whereClause().sql
        assertFalse(sql.contains("source ="))
    }

    @Test
    fun `every sort order ends with the id tie-breaker`() {
        for (order in SortOrder.entries) {
            val sql = LibraryQuery(sortOrder = order).toSupportQuery().sql
            assertTrue("$order must tie-break by id: $sql", sql.endsWith(", id ASC"))
            val idsSql = LibraryQuery(sortOrder = order).toIdsQuery().sql
            assertTrue(idsSql.endsWith(", id ASC"))
        }
    }

    @Test
    fun `blank or diacritic-only search adds no clause`() {
        assertEquals(
            "WHERE 1 = 1",
            LibraryQuery(search = "  ").whereClause().sql
        )
        assertEquals(
            "WHERE 1 = 1",
            LibraryQuery(search = "َّ").whereClause().sql
        )
    }
}
