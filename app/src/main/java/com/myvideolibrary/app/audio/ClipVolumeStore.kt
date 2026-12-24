package com.myvideolibrary.app.audio

import android.content.Context
import com.myvideolibrary.app.data.local.entity.VideoEntity
import java.io.File
import java.security.MessageDigest
import kotlin.math.log10
import kotlin.math.pow

/** How a clip's saved playback volume was chosen. */
enum class ClipVolumeMode {
    /** No saved adjustment (default; nothing stored). */
    OFF,

    /** User picked a level with the slider; [ClipVolumeSetting.gainDb] applies. */
    MANUAL,

    /**
     * Loudness normalization: the clip was measured once and [gainDb] brings it
     * to [ClipVolumeSetting.targetDb]. The measurement is cached in the setting
     * so playback applies instantly next time.
     */
    NORMALIZE
}

/**
 * Saved volume for one clip. Stored **outside Room** in its own
 * SharedPreferences file, so this feature needs no schema change and no
 * migration — existing data cannot be endangered by it.
 */
data class ClipVolumeSetting(
    val mode: ClipVolumeMode = ClipVolumeMode.OFF,
    /** Gain to apply at playback, in dB (negative = quieter). */
    val gainDb: Double = 0.0,
    /** Normalization target loudness in dBFS (≈ LUFS), for [ClipVolumeMode.NORMALIZE]. */
    val targetDb: Double = NormalizationPlanner.DEFAULT_TARGET_DB,
    /** Cached measurement, when the clip has been analysed. */
    val measuredPeakDb: Double? = null,
    val measuredRmsDb: Double? = null,
    val updatedAtMs: Long = 0
) {
    val gainPercent: Int get() = ClipVolumeStore.dbToPercent(gainDb)
}

/**
 * Per-clip volume persistence, keyed by a SHA-256 of the clip's fingerprint
 * (content hash when available, otherwise path + size + duration). The raw
 * path itself is never stored as a key.
 *
 * Pick **one** key style per call site and use it consistently for reading and
 * writing — [keyForEntity] is preferred; [keyForPlayback] is the fallback when
 * only a video id / source string is at hand (e.g. streams, external files).
 */
object ClipVolumeStore {
    private const val PREFS = "clip_volume_v1"
    private const val VALUE_VERSION = "1"

    const val MIN_GAIN_DB = -12.0
    const val MAX_GAIN_DB = 24.0

    fun keyForEntity(entity: VideoEntity): String {
        val hash = entity.contentHash?.takeIf { it.isNotBlank() }
        val identity = if (hash != null) {
            "hash:$hash"
        } else {
            "path:${entity.localPath}|${entity.fileSize}|${entity.duration}"
        }
        return sha256(identity)
    }

    fun keyForFile(file: File, durationMs: Long = 0): String =
        sha256("path:${file.absolutePath}|${file.length()}|$durationMs")

    fun keyForPlayback(videoId: Long, source: String): String =
        if (videoId > 0) sha256("id:$videoId") else sha256("src:$source")

    /** Saved setting for [key], or an OFF default when nothing is stored. */
    fun get(context: Context, key: String): ClipVolumeSetting {
        val raw = prefs(context).getString(key, null) ?: return ClipVolumeSetting()
        return decode(raw) ?: ClipVolumeSetting()
    }

    fun put(context: Context, key: String, setting: ClipVolumeSetting) {
        if (setting.mode == ClipVolumeMode.OFF) {
            clear(context, key)
            return
        }
        val safe = setting.copy(
            gainDb = setting.gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB),
            updatedAtMs = System.currentTimeMillis()
        )
        prefs(context).edit().putString(key, encode(safe)).apply()
    }

    fun putManual(context: Context, key: String, gainDb: Double): ClipVolumeSetting {
        val setting = ClipVolumeSetting(
            mode = if (gainDb == 0.0) ClipVolumeMode.OFF else ClipVolumeMode.MANUAL,
            gainDb = gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        )
        put(context, key, setting)
        return setting
    }

    fun clear(context: Context, key: String) {
        prefs(context).edit().remove(key).apply()
    }

    /** True when any per-clip volume has been saved (for settings screens). */
    fun hasAny(context: Context): Boolean = prefs(context).all.isNotEmpty()

    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }

    // ---- dB <-> percent helpers (the player slider speaks percent) ---------

    /** 100% = 0 dB, 200% ≈ +6 dB, 500% ≈ +14 dB, 50% ≈ −6 dB. */
    fun percentToDb(percent: Int): Double =
        if (percent <= 0) MIN_GAIN_DB else (20.0 * log10(percent / 100.0))
            .coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)

    fun dbToPercent(db: Double): Int =
        (100.0 * 10.0.pow(db / 20.0)).toInt().coerceIn(1, 1600)

    // ---- Encoding ------------------------------------------------------------
    // "1|MODE|gainDb|targetDb|peakDb|rmsDb|updatedAtMs" — empty field = null.
    // Hand-rolled on purpose: no JSON dependency, and a corrupt value simply
    // falls back to OFF instead of crashing playback.

    private fun encode(s: ClipVolumeSetting): String = listOf(
        VALUE_VERSION,
        s.mode.name,
        s.gainDb.toString(),
        s.targetDb.toString(),
        s.measuredPeakDb?.toString().orEmpty(),
        s.measuredRmsDb?.toString().orEmpty(),
        s.updatedAtMs.toString()
    ).joinToString("|")

    private fun decode(raw: String): ClipVolumeSetting? = runCatching {
        val parts = raw.split("|")
        if (parts.size != 7 || parts[0] != VALUE_VERSION) return null
        ClipVolumeSetting(
            mode = ClipVolumeMode.valueOf(parts[1]),
            gainDb = parts[2].toDouble().coerceIn(MIN_GAIN_DB, MAX_GAIN_DB),
            targetDb = parts[3].toDouble(),
            measuredPeakDb = parts[4].toDoubleOrNull(),
            measuredRmsDb = parts[5].toDoubleOrNull(),
            updatedAtMs = parts[6].toLongOrNull() ?: 0L
        )
    }.getOrNull()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return "v1_" + digest.joinToString("") { "%02x".format(it) }
    }
}
