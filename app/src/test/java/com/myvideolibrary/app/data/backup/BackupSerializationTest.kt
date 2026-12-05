package com.myvideolibrary.app.data.backup

import com.google.gson.Gson
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSerializationTest {

    @Test
    fun gsonRoundTripKeepsVideoCategoriesAndCategorySettings() {
        val original = BackupData(
            exportedAt = 1_700_000_000_000L,
            videos = listOf(
                VideoEntity(
                    title = "clip-one",
                    localPath = "/app/files/videos/clip-one.mp4",
                    source = "local_import",
                    category = "العائلة",
                    createdDate = 1_699_000_000_000L
                ),
                VideoEntity(
                    title = "clip-two",
                    localPath = "/app/files/videos/clip-two.mp4",
                    source = "local_import",
                    category = "عمل",
                    createdDate = 1_699_000_000_001L
                )
            ),
            folders = emptyList(),
            settings = SettingsEntity(
                categoryOrder = "العائلة\nعمل\nبدون مقاطع بعد",
                hiddenCategories = "عمل",
                manualOrder = "2,1"
            ),
            audioBoostLevel = "high",
            hideBoxes = mapOf("42" to "0.1,0.2,0.8,0.9")
        )

        val restored = Gson().fromJson(Gson().toJson(original), BackupData::class.java)

        assertEquals(4, restored.version)
        assertEquals(listOf("العائلة", "عمل"), restored.videos.mapNotNull { it.category })
        assertEquals("العائلة\nعمل\nبدون مقاطع بعد", restored.settings?.categoryOrder)
        assertEquals("عمل", restored.settings?.hiddenCategories)
        assertEquals("2,1", restored.settings?.manualOrder)
        assertEquals("high", restored.audioBoostLevel)
        assertEquals(mapOf("42" to "0.1,0.2,0.8,0.9"), restored.hideBoxes)
        assertTrue(restored.downloads.isEmpty())
    }

    @Test
    fun parserAcceptsLegacyV1PayloadAndInitializesNewTablesAsEmpty() {
        val oldJson = """
            {"exportedAt":1700000000000,"videos":[{"id":7,"title":"old clip",
             "localPath":"/old/old.mp4","source":"local","createdDate":10,
             "category":"العائلة"}],"folders":[],"settings":null}
        """.trimIndent()

        val restored = BackupPayloadParser.parse(oldJson, Gson())

        assertEquals(1, restored.version)
        assertEquals("العائلة", restored.videos.single().category)
        assertTrue(restored.downloads.isEmpty())
        assertTrue(restored.playlists.isEmpty())
        assertTrue(restored.playlistVideos.isEmpty())
        assertTrue(restored.savedSearches.isEmpty())
    }

    @Test
    fun mergeRestoresMissingCategoryButPreservesCurrentPlaybackAndProtectionState() {
        val current = VideoEntity(
            id = 42,
            title = "current title",
            localPath = "/current/video.mp4",
            source = "local_import",
            createdDate = 100,
            lastPlayedPosition = 77_000,
            lastPlayedDate = 200,
            isFavorite = true,
            isLocked = true,
            isPrivate = true,
            playCount = 9
        )
        val backup = current.copy(
            id = 7,
            title = "backup title",
            localPath = "/backup/video.mp4",
            category = "العائلة",
            description = "وصف محفوظ",
            sourceUrl = "https://example.test/clip",
            lastPlayedPosition = 0,
            lastPlayedDate = null,
            isFavorite = false,
            isLocked = false,
            isPrivate = false,
            playCount = 0
        )

        val merged = VideoBackupMerge.merge(
            existing = current,
            incoming = backup,
            resolvedPath = "/current/video.mp4",
            restoredFolderId = 3
        )

        assertEquals(42L, merged.id)
        assertEquals("العائلة", merged.category)
        assertEquals("وصف محفوظ", merged.description)
        assertEquals("https://example.test/clip", merged.sourceUrl)
        assertEquals("backup title", merged.title)
        assertEquals("/current/video.mp4", merged.localPath)
        assertEquals(77_000L, merged.lastPlayedPosition)
        assertEquals(200L, merged.lastPlayedDate)
        assertTrue(merged.isFavorite)
        assertTrue(merged.isLocked)
        assertTrue(merged.isPrivate)
        assertEquals(9, merged.playCount)
        assertFalse(merged.localPath == backup.localPath)
    }
}
