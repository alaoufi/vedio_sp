package com.myvideolibrary.app.data.backup

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.myvideolibrary.app.data.local.entity.FolderEntity
import com.myvideolibrary.app.data.local.entity.PlaylistEntity
import com.myvideolibrary.app.data.local.entity.PlaylistVideoEntity
import com.myvideolibrary.app.data.local.entity.SavedSearchEntity
import com.myvideolibrary.app.data.local.entity.SettingsEntity
import com.myvideolibrary.app.data.local.entity.VideoEntity

/**
 * Everything a backup holds. Version 2 covers the WHOLE library, not just videos:
 * videos (titles, descriptions, categories, tags, favourites, playback positions…),
 * folders, playlists and their order, saved searches, the settings row (category
 * order / hidden / passwords, sort, view, end-of-clip…), plus the app preferences
 * that live outside the database ([prefs]: theme, audio, audio boost, player
 * boxes, subscriptions) and the app language.
 *
 * Version 1 files (videos + folders + settings only) are still read.
 */
data class BackupData(
    val version: Int = CURRENT_VERSION,
    val exportedAt: Long,
    val videos: List<VideoEntity>,
    val folders: List<FolderEntity>,
    val settings: SettingsEntity?,
    val playlists: List<PlaylistEntity> = emptyList(),
    val playlistVideos: List<PlaylistVideoEntity> = emptyList(),
    val savedSearches: List<SavedSearchEntity> = emptyList(),
    /** SharedPreferences file name → key → typed value. */
    val prefs: Map<String, Map<String, PrefValue>> = emptyMap(),
    /** App language as BCP-47 tags ("" = follow the system). Null in v1 files. */
    val appLocales: String? = null,
    /** "manual", "auto" or "safety" — informational. */
    val kind: String? = null,
    val appVersion: String? = null,
    /**
     * Media carried INSIDE a full archive (ZIP), keyed "video:<id>" / "thumbnail:<id>".
     * Empty for data-only backups. Same layout as the archives made by build 1.0.249,
     * so those archives restore here too.
     */
    val mediaFiles: Map<String, MediaRef> = emptyMap()
) {
    companion object {
        const val CURRENT_VERSION = 2
    }
}

/**
 * One SharedPreferences value with its type, so ints stay ints (Gson would turn
 * a bare `Any` number into a double). [t] is one of s, i, l, f, b, ss.
 */
data class PrefValue(val t: String, val v: String? = null, val set: List<String>? = null)

/** One media file stored in a full archive at [entryName] (e.g. "media/<sha256>"). */
data class MediaRef(
    val entryName: String,
    val size: Long,
    val sha256: String,
    val originalName: String,
    val kind: String
)

/** Short, human-meaningful summary of a backup, shown before restoring. */
data class BackupSummary(
    val exportedAt: Long,
    val version: Int,
    val videos: Int,
    val categories: Int,
    val folders: Int,
    val playlists: Int,
    val savedSearches: Int,
    val hasSettings: Boolean,
    val hasAppPrefs: Boolean,
    /** Videos whose media is inside the archive (full backups). */
    val archivedVideos: Int = 0
)

/**
 * Pure (Android-free) encode/decode of the backup payload, unit-tested on the JVM.
 */
object BackupFormat {

    /**
     * SharedPreferences files that hold user-facing settings and are safe and
     * meaningful to move to another install. Deliberately EXCLUDED: security/PIN
     * and the database key (device-bound, Keystore-backed), license/billing,
     * the backup folder URI (a per-device permission) and one-time flags.
     */
    val PREF_FILES = listOf(
        "mvl_theme",          // light / dark / system
        "mvl_audio_prefs",    // default volume boost + audio effect
        "audio_boost",        // download audio boost level
        "hidebox",            // player hide boxes
        "local_subscriptions" // followed YouTube channels
    )

    fun toJson(gson: Gson, data: BackupData): String = gson.toJson(data)

    /**
     * Parses a backup and fills every field a backup may lack (older app versions,
     * or columns added since) with the entity's own default. Without this, Gson
     * leaves such fields null even when Kotlin declares them non-null — e.g. a
     * v1 backup has no `mediaType`, and inserting that null crashed the restore.
     */
    fun fromJson(gson: Gson, json: String): BackupData =
        fromRoot(gson, JsonParser.parseString(json).asJsonObject)

    /** Streaming parse: the payload is read from [reader], never held as one string. */
    fun fromJson(gson: Gson, reader: java.io.Reader): BackupData =
        fromRoot(gson, JsonParser.parseReader(reader).asJsonObject)

    private fun fromRoot(gson: Gson, root: JsonObject): BackupData {
        fun list(name: String, template: JsonObject): JsonArray {
            val out = JsonArray()
            root.get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                if (el.isJsonObject) out.add(overlay(template, el.asJsonObject))
            }
            return out
        }
        val fixed = JsonObject()
        fixed.add("version", root.get("version") ?: com.google.gson.JsonPrimitive(1))
        fixed.add("exportedAt", root.get("exportedAt") ?: com.google.gson.JsonPrimitive(0L))
        fixed.add("videos", list("videos", gson.toJsonTree(VIDEO_DEFAULTS).asJsonObject))
        fixed.add("folders", list("folders", gson.toJsonTree(FOLDER_DEFAULTS).asJsonObject))
        fixed.add("playlists", list("playlists", gson.toJsonTree(PLAYLIST_DEFAULTS).asJsonObject))
        fixed.add("playlistVideos", list("playlistVideos", gson.toJsonTree(REF_DEFAULTS).asJsonObject))
        fixed.add("savedSearches", list("savedSearches", gson.toJsonTree(SEARCH_DEFAULTS).asJsonObject))
        root.get("settings")?.takeIf { it.isJsonObject }?.let {
            fixed.add("settings", overlay(gson.toJsonTree(SettingsEntity()).asJsonObject, it.asJsonObject))
        }
        root.get("prefs")?.takeIf { it.isJsonObject }?.let { fixed.add("prefs", it) }
        listOf("appLocales", "kind", "appVersion").forEach { k -> root.get(k)?.let { fixed.add(k, it) } }
        root.get("mediaFiles")?.takeIf { it.isJsonObject }?.let { fixed.add("mediaFiles", it) }
        if (!fixed.has("prefs")) fixed.add("prefs", JsonObject())
        // Archives from build 1.0.249 keep two app preferences as their own fields.
        val prefs = fixed.getAsJsonObject("prefs")
        root.get("audioBoostLevel")?.takeIf { it.isJsonPrimitive }?.asString?.let { level ->
            if (!prefs.has("audio_boost")) {
                prefs.add("audio_boost", gson.toJsonTree(mapOf("level" to PrefValue("s", level))))
            }
        }
        root.get("hideBoxes")?.takeIf { it.isJsonObject }?.asJsonObject?.let { boxes ->
            if (!prefs.has("hidebox") && boxes.size() > 0) {
                val m = boxes.entrySet().filter { it.value.isJsonPrimitive }
                    .associate { "v${it.key}" to PrefValue("s", it.value.asString) }
                prefs.add("hidebox", gson.toJsonTree(m))
            }
        }
        if (!fixed.has("mediaFiles")) fixed.add("mediaFiles", JsonObject())
        return gson.fromJson(fixed, BackupData::class.java)
    }

    /** [template] with every non-null field of [obj] laid over it. */
    private fun overlay(template: JsonObject, obj: JsonObject): JsonObject {
        val out = template.deepCopy()
        for ((k, v) in obj.entrySet()) {
            // A JSON null over a non-null default would reintroduce the null; keep
            // the default then. Nullable fields (default absent) take the null as-is.
            val def: JsonElement? = template.get(k)
            if (!v.isJsonNull || def == null || def.isJsonNull) out.add(k, v)
        }
        return out
    }

    fun summarize(data: BackupData) = BackupSummary(
        exportedAt = data.exportedAt,
        version = data.version,
        videos = data.videos.size,
        categories = data.videos.mapNotNull { it.category?.trim()?.lowercase()?.takeIf(String::isNotEmpty) }
            .toSet().size,
        folders = data.folders.size,
        playlists = data.playlists.size,
        savedSearches = data.savedSearches.size,
        hasSettings = data.settings != null,
        hasAppPrefs = data.prefs.isNotEmpty(),
        archivedVideos = data.mediaFiles.keys.count { it.startsWith("video:") }
    )

    // ---- SharedPreferences <-> typed map ----

    fun encodePrefs(all: Map<String, *>): Map<String, PrefValue> = buildMap {
        for ((k, v) in all) {
            val pv = when (v) {
                is String -> PrefValue("s", v)
                is Int -> PrefValue("i", v.toString())
                is Long -> PrefValue("l", v.toString())
                is Float -> PrefValue("f", v.toString())
                is Boolean -> PrefValue("b", v.toString())
                is Set<*> -> PrefValue("ss", set = v.filterIsInstance<String>().sorted())
                else -> null
            }
            if (pv != null) put(k, pv)
        }
    }

    /** Decodes back to the exact Kotlin types SharedPreferences stores. */
    fun decodePrefs(values: Map<String, PrefValue>): Map<String, Any> = buildMap {
        for ((k, p) in values) {
            val v: Any? = when (p.t) {
                "s" -> p.v
                "i" -> p.v?.toIntOrNull()
                "l" -> p.v?.toLongOrNull()
                "f" -> p.v?.toFloatOrNull()
                "b" -> p.v?.toBooleanStrictOrNull()
                "ss" -> p.set?.toSet()
                else -> null
            }
            if (v != null) put(k, v)
        }
    }

    // ---- Defaults used to fill fields missing from older backups ----

    private val VIDEO_DEFAULTS = VideoEntity(title = "", localPath = "", source = "other", createdDate = 0)
    private val FOLDER_DEFAULTS = FolderEntity(name = "", createdDate = 0)
    private val PLAYLIST_DEFAULTS = PlaylistEntity(name = "", createdDate = 0)
    private val REF_DEFAULTS = PlaylistVideoEntity(playlistId = 0, videoId = 0, position = 0)
    private val SEARCH_DEFAULTS = SavedSearchEntity(name = "", createdDate = 0)
}

/**
 * Decides what the library looks like after a restore. Pure + unit-tested.
 *
 * The backup is restored EXACTLY (original ids, so folder / playlist links stay
 * valid), and nothing created after the backup is lost: clips, folders,
 * playlists (with their clips) and saved searches the backup doesn't know about
 * are carried over and re-linked. The manager inserts the carried-over rows and
 * remaps their ids with [Plan.backupVideoIdFor] / names.
 */
object RestorePlanner {

    data class Plan(
        /** The backup's clips, with dangling folder links cleared. */
        val videos: List<VideoEntity>,
        /** Current clips absent from the backup (ORIGINAL current ids; re-inserted with new ids). */
        val keptFromCurrent: List<VideoEntity>,
        /** Current clip id → the backup clip that is the same clip (same file / same link). */
        val backupVideoIdFor: Map<Long, Long>,
        /** The backup's playlist links whose clip and playlist both exist. */
        val playlistVideos: List<PlaylistVideoEntity>,
        /** Current folders whose name the backup doesn't have (original ids). */
        val extraFolders: List<FolderEntity>,
        /** Current playlists whose name the backup doesn't have (original ids). */
        val extraPlaylists: List<PlaylistEntity>,
        /** Current saved searches whose name the backup doesn't have. */
        val extraSearches: List<SavedSearchEntity>
    )

    fun plan(
        backup: BackupData,
        current: List<VideoEntity>,
        currentFolders: List<FolderEntity> = emptyList(),
        currentPlaylists: List<PlaylistEntity> = emptyList(),
        currentSearches: List<SavedSearchEntity> = emptyList()
    ): Plan {
        val folderIds = backup.folders.map { it.id }.toSet()
        val videos = backup.videos.map { v ->
            // Drop a dangling folder link rather than violate the foreign key.
            if (v.folderId != null && v.folderId !in folderIds) v.copy(folderId = null) else v
        }
        val byPath = videos.filter { it.localPath.isNotBlank() }.associateBy { it.localPath }
        val byNormPath = videos.filter { it.localPath.isNotBlank() }.groupBy { normalizePath(it.localPath) }
            .filterValues { it.size == 1 }.mapValues { it.value.single() }
        val byLink = videos.filter { it.localPath.isBlank() && it.sourceUrl != null }.associateBy { it.sourceUrl!! }
        val same = HashMap<Long, Long>()
        val taken = HashSet<Long>()
        // Backup clip id -> this device's path, when the same file is known here by another path.
        val relinkTo = HashMap<Long, String>()
        val unmatched = ArrayList<VideoEntity>()
        for (c in current) {
            val exact = if (c.localPath.isNotBlank()) byPath[c.localPath] else c.sourceUrl?.let { byLink[it] }
            val match = exact?.takeIf { it.id !in taken }
                ?: c.localPath.takeIf { it.isNotBlank() }?.let { byNormPath[normalizePath(it)] }?.takeIf { it.id !in taken }
            if (match != null) {
                same[c.id] = match.id; taken += match.id
                if (match.localPath != c.localPath) relinkTo[match.id] = c.localPath
            } else unmatched += c
        }
        // Last resort, so a restore never shows the same clip twice: the same file stored
        // under a new name (e.g. re-imported after a data loss) has the exact same byte
        // size. Only sizes that are unique on BOTH sides are trusted.
        val kept = ArrayList<VideoEntity>()
        val freeBySize = videos.filter { it.id !in taken && it.fileSize > 0 && it.localPath.isNotBlank() }
            .groupBy { it.fileSize to it.mediaType }.filterValues { it.size == 1 }.mapValues { it.value.single() }
        val curSizeCount = unmatched.filter { it.fileSize > 0 }.groupingBy { it.fileSize to it.mediaType }.eachCount()
        for (c in unmatched) {
            val key = c.fileSize to c.mediaType
            val match = if (c.fileSize > 0 && c.localPath.isNotBlank() && curSizeCount[key] == 1) freeBySize[key] else null
            if (match != null && match.id !in taken) {
                same[c.id] = match.id; taken += match.id
                relinkTo[match.id] = c.localPath
            } else kept += c
        }
        val restored = if (relinkTo.isEmpty()) videos
            else videos.map { v -> relinkTo[v.id]?.let { v.copy(localPath = it) } ?: v }
        val videoIds = videos.map { it.id }.toSet()
        val playlistIds = backup.playlists.map { it.id }.toSet()
        val refs = backup.playlistVideos.filter { it.videoId in videoIds && it.playlistId in playlistIds }

        fun norm(s: String) = s.trim().lowercase()
        val folderNames = backup.folders.map { norm(it.name) }.toSet()
        val playlistNames = backup.playlists.map { norm(it.name) }.toSet()
        val searchNames = backup.savedSearches.map { norm(it.name) }.toSet()
        return Plan(
            videos = restored,
            keptFromCurrent = kept,
            backupVideoIdFor = same,
            playlistVideos = refs,
            extraFolders = currentFolders.filter { norm(it.name) !in folderNames },
            extraPlaylists = currentPlaylists.filter { norm(it.name) !in playlistNames },
            extraSearches = currentSearches.filter { norm(it.name) !in searchNames }
        )
    }

    /**
     * One spelling for the same file: URL-decoded, /data/data/<pkg> and /data/user/0/<pkg>
     * unified, SAF document ids reduced to their "volume:relative/path", lower case.
     */
    internal fun normalizePath(path: String): String {
        var p = runCatching { java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)
        val doc = p.indexOf("/document/")
        if (p.startsWith("content://") && doc >= 0) p = p.substring(doc + "/document/".length)
        p = p.replace(Regex("^/data/data/"), "/data/user/0/")
            .replace(Regex("^/storage/emulated/0/"), "primary:")
            .replace(Regex("^/sdcard/"), "primary:")
        return p.trim().lowercase()
    }

    /**
     * Where a current folder id lands after the restore: the backup folder with
     * the same name (names are unique), else the id the extra folder was
     * re-inserted with ([insertedExtra]). Never matched by numeric id — ids differ
     * between installs, so the same number can be a different folder.
     */
    fun folderTarget(
        currentFolderId: Long?,
        currentFolders: List<FolderEntity>,
        backupFolders: List<FolderEntity>,
        insertedExtra: Map<Long, Long>
    ): Long? {
        if (currentFolderId == null) return null
        insertedExtra[currentFolderId]?.let { return it }
        val name = currentFolders.firstOrNull { it.id == currentFolderId }?.name?.trim()?.lowercase()
            ?: return null
        return backupFolders.firstOrNull { it.name.trim().lowercase() == name }?.id
    }
}

/** Backup file names and where they come from. */
object BackupNaming {
    const val EXT = ".mvlbak"
    const val AUTO_PREFIX = "mvl_backup_"
    const val MANUAL_PREFIX = "mvl_manual_"
    const val SAFETY_PREFIX = "mvl_safety_"

    const val UPDATE_PREFIX = "mvl_preupdate_"

    /** SAFETY = taken just before a restore; UPDATE = just before an app update. */
    enum class Kind { MANUAL, AUTO, SAFETY, UPDATE }

    fun name(kind: Kind, at: Long): String = when (kind) {
        Kind.MANUAL -> MANUAL_PREFIX
        Kind.AUTO -> AUTO_PREFIX
        Kind.SAFETY -> SAFETY_PREFIX
        Kind.UPDATE -> UPDATE_PREFIX
    } + at + EXT

    /**
     * Classifies a file. [inAppStorage] = the app's private backups folder, where
     * older versions wrote MANUAL backups with the auto prefix.
     */
    fun kindOf(fileName: String, inAppStorage: Boolean): Kind? {
        if (!fileName.endsWith(EXT)) return null
        return when {
            fileName.startsWith(SAFETY_PREFIX) -> Kind.SAFETY
            fileName.startsWith(UPDATE_PREFIX) -> Kind.UPDATE
            fileName.startsWith(MANUAL_PREFIX) -> Kind.MANUAL
            inAppStorage -> Kind.MANUAL
            else -> Kind.AUTO
        }
    }

    /** Timestamp embedded in the name, if any (fallback for the date shown). */
    fun timestampOf(fileName: String): Long? =
        Regex("_(\\d{10,})\\.mvlbak$").find(fileName)?.groupValues?.get(1)?.toLongOrNull()

    /** Files to delete so that only the newest [keep] of [kind] remain. */
    fun toRotate(names: List<Pair<String, Long>>, kind: Kind, keep: Int): List<String> =
        names.filter { kindOf(it.first, inAppStorage = false) == kind }
            .sortedByDescending { timestampOf(it.first) ?: it.second }
            .drop(keep)
            .map { it.first }
}
