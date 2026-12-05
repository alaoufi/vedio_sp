package com.myvideolibrary.app.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Adds the audio_url column for muxed (video-only + audio) downloads. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE downloads ADD COLUMN audio_url TEXT")
    }
}

/** Adds the is_locked column for per-video locking. */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN is_locked INTEGER NOT NULL DEFAULT 0")
    }
}

/** Adds is_link_only for saved links that stream instead of storing a file. */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN is_link_only INTEGER NOT NULL DEFAULT 0")
    }
}

/** Adds category_order for a user-defined category display order. */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE settings ADD COLUMN category_order TEXT")
    }
}

/** Adds the download kind (full/video/audio/image). */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE downloads ADD COLUMN kind TEXT NOT NULL DEFAULT 'full'")
    }
}

/** Adds media_type (video/audio/image) so audio + image items are filterable. */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN media_type TEXT NOT NULL DEFAULT 'video'")
    }
}

/**
 * Indexes the columns the library query filters and sorts on, so large
 * libraries stay fast. is_locked is applied to every query; category/source/
 * media_type are common filters; play_count/last_played_date back the stats.
 */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_is_locked ON videos(is_locked)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_category ON videos(category)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_source ON videos(source)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_media_type ON videos(media_type)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_play_count ON videos(play_count)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_last_played_date ON videos(last_played_date)")
    }
}

/** Adds the end-of-clip action (stop / repeat / next) player preference. */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE settings ADD COLUMN end_of_clip_action TEXT NOT NULL DEFAULT 'next'")
    }
}

/** Adds per-category visibility (hidden) and password protection. */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE settings ADD COLUMN hidden_categories TEXT")
        db.execSQL("ALTER TABLE settings ADD COLUMN category_passwords TEXT")
    }
}

/** Adds the password gating the category-management screen. */
val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE settings ADD COLUMN manage_categories_password TEXT")
    }
}

/** Adds image_urls for building a video from a TikTok slideshow post. */
val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE downloads ADD COLUMN image_urls TEXT")
    }
}

/** Adds playlists and their video membership table. */
val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS playlists (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "name TEXT NOT NULL, created_date INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS playlist_videos (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "playlist_id INTEGER NOT NULL, video_id INTEGER NOT NULL, position INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_playlist_videos_playlist_id " +
                "ON playlist_videos (playlist_id)"
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS index_playlist_videos_playlist_id_video_id " +
                "ON playlist_videos (playlist_id, video_id)"
        )
    }
}

val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS saved_searches (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "name TEXT NOT NULL, created_date INTEGER NOT NULL, " +
                "search TEXT, " +
                "favorites_only INTEGER NOT NULL DEFAULT 0, " +
                "protected_mode INTEGER NOT NULL DEFAULT 0, " +
                "sources TEXT, categories TEXT, media_types TEXT, tags TEXT, sort_order TEXT)"
        )
    }
}

val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE videos ADD COLUMN is_private INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE settings ADD COLUMN private_vault_password TEXT")
    }
}

/**
 * ---- Unifying the two schema lines (v16 → v18) ----
 *
 * Two builds of this app diverged at schema 15:
 *  - the main line:     16 = videos.sort_index (custom order), 17 = settings.social_open_in_browser
 *  - an outside build:  16 = settings.manual_order (comma-separated manual order, sort "manual")
 * Both report "version 16", so a numbered migration can't know which one it is
 * looking at. Every step below therefore INSPECTS the real columns and only adds
 * what is missing — never drops or rewrites user data — so a database from either
 * line ends up on the same v18 schema with everything kept. A manual order made in
 * the outside build is converted into the main line's custom order (sort_index).
 */
internal fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean =
    db.query("PRAGMA table_info(`$table`)").use { c ->
        val nameIdx = c.getColumnIndex("name")
        while (c.moveToNext()) if (c.getString(nameIdx).equals(column, ignoreCase = true)) return true
        false
    }

/** Adds videos.sort_index if missing, seeded so the visible order is preserved. */
internal fun ensureSortIndex(db: SupportSQLiteDatabase) {
    if (!hasColumn(db, "videos", "sort_index")) {
        db.execSQL("ALTER TABLE videos ADD COLUMN sort_index INTEGER NOT NULL DEFAULT 0")
        // Seed so custom order starts as newest-first until the user rearranges.
        db.execSQL("UPDATE videos SET sort_index = created_date")
        applyManualOrder(db)
    }
    db.execSQL("CREATE INDEX IF NOT EXISTS index_videos_sort_index ON videos (sort_index)")
}

/**
 * Converts the outside build's settings.manual_order ("12,7,30…", first = top) into
 * sort_index values above every created_date, so those clips keep their exact order
 * at the top and the rest follow newest-first — the same rule that build used.
 * A sort order of "manual" becomes the main line's "custom".
 */
internal fun applyManualOrder(db: SupportSQLiteDatabase) {
    if (!hasColumn(db, "settings", "manual_order")) return
    val raw = db.query("SELECT manual_order FROM settings WHERE id = 1").use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
    } ?: return
    val ids = raw.split(',').mapNotNull { it.trim().toLongOrNull() }.filter { it > 0 }.distinct()
    if (ids.isNotEmpty()) {
        val base = db.query("SELECT COALESCE(MAX(created_date), 0) FROM videos").use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        } + 1
        ids.forEachIndexed { i, id ->
            db.execSQL("UPDATE videos SET sort_index = ? WHERE id = ?", arrayOf<Any>(base + (ids.size - i), id))
        }
    }
    db.execSQL("UPDATE settings SET sort_order = 'custom' WHERE sort_order = 'manual'")
}

internal fun ensureSocialOpenInBrowser(db: SupportSQLiteDatabase) {
    if (!hasColumn(db, "settings", "social_open_in_browser")) {
        db.execSQL("ALTER TABLE settings ADD COLUMN social_open_in_browser INTEGER NOT NULL DEFAULT 1")
    }
}

internal fun ensureManualOrderColumn(db: SupportSQLiteDatabase) {
    if (!hasColumn(db, "settings", "manual_order")) {
        db.execSQL("ALTER TABLE settings ADD COLUMN manual_order TEXT")
    }
}

/** 15 → 16 (either line's 16): the custom order column. */
val MIGRATION_15_16 = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        ensureSortIndex(db)
    }
}

/**
 * 16 → 17. A "16" may be the main line's (has sort_index) or the outside build's
 * (has manual_order instead) — bring either to the main line's 17.
 */
val MIGRATION_16_17 = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        ensureSortIndex(db)
        ensureSocialOpenInBrowser(db)
    }
}

/** 17 → 18: the unified schema also keeps settings.manual_order (no data dropped). */
val MIGRATION_17_18 = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        ensureSortIndex(db)
        ensureSocialOpenInBrowser(db)
        ensureManualOrderColumn(db)
    }
}
