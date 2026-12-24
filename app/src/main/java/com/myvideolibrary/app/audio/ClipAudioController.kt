package com.myvideolibrary.app.audio

import android.content.Context
import com.myvideolibrary.app.data.local.entity.VideoEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Glue between the per-clip store ([ClipVolumeStore]), loudness measurement
 * ([AudioBooster.measure] + [NormalizationPlanner]) and the player's
 * [PlaybackGainAudioProcessor].
 *
 * Typical playback flow:
 *  1. [applySaved] synchronously before `prepare()` — instant, no IO beyond
 *     SharedPreferences; a previously measured normalization applies at once.
 *  2. If the clip is set to normalize but was never measured (or the user just
 *     pressed "normalize"), call [normalizeAndApply] from a coroutine; the
 *     measurement runs on IO and the gain glides in when ready, then is cached
 *     in the store for next time.
 *  3. Slider changes call [saveManual] (persist) + processor.setGainDb (live).
 *
 * Nothing here modifies the media file or the Room database.
 */
object ClipAudioController {

    /** Saved setting for a library clip (OFF default when unset). */
    fun settingFor(context: Context, entity: VideoEntity): ClipVolumeSetting =
        ClipVolumeStore.get(context, ClipVolumeStore.keyForEntity(entity))

    /** Saved setting when only an id/source is known (streams, external files). */
    fun settingForPlayback(context: Context, videoId: Long, source: String): ClipVolumeSetting =
        ClipVolumeStore.get(context, ClipVolumeStore.keyForPlayback(videoId, source))

    /**
     * Applies the clip's saved level to [processor] immediately and returns it.
     * Safe on the main thread.
     */
    fun applySaved(
        context: Context,
        entity: VideoEntity,
        processor: PlaybackGainAudioProcessor
    ): ClipVolumeSetting {
        val setting = settingFor(context, entity)
        processor.setGainDb(setting.gainDb)
        return setting
    }

    /** [applySaved] variant for id/source playback. */
    fun applySavedForPlayback(
        context: Context,
        videoId: Long,
        source: String,
        processor: PlaybackGainAudioProcessor
    ): ClipVolumeSetting {
        val setting = settingForPlayback(context, videoId, source)
        processor.setGainDb(setting.gainDb)
        return setting
    }

    /**
     * Persists a manual slider level for the clip and applies it live.
     * A 0 dB level clears the saved setting (back to default).
     */
    fun saveManual(
        context: Context,
        entity: VideoEntity,
        gainDb: Double,
        processor: PlaybackGainAudioProcessor? = null
    ): ClipVolumeSetting {
        val setting = ClipVolumeStore.putManual(
            context, ClipVolumeStore.keyForEntity(entity), gainDb
        )
        processor?.setGainDb(setting.gainDb)
        return setting
    }

    /** Percent-slider variant of [saveManual] (100 = normal). */
    fun saveManualPercent(
        context: Context,
        entity: VideoEntity,
        percent: Int,
        processor: PlaybackGainAudioProcessor? = null
    ): ClipVolumeSetting =
        saveManual(context, entity, ClipVolumeStore.percentToDb(percent), processor)

    /** Removes the clip's saved level and returns playback to 0 dB. */
    fun clear(
        context: Context,
        entity: VideoEntity,
        processor: PlaybackGainAudioProcessor? = null
    ) {
        ClipVolumeStore.clear(context, ClipVolumeStore.keyForEntity(entity))
        processor?.setGainDb(0.0)
    }

    /**
     * Measures the clip (local files only), saves a NORMALIZE setting keyed by
     * the clip fingerprint, and applies it to [processor] if given.
     *
     * Returns the saved setting, or null when the clip has no local decodable
     * audio (link-only, stream, silent) — in that case nothing is stored and
     * any previous manual level is left as-is.
     */
    suspend fun normalizeAndApply(
        context: Context,
        entity: VideoEntity,
        processor: PlaybackGainAudioProcessor? = null,
        targetDb: Double = NormalizationPlanner.DEFAULT_TARGET_DB
    ): ClipVolumeSetting? {
        if (entity.isLinkOnly) return null
        val file = File(entity.localPath)
        if (!file.isFile) return null
        val stats = withContext(Dispatchers.IO) {
            runCatching { AudioBooster.measure(file) }.getOrNull()
        } ?: return null
        if (stats.isSilent) return null
        val setting = NormalizationPlanner.settingFor(stats, targetDb)
        ClipVolumeStore.put(context, ClipVolumeStore.keyForEntity(entity), setting)
        processor?.setGainDb(setting.gainDb)
        return setting
    }

    /**
     * If the clip's saved mode is NORMALIZE but it has no cached measurement
     * yet, measures and caches it now; otherwise just applies the saved level.
     * Returns the effective setting. Call from a coroutine after [applySaved].
     */
    suspend fun ensureNormalized(
        context: Context,
        entity: VideoEntity,
        processor: PlaybackGainAudioProcessor? = null
    ): ClipVolumeSetting {
        val saved = settingFor(context, entity)
        if (saved.mode != ClipVolumeMode.NORMALIZE || saved.measuredRmsDb != null) {
            processor?.setGainDb(saved.gainDb)
            return saved
        }
        return normalizeAndApply(context, entity, processor, saved.targetDb) ?: saved
    }
}
