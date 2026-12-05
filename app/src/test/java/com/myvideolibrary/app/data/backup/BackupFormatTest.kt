package com.myvideolibrary.app.data.backup

import com.google.gson.Gson
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFormatTest {

    private val gson = Gson()

    private fun video(id: Long, path: String, cat: String? = null, folder: Long? = null, url: String? = null) =
        VideoEntity(
            id = id, title = "T$id", description = "info $id", localPath = path, source = "tiktok",
            category = cat, tags = "a,b", folderId = folder, sourceUrl = url, createdDate = 100 + id,
            isFavorite = true, lastPlayedPosition = 1234, playCount = 3, duration = 60_000
        )

    private fun full(): BackupData = BackupData(
        exportedAt = 1_764_000_000_000,
        videos = listOf(video(1, "/v/1.mp4", "Cats", folder = 10), video(2, "/v/2.mp4", "cats"), video(3, "/v/3.mp4", "Dogs")),
        folders = listOf(FolderEntity(id = 10, name = "F", color = 5, createdDate = 1)),
        settings = SettingsEntity(
            theme = "dark", sortOrder = "title_asc", viewMode = "list",
            categoryOrder = "Dogs\nCats", hiddenCategories = "Dogs", categoryPasswords = "Cats\tabc\tvisible"
        ),
        playlists = listOf(PlaylistEntity(id = 7, name = "P", createdDate = 9)),
        playlistVideos = listOf(PlaylistVideoEntity(id = 1, playlistId = 7, videoId = 2, position = 0)),
        savedSearches = listOf(SavedSearchEntity(id = 4, name = "S", createdDate = 2, categories = "Cats")),
        prefs = mapOf(
            "mvl_theme" to BackupFormat.encodePrefs(mapOf("app_theme" to "dark")),
            "mvl_audio_prefs" to BackupFormat.encodePrefs(
                mapOf("default_boost" to 140, "big" to 5_000_000_000L, "f" to 1.5f, "on" to true, "set" to setOf("b", "a"))
            )
        ),
        appLocales = "ar",
        kind = "manual"
    )

    @Test fun wholeLibrary_roundTrips_exactly() {
        val original = full()
        val back = BackupFormat.fromJson(gson, BackupFormat.toJson(gson, original))
        assertEquals(original.videos, back.videos) // titles, descriptions, categories, tags, playback…
        assertEquals(original.folders, back.folders)
        assertEquals(original.settings, back.settings) // category order / hidden / passwords, sort, view
        assertEquals(original.playlists, back.playlists)
        assertEquals(original.playlistVideos, back.playlistVideos)
        assertEquals(original.savedSearches, back.savedSearches)
        assertEquals("ar", back.appLocales)
        assertEquals(BackupData.CURRENT_VERSION, back.version)
    }

    @Test fun appPrefs_keepTheirExactTypes() {
        val back = BackupFormat.fromJson(gson, BackupFormat.toJson(gson, full()))
        val audio = BackupFormat.decodePrefs(back.prefs.getValue("mvl_audio_prefs"))
        assertEquals(140, audio["default_boost"]) // Int, not 140.0
        assertTrue(audio["default_boost"] is Int)
        assertEquals(5_000_000_000L, audio["big"])
        assertEquals(1.5f, audio["f"])
        assertEquals(true, audio["on"])
        assertEquals(setOf("a", "b"), audio["set"])
        assertEquals("dark", BackupFormat.decodePrefs(back.prefs.getValue("mvl_theme"))["app_theme"])
    }

    @Test fun legacyV1Backup_isReadWithDefaults_insteadOfNulls() {
        // A v1 file: no mediaType/isLinkOnly etc. on videos, a partial settings row,
        // no playlists/prefs at all. Gson alone left non-null fields null here,
        // which crashed the database insert.
        val v1 = """{"version":1,"exportedAt":5,"videos":[{"id":1,"title":"a","localPath":"/p","source":"x",
            "createdDate":1,"category":"Cats"}],"folders":[{"id":2,"name":"F","createdDate":1}],
            "settings":{"id":1,"hiddenCategories":"Cats"}}"""
        val d = BackupFormat.fromJson(gson, v1)
        val v = d.videos.single()
        assertEquals("video", v.mediaType)
        assertEquals("Cats", v.category)
        assertFalse(v.isLinkOnly)
        assertNull(v.description)
        assertEquals("Cats", d.settings!!.hiddenCategories)
        assertEquals("last_played_desc", d.settings!!.sortOrder)
        assertTrue(d.playlists.isEmpty())
        assertTrue(d.prefs.isEmpty())
        assertNull(d.appLocales)
        assertEquals(1, d.version)
    }

    @Test fun explicitNullForNonNullField_fallsBackToDefault_butNullableStaysNull() {
        val json = """{"version":2,"exportedAt":1,"videos":[{"id":1,"title":"a","localPath":"/p","source":"x",
            "createdDate":1,"mediaType":null,"category":null}],"folders":[]}"""
        val v = BackupFormat.fromJson(gson, json).videos.single()
        assertEquals("video", v.mediaType)
        assertNull(v.category)
    }

    @Test fun summary_countsCategoriesCaseInsensitively() {
        val s = BackupFormat.summarize(full())
        assertEquals(3, s.videos)
        assertEquals(2, s.categories) // Cats == cats, Dogs
        assertEquals(1, s.folders)
        assertEquals(1, s.playlists)
        assertEquals(1, s.savedSearches)
        assertTrue(s.hasSettings)
        assertTrue(s.hasAppPrefs)
        assertEquals(1_764_000_000_000, s.exportedAt)
    }

    @Test fun prefWhitelist_neverIncludesSecretsOrDeviceBoundState() {
        val forbidden = listOf(
            "mvl_security", "mvl_secure_prefs", "mvl_key_backup", "license", "billing", "mvl_backup_prefs"
        )
        assertTrue(BackupFormat.PREF_FILES.none { it in forbidden })
    }

    // ---- RestorePlanner ----

    @Test fun restoringTheSameBackupTwice_createsNoDuplicates_andKeepsIds() {
        val b = full()
        val plan = RestorePlanner.plan(b, current = b.videos)
        assertEquals(b.videos, plan.videos) // exact, original ids
        assertTrue(plan.keptFromCurrent.isEmpty())
        assertEquals(mapOf(1L to 1L, 2L to 2L, 3L to 3L), plan.backupVideoIdFor)
        assertEquals(b.playlistVideos, plan.playlistVideos)
    }

    @Test fun clipsAddedAfterTheBackup_areKept() {
        val b = full()
        val newer = video(99, "/v/new.mp4", "New", folder = 555)
        val plan = RestorePlanner.plan(b, current = b.videos + newer)
        val kept = plan.keptFromCurrent.single()
        assertEquals("/v/new.mp4", kept.localPath)
        assertEquals("New", kept.category)
        assertEquals(99L, kept.id) // original id, so its playlist links / downloads can be remapped
    }

    @Test fun foldersPlaylistsAndSearchesCreatedAfterTheBackup_areCarriedOver() {
        val b = full()
        val plan = RestorePlanner.plan(
            b, current = b.videos,
            currentFolders = listOf(FolderEntity(id = 10, name = "f", createdDate = 1), FolderEntity(id = 11, name = "Trip", createdDate = 2)),
            currentPlaylists = listOf(PlaylistEntity(id = 7, name = "p", createdDate = 1), PlaylistEntity(id = 8, name = "Trip mix", createdDate = 2)),
            currentSearches = listOf(SavedSearchEntity(id = 4, name = "S", createdDate = 1), SavedSearchEntity(id = 5, name = "New search", createdDate = 2))
        )
        assertEquals(listOf("Trip"), plan.extraFolders.map { it.name })          // "f" == backup "F"
        assertEquals(listOf("Trip mix"), plan.extraPlaylists.map { it.name })    // "p" == backup "P"
        assertEquals(listOf("New search"), plan.extraSearches.map { it.name })
    }

    @Test fun keptClipsFolder_isMatchedByName_neverByNumericId() {
        val current = listOf(FolderEntity(id = 3, name = "Music", createdDate = 1), FolderEntity(id = 4, name = "Work", createdDate = 1))
        val backupFolders = listOf(FolderEntity(id = 3, name = "Work", createdDate = 1))
        // Current folder 3 is "Music"; backup folder 3 is "Work" — must NOT land in "Work".
        assertNull(RestorePlanner.folderTarget(3, current, backupFolders, insertedExtra = emptyMap()))
        assertEquals(77L, RestorePlanner.folderTarget(3, current, backupFolders, insertedExtra = mapOf(3L to 77L)))
        // Current folder 4 "Work" is the backup's folder 3 "Work".
        assertEquals(3L, RestorePlanner.folderTarget(4, current, backupFolders, insertedExtra = emptyMap()))
        assertNull(RestorePlanner.folderTarget(null, current, backupFolders, emptyMap()))
    }

    @Test fun linkOnlyEntries_matchBySourceUrl() {
        val b = full().copy(videos = listOf(video(1, "", url = "https://x/1")))
        val plan = RestorePlanner.plan(b, current = listOf(video(50, "", url = "https://x/1"), video(51, "", url = "https://x/2")))
        assertEquals(listOf("https://x/2"), plan.keptFromCurrent.map { it.sourceUrl })
    }

    @Test fun danglingReferences_areCleanedNotCrashing() {
        val b = full().copy(
            videos = listOf(video(1, "/a", folder = 777)),
            playlistVideos = listOf(
                PlaylistVideoEntity(id = 1, playlistId = 7, videoId = 1, position = 0),
                PlaylistVideoEntity(id = 2, playlistId = 7, videoId = 42, position = 1),
                PlaylistVideoEntity(id = 3, playlistId = 8, videoId = 1, position = 0)
            )
        )
        val plan = RestorePlanner.plan(b, emptyList())
        assertNull(plan.videos.single().folderId)
        assertEquals(listOf(1L), plan.playlistVideos.map { it.id })
    }

    // ---- BackupNaming ----

    @Test fun preUpdateCopies_rotateSeparatelyFromPreRestoreCopies() {
        val names = (1..4).map { "mvl_preupdate_17000000000${it}0.mvlbak" to 0L } +
            listOf("mvl_safety_1700000000000.mvlbak" to 0L)
        assertEquals(BackupNaming.Kind.UPDATE, BackupNaming.kindOf(names[0].first, inAppStorage = true))
        val del = BackupNaming.toRotate(names, BackupNaming.Kind.UPDATE, keep = 2)
        assertEquals(2, del.size)
        assertTrue(del.none { it.startsWith("mvl_safety_") }) // the restore undo copy survives updates
    }

    @Test fun naming_classifiesSourcesAndLegacyFiles() {
        val k = BackupNaming
        assertEquals(BackupNaming.Kind.AUTO, k.kindOf(k.name(BackupNaming.Kind.AUTO, 1_700_000_000_000), inAppStorage = false))
        assertEquals(BackupNaming.Kind.MANUAL, k.kindOf(k.name(BackupNaming.Kind.MANUAL, 1_700_000_000_000), inAppStorage = false))
        assertEquals(BackupNaming.Kind.SAFETY, k.kindOf(k.name(BackupNaming.Kind.SAFETY, 1_700_000_000_000), inAppStorage = true))
        // Older versions saved MANUAL backups in the app with the auto prefix.
        assertEquals(BackupNaming.Kind.MANUAL, k.kindOf("mvl_backup_1700000000000.mvlbak", inAppStorage = true))
        assertNull(k.kindOf("photo.jpg", inAppStorage = false))
        assertEquals(1_700_000_000_000, k.timestampOf("mvl_manual_1700000000000.mvlbak"))
    }

    @Test fun rotation_ofAutoBackups_neverDeletesManualOnes() {
        val names = (1..8).map { "mvl_backup_17000000000${it}0.mvlbak" to 0L } +
            (1..3).map { "mvl_manual_17000000000${it}0.mvlbak" to 0L }
        val del = BackupNaming.toRotate(names, BackupNaming.Kind.AUTO, keep = 5)
        assertEquals(3, del.size)
        assertTrue(del.all { it.startsWith("mvl_backup_") })
        assertTrue(del.containsAll(listOf("mvl_backup_1700000000010.mvlbak", "mvl_backup_1700000000020.mvlbak")))
    }

    @Test
    fun restore_sameFileUnderAnotherSpelling_isNotDuplicated() {
        val b = full().copy(videos = listOf(
            video(1, "content://com.android.externalstorage.documents/tree/primary%3Avedio_sp/document/primary%3Avedio_sp%2F%D8%B4%D9%8A%D9%84%D8%A9.mp4", cat = "شيلات"),
            video(2, "/data/user/0/com.myvideolibrary.app.debug/files/videos/vid_2.mp4", cat = "زنجول")
        ), folders = emptyList(), playlists = emptyList(), playlistVideos = emptyList())
        val current = listOf(
            video(70, "/storage/emulated/0/vedio_sp/شيلة.mp4"),
            video(71, "/data/data/com.myvideolibrary.app.debug/files/videos/vid_2.mp4")
        )
        val plan = RestorePlanner.plan(b, current)
        assertTrue(plan.keptFromCurrent.isEmpty())
        assertEquals(2, plan.videos.size)
        assertEquals(mapOf(70L to 1L, 71L to 2L), plan.backupVideoIdFor)
        // Categories come back, and each clip points at the file this phone has now.
        assertEquals("/storage/emulated/0/vedio_sp/شيلة.mp4", plan.videos.first { it.id == 1L }.localPath)
        assertEquals("شيلات", plan.videos.first { it.id == 1L }.category)
        assertEquals("/data/data/com.myvideolibrary.app.debug/files/videos/vid_2.mp4", plan.videos.first { it.id == 2L }.localPath)
    }

    @Test
    fun restore_reimportedFileWithNewName_matchedByUniqueSize() {
        val b = full().copy(videos = listOf(
            video(1, "/x/vid_1.mp4", cat = "شيلات").copy(fileSize = 4_649_201),
            video(2, "/x/vid_2.mp4", cat = "رياضة").copy(fileSize = 777),
            video(3, "/x/vid_3.mp4").copy(fileSize = 777)
        ), folders = emptyList(), playlists = emptyList(), playlistVideos = emptyList())
        val current = listOf(
            video(80, "/y/recovered_a.mp4").copy(fileSize = 4_649_201),
            video(81, "/y/recovered_b.mp4").copy(fileSize = 777), // size not unique: not trusted
            video(82, "/y/new_clip.mp4").copy(fileSize = 12345)
        )
        val plan = RestorePlanner.plan(b, current)
        assertEquals(mapOf(80L to 1L), plan.backupVideoIdFor)
        assertEquals("/y/recovered_a.mp4", plan.videos.first { it.id == 1L }.localPath)
        assertEquals("شيلات", plan.videos.first { it.id == 1L }.category)
        assertEquals(listOf(81L, 82L), plan.keptFromCurrent.map { it.id })
    }
}
