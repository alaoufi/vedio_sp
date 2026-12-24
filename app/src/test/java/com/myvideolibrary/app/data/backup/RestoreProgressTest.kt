package com.myvideolibrary.app.data.backup

import com.myvideolibrary.app.data.local.entity.VideoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Counter math + identity keys behind no-duplicate repeated restores. */
class RestoreProgressTest {

    private fun video(path: String, hash: String? = null, size: Long = 10) = VideoEntity(
        id = 1, title = "a", localPath = path, source = "tiktok", createdDate = 1, fileSize = size, contentHash = hash
    )

    @Test
    fun `counter percent is done of total`() {
        assertEquals(49, BackupProgress("restore", completedItems = 98, totalItems = 197).percent)
        assertEquals(100, BackupProgress("restore", completedItems = 197, totalItems = 197).percent)
        assertEquals(0, BackupProgress("restore").percent)
        val ui = RestoreUiProgress(completed = 197, total = 197, alreadyPresent = 197)
        assertEquals(100, ui.percent)
        assertTrue(ui.counterText.contains("197 من 197"))
        assertTrue(ui.counterText.contains("لن يتكرر: 197"))
    }

    @Test
    fun `restore shows wait message immediately before counter`() {
        assertEquals("انتظر لحظات…", RestoreUiProgress().counterText)
        assertTrue(RestoreUiProgress(completed = 1, total = 197)
            .counterText.contains("1 من 197"))
    }

    @Test
    fun `counter shows destination current item number and sizes`() {
        val text = BackupProgress(
            "export",
            completedBytes = 50, totalBytes = 200,
            completedItems = 2, totalItems = 197,
            destinationLabel = "Backup/mvl_manual.mvlbak",
            currentName = "clip.mp4", currentItemNumber = 3,
            currentCompletedBytes = 25, currentTotalBytes = 100
        ).counterText { "$it B" }
        assertTrue(text.contains("مكان الحفظ: Backup/mvl_manual.mvlbak"))
        assertTrue(text.contains("الآن: clip.mp4 (رقم 3 من 197)"))
        assertTrue(text.contains("حجم الحالي: 25 B من 100 B"))
        assertTrue(text.contains("العدد: 2 من 197"))
        assertTrue(text.contains("الحجم الإجمالي: 50 B من 200 B"))
        val restore = RestoreUiProgress(
            completed = 2, total = 197,
            destinationLabel = "مكتبة التطبيق الداخلية",
            currentName = "clip.mp4", currentItemNumber = 3,
            currentTotalBytes = 100
        )
        assertTrue(restore.counterText.contains("مكان الحفظ: مكتبة التطبيق الداخلية"))
        assertTrue(restore.counterText.contains("الآن: clip.mp4"))
    }

    @Test
    fun `same content yields same dedupe keys on a repeated restore`() {
        val first = restoreDedupeKeys(video("/v/1.mp4", "abc"), "deadbeef")
        val second = restoreDedupeKeys(video("/other/1.mp4", "abc"), "deadbeef")
        // Fingerprint and content-hash keys match even if the path moved,
        // so the second restore counts it present instead of duplicating.
        assertTrue(first.intersect(second.toSet()).containsAll(
            listOf("sha:deadbeef", "hash:abc|10")))
        assertTrue(restoreDedupeKeys(video("/v/1.mp4"), null)
            .contains("path:/v/1.mp4"))
    }
}
