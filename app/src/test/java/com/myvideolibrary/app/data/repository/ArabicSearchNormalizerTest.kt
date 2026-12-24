package com.myvideolibrary.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArabicSearchNormalizerTest {

    @Test
    fun `hamza forms fold to bare alef`() {
        assertEquals("احمد", ArabicSearchNormalizer.normalize("أحمد"))
        assertEquals("اسلام", ArabicSearchNormalizer.normalize("إسلام"))
        assertEquals("امن", ArabicSearchNormalizer.normalize("آمن"))
    }

    @Test
    fun `teh marbuta and alef maksura fold`() {
        assertEquals("المدرسه", ArabicSearchNormalizer.normalize("المدرسة"))
        assertEquals("علي", ArabicSearchNormalizer.normalize("على"))
        assertEquals("موسي", ArabicSearchNormalizer.normalize("موسى"))
        assertEquals("سوال", ArabicSearchNormalizer.normalize("سؤال"))
        assertEquals("قاري", ArabicSearchNormalizer.normalize("قارئ"))
    }

    @Test
    fun `diacritics and tatweel are removed`() {
        assertEquals("احمد في المدرسه", ArabicSearchNormalizer.normalize("أَحْمَد فِي المَدْرَسَة"))
        assertEquals("كتاب", ArabicSearchNormalizer.normalize("كتـــاب"))
        assertEquals("محمد", ArabicSearchNormalizer.normalize("مُحَمَّد"))
    }

    @Test
    fun `whitespace runs collapse and trim`() {
        assertEquals("احمد في المدرسه", ArabicSearchNormalizer.normalize("  احمد   في\tالمدرسه  "))
        assertEquals("احمد في", ArabicSearchNormalizer.normalize("احمد\u00A0\u00A0في"))
        assertEquals("", ArabicSearchNormalizer.normalize("   "))
        assertEquals("", ArabicSearchNormalizer.normalize(null))
    }

    @Test
    fun `ascii case folds and digits are left as typed`() {
        assertEquals("youtube 4k", ArabicSearchNormalizer.normalize("YouTube 4K"))
        // Documented limit: Arabic-Indic digits are not folded (parser depth).
        assertEquals("جزء ١٢", ArabicSearchNormalizer.normalize("جزء ١٢"))
    }

    @Test
    fun `normalize is idempotent`() {
        val once = ArabicSearchNormalizer.normalize("أَحْمَد  فِي المَدْرَسَة")
        assertEquals(once, ArabicSearchNormalizer.normalize(once))
    }

    @Test
    fun `like metacharacters are escaped literally`() {
        assertEquals("100\\%\\_", ArabicSearchNormalizer.escapeLike("100%_"))
        assertEquals("a\\\\b", ArabicSearchNormalizer.escapeLike("a\\b"))
        assertEquals("%100\\%\\_%", ArabicSearchNormalizer.containsPattern("100%_"))
    }

    @Test
    fun `contains pattern normalises and rejects empty terms`() {
        assertEquals("%احمد%", ArabicSearchNormalizer.containsPattern(" أَحْمَد "))
        assertNull(ArabicSearchNormalizer.containsPattern("  "))
        assertNull(ArabicSearchNormalizer.containsPattern("َّ"))
        assertNull(ArabicSearchNormalizer.containsPattern(null))
    }

    @Test
    fun `sql expression mirrors the kotlin rules`() {
        val sql = ArabicSearchNormalizer.sqlNormalizedExpression("title")
        // Same tables drive both sides: spot-check each rule family.
        assertTrue(sql.startsWith("TRIM(LOWER(REPLACE("))
        assertTrue(sql.contains("COALESCE(title, '')"))
        assertTrue(sql.contains("CHAR(1571), CHAR(1575)")) // أ -> ا
        assertTrue(sql.contains("CHAR(1577), CHAR(1607)")) // ة -> ه
        assertTrue(sql.contains("CHAR(1600), ''")) // tatweel removed
        assertTrue(sql.contains("CHAR(1614), ''")) // fatha removed
        assertTrue(sql.contains("CHAR(160), ' '")) // NBSP -> space
        assertTrue(sql.contains("REPLACE(") && sql.contains("'  ', ' '")) // collapse
    }
}
