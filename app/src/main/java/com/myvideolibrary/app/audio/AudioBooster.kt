package com.myvideolibrary.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.coroutines.resume

/**
 * Makes a downloaded file's audio **louder than the original** without
 * distortion, entirely on the device:
 *
 * 1. [measure] decodes the audio track and measures its peak and gated RMS.
 * 2. [BoostPlanner] turns that into a gain for the chosen [BoostLevel]
 *    (always ≥ the level's minimum gain, capped by its maximum).
 * 3. A Media3 Transformer export runs the audio through [GainLimiterAudioProcessor]
 *    (gain + look-ahead peak limiter, ceiling −1 dBFS) and re-encodes it as AAC
 *    at 192 kb/s — higher than the usual 128 kb/s source, so the re-encode
 *    doesn't cost quality. The **video track is copied untouched** (no effects =
 *    Transformer pass-through), so the picture is identical.
 *
 * Any failure returns [Result.Skipped]/[Result.Failed] and leaves the original
 * file in place — a boost problem never loses the download.
 */
@OptIn(UnstableApi::class)
object AudioBooster {

    sealed interface Result {
        data class Boosted(val output: File, val before: LoudnessStats, val gainDb: Double) : Result
        data class Skipped(val reason: String) : Result
        data class Failed(val reason: String) : Result
    }

    const val AUDIO_BITRATE = 192_000

    suspend fun boost(context: Context, input: File, output: File, level: BoostLevel): Result {
        if (level == BoostLevel.OFF) return Result.Skipped("off")
        val stats = withContext(Dispatchers.IO) { runCatching { measure(input) }.getOrNull() }
            ?: return Result.Skipped("no decodable audio track")
        val gain = BoostPlanner.gainDb(stats, level)
        if (gain <= 0.0) return Result.Skipped("silent")
        output.delete()
        val error = export(context, input, output, gain)
        if (error != null) {
            output.delete()
            return Result.Failed(error)
        }
        if (!output.exists() || output.length() == 0L) return Result.Failed("empty output")
        // Never keep a result that isn't really louder than the original.
        val after = withContext(Dispatchers.IO) { runCatching { measure(output) }.getOrNull() }
        if (after == null || !BoostPlanner.isLouder(stats, after)) {
            output.delete()
            return Result.Skipped("not louder after export")
        }
        return Result.Boosted(output, stats, gain)
    }

    /** Decodes the first audio track of [file] and measures it. Null if none. */
    fun measure(file: File): LoudnessStats? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            var meter = LoudnessMeter(sampleRate, channels)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var shorts = ShortArray(0)
            var floats = FloatArray(0)
            var idleAfterInput = 0
            while (true) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                // Guard against a decoder that never signals end-of-stream (~5 s idle).
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone && ++idleAfterInput > 500) break
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        meter = LoudnessMeter(sampleRate, channels)
                    }
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val buf = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            if (isFloat) {
                                val n = info.size / 4
                                if (floats.size < n) floats = FloatArray(n)
                                buf.asFloatBuffer().get(floats, 0, n)
                                meter.addFloat(floats, n)
                            } else {
                                val n = info.size / 2
                                if (shorts.size < n) shorts = ShortArray(n)
                                buf.asShortBuffer().get(shorts, 0, n)
                                meter.addPcm16(shorts, n)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            return meter.result()
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Runs the Transformer export on its own Looper thread; returns an error or null. */
    private suspend fun export(context: Context, input: File, output: File, gainDb: Double): String? {
        val thread = HandlerThread("audio-boost").apply { start() }
        val handler = Handler(thread.looper)
        try {
            return suspendCancellableCoroutine { cont ->
                handler.post {
                    try {
                        val encoderFactory = DefaultEncoderFactory.Builder(context.applicationContext)
                            .setRequestedAudioEncoderSettings(
                                AudioEncoderSettings.Builder().setBitrate(AUDIO_BITRATE).build()
                            )
                            .setEnableFallback(true)
                            .build()
                        val transformer = Transformer.Builder(context.applicationContext)
                            .setLooper(thread.looper)
                            .setAudioMimeType(MimeTypes.AUDIO_AAC)
                            .setEncoderFactory(encoderFactory)
                            .addListener(object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    if (cont.isActive) cont.resume(null)
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException
                                ) {
                                    if (cont.isActive) cont.resume(exportException.message ?: "export failed")
                                }
                            })
                            .build()
                        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                            .setEffects(Effects(listOf(GainLimiterAudioProcessor(gainDb)), emptyList()))
                            .build()
                        cont.invokeOnCancellation { handler.post { runCatching { transformer.cancel() } } }
                        transformer.start(item, output.absolutePath)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resume(t.message ?: t.javaClass.simpleName)
                    }
                }
            }
        } finally {
            thread.quitSafely()
        }
    }
}
