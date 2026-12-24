package com.myvideolibrary.app.data.health

import java.io.File

/** Severity of one health check / of the whole report (worst check wins). */
enum class HealthStatus { OK, WARN, FAIL }

/** One line of the library health card. Titles/details are user-facing Arabic. */
data class HealthCheck(
    val id: String,
    val titleAr: String,
    val status: HealthStatus,
    val detailAr: String
)

/** Size of one data vessel (media dir, thumbnails, backups, database, …). */
data class VesselSize(
    val nameAr: String,
    val bytes: Long,
    val fileCount: Int
)

/** A library row whose local file is gone. */
data class MissingFile(
    val videoId: Long,
    val title: String,
    val path: String
)

/** Duplicate summary from content_hash groups. */
data class DuplicateSummary(
    val groups: Int,
    val videosInvolved: Int,
    /** Copies beyond the first in each group — what deleting duplicates frees. */
    val extraCopies: Int
) {
    companion object {
        val NONE = DuplicateSummary(0, 0, 0)
    }
}

/**
 * Everything [LibraryHealth.evaluate] needs, gathered by
 * [LibraryHealthCollector] (or a test). Bucket sums are nullable: pass null
 * when that breakdown was not computed, and the check is skipped rather than
 * guessed.
 */
data class LibraryHealthInput(
    /** All rows, including hidden categories (unfiltered count). */
    val totalVideos: Int,
    /** Rows in the current filtered view, if known. */
    val filteredVideos: Int? = null,
    /** sum(category buckets) + uncategorized, from LibraryBreakdown. */
    val categoryBucketsSum: Int? = null,
    /** sum(source buckets), from LibraryBreakdown. */
    val sourceBucketsSum: Int? = null,
    /** sum(folder buckets) + noFolder, from LibraryBreakdown. */
    val folderBucketsSum: Int? = null,
    /** The total those bucket sums must reconcile with (the breakdown base). */
    val breakdownTotal: Int? = null,
    val missingFiles: List<MissingFile> = emptyList(),
    /** Rows whose file presence could not be checked (content://, remote). */
    val unknownPresenceCount: Int = 0,
    val duplicates: DuplicateSummary = DuplicateSummary.NONE,
    /** Epoch millis of the newest backup, or null if none exists. */
    val lastBackupAtMillis: Long? = null,
    val nowMillis: Long,
    val vessels: List<VesselSize> = emptyList(),
    val backupWarnAgeDays: Long = 7,
    val backupFailAgeDays: Long = 30
)

/** Evaluated health report rendered by the health card. */
data class LibraryHealthReport(
    val generatedAtMillis: Long,
    val overall: HealthStatus,
    val checks: List<HealthCheck>,
    val totalVideos: Int,
    val filteredVideos: Int?,
    val missingFiles: List<MissingFile>,
    val duplicates: DuplicateSummary,
    val lastBackupAtMillis: Long?,
    val vessels: List<VesselSize>
) {
    val totalVesselBytes: Long get() = vessels.sumOf { it.bytes }
}

/**
 * Pure health evaluation: matching counts, missing files, duplicates,
 * backup age, vessel sizes. No Android, no I/O — unit-testable as-is.
 */
object LibraryHealth {

    fun evaluate(input: LibraryHealthInput): LibraryHealthReport {
        val checks = mutableListOf<HealthCheck>()

        // 1) Counts reconcile: every breakdown must sum to its base total.
        val mismatches = mutableListOf<String>()
        val base = input.breakdownTotal
        if (base != null) {
            input.categoryBucketsSum?.let {
                if (it != base) mismatches += "التصنيفات $it ≠ الكل $base"
            }
            input.sourceBucketsSum?.let {
                if (it != base) mismatches += "المصادر $it ≠ الكل $base"
            }
            input.folderBucketsSum?.let {
                if (it != base) mismatches += "المجلدات $it ≠ الكل $base"
            }
        }
        val anySum = input.categoryBucketsSum != null ||
            input.sourceBucketsSum != null || input.folderBucketsSum != null
        checks += when {
            base == null || !anySum -> HealthCheck(
                "counts", "تطابق الأعداد", HealthStatus.WARN,
                "لم يُحسب تفصيل الأعداد، فلا يمكن التحقق من تطابق البطاقات مع القوائم"
            )
            mismatches.isEmpty() -> HealthCheck(
                "counts", "تطابق الأعداد", HealthStatus.OK,
                "مجموع التصنيفات والمصادر والمجلدات يساوي الكل ($base)"
            )
            else -> HealthCheck(
                "counts", "تطابق الأعداد", HealthStatus.FAIL,
                "عدم تطابق: " + mismatches.joinToString("، ")
            )
        }

        // 2) Missing local files.
        checks += if (input.missingFiles.isEmpty()) {
            HealthCheck(
                "missing", "الملفات المفقودة", HealthStatus.OK,
                "لا ملفات مفقودة" +
                    if (input.unknownPresenceCount > 0)
                        " (${input.unknownPresenceCount} لم يمكن التحقق منها: روابط/محتوى خارجي)"
                    else ""
            )
        } else {
            HealthCheck(
                "missing", "الملفات المفقودة", HealthStatus.FAIL,
                "${input.missingFiles.size} ملفًا مفقودًا من أصل ${input.totalVideos}: " +
                    input.missingFiles.take(5).joinToString("، ") { it.title } +
                    if (input.missingFiles.size > 5) "…" else ""
            )
        }

        // 3) Duplicates by content hash.
        val dup = input.duplicates
        checks += if (dup.groups == 0) {
            HealthCheck("duplicates", "المكررات", HealthStatus.OK, "لا مكررات بالبصمة")
        } else {
            HealthCheck(
                "duplicates", "المكررات", HealthStatus.WARN,
                "${dup.groups} مجموعة مكررة، ${dup.videosInvolved} مقطعًا، " +
                    "منها ${dup.extraCopies} نسخة زائدة"
            )
        }

        // 4) Backup age.
        val lastBackup = input.lastBackupAtMillis
        checks += when {
            lastBackup == null -> HealthCheck(
                "backup", "آخر نسخة احتياطية", HealthStatus.WARN,
                "لا توجد نسخة احتياطية معروفة — خذ نسخة قبل أي تطوير أو نقل"
            )
            lastBackup > input.nowMillis -> HealthCheck(
                "backup", "آخر نسخة احتياطية", HealthStatus.WARN,
                "تاريخ آخر نسخة في المستقبل، تحقق من ساعة الجهاز"
            )
            else -> {
                val ageDays = (input.nowMillis - lastBackup) / DAY_MILLIS
                when {
                    ageDays >= input.backupFailAgeDays -> HealthCheck(
                        "backup", "آخر نسخة احتياطية", HealthStatus.FAIL,
                        "آخر نسخة قبل $ageDays يومًا — خذ نسخة جديدة الآن"
                    )
                    ageDays >= input.backupWarnAgeDays -> HealthCheck(
                        "backup", "آخر نسخة احتياطية", HealthStatus.WARN,
                        "آخر نسخة قبل $ageDays يومًا"
                    )
                    else -> HealthCheck(
                        "backup", "آخر نسخة احتياطية", HealthStatus.OK,
                        if (ageDays == 0L) "آخر نسخة اليوم" else "آخر نسخة قبل $ageDays يومًا"
                    )
                }
            }
        }

        // 5) Vessel sizes (informational; empty media vessel with rows is a warning).
        val mediaVessel = input.vessels.firstOrNull { it.nameAr.contains("وسائط") }
        checks += when {
            input.vessels.isEmpty() -> HealthCheck(
                "vessels", "مساحة أوعية البيانات", HealthStatus.WARN,
                "لم تُقَس مساحات الأوعية"
            )
            mediaVessel != null && mediaVessel.bytes == 0L && input.totalVideos > 0 ->
                HealthCheck(
                    "vessels", "مساحة أوعية البيانات", HealthStatus.WARN,
                    "وعاء الوسائط فارغ رغم وجود ${input.totalVideos} مقطعًا — تحقق من مكان الملفات"
                )
            else -> HealthCheck(
                "vessels", "مساحة أوعية البيانات", HealthStatus.OK,
                input.vessels.joinToString("، ") {
                    "${it.nameAr}: ${formatBytesAr(it.bytes)} (${it.fileCount} ملفًا)"
                }
            )
        }

        val overall = when {
            checks.any { it.status == HealthStatus.FAIL } -> HealthStatus.FAIL
            checks.any { it.status == HealthStatus.WARN } -> HealthStatus.WARN
            else -> HealthStatus.OK
        }
        return LibraryHealthReport(
            generatedAtMillis = input.nowMillis,
            overall = overall,
            checks = checks,
            totalVideos = input.totalVideos,
            filteredVideos = input.filteredVideos,
            missingFiles = input.missingFiles,
            duplicates = input.duplicates,
            lastBackupAtMillis = input.lastBackupAtMillis,
            vessels = input.vessels
        )
    }

    /** Arabic byte formatting: بايت / ك.ب / م.ب / ج.ب with one decimal. */
    fun formatBytesAr(bytes: Long): String {
        if (bytes < 1024) return "$bytes بايت"
        val units = listOf("ك.ب", "م.ب", "ج.ب", "ت.ب")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        val rounded = String.format(java.util.Locale.US, "%.1f", value)
        return "$rounded ${units[unit]}"
    }

    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
}

/** Recursive vessel measurement; plain java.io so it is unit-testable. */
object VesselSizer {

    /**
     * Measures [root] (file or directory). Symlink cycles are guarded by
     * canonical path; unreadable entries are skipped, never thrown on.
     */
    fun measure(nameAr: String, root: File): VesselSize {
        var bytes = 0L
        var files = 0
        val visitedDirs = HashSet<String>()
        val stack = ArrayDeque<File>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            when {
                current.isDirectory -> {
                    val canonical = runCatching { current.canonicalPath }
                        .getOrElse { current.absolutePath }
                    if (visitedDirs.add(canonical)) {
                        current.listFiles()?.forEach { stack.add(it) }
                    }
                }
                current.isFile -> {
                    bytes += current.length()
                    files++
                }
            }
        }
        return VesselSize(nameAr, bytes, files)
    }

    /**
     * Newest backup timestamp in [dir] among files with one of [extensions]
     * (e.g. "mvlbak"), or null when the directory has none. This only reads
     * file metadata; it never opens a backup.
     */
    fun newestBackupAt(dir: File, extensions: Set<String>): Long? {
        val files = dir.listFiles() ?: return null
        return files
            .filter { it.isFile && it.extension.lowercase() in extensions }
            .maxOfOrNull { it.lastModified() }
            ?.takeIf { it > 0 }
    }
}
