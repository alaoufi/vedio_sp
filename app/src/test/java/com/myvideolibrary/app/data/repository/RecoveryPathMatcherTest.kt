package com.myvideolibrary.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryPathMatcherTest {
    @Test
    fun repairsOnlyAnExactUniqueFilenameAndSizeMatch() {
        val result = RecoveryPathMatcher.match(
            records = listOf(RecoveryPathMatcher.Record(1, "clip.mp4", 100L)),
            candidates = listOf(RecoveryPathMatcher.Candidate("/app/videos/clip.mp4", "clip.mp4", 100L)),
            occupiedPaths = emptySet()
        )

        assertEquals(mapOf(1L to "/app/videos/clip.mp4"), result.matches)
        assertTrue(result.ambiguousIds.isEmpty())
    }

    @Test
    fun leavesMultipleIdenticalCandidatesUnchangedAsAmbiguous() {
        val result = RecoveryPathMatcher.match(
            records = listOf(RecoveryPathMatcher.Record(1, "clip.mp4", 100L)),
            candidates = listOf(
                RecoveryPathMatcher.Candidate("/app/videos/clip.mp4", "clip.mp4", 100L),
                RecoveryPathMatcher.Candidate("/app/downloads/clip.mp4", "clip.mp4", 100L)
            ),
            occupiedPaths = emptySet()
        )

        assertTrue(result.matches.isEmpty())
        assertEquals(setOf(1L), result.ambiguousIds)
    }

    @Test
    fun doesNotMatchWhenFileSizeDiffers() {
        val result = RecoveryPathMatcher.match(
            records = listOf(RecoveryPathMatcher.Record(1, "clip.mp4", 100L)),
            candidates = listOf(RecoveryPathMatcher.Candidate("/app/videos/clip.mp4", "clip.mp4", 101L)),
            occupiedPaths = emptySet()
        )

        assertTrue(result.matches.isEmpty())
        assertTrue(result.ambiguousIds.isEmpty())
    }

    @Test
    fun refusesToAttachOneFileToTwoExistingRecords() {
        val result = RecoveryPathMatcher.match(
            records = listOf(
                RecoveryPathMatcher.Record(1, "clip.mp4", 100L),
                RecoveryPathMatcher.Record(2, "clip.mp4", 100L)
            ),
            candidates = listOf(RecoveryPathMatcher.Candidate("/app/videos/clip.mp4", "clip.mp4", 100L)),
            occupiedPaths = emptySet()
        )

        assertTrue(result.matches.isEmpty())
        assertEquals(setOf(1L, 2L), result.ambiguousIds)
    }

    @Test
    fun doesNotReuseAFileAlreadyReferencedByAnotherRecord() {
        val result = RecoveryPathMatcher.match(
            records = listOf(RecoveryPathMatcher.Record(1, "clip.mp4", 100L)),
            candidates = listOf(RecoveryPathMatcher.Candidate("/app/videos/clip.mp4", "clip.mp4", 100L)),
            occupiedPaths = setOf("/app/videos/clip.mp4")
        )

        assertTrue(result.matches.isEmpty())
        assertTrue(result.ambiguousIds.isEmpty())
    }
}
