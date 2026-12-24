package com.myvideolibrary.app.data.health

import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.model.SortOrder
import com.myvideolibrary.app.data.model.SourceFilter
import com.myvideolibrary.app.data.repository.ArabicSearchNormalizer
import com.myvideolibrary.app.data.repository.LibraryQuery
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Runner logic against an in-memory fake store whose predicate mirrors
 * LibraryQuery semantics (normalised search/category/tags, exclusions,
 * buckets, id tie-break). The real SQL is exercised by the in-app phase 1
 * against an in-memory Room database.
 */
class LibraryLiveTestRunnerTest {

    private val now = 1_800_000_000_000L
    private val runner = LibraryLiveTestRunner(clock = { now })

    private class FakeStore(initial: List<VideoEntity> = emptyList()) : LibraryTestStore {
        val rows = initial.toMutableList()
        private var nextId = (initial.maxOfOrNull { it.id } ?: 0) + 1

        override suspend fun count(query: LibraryQuery): Int =
            rows.count { matches(it, query) }

        override suspend fun ids(query: LibraryQuery): List<Long> =
            rows.filter { matches(it, query) }
                .sortedWith(comparator(query.sortOrder))
                .map { it.id }

        override suspend fun insert(videos: List<VideoEntity>): List<Long> =
            videos.map { video ->
                val id = nextId++
                rows += video.copy(id = id)
                id
            }

        override suspend fun delete(ids: List<Long>) {
            rows.removeAll { it.id in ids }
        }

        override suspend fun totalCount(): Int = rows.size

        fun snapshot(): List<VideoEntity> = rows.toList()
        fun replaceWith(snapshot: List<VideoEntity>) {
            rows.clear()
            rows.addAll(snapshot)
        }

        private fun comparator(order: SortOrder): Comparator<VideoEntity> {
            val primary: Comparator<VideoEntity> = when (order) {
                SortOrder.NAME_ASC -> compareBy { it.title.lowercase() }
                SortOrder.NAME_DESC -> compareByDescending { it.title.lowercase() }
                SortOrder.DATE_ADDED_DESC -> compareByDescending { it.createdDate }
                SortOrder.DATE_ADDED_ASC -> compareBy { it.createdDate }
                SortOrder.DURATION_DESC -> compareByDescending { it.duration }
                SortOrder.DURATION_ASC -> compareBy { it.duration }
                SortOrder.SIZE_DESC -> compareByDescending { it.fileSize }
                SortOrder.SIZE_ASC -> compareBy { it.fileSize }
                SortOrder.LAST_PLAYED_DESC -> compareByDescending {
                    maxOf(it.lastPlayedDate ?: 0L, it.createdDate)
                }
                SortOrder.CUSTOM -> compareByDescending {
                    if (it.sortIndex == 0L) it.createdDate else it.sortIndex
                }
                SortOrder.CATEGORY_ASC -> compareBy(
                    { it.category.isNullOrBlank() },
                    { it.category?.lowercase() ?: "" },
                    { it.title.lowercase() }
                )
            }
            return primary.thenBy { it.id }
        }

        private fun matches(v: VideoEntity, q: LibraryQuery): Boolean {
            val term = ArabicSearchNormalizer.normalize(q.search)
            if (term.isNotEmpty()) {
                val haystacks = listOf(v.title, v.description, v.tags)
                    .map { ArabicSearchNormalizer.normalize(it) }
                if (haystacks.none { term in it }) return false
            }
            if (q.folderId != null && v.folderId != q.folderId) return false
            if (q.noFolderOnly && v.folderId != null) return false
            if (q.favoritesOnly && !v.isFavorite) return false
            val category = ArabicSearchNormalizer.normalize(v.category)
            if (q.categories.isNotEmpty()) {
                if (category !in q.categories.map { ArabicSearchNormalizer.normalize(it) }) {
                    return false
                }
            } else {
                if (q.uncategorizedOnly && !v.category.isNullOrBlank()) return false
                val excluded = q.excludedCategories
                    .map { ArabicSearchNormalizer.normalize(it) }
                if (category.isNotEmpty() && category in excluded) return false
            }
            if (q.mediaTypes.isNotEmpty() &&
                v.mediaType.lowercase() !in q.mediaTypes.map { it.lowercase() }
            ) return false
            if (q.tags.isNotEmpty()) {
                val own = v.tags.orEmpty().split(',')
                    .map { ArabicSearchNormalizer.normalize(it) }.toSet()
                if (q.tags.none { ArabicSearchNormalizer.normalize(it) in own }) return false
            }
            if (q.sourceFilters.isNotEmpty() && SourceFilter.ALL !in q.sourceFilters) {
                val inBucket = q.sourceFilters.any { filter ->
                    when (filter) {
                        SourceFilter.TIKTOK -> v.source == "tiktok"
                        SourceFilter.YOUTUBE -> v.source == "youtube"
                        SourceFilter.OTHER -> v.source != "tiktok" && v.source != "youtube"
                        SourceFilter.ALL -> true
                    }
                }
                if (!inBucket) return false
            }
            return true
        }
    }

    private fun existing(title: String) = VideoEntity(
        id = 1,
        title = title,
        localPath = "/existing.mp4",
        source = "local_import",
        createdDate = now - 1000
    )

    @Test
    fun `isolated phase passes and cleans up to baseline`() = runBlocking {
        val store = FakeStore()
        val report = runner.runIsolated(store, "unit1")
        assertTrue(report.summaryAr(), report.allPassed)
        assertEquals(0, store.totalCount())
        assertEquals(report.checks.size, report.passedCount)
    }

    @Test
    fun `live phase restores confirmed backup and counts match snapshot`() = runBlocking {
        val store = FakeStore(listOf(existing("احمد قديم")))
        val snapshot = store.snapshot()
        val restorer = object : BackupRestorer {
            override val replacesExistingLibrary = true
            override suspend fun restore(confirmation: BackupConfirmation): Int {
                store.replaceWith(snapshot)
                return store.totalCount()
            }
        }
        val report = runner.runLive(
            store = store,
            runId = "unit2",
            confirmation = BackupConfirmation(
                backupId = "b1",
                createdAtMillis = now - 60_000,
                videoCountAtBackup = 1,
                restoreVerified = true
            ),
            restorer = restorer,
            userConfirmed = true
        )
        assertTrue(report.summaryAr(), report.allPassed)
        assertEquals(true, report.restoreOk)
        assertEquals(1, store.totalCount())
        assertEquals("احمد قديم", store.rows.single().title)
    }

    @Test
    fun `live phase refuses unsafe backups without any write`() = runBlocking {
        val replacing = object : BackupRestorer {
            override val replacesExistingLibrary = true
            override suspend fun restore(confirmation: BackupConfirmation): Int = -1
        }
        val appending = object : BackupRestorer {
            override val replacesExistingLibrary = false
            override suspend fun restore(confirmation: BackupConfirmation): Int = -1
        }
        val good = BackupConfirmation("b1", now - 60_000, 1, restoreVerified = true)
        val cases = listOf(
            Triple(good.copy(restoreVerified = false), replacing, true),
            Triple(good, appending, true),
            Triple(good.copy(createdAtMillis = now - 48L * 60 * 60 * 1000), replacing, true),
            Triple(good.copy(videoCountAtBackup = 99), replacing, true),
            Triple(good, replacing, false)
        )
        for ((confirmation, restorer, confirmed) in cases) {
            val store = FakeStore(listOf(existing("احمد قديم")))
            val report = runner.runLive(
                store, "unit3", confirmation, restorer, userConfirmed = confirmed
            )
            assertFalse(report.allPassed)
            assertEquals(false, report.restoreOk)
            assertEquals("no writes on refusal", 1, store.totalCount())
            assertEquals("احمد قديم", store.rows.single().title)
        }
    }
}
