package com.myvideolibrary.app.data.health

import com.myvideolibrary.app.data.local.dao.LibraryCountDao
import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.model.SortOrder
import com.myvideolibrary.app.data.model.SourceFilter
import com.myvideolibrary.app.data.repository.LibraryQuery

/**
 * In-app live test for filters/search/counts, in two phases:
 *
 *  Phase 1 — ISOLATED: runs against a throwaway store (in-memory database or
 *  a copy), inserts deterministic fixtures, asserts that every card count
 *  equals its list, Arabic-normalised search finds its variants, LIKE
 *  metacharacters match literally, hidden categories stay hidden, bucket
 *  sums reconcile, and sorting is deterministic. Fixtures are always
 *  deleted afterwards and the store must return to its baseline count.
 *
 *  Phase 2 — LIVE: same assertions against the real library, but only after
 *  a CONFIRMED backup (restore already verified, e.g. in phase 1 / an
 *  isolated restore), with explicit user confirmation. Fixtures carry a
 *  unique marker, are deleted, then the backup is restored (replace, not
 *  append) and every count is compared with the pre-test snapshot.
 *
 * Safety gates for phase 2 — all checked BEFORE any mutation, any failure
 * aborts with a failed report and zero writes:
 *  - explicit user confirmation;
 *  - backup marked restore-verified, fresh, and taken at the current row
 *    count (library unchanged since the backup);
 *  - the restorer must REPLACE the library. An append-style restore (the
 *    current BackupManager.restore inserts copies with id = 0) would
 *    duplicate the whole library, so it is refused here;
 *  - no leftover fixtures from an earlier run with the same marker.
 *
 * During phase 2 the user must not edit the library: the final restore
 * returns it to the backup state by design.
 */

/** Minimal store the runner needs; backed by Room in the app, fake in tests. */
interface LibraryTestStore {
    suspend fun count(query: LibraryQuery): Int
    suspend fun ids(query: LibraryQuery): List<Long>
    suspend fun insert(videos: List<VideoEntity>): List<Long>
    suspend fun delete(ids: List<Long>)
    suspend fun totalCount(): Int
}

/** Room-backed [LibraryTestStore] over the real (or in-memory) database. */
class DaoLibraryTestStore(
    private val videoDao: VideoDao,
    private val countDao: LibraryCountDao
) : LibraryTestStore {
    override suspend fun count(query: LibraryQuery): Int =
        countDao.countOnce(query.toCountQuery())

    override suspend fun ids(query: LibraryQuery): List<Long> =
        countDao.idsOnce(query.toIdsQuery())

    override suspend fun insert(videos: List<VideoEntity>): List<Long> =
        videoDao.insertAll(videos)

    override suspend fun delete(ids: List<Long>) {
        if (ids.isNotEmpty()) videoDao.deleteByIds(ids)
    }

    override suspend fun totalCount(): Int =
        countDao.countOnce(LibraryQuery().toCountQuery())
}

/** A backup the caller has taken AND verified restorable before phase 2. */
data class BackupConfirmation(
    val backupId: String,
    val createdAtMillis: Long,
    /** Library row count when the backup was taken. */
    val videoCountAtBackup: Int,
    /** True only after a successful test restore (isolated) of this backup. */
    val restoreVerified: Boolean,
    val checksum: String? = null
)

/**
 * Restores a confirmed backup. [replacesExistingLibrary] must be true:
 * restoring must return the library to exactly the backup state.
 */
interface BackupRestorer {
    val replacesExistingLibrary: Boolean
    /** Returns the number of videos in the library after the restore. */
    suspend fun restore(confirmation: BackupConfirmation): Int
}

enum class LiveTestPhase { ISOLATED, LIVE }

data class LiveTestCheck(val nameAr: String, val passed: Boolean, val detailAr: String)

data class LiveTestReport(
    val phase: LiveTestPhase,
    val checks: List<LiveTestCheck>,
    val startedAtMillis: Long,
    val finishedAtMillis: Long,
    val cleanupOk: Boolean,
    /** Phase 2 only: true when the backup restore + count comparison passed. */
    val restoreOk: Boolean? = null
) {
    val passedCount: Int get() = checks.count { it.passed }
    val failedCount: Int get() = checks.count { !it.passed }
    val allPassed: Boolean get() = failedCount == 0 && cleanupOk && restoreOk != false

    fun summaryAr(): String {
        val phaseAr = when (phase) {
            LiveTestPhase.ISOLATED -> "المرحلة المعزولة"
            LiveTestPhase.LIVE -> "المرحلة الحية"
        }
        val head = "$phaseAr: $passedCount ناجح، $failedCount فاشل" +
            if (allPassed) " — الكل سليم" else " — توجد مشاكل"
        val lines = checks.joinToString("\n") {
            (if (it.passed) "✓ " else "✗ ") + it.nameAr +
                if (it.detailAr.isNotBlank()) " — ${it.detailAr}" else ""
        }
        return head + "\n" + lines
    }
}

class LibraryLiveTestRunner(
    private val clock: () -> Long = System::currentTimeMillis
) {

    /** Phase 1: isolated store (in-memory/copy). No backup needed. */
    suspend fun runIsolated(store: LibraryTestStore, runId: String): LiveTestReport {
        val started = clock()
        val checks = mutableListOf<LiveTestCheck>()
        val marker = marker(runId)
        val baselineTotal = store.totalCount()
        var inserted: List<Long> = emptyList()
        var cleanupOk = false
        try {
            if (store.count(LibraryQuery(search = marker)) != 0) {
                checks += fail("لا بقايا اختبار سابق", "وجدت بيانات بالعلامة $marker قبل البدء")
            } else {
                val baseline = snapshot(store, marker)
                inserted = store.insert(fixtures(marker))
                runAssertions(store, marker, inserted, baseline, checks)
            }
        } catch (t: Throwable) {
            checks += fail("إكمال المرحلة المعزولة", t.message ?: t.javaClass.simpleName)
        } finally {
            cleanupOk = cleanup(store, inserted, marker, baselineTotal, checks)
        }
        return LiveTestReport(
            LiveTestPhase.ISOLATED, checks, started, clock(), cleanupOk
        )
    }

    /**
     * Phase 2: real library. Refuses (zero writes) unless every gate in the
     * class doc passes. After the assertions, fixtures are deleted, the
     * backup is restored, and counts are compared with the pre-test snapshot.
     */
    suspend fun runLive(
        store: LibraryTestStore,
        runId: String,
        confirmation: BackupConfirmation,
        restorer: BackupRestorer,
        userConfirmed: Boolean,
        maxBackupAgeMillis: Long = DEFAULT_MAX_BACKUP_AGE_MILLIS
    ): LiveTestReport {
        val started = clock()
        val checks = mutableListOf<LiveTestCheck>()
        val marker = marker(runId)

        // ---- Gates: no mutation before all of these pass. ----
        val now = clock()
        val currentTotal = store.totalCount()
        val gateFailures = mutableListOf<String>()
        if (!userConfirmed) gateFailures += "لا تأكيد صريح من المستخدم"
        if (!confirmation.restoreVerified) {
            gateFailures += "النسخة ${confirmation.backupId} غير مؤكدة الاستعادة"
        }
        if (!restorer.replacesExistingLibrary) {
            gateFailures += "الاستعادة إضافية لا استبدالية، ستضاعف المكتبة"
        }
        if (confirmation.createdAtMillis > now ||
            now - confirmation.createdAtMillis > maxBackupAgeMillis
        ) {
            gateFailures += "النسخة قديمة أو بتاريخ مستقبلي"
        }
        if (confirmation.videoCountAtBackup != currentTotal) {
            gateFailures += "عدد المكتبة تغير بعد النسخة " +
                "(${confirmation.videoCountAtBackup} ← $currentTotal)"
        }
        if (store.count(LibraryQuery(search = marker)) != 0) {
            gateFailures += "بقايا اختبار سابق بالعلامة $marker"
        }
        if (gateFailures.isNotEmpty()) {
            checks += fail("بوابات الأمان قبل الاختبار الحي", gateFailures.joinToString("، "))
            return LiveTestReport(
                LiveTestPhase.LIVE, checks, started, clock(),
                cleanupOk = true, restoreOk = false
            )
        }
        checks += pass("بوابات الأمان قبل الاختبار الحي", "نسخة مؤكدة ${confirmation.backupId}")

        val baseline = snapshot(store, marker)
        var inserted: List<Long> = emptyList()
        var cleanupOk = false
        var restoreOk = false
        try {
            inserted = store.insert(fixtures(marker))
            runAssertions(store, marker, inserted, baseline, checks)
        } catch (t: Throwable) {
            checks += fail("إكمال المرحلة الحية", t.message ?: t.javaClass.simpleName)
        } finally {
            cleanupOk = cleanup(store, inserted, marker, currentTotal, checks)
        }

        // ---- Restore the confirmed backup and compare every count. ----
        try {
            val restoredCount = restorer.restore(confirmation)
            val after = snapshot(store, marker)
            val mismatches = baseline.keys.filter { baseline[it] != after[it] }
            restoreOk = restoredCount == confirmation.videoCountAtBackup &&
                mismatches.isEmpty() && store.totalCount() == currentTotal
            checks += if (restoreOk) {
                pass(
                    "استيراد النسخة المؤكدة ومقارنة الأعداد",
                    "رجع العدد إلى $currentTotal وكل الأعداد مطابقة لما قبل الاختبار"
                )
            } else {
                fail(
                    "استيراد النسخة المؤكدة ومقارنة الأعداد",
                    "المستورد $restoredCount، المتوقع ${confirmation.videoCountAtBackup}" +
                        if (mismatches.isNotEmpty())
                            "، أعداد مختلفة: ${mismatches.joinToString()}" else ""
                )
            }
        } catch (t: Throwable) {
            restoreOk = false
            checks += fail(
                "استيراد النسخة المؤكدة ومقارنة الأعداد",
                "فشلت الاستعادة من ${confirmation.backupId}: ${t.message}. " +
                    "لا تحذف النسخة، استعدها يدويًا"
            )
        }
        return LiveTestReport(
            LiveTestPhase.LIVE, checks, started, clock(), cleanupOk, restoreOk
        )
    }

    // ---- Assertions shared by both phases (deltas over the baseline) ----

    private suspend fun runAssertions(
        store: LibraryTestStore,
        marker: String,
        inserted: List<Long>,
        baseline: Map<String, Int>,
        checks: MutableList<LiveTestCheck>
    ) {
        val hiddenCategory = "مخفي-$marker"
        // name -> (query, expected delta over baseline)
        val cases: List<Triple<String, LibraryQuery, Int>> = listOf(
            Triple("كل بيانات الاختبار بالعلامة", LibraryQuery(search = marker), 8),
            Triple("بحث مطبّع: احمد يجد أَحْمَد", LibraryQuery(search = "احمد"), 2),
            Triple("بحث مطبّع: المدرسه تجد المَدْرَسَة", LibraryQuery(search = "المدرسه"), 2),
            Triple(
                "تهريب LIKE حرفي: 100%_ لا نمط",
                LibraryQuery(search = "100%_"), 1
            ),
            Triple(
                "تصنيف مطبّع: اطفال يجد أطفال",
                LibraryQuery(search = marker, categories = setOf("اطفال")), 3
            ),
            Triple(
                "تصنيف مخفي مستبعد من العرض العام",
                LibraryQuery(search = marker, excludedCategories = setOf(hiddenCategory)), 7
            ),
            Triple(
                "فتح التصنيف المخفي صراحة",
                LibraryQuery(search = marker, categories = setOf(hiddenCategory)), 1
            ),
            Triple(
                "المفضلة فقط",
                LibraryQuery(search = marker, favoritesOnly = true), 3
            ),
            Triple(
                "مصدر تيك توك",
                LibraryQuery(search = marker, sourceFilters = setOf(SourceFilter.TIKTOK)), 2
            ),
            Triple(
                "مصدر آخر (ليس تيك توك/يوتيوب)",
                LibraryQuery(search = marker, sourceFilters = setOf(SourceFilter.OTHER)), 4
            ),
            Triple(
                "نوع صورة",
                LibraryQuery(search = marker, mediaTypes = setOf("image")), 1
            ),
            Triple(
                "وسم كامل: عائلة",
                LibraryQuery(search = marker, tags = setOf("عائلة")), 3
            ),
            Triple(
                "بدون تصنيف",
                LibraryQuery(search = marker, uncategorizedOnly = true), 1
            )
        )
        for ((name, query, expectedDelta) in cases) {
            check(checks, name) {
                val count = store.count(query)
                val ids = store.ids(query)
                val delta = count - (baseline[name] ?: 0)
                val ok = delta == expectedDelta && count == ids.size
                ok to "العدّ $count، القائمة ${ids.size}، الزيادة $delta (المتوقع $expectedDelta)"
            }
        }

        // Bucket reconciliation within the marker slice.
        check(checks, "مجموع التصنيفات + بدون تصنيف = الكل") {
            val total = store.count(LibraryQuery(search = marker))
            val parts = listOf("أطفال", "رياضة", hiddenCategory).sumOf {
                store.count(LibraryQuery(search = marker, categories = setOf(it)))
            } + store.count(LibraryQuery(search = marker, uncategorizedOnly = true))
            (parts == total) to "المجموع $parts، الكل $total"
        }
        check(checks, "مجموع المصادر = الكل") {
            val total = store.count(LibraryQuery(search = marker))
            val parts = listOf(
                SourceFilter.TIKTOK, SourceFilter.YOUTUBE, SourceFilter.OTHER
            ).sumOf {
                store.count(LibraryQuery(search = marker, sourceFilters = setOf(it)))
            }
            (parts == total) to "المجموع $parts، الكل $total"
        }

        // Deterministic sort: same order twice, ties broken by ascending id.
        check(checks, "فرز ثابت وكاسر تعادل بالمعرف") {
            val query = LibraryQuery(search = marker, sortOrder = SortOrder.NAME_ASC)
            val first = store.ids(query)
            val second = store.ids(query)
            val tieIds = inserted.takeLast(2) // identical title/date/duration/size
            val tieOrderOk = first.indexOf(tieIds[0]) in 0 until first.indexOf(tieIds[1])
            (first == second && tieOrderOk && first.size == 8) to
                "ترتيبان متطابقان: ${first == second}، تعادل مرتب بالمعرف: $tieOrderOk"
        }
    }

    /** Baseline counts for the assertion queries, keyed by check name. */
    private suspend fun snapshot(
        store: LibraryTestStore,
        marker: String
    ): Map<String, Int> {
        // The search-only cases have non-marker baselines (the real library
        // may already contain "احمد"); the marker-scoped cases baseline at 0
        // because the marker is unique per run. Snapshot all of them anyway.
        val queries = mapOf(
            "كل بيانات الاختبار بالعلامة" to LibraryQuery(search = marker),
            "بحث مطبّع: احمد يجد أَحْمَد" to LibraryQuery(search = "احمد"),
            "بحث مطبّع: المدرسه تجد المَدْرَسَة" to LibraryQuery(search = "المدرسه"),
            "تهريب LIKE حرفي: 100%_ لا نمط" to LibraryQuery(search = "100%_")
        )
        return queries.mapValues { (_, query) -> store.count(query) }
    }

    private suspend fun cleanup(
        store: LibraryTestStore,
        inserted: List<Long>,
        marker: String,
        baselineTotal: Int,
        checks: MutableList<LiveTestCheck>
    ): Boolean {
        return try {
            store.delete(inserted)
            val remaining = store.count(LibraryQuery(search = marker))
            val total = store.totalCount()
            val ok = remaining == 0 && total == baselineTotal
            checks += if (ok) {
                pass("حذف بيانات الاختبار", "رجع العدد إلى $baselineTotal ولا بقايا")
            } else {
                fail(
                    "حذف بيانات الاختبار",
                    "بقايا بالعلامة: $remaining، العدد $total (قبل الاختبار $baselineTotal)"
                )
            }
            ok
        } catch (t: Throwable) {
            checks += fail("حذف بيانات الاختبار", t.message ?: t.javaClass.simpleName)
            false
        }
    }

    private suspend fun check(
        checks: MutableList<LiveTestCheck>,
        name: String,
        block: suspend () -> Pair<Boolean, String>
    ) {
        try {
            val (ok, detail) = block()
            checks += if (ok) pass(name, detail) else fail(name, detail)
        } catch (t: Throwable) {
            checks += fail(name, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun pass(name: String, detail: String) = LiveTestCheck(name, true, detail)
    private fun fail(name: String, detail: String) = LiveTestCheck(name, false, detail)

    private fun marker(runId: String): String {
        val clean = runId.filter { it.isLetterOrDigit() }
        require(clean.isNotEmpty()) { "runId must contain letters or digits" }
        return "LIVETEST$clean"
    }

    /**
     * Eight deterministic fixtures. Titles carry the unique [marker] so the
     * whole set is findable/deletable as one slice; local paths point at a
     * non-existent directory (the test never creates media files).
     */
    private fun fixtures(marker: String): List<VideoEntity> {
        val base = 1_700_000_000_000L
        fun video(
            title: String,
            category: String?,
            tags: String?,
            source: String,
            mediaType: String = "video",
            favorite: Boolean = false,
            created: Long = base,
            hash: String? = null
        ) = VideoEntity(
            title = "$title $marker",
            description = "بيانات اختبار حي $marker",
            localPath = "/nonexistent/$marker/${title.hashCode()}.mp4",
            source = source,
            mediaType = mediaType,
            category = category,
            tags = tags,
            duration = 60_000,
            fileSize = 1_000_000,
            createdDate = created,
            isFavorite = favorite,
            contentHash = hash
        )
        return listOf(
            video(
                "أَحْمَد في المَدْرَسَة 100%_", "أطفال", "عائلة,تعليم",
                "tiktok", favorite = true, hash = "dup-$marker"
            ),
            video(
                "احمد في المدرسه 1000X", "اطفال", "عائلة",
                "youtube", hash = "dup-$marker"
            ),
            video(
                "مباراة رياضية", "رياضة", "رياضة",
                "youtube", favorite = true, created = base + 1
            ),
            video(
                "نشيد صوتي", null, "عائلة",
                "local_import", mediaType = "audio", created = base + 2
            ),
            video(
                "صورة عائلية", "أطفال", "صور",
                "local_import", mediaType = "image", favorite = true, created = base + 3
            ),
            video(
                "سري", "مخفي-$marker", "خاصة",
                "tiktok", created = base + 4
            ),
            // Tie pair: identical title/date/duration/size — order must be id ASC.
            video("مكرر", "رياضة", "رياضة", "other", created = base + 5),
            video("مكرر", "رياضة", "رياضة", "other", created = base + 5)
        )
    }

    companion object {
        const val DEFAULT_MAX_BACKUP_AGE_MILLIS: Long = 24L * 60 * 60 * 1000
    }
}
