package com.myvideolibrary.app.media

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shared, cancellable Media3 Transformer export used by batch compression and
 * by audio gain/normalize copies.
 *
 * Safety contract (enforced here, relied on by callers):
 *  - [input] is only ever read; this object never writes to, moves or deletes it.
 *  - [output] must not be the same file as [input] and must not already exist,
 *    so an export can never overwrite the original or a previous copy.
 *  - On failure or cancellation the partial [output] created by this export is
 *    deleted; nothing else is touched.
 *
 * The export runs on its own [HandlerThread] (Transformer requires a Looper),
 * so callers may invoke it from any dispatcher and the work continues while the
 * calling Activity is gone, as long as the process lives.
 */
@OptIn(UnstableApi::class)
internal object TransformerExport {

    /**
     * @param videoBitrate target video bitrate in bits/sec, or null to leave the
     *   video track untouched (pass-through, e.g. audio-only processing).
     * @param audioBitrate target audio bitrate in bits/sec, or null for default.
     * @param maxHeight when set and the source is taller, the video is scaled
     *   down to this display height (aspect preserved, never upscaled).
     * @param preferHevc encode video as HEVC (H.265) with encoder fallback.
     */
    data class Spec(
        val videoBitrate: Int? = null,
        val audioBitrate: Int? = null,
        val maxHeight: Int? = null,
        val preferHevc: Boolean = true,
        val audioProcessors: List<AudioProcessor> = emptyList()
    )

    class ExportFailed(message: String) : Exception(message)

    /**
     * Runs one export to completion. [onProgress] receives 0..100 and may be
     * called from the export thread; keep it cheap and thread-safe (e.g. update
     * a StateFlow). Cancelling the calling coroutine cancels the Transformer.
     *
     * @throws ExportFailed on encoder/muxer errors or unsafe paths.
     * @throws kotlinx.coroutines.CancellationException when cancelled.
     */
    suspend fun export(
        context: Context,
        input: File,
        output: File,
        spec: Spec,
        onProgress: (Int) -> Unit = {}
    ) {
        requireSafePaths(input, output)
        val appContext = context.applicationContext
        val thread = HandlerThread("media-export").apply { start() }
        val handler = Handler(thread.looper)
        val transformerRef = AtomicReference<Transformer?>(null)
        val cancelRequested = AtomicBoolean(false)
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                cont.invokeOnCancellation {
                    cancelRequested.set(true)
                    handler.post { runCatching { transformerRef.get()?.cancel() } }
                }
                handler.post {
                    try {
                        if (cancelRequested.get()) return@post
                        val transformer = buildTransformer(appContext, thread, spec, cont)
                        transformerRef.set(transformer)
                        if (cancelRequested.get()) {
                            runCatching { transformer.cancel() }
                            return@post
                        }
                        val videoEffects: List<Effect> = spec.maxHeight
                            ?.let { listOf(Presentation.createForHeight(it)) }
                            ?: emptyList()
                        val item = EditedMediaItem.Builder(
                            MediaItem.fromUri(Uri.fromFile(input))
                        )
                            .setEffects(Effects(spec.audioProcessors, videoEffects))
                            .build()
                        transformer.start(item, output.absolutePath)
                        pollProgress(handler, transformer, cancelRequested, cont, onProgress)
                    } catch (t: Throwable) {
                        if (cont.isActive) {
                            cont.resumeWithException(
                                ExportFailed(t.message ?: t.javaClass.simpleName)
                            )
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            // Only the partial file this export created is removed. The input is
            // never touched, whatever went wrong.
            runCatching { if (output.exists()) output.delete() }
            throw t
        } finally {
            thread.quitSafely()
        }
        if (!output.exists() || output.length() == 0L) {
            runCatching { output.delete() }
            throw ExportFailed("empty output")
        }
        onProgress(100)
    }

    private fun buildTransformer(
        appContext: Context,
        thread: HandlerThread,
        spec: Spec,
        cont: kotlinx.coroutines.CancellableContinuation<Unit>
    ): Transformer {
        val encoderFactoryBuilder = DefaultEncoderFactory.Builder(appContext)
            .setEnableFallback(true)
        spec.videoBitrate?.let { bitrate ->
            encoderFactoryBuilder.setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(bitrate).build()
            )
        }
        spec.audioBitrate?.let { bitrate ->
            encoderFactoryBuilder.setRequestedAudioEncoderSettings(
                AudioEncoderSettings.Builder().setBitrate(bitrate).build()
            )
        }
        val builder = Transformer.Builder(appContext)
            .setLooper(thread.looper)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactoryBuilder.build())
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            ExportFailed(exportException.message ?: "export failed")
                        )
                    }
                }
            })
        // Only force a video mime type when we are actually re-encoding video.
        // With no video bitrate/effects the video track passes through untouched
        // (same behaviour the existing AudioBooster relies on).
        if (spec.videoBitrate != null || spec.maxHeight != null) {
            builder.setVideoMimeType(
                if (spec.preferHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
            )
        }
        return builder.build()
    }

    /** Polls Transformer progress on its own Looper thread until it finishes. */
    private fun pollProgress(
        handler: Handler,
        transformer: Transformer,
        cancelRequested: AtomicBoolean,
        cont: kotlinx.coroutines.CancellableContinuation<Unit>,
        onProgress: (Int) -> Unit
    ) {
        val holder = ProgressHolder()
        var lastReported = -1
        lateinit var tick: Runnable
        tick = Runnable {
            if (!cont.isActive || cancelRequested.get()) return@Runnable
            runCatching { transformer.getProgress(holder) }
            val percent = holder.progress.coerceIn(0, 100)
            if (percent != lastReported) {
                lastReported = percent
                runCatching { onProgress(percent) }
            }
            if (cont.isActive) handler.postDelayed(tick, PROGRESS_POLL_MS)
        }
        handler.postDelayed(tick, PROGRESS_POLL_MS)
    }

    private fun requireSafePaths(input: File, output: File) {
        if (!input.isFile || input.length() == 0L) {
            throw ExportFailed("source missing or empty")
        }
        val inputPath = runCatching { input.canonicalPath }.getOrDefault(input.absolutePath)
        val outputPath = runCatching { output.canonicalPath }.getOrDefault(output.absolutePath)
        if (inputPath == outputPath) {
            throw ExportFailed("output must differ from source")
        }
        if (output.exists()) {
            throw ExportFailed("output already exists; refusing to overwrite")
        }
        val parent = output.absoluteFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
    }

    private const val PROGRESS_POLL_MS = 400L
}
