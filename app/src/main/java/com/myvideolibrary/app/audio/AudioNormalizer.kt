package com.myvideolibrary.app.audio

import android.content.Context
import com.myvideolibrary.app.media.TransformerExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Creates a **new copy** of a clip with its audio level raised or normalized,
 * for users who want the adjustment baked into a file (sharing, other
 * players). Playback-time adjustment lives in [ClipAudioController] and does
 * not modify any file.
 *
 * Safety: the input is only read; [output] must be a different, not-yet
 * existing file; a failed/cancelled export deletes only its own partial
 * output. The video track passes through untouched; audio is re-encoded as
 * AAC 192 kb/s through [GainLimiterAudioProcessor] (gain + look-ahead peak
 * limiter, ceiling −1 dBFS), exactly like the existing [AudioBooster].
 */
object AudioNormalizer {

    sealed interface Result {
        data class Done(
            val output: File,
            val before: LoudnessStats?,
            val gainDb: Double
        ) : Result

        data class Skipped(val reason: String) : Result
        data class Failed(val reason: String) : Result
    }

    /**
     * Normalizes [input] to [targetDb] (≈ LUFS) into [output].
     * [onProgress] receives 0..100 during the export phase.
     */
    suspend fun normalizeCopy(
        context: Context,
        input: File,
        output: File,
        targetDb: Double = NormalizationPlanner.DEFAULT_TARGET_DB,
        onProgress: (Int) -> Unit = {}
    ): Result {
        val stats = withContext(Dispatchers.IO) {
            runCatching { AudioBooster.measure(input) }.getOrNull()
        } ?: return Result.Skipped("no decodable audio track")
        if (stats.isSilent) return Result.Skipped("silent")
        val gain = NormalizationPlanner.gainDb(stats, targetDb)
        return applyGainCopy(context, input, output, gain, stats, onProgress)
    }

    /**
     * Applies an explicit [gainDb] (boost or cut) into a new copy.
     * A 0 dB gain is skipped rather than producing an identical re-encode.
     */
    suspend fun applyGainCopy(
        context: Context,
        input: File,
        output: File,
        gainDb: Double,
        measuredBefore: LoudnessStats? = null,
        onProgress: (Int) -> Unit = {}
    ): Result {
        if (gainDb == 0.0) return Result.Skipped("zero gain")
        val clamped = gainDb.coerceIn(ClipVolumeStore.MIN_GAIN_DB, ClipVolumeStore.MAX_GAIN_DB)
        val sizeBefore = input.length()
        val modifiedBefore = input.lastModified()
        return try {
            TransformerExport.export(
                context = context,
                input = input,
                output = output,
                spec = TransformerExport.Spec(
                    videoBitrate = null, // video passes through untouched
                    audioBitrate = AudioBooster.AUDIO_BITRATE,
                    maxHeight = null,
                    audioProcessors = listOf(GainLimiterAudioProcessor(clamped))
                ),
                onProgress = onProgress
            )
            if (input.length() != sizeBefore || input.lastModified() != modifiedBefore) {
                runCatching { output.delete() }
                Result.Failed("source changed during export")
            } else {
                Result.Done(output, measuredBefore, clamped)
            }
        } catch (e: CancellationException) {
            // TransformerExport already removed the partial output.
            throw e
        } catch (t: Throwable) {
            Result.Failed(t.message ?: t.javaClass.simpleName)
        }
    }
}
