package com.myvideolibrary.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOnlyMarkerTest {

    @Test fun `new isolated clip is marked by title and tag`() {
        assertTrue(VoiceOnlyMarker.isVoiceOnly("نشيد — صوت فقط", "صوت فقط"))
        assertTrue(VoiceOnlyMarker.isVoiceOnly("نشيد — صوت فقط 2", null))
    }

    @Test fun `clip isolated before the mark is recognised by old suffix`() {
        assertTrue(VoiceOnlyMarker.isVoiceOnly("نشيد صوت", null))
        assertTrue(VoiceOnlyMarker.isVoiceOnly("نشيد صوت 3", "عائلة"))
    }

    @Test fun `renamed clip keeps the mark through its tag`() {
        assertTrue(VoiceOnlyMarker.isVoiceOnly("اسم جديد", "عائلة,صوت فقط"))
    }

    @Test fun `ordinary clips are not marked`() {
        assertFalse(VoiceOnlyMarker.isVoiceOnly("نشيد الصباح", null))
        assertFalse(VoiceOnlyMarker.isVoiceOnly("صوت", null))
        assertFalse(VoiceOnlyMarker.isVoiceOnly(null, null))
    }

    @Test fun `hidden or protected category is dropped so the clip surfaces`() {
        val blocked = setOf("مخفي", "Protected")
        assertEquals(null, VoiceOnlyMarker.surfaceCategory("مخفي", blocked))
        assertEquals(null, VoiceOnlyMarker.surfaceCategory(" protected ", blocked))
        assertEquals("عائلة", VoiceOnlyMarker.surfaceCategory("عائلة", blocked))
        assertEquals(null, VoiceOnlyMarker.surfaceCategory(null, blocked))
        assertEquals(null, VoiceOnlyMarker.surfaceCategory("  ", blocked))
    }

    @Test fun `tag is added once and other tags kept`() {
        assertEquals("عائلة,صوت فقط", VoiceOnlyMarker.withTag("عائلة"))
        assertEquals("صوت فقط", VoiceOnlyMarker.withTag("صوت فقط"))
        assertEquals("صوت فقط", VoiceOnlyMarker.withTag(null))
    }
}
