package com.myvideolibrary.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Upgrading must never lose data — from EITHER schema line. Builds a real database
 * exactly as an older build left it (the outside "manual_order" v16, the main
 * line's v17, and v15), fills it with a library, then opens it with the current
 * app database + migrations and checks every row survived, and that the outside
 * build's manual order became the custom order.
 */
@RunWith(AndroidJUnit4::class)
class SchemaUpgradeTest {

    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "upgrade-test.db"

    @After fun tearDown() { ctx.deleteDatabase(name) }

    private fun createOld(version: Int, statements: List<String>, fill: (SupportSQLiteDatabase) -> Unit) {
        ctx.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx).name(name).callback(
                object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        statements.forEach { db.execSQL(it) }
                        fill(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }
            ).build()
        )
        helper.writableDatabase.close()
        helper.close()
    }

    private fun openCurrent(): AppDatabase = Room.databaseBuilder(ctx, AppDatabase::class.java, name)
        .addMigrations(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7,
            MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
            MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17,
            MIGRATION_17_18
        ).build()

    /** [withSortIndex]: the main line's v16+/v17 has a NOT NULL sort_index column. */
    private fun library(db: SupportSQLiteDatabase, withSortIndex: Boolean = false) {
        db.execSQL("INSERT INTO folders (id, name, color, created_date) VALUES (5, 'Fam', NULL, 1)")
        for (i in 1..4) {
            db.execSQL(
                "INSERT INTO videos (id, title, description, local_path, source, media_type, category, tags, " +
                    "folder_id, duration, file_size, width, height, created_date, last_played_position, " +
                    "is_favorite, is_locked, is_private, is_link_only, play_count" +
                    (if (withSortIndex) ", sort_index" else "") + ") VALUES " +
                    "($i, 'Clip $i', 'info $i', '/v/$i.mp4', 'tiktok', 'video', 'Cat$i', 't$i', " +
                    "${if (i == 1) "5" else "NULL"}, 1000, 2000, 720, 1280, ${100 + i}, 50, 1, 0, 0, 0, $i" +
                    (if (withSortIndex) ", ${100 + i}" else "") + ")"
            )
        }
        db.execSQL("INSERT INTO playlists (id, name, created_date) VALUES (9, 'Mix', 1)")
        db.execSQL("INSERT INTO playlist_videos (id, playlist_id, video_id, position) VALUES (1, 9, 3, 0)")
    }

    private suspend fun assertLibraryKept(db: AppDatabase) {
        val videos = db.videoDao().getAllOnce().sortedBy { it.id }
        assertEquals(4, videos.size)
        videos.forEachIndexed { k, v ->
            val i = k + 1
            assertEquals("Clip $i", v.title)
            assertEquals("info $i", v.description)
            assertEquals("Cat$i", v.category)
            assertEquals("t$i", v.tags)
            assertEquals(i, v.playCount)
            assertTrue(v.isFavorite)
        }
        assertEquals(5L, videos[0].folderId)
        assertEquals(listOf("Fam"), db.folderDao().getAllOnce().map { it.name })
        assertEquals(listOf(3L), db.playlistDao().getAllRefsOnce().map { it.videoId })
    }

    @Test fun outsideBuildV16_withManualOrder_upgradesWithoutLoss_andKeepsTheOrder() = runBlocking {
        createOld(16, MANUS_16) { db ->
            library(db)
            db.execSQL("INSERT INTO settings (id, theme, language, wifi_only_downloads, max_concurrent_downloads, " +
                "view_mode, sort_order, app_lock_enabled, biometric_enabled, hide_preview_in_recents, " +
                "prevent_screenshots, auto_cleanup_enabled, hidden_categories, end_of_clip_action, manual_order) " +
                "VALUES (1, 'dark', 'system', 0, 2, 'grid', 'manual', 0, 0, 1, 1, 0, 'Cat2', 'next', '3,1')")
        }
        val db = openCurrent()
        assertLibraryKept(db)
        val s = db.settingsDao().get()!!
        assertEquals("custom", s.sortOrder)        // "manual" → the main line's custom order
        assertEquals("Cat2", s.hiddenCategories)
        assertEquals("dark", s.theme)
        assertEquals("3,1", s.manualOrder)         // kept, nothing dropped
        assertTrue(s.socialOpenInBrowser)
        // Custom order: 3, then 1 on top (manual order), then the rest newest-first.
        val order = db.videoDao().getAllOnce().sortedByDescending { if (it.sortIndex == 0L) it.createdDate else it.sortIndex }
            .map { it.id }
        assertEquals(listOf(3L, 1L, 4L, 2L), order)
        db.close()
    }

    @Test fun mainLineV17_upgradesWithoutLoss() = runBlocking {
        createOld(17, MAIN_17) { db ->
            library(db, withSortIndex = true)
            db.execSQL("INSERT INTO settings (id, theme, language, wifi_only_downloads, max_concurrent_downloads, " +
                "social_open_in_browser, view_mode, sort_order, app_lock_enabled, biometric_enabled, " +
                "hide_preview_in_recents, prevent_screenshots, auto_cleanup_enabled, end_of_clip_action) " +
                "VALUES (1, 'light', 'system', 0, 2, 0, 'list', 'title_asc', 0, 0, 1, 1, 0, 'stop')")
        }
        val db = openCurrent()
        assertLibraryKept(db)
        val s = db.settingsDao().get()!!
        assertEquals("title_asc", s.sortOrder)
        assertEquals(false, s.socialOpenInBrowser)
        assertNull(s.manualOrder)
        db.close()
    }

    @Test fun v15_upgradesWithoutLoss() = runBlocking {
        createOld(15, V15) { db -> library(db) }
        val db = openCurrent()
        assertLibraryKept(db)
        db.close()
    }

    private companion object {
        val MANUS_16 = listOf(
            "CREATE TABLE IF NOT EXISTS `videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `description` TEXT, `thumbnail_path` TEXT, `local_path` TEXT NOT NULL, `source` TEXT NOT NULL, `media_type` TEXT NOT NULL, `source_url` TEXT, `folder_id` INTEGER, `category` TEXT, `tags` TEXT, `duration` INTEGER NOT NULL, `file_size` INTEGER NOT NULL, `quality` TEXT, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, `created_date` INTEGER NOT NULL, `last_played_position` INTEGER NOT NULL, `last_played_date` INTEGER, `is_favorite` INTEGER NOT NULL, `is_locked` INTEGER NOT NULL, `is_private` INTEGER NOT NULL, `is_link_only` INTEGER NOT NULL, `play_count` INTEGER NOT NULL, `content_hash` TEXT, FOREIGN KEY(`folder_id`) REFERENCES `folders`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )",
            "CREATE INDEX IF NOT EXISTS `index_videos_folder_id` ON `videos` (`folder_id`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_favorite` ON `videos` (`is_favorite`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_created_date` ON `videos` (`created_date`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_content_hash` ON `videos` (`content_hash`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_locked` ON `videos` (`is_locked`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_category` ON `videos` (`category`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_source` ON `videos` (`source`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_media_type` ON `videos` (`media_type`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_play_count` ON `videos` (`play_count`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_last_played_date` ON `videos` (`last_played_date`)",
            "CREATE TABLE IF NOT EXISTS `folders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `color` INTEGER, `created_date` INTEGER NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_folders_name` ON `folders` (`name`)",
            "CREATE TABLE IF NOT EXISTS `downloads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `video_id` INTEGER, `title` TEXT NOT NULL, `source` TEXT NOT NULL, `source_url` TEXT NOT NULL, `download_url` TEXT, `audio_url` TEXT, `thumbnail_url` TEXT, `image_urls` TEXT, `kind` TEXT NOT NULL, `dest_path` TEXT, `status` TEXT NOT NULL, `progress` INTEGER NOT NULL, `downloaded_bytes` INTEGER NOT NULL, `total_bytes` INTEGER NOT NULL, `download_speed` INTEGER NOT NULL, `error_message` TEXT, `retry_count` INTEGER NOT NULL, `download_date` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_status` ON `downloads` (`status`)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_download_date` ON `downloads` (`download_date`)",
            "CREATE TABLE IF NOT EXISTS `settings` (`id` INTEGER NOT NULL, `theme` TEXT NOT NULL, `language` TEXT NOT NULL, `storage_path` TEXT, `wifi_only_downloads` INTEGER NOT NULL, `max_concurrent_downloads` INTEGER NOT NULL, `view_mode` TEXT NOT NULL, `sort_order` TEXT NOT NULL, `app_lock_enabled` INTEGER NOT NULL, `pin_hash` TEXT, `biometric_enabled` INTEGER NOT NULL, `hide_preview_in_recents` INTEGER NOT NULL, `prevent_screenshots` INTEGER NOT NULL, `auto_cleanup_enabled` INTEGER NOT NULL, `category_order` TEXT, `hidden_categories` TEXT, `category_passwords` TEXT, `manage_categories_password` TEXT, `private_vault_password` TEXT, `end_of_clip_action` TEXT NOT NULL, `manual_order` TEXT, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `playlist_videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlist_id` INTEGER NOT NULL, `video_id` INTEGER NOT NULL, `position` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id` ON `playlist_videos` (`playlist_id`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id_video_id` ON `playlist_videos` (`playlist_id`, `video_id`)",
            "CREATE TABLE IF NOT EXISTS `saved_searches` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL, `search` TEXT, `favorites_only` INTEGER NOT NULL, `protected_mode` INTEGER NOT NULL, `sources` TEXT, `categories` TEXT, `media_types` TEXT, `tags` TEXT, `sort_order` TEXT)"
        )

        val MAIN_17 = listOf(
            "CREATE TABLE IF NOT EXISTS `videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `description` TEXT, `thumbnail_path` TEXT, `local_path` TEXT NOT NULL, `source` TEXT NOT NULL, `media_type` TEXT NOT NULL, `source_url` TEXT, `folder_id` INTEGER, `category` TEXT, `tags` TEXT, `duration` INTEGER NOT NULL, `file_size` INTEGER NOT NULL, `quality` TEXT, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, `created_date` INTEGER NOT NULL, `last_played_position` INTEGER NOT NULL, `last_played_date` INTEGER, `is_favorite` INTEGER NOT NULL, `is_locked` INTEGER NOT NULL, `is_private` INTEGER NOT NULL, `is_link_only` INTEGER NOT NULL, `play_count` INTEGER NOT NULL, `sort_index` INTEGER NOT NULL, `content_hash` TEXT, FOREIGN KEY(`folder_id`) REFERENCES `folders`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )",
            "CREATE INDEX IF NOT EXISTS `index_videos_folder_id` ON `videos` (`folder_id`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_favorite` ON `videos` (`is_favorite`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_created_date` ON `videos` (`created_date`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_content_hash` ON `videos` (`content_hash`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_locked` ON `videos` (`is_locked`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_category` ON `videos` (`category`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_source` ON `videos` (`source`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_media_type` ON `videos` (`media_type`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_play_count` ON `videos` (`play_count`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_last_played_date` ON `videos` (`last_played_date`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_sort_index` ON `videos` (`sort_index`)",
            "CREATE TABLE IF NOT EXISTS `folders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `color` INTEGER, `created_date` INTEGER NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_folders_name` ON `folders` (`name`)",
            "CREATE TABLE IF NOT EXISTS `downloads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `video_id` INTEGER, `title` TEXT NOT NULL, `source` TEXT NOT NULL, `source_url` TEXT NOT NULL, `download_url` TEXT, `audio_url` TEXT, `thumbnail_url` TEXT, `image_urls` TEXT, `kind` TEXT NOT NULL, `dest_path` TEXT, `status` TEXT NOT NULL, `progress` INTEGER NOT NULL, `downloaded_bytes` INTEGER NOT NULL, `total_bytes` INTEGER NOT NULL, `download_speed` INTEGER NOT NULL, `error_message` TEXT, `retry_count` INTEGER NOT NULL, `download_date` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_status` ON `downloads` (`status`)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_download_date` ON `downloads` (`download_date`)",
            "CREATE TABLE IF NOT EXISTS `settings` (`id` INTEGER NOT NULL, `theme` TEXT NOT NULL, `language` TEXT NOT NULL, `storage_path` TEXT, `wifi_only_downloads` INTEGER NOT NULL, `max_concurrent_downloads` INTEGER NOT NULL, `social_open_in_browser` INTEGER NOT NULL, `view_mode` TEXT NOT NULL, `sort_order` TEXT NOT NULL, `app_lock_enabled` INTEGER NOT NULL, `pin_hash` TEXT, `biometric_enabled` INTEGER NOT NULL, `hide_preview_in_recents` INTEGER NOT NULL, `prevent_screenshots` INTEGER NOT NULL, `auto_cleanup_enabled` INTEGER NOT NULL, `category_order` TEXT, `hidden_categories` TEXT, `category_passwords` TEXT, `manage_categories_password` TEXT, `private_vault_password` TEXT, `end_of_clip_action` TEXT NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `playlist_videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlist_id` INTEGER NOT NULL, `video_id` INTEGER NOT NULL, `position` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id` ON `playlist_videos` (`playlist_id`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id_video_id` ON `playlist_videos` (`playlist_id`, `video_id`)",
            "CREATE TABLE IF NOT EXISTS `saved_searches` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL, `search` TEXT, `favorites_only` INTEGER NOT NULL, `protected_mode` INTEGER NOT NULL, `sources` TEXT, `categories` TEXT, `media_types` TEXT, `tags` TEXT, `sort_order` TEXT)"
        )

        val V15 = listOf(
            "CREATE TABLE IF NOT EXISTS `videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `description` TEXT, `thumbnail_path` TEXT, `local_path` TEXT NOT NULL, `source` TEXT NOT NULL, `media_type` TEXT NOT NULL, `source_url` TEXT, `folder_id` INTEGER, `category` TEXT, `tags` TEXT, `duration` INTEGER NOT NULL, `file_size` INTEGER NOT NULL, `quality` TEXT, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, `created_date` INTEGER NOT NULL, `last_played_position` INTEGER NOT NULL, `last_played_date` INTEGER, `is_favorite` INTEGER NOT NULL, `is_locked` INTEGER NOT NULL, `is_private` INTEGER NOT NULL, `is_link_only` INTEGER NOT NULL, `play_count` INTEGER NOT NULL, `content_hash` TEXT, FOREIGN KEY(`folder_id`) REFERENCES `folders`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL )",
            "CREATE INDEX IF NOT EXISTS `index_videos_folder_id` ON `videos` (`folder_id`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_favorite` ON `videos` (`is_favorite`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_created_date` ON `videos` (`created_date`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_content_hash` ON `videos` (`content_hash`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_is_locked` ON `videos` (`is_locked`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_category` ON `videos` (`category`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_source` ON `videos` (`source`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_media_type` ON `videos` (`media_type`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_play_count` ON `videos` (`play_count`)",
            "CREATE INDEX IF NOT EXISTS `index_videos_last_played_date` ON `videos` (`last_played_date`)",
            "CREATE TABLE IF NOT EXISTS `folders` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `color` INTEGER, `created_date` INTEGER NOT NULL)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_folders_name` ON `folders` (`name`)",
            "CREATE TABLE IF NOT EXISTS `downloads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `video_id` INTEGER, `title` TEXT NOT NULL, `source` TEXT NOT NULL, `source_url` TEXT NOT NULL, `download_url` TEXT, `audio_url` TEXT, `thumbnail_url` TEXT, `image_urls` TEXT, `kind` TEXT NOT NULL, `dest_path` TEXT, `status` TEXT NOT NULL, `progress` INTEGER NOT NULL, `downloaded_bytes` INTEGER NOT NULL, `total_bytes` INTEGER NOT NULL, `download_speed` INTEGER NOT NULL, `error_message` TEXT, `retry_count` INTEGER NOT NULL, `download_date` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_status` ON `downloads` (`status`)",
            "CREATE INDEX IF NOT EXISTS `index_downloads_download_date` ON `downloads` (`download_date`)",
            "CREATE TABLE IF NOT EXISTS `settings` (`id` INTEGER NOT NULL, `theme` TEXT NOT NULL, `language` TEXT NOT NULL, `storage_path` TEXT, `wifi_only_downloads` INTEGER NOT NULL, `max_concurrent_downloads` INTEGER NOT NULL, `view_mode` TEXT NOT NULL, `sort_order` TEXT NOT NULL, `app_lock_enabled` INTEGER NOT NULL, `pin_hash` TEXT, `biometric_enabled` INTEGER NOT NULL, `hide_preview_in_recents` INTEGER NOT NULL, `prevent_screenshots` INTEGER NOT NULL, `auto_cleanup_enabled` INTEGER NOT NULL, `category_order` TEXT, `hidden_categories` TEXT, `category_passwords` TEXT, `manage_categories_password` TEXT, `private_vault_password` TEXT, `end_of_clip_action` TEXT NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `playlists` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `playlist_videos` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `playlist_id` INTEGER NOT NULL, `video_id` INTEGER NOT NULL, `position` INTEGER NOT NULL)",
            "CREATE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id` ON `playlist_videos` (`playlist_id`)",
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_videos_playlist_id_video_id` ON `playlist_videos` (`playlist_id`, `video_id`)",
            "CREATE TABLE IF NOT EXISTS `saved_searches` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `created_date` INTEGER NOT NULL, `search` TEXT, `favorites_only` INTEGER NOT NULL, `protected_mode` INTEGER NOT NULL, `sources` TEXT, `categories` TEXT, `media_types` TEXT, `tags` TEXT, `sort_order` TEXT)"
        )
    }
}
