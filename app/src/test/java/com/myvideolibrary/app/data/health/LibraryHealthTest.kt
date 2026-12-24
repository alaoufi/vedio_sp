package com.myvideolibrary.app.data.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LibraryHealthTest {

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun healthyInput() = LibraryHealthInput(
        totalVideos = 100,
        filteredVideos = 90,
        categoryBucketsSum = 90,
        sourceBucketsSum = 90,
        folderBucketsSum = 90,
        breakdownTotal = 90,
        lastBackupAtMillis = now - day,
        nowMillis = now,
        vessels = listOf(
            VesselSize("وسائط المكتبة", 5_000_000, 100),
            VesselSize("النسخ الاحتياطية", 2_000_000, 3)
        )
    )

    @Test
    fun `healthy library is all ok`() {
        val report = LibraryHealth.evaluate(healthyInput())
        assertEquals(HealthStatus.OK, report.overall)
        assertTrue(report.checks.all { it.status == HealthStatus.OK })
    }

    @Test
    fun `count mismatch fails and names the numbers`() {
        val report = LibraryHealth.evaluate(
            healthyInput().copy(categoryBucketsSum = 85)
        )
        assertEquals(HealthStatus.FAIL, report.overall)
        val counts = report.checks.first { it.id == "counts" }
        assertEquals(HealthStatus.FAIL, counts.status)
        assertTrue(counts.detailAr.contains("85"))
        assertTrue(counts.detailAr.contains("90"))
    }

    @Test
    fun `missing files fail, duplicates and no backup warn`() {
        val report = LibraryHealth.evaluate(
            healthyInput().copy(
                missingFiles = listOf(MissingFile(1, "مقطع", "/x.mp4")),
                duplicates = DuplicateSummary(groups = 2, videosInvolved = 5, extraCopies = 3),
                lastBackupAtMillis = null
            )
        )
        assertEquals(HealthStatus.FAIL, report.overall)
        assertEquals(
            HealthStatus.FAIL,
            report.checks.first { it.id == "missing" }.status
        )
        assertEquals(
            HealthStatus.WARN,
            report.checks.first { it.id == "duplicates" }.status
        )
        assertEquals(
            HealthStatus.WARN,
            report.checks.first { it.id == "backup" }.status
        )
    }

    @Test
    fun `backup age thresholds`() {
        fun backupStatus(ageDays: Long) = LibraryHealth.evaluate(
            healthyInput().copy(lastBackupAtMillis = now - ageDays * day)
        ).checks.first { it.id == "backup" }.status

        assertEquals(HealthStatus.OK, backupStatus(0))
        assertEquals(HealthStatus.OK, backupStatus(6))
        assertEquals(HealthStatus.WARN, backupStatus(7))
        assertEquals(HealthStatus.WARN, backupStatus(29))
        assertEquals(HealthStatus.FAIL, backupStatus(30))
    }

    @Test
    fun `uncomputed breakdown warns instead of claiming a match`() {
        val report = LibraryHealth.evaluate(
            healthyInput().copy(
                categoryBucketsSum = null,
                sourceBucketsSum = null,
                folderBucketsSum = null
            )
        )
        assertEquals(
            HealthStatus.WARN,
            report.checks.first { it.id == "counts" }.status
        )
    }

    @Test
    fun `byte formatting is arabic`() {
        assertEquals("512 بايت", LibraryHealth.formatBytesAr(512))
        assertEquals("1.0 ك.ب", LibraryHealth.formatBytesAr(1024))
        assertEquals("1.5 م.ب", LibraryHealth.formatBytesAr(1536 * 1024))
    }

    @Test
    fun `vessel sizer measures recursively and finds newest backup`() {
        val root = Files.createTempDirectory("vessel").toFile()
        try {
            File(root, "a.bin").writeBytes(ByteArray(100))
            val sub = File(root, "sub").apply { mkdirs() }
            File(sub, "b.bin").writeBytes(ByteArray(50))
            val measured = VesselSizer.measure("وسائط المكتبة", root)
            assertEquals(150, measured.bytes)
            assertEquals(2, measured.fileCount)

            val old = File(root, "old.mvlbak").apply {
                writeBytes(ByteArray(1)); setLastModified(now - 10 * day)
            }
            val fresh = File(root, "fresh.mvlbak").apply {
                writeBytes(ByteArray(1)); setLastModified(now - day)
            }
            assertTrue(old.exists() && fresh.exists())
            assertEquals(
                now - day,
                VesselSizer.newestBackupAt(root, setOf("mvlbak"))
            )
            assertEquals(null, VesselSizer.newestBackupAt(root, setOf("zip")))
        } finally {
            root.deleteRecursively()
        }
    }
}
