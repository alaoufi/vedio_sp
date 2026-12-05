package com.myvideolibrary.app.data.backup

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import com.myvideolibrary.app.data.local.AppDatabase
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.util.StorageManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end on a real Android device/emulator: back up a full library, wipe and
 * change it, restore, and verify EVERY table, the app preferences, that newer
 * clips survive, that restoring twice adds no duplicates — and that a restored
 * clip actually plays in the app's player (Media3 ExoPlayer).
 */
@RunWith(AndroidJUnit4::class)
class BackupRestoreTest {

    private lateinit var ctx: Context
    private lateinit var db: AppDatabase
    private lateinit var storage: StorageManager
    private lateinit var backup: BackupManager
    private lateinit var media: File

    @Before fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
        storage = StorageManager(ctx)
        backup = BackupManager(ctx, db, storage, Gson())
        storage.backupsDir.listFiles()?.forEach { it.delete() }
        media = File(storage.videosDir, "restore_test_tone.mp3")
        InstrumentationRegistry.getInstrumentation().context.assets.open("tone.mp3").use { input ->
            media.outputStream().use { input.copyTo(it) }
        }
    }

    @After fun tearDown() {
        db.close()
        media.delete()
        storage.backupsDir.listFiles()?.forEach { it.delete() }
    }

    private fun video(id: Long, path: String, cat: String?, folder: Long? = null) = VideoEntity(
        id = id, title = "Clip $id", description = "info $id", localPath = path, source = "tiktok",
        mediaType = "audio", category = cat, tags = "t$id", folderId = folder, createdDate = 1000 + id,
        isFavorite = id % 2 == 0L, lastPlayedPosition = 5000, playCount = id.toInt(), duration = 164_000
    )

    @Test fun fullLibrary_backupThenRestore_bringsEverythingBack_andTheClipPlays(): Unit = runBlocking {
        // ---- A full library ----
        val folders = listOf(FolderEntity(id = 3, name = "Fav folder", color = 7, createdDate = 1))
        val videos = listOf(
            video(1, media.absolutePath, "Cats", folder = 3),
            video(2, media.absolutePath + ".missing", "Dogs"),
            video(5, media.absolutePath + ".other", "Cats")
        )
        val settings = SettingsEntity(
            theme = "dark", sortOrder = "title_asc", viewMode = "list", categoryOrder = "Dogs\nCats",
            hiddenCategories = "Dogs", categoryPasswords = "Cats\tdeadbeef\tvisible"
        )
        val playlists = listOf(PlaylistEntity(id = 9, name = "Mix", createdDate = 2))
        val refs = listOf(
            PlaylistVideoEntity(id = 1, playlistId = 9, videoId = 5, position = 0),
            PlaylistVideoEntity(id = 2, playlistId = 9, videoId = 1, position = 1)
        )
        val searches = listOf(SavedSearchEntity(id = 4, name = "Only cats", createdDate = 3, categories = "Cats"))
        db.folderDao().insertAll(folders)
        db.videoDao().insertAll(videos)
        db.settingsDao().insert(settings)
        db.playlistDao().insertPlaylists(playlists)
        db.playlistDao().insertRefs(refs)
        db.savedSearchDao().insertAll(searches)
        prefs("mvl_theme").edit().clear().putString("app_theme", "dark").commit()
        prefs("mvl_audio_prefs").edit().clear().putInt("default_boost", 140).commit()

        // ---- Manual backup, no password ----
        val file = backup.export()
        val summary = backup.readSummary(Uri.fromFile(file))
        assertEquals(3, summary.videos)
        assertEquals(2, summary.categories)
        assertTrue(summary.exportedAt > 0)

        // ---- Lose / change everything, and add a clip newer than the backup ----
        db.playlistDao().deleteAllRefs(); db.playlistDao().deleteAllPlaylists()
        db.savedSearchDao().deleteAll(); db.videoDao().deleteAll(); db.folderDao().deleteAll()
        db.settingsDao().update(SettingsEntity())
        prefs("mvl_theme").edit().putString("app_theme", "light").commit()
        prefs("mvl_audio_prefs").edit().putInt("default_boost", 100).commit()
        val newerId = db.videoDao().insert(video(0, "/newer/clip.mp4", "New").copy(title = "Newer"))
        val tripFolder = db.folderDao().insert(FolderEntity(name = "Trip", createdDate = 9))
        db.videoDao().update(db.videoDao().getAllOnce().single { it.id == newerId }.copy(folderId = tripFolder))
        val tripPlaylist = db.playlistDao().insert(PlaylistEntity(name = "Trip mix", createdDate = 9))
        db.playlistDao().addVideo(PlaylistVideoEntity(playlistId = tripPlaylist, videoId = newerId, position = 0))

        // ---- Restore ----
        val result = backup.restore(Uri.fromFile(file))

        val restored = db.videoDao().getAllOnce()
        for (v in videos) assertEquals(v, restored.single { it.id == v.id }) // every field, same id
        val newer = restored.single { it.title == "Newer" }
        assertEquals("New", newer.category)
        assertEquals(4, restored.size)
        // Things created after the backup survive, still linked to their clip.
        val trip = db.folderDao().getAllOnce().single { it.name == "Trip" }
        assertEquals(trip.id, newer.folderId)
        assertEquals(folders, db.folderDao().getAllOnce().filter { it.name != "Trip" })
        val tripList = db.playlistDao().getAllPlaylistsOnce().single { it.name == "Trip mix" }
        assertEquals(listOf(newer.id), db.playlistDao().getAllRefsOnce().filter { it.playlistId == tripList.id }.map { it.videoId })
        assertEquals(playlists, db.playlistDao().getAllPlaylistsOnce().filter { it.name != "Trip mix" })
        assertEquals(refs.sortedBy { it.id }, db.playlistDao().getAllRefsOnce().filter { it.playlistId == 9L }.sortedBy { it.id })
        assertEquals(searches, db.savedSearchDao().getAllOnce())
        val s = db.settingsDao().get()!!
        assertEquals("Dogs\nCats", s.categoryOrder)
        assertEquals("Dogs", s.hiddenCategories)
        assertEquals("Cats\tdeadbeef\tvisible", s.categoryPasswords)
        assertEquals("title_asc", s.sortOrder)
        assertEquals("dark", prefs("mvl_theme").getString("app_theme", null))
        assertEquals(140, prefs("mvl_audio_prefs").getInt("default_boost", 0))
        assertEquals(1, result.keptNewer)
        assertEquals(2, result.missingFiles) // the two fake paths
        assertNotNull(result.safetyBackup)   // current state saved before replacing

        // ---- Restoring the same backup again must not duplicate anything ----
        backup.restore(Uri.fromFile(file))
        assertEquals(4, db.videoDao().getAllOnce().size)
        assertEquals(3, db.playlistDao().getAllRefsOnce().size)
        assertEquals(2, db.folderDao().getAllOnce().size)
        assertEquals(2, db.playlistDao().getAllPlaylistsOnce().size)

        // ---- The restored clip plays in the app's player ----
        val clip = db.videoDao().getAllOnce().single { it.id == 1L }
        assertPlays(File(clip.localPath))
    }

    @Test fun fullArchive_bringsBackTheVideoFile_onANewPhone(): Unit = runBlocking {
        db.videoDao().insertAll(listOf(video(1, media.absolutePath, "Cats")))
        val original = media.readBytes()
        val archive = File(ctx.cacheDir, "full_test.mvlbak")
        val s = archive.outputStream().use { backup.writeFullArchive(it) }
        assertEquals(1, s.archivedVideos)

        // "New phone": the media file and the library are gone.
        media.delete()
        db.videoDao().deleteAll()

        val r = backup.restore(Uri.fromFile(archive))
        assertEquals(0, r.missingFiles)
        val clip = db.videoDao().getAllOnce().single()
        assertEquals("Cats", clip.category)
        val restoredFile = File(clip.localPath)
        assertTrue(restoredFile.exists())
        assertTrue(original.contentEquals(restoredFile.readBytes()))
        assertPlays(restoredFile)
        restoredFile.delete(); archive.delete()
    }

    @Test fun archiveFromBuild249_restores_andKeepsThisPhonesCategoryPasswords(): Unit = runBlocking {
        db.settingsDao().insert(SettingsEntity(categoryPasswords = "Cats\tabc\tvisible", theme = "light"))
        // Exactly the layout build 1.0.249 wrote: ZIP, metadata.json first, extra fields,
        // passwords left out of the settings.
        val meta = """{"version":4,"archiveId":"x","exportedAt":1764900000000,
            "videos":[{"id":7,"title":"From 249","localPath":"${media.absolutePath}","source":"tiktok",
              "mediaType":"video","category":"Dogs","createdDate":5,"isFavorite":true}],
            "folders":[],"settings":{"id":1,"theme":"dark","sortOrder":"title_asc","hiddenCategories":"Dogs"},
            "downloads":[],"playlists":[],"playlistVideos":[],"savedSearches":[],
            "audioBoostLevel":"low","hideBoxes":{"7":"0.1,0.1,0.5,0.2"},"mediaFiles":{}}"""
        val archive = File(ctx.cacheDir, "from249.mvlbak")
        java.util.zip.ZipOutputStream(archive.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("metadata.json")); z.write(meta.toByteArray()); z.closeEntry()
        }
        val summary = backup.readSummary(Uri.fromFile(archive))
        assertEquals(1, summary.videos)

        backup.restore(Uri.fromFile(archive))
        val v = db.videoDao().getAllOnce().single()
        assertEquals("From 249", v.title)
        assertEquals("Dogs", v.category)
        val st = db.settingsDao().get()!!
        assertEquals("dark", st.theme)
        assertEquals("Dogs", st.hiddenCategories)
        assertEquals("Cats\tabc\tvisible", st.categoryPasswords) // not erased
        assertEquals("low", prefs("audio_boost").getString("level", null))
        assertEquals("0.1,0.1,0.5,0.2", prefs("hidebox").getString("v7", null))
        archive.delete()
    }

    private fun prefs(name: String) = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** Prepares the file in ExoPlayer and checks playback actually advances. */
    private fun assertPlays(file: File) {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ready = CountDownLatch(1)
        val error = AtomicReference<PlaybackException?>()
        val player = AtomicReference<ExoPlayer>()
        instr.runOnMainSync {
            val p = ExoPlayer.Builder(ctx).build()
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) ready.countDown()
                }
                override fun onPlayerError(e: PlaybackException) { error.set(e); ready.countDown() }
            })
            p.volume = 0f
            p.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            p.prepare()
            p.play()
            player.set(p)
        }
        assertTrue("player never became ready", ready.await(20, TimeUnit.SECONDS))
        assertEquals(null, error.get())
        Thread.sleep(1500)
        val pos = AtomicLong()
        instr.runOnMainSync {
            pos.set(player.get().currentPosition)
            player.get().release()
        }
        assertTrue("playback did not advance (pos=${pos.get()})", pos.get() > 500)
    }
}
