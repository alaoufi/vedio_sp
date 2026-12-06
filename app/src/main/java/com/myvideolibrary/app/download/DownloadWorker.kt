package com.myvideolibrary.app.download

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.data.model.DownloadStatus
import com.myvideolibrary.app.data.repository.DownloadRepository
import com.myvideolibrary.app.data.repository.SettingsRepository
import com.myvideolibrary.app.data.repository.VideoRepository
import com.myvideolibrary.app.util.StorageManager
import com.myvideolibrary.app.util.ThumbnailGenerator
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Downloads a single video file with resume support (HTTP Range), progress
 * reporting and a foreground notification. Cancellation (pause) leaves the partial
 * file in place so the next run resumes from where it stopped.
 */
@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val okHttpClient: OkHttpClient,
    private val downloadRepository: DownloadRepository,
    private val videoRepository: VideoRepository,
    private val settingsRepository: SettingsRepository,
    private val storageManager: StorageManager,
    private val thumbnailGenerator: ThumbnailGenerator,
    private val notifier: DownloadNotifier,
    private val providerRegistry: com.myvideolibrary.app.provider.ProviderRegistry
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val downloadId = inputData.getLong(KEY_DOWNLOAD_ID, -1)
        if (downloadId <= 0) return Result.failure()

        val download = downloadRepository.get(downloadId) ?: return Result.failure()
        val kind = com.myvideolibrary.app.data.model.DownloadKind.fromId(download.kind)
        val url = download.downloadUrl
        // "Image only" fetches the cover; if the platform gave none, the video URL is
        // used and a frame is extracted from it — the video itself is never saved.
        val primaryUrl =
            if (kind == com.myvideolibrary.app.data.model.DownloadKind.IMAGE_ONLY) {
                download.thumbnailUrl?.takeIf { it.isNotBlank() } ?: url
            } else url
        if (primaryUrl.isNullOrBlank()) {
            downloadRepository.setStatus(
                downloadId, DownloadStatus.FAILED, "Missing download URL"
            )
            return Result.failure()
        }

        val notificationId = downloadId.toInt()
        val destFile = File(download.destPath ?: storageManager.newVideoFile("mp4").absolutePath)
        return try {
            downloadRepository.setStatus(downloadId, DownloadStatus.DOWNLOADING)

            val finished = when (kind) {
                com.myvideolibrary.app.data.model.DownloadKind.SLIDESHOW ->
                    buildSlideshow(download, destFile, downloadId)
                com.myvideolibrary.app.data.model.DownloadKind.IMAGE_ONLY ->
                    downloadSmart(primaryUrl, destFile, downloadId, download.title)
                com.myvideolibrary.app.data.model.DownloadKind.AUDIO_ONLY ->
                    downloadAudioOnly(download, destFile, downloadId)
                com.myvideolibrary.app.data.model.DownloadKind.VIDEO_ONLY ->
                    downloadVideoOnly(download, destFile, downloadId)
                com.myvideolibrary.app.data.model.DownloadKind.FULL -> {
                    val audioUrl = download.audioUrl
                    if (audioUrl.isNullOrBlank()) {
                        downloadSmart(url!!, destFile, downloadId, download.title)
                    } else {
                        downloadAndMux(
                            videoUrl = url!!,
                            audioUrl = audioUrl,
                            destFile = destFile,
                            downloadId = downloadId,
                            title = download.title,
                            notificationId = notificationId
                        )
                    }
                }
            }

            if (!finished) {
                // Interrupted (paused/stopped): keep partial data for resume.
                downloadRepository.setStatus(downloadId, DownloadStatus.PAUSED)
                return Result.success()
            }

            // Reading metadata + generating a thumbnail is the last on-device step;
            // show it as processing rather than a stalled 100%.
            markProcessing(downloadId)
            // Make the saved file match the chosen option exactly (right type and
            // extension), then make its sound louder than the original.
            var finalFile = enforceKind(destFile, kind)
            finalFile = maybeBoostAudio(finalFile, kind)
            finalize(downloadId, download.title, finalFile, kind)
            notifier.showComplete(notificationId, download.title, true)
            Result.success(workDataOf(KEY_DOWNLOAD_ID to downloadId))
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            // A slideshow build can't be fixed by retrying the same device encoder.
            // Keep the requested video kind. An encoder failure must not silently
            // save its first picture and report a successful video download.
            if (kind == com.myvideolibrary.app.data.model.DownloadKind.SLIDESHOW) {
                downloadRepository.setStatus(
                    downloadId, DownloadStatus.FAILED, e.message ?: "Slideshow build failed"
                )
                notifier.showComplete(notificationId, download.title, false)
                return Result.failure()
            }
            val attempts = runAttemptCount
            if (attempts < MAX_ATTEMPTS) {
                // A very common failure is an expired CDN link (TikTok/YouTube URLs
                // are short-lived). Re-resolve the source so the retry gets fresh
                // URLs instead of hammering the dead one.
                refreshUrls(downloadId)
                downloadRepository.updateProgress(
                    downloadId, DownloadStatus.WAITING, download.progress,
                    download.downloadedBytes, download.totalBytes, 0
                )
                Result.retry()
            } else {
                downloadRepository.setStatus(
                    downloadId, DownloadStatus.FAILED, e.message ?: "Download failed"
                )
                notifier.showComplete(notificationId, download.title, false)
                Result.failure()
            }
        }
    }

    /**
     * Picks the fastest safe strategy: parallel segmented download when the server
     * advertises a total size and honours ranges (bypasses YouTube's per-connection
     * throttle by using several connections at once); otherwise the sequential
     * chunked download. Falls back to sequential if the parallel attempt errors.
     */
    private suspend fun downloadSmart(
        url: String,
        destFile: File,
        downloadId: Long,
        title: String
    ): Boolean {
        val total = runCatching { probeTotalSize(url) }.getOrNull()
        if (total != null && total > MIN_PARALLEL_SIZE) {
            try {
                return downloadParallel(url, destFile, downloadId, total)
            } catch (e: Exception) {
                if (isStopped) return false
                // Parallel failed: discard the sparse pre-allocated file and retry
                // sequentially so we never keep a half-written file.
                runCatching { destFile.delete() }
                runCatching { File(destFile.parentFile, destFile.name + PARTS_SUFFIX).delete() }
            }
        }
        return downloadFile(url, destFile, downloadId, title, 0)
    }

    /** Asks for one byte to learn the total size (only if the server returns 206). */
    private suspend fun probeTotalSize(url: String): Long? = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Range", "bytes=0-0")
        if (isTikTokCdn(url)) builder.header("Referer", "https://www.tiktok.com/")
        okHttpClient.newCall(builder.build()).execute().use { resp ->
            if (resp.code == 206) parseContentRangeTotal(resp.header("Content-Range")) else null
        }
    }

    /**
     * Downloads [url] into a pre-allocated [destFile] using several parallel Range
     * segments. Completed segment offsets are recorded in a sidecar so a killed
     * worker resumes only the missing segments. Returns false if stopped/paused.
     */
    private suspend fun downloadParallel(
        url: String,
        destFile: File,
        downloadId: Long,
        total: Long
    ): Boolean = coroutineScope {
        val partsFile = File(destFile.parentFile, destFile.name + PARTS_SUFFIX)
        val reusable = destFile.exists() && destFile.length() == total
        if (!reusable) {
            RandomAccessFile(destFile, "rw").use { it.setLength(total) }
            runCatching { partsFile.delete() }
        }
        val done = (if (partsFile.exists()) {
            partsFile.readLines().mapNotNull { it.toLongOrNull() }
        } else emptyList()).toHashSet()

        val segments = ArrayList<Pair<Long, Long>>()
        var s = 0L
        while (s < total) {
            segments.add(s to minOf(s + SEGMENT_SIZE - 1, total - 1))
            s += SEGMENT_SIZE
        }

        val downloaded = AtomicLong(done.sumOf { minOf(SEGMENT_SIZE, total - it) })
        val partsMutex = Mutex()
        val sem = Semaphore(PARALLELISM)

        // Single reporter polls the shared counter so segments stay lock-free.
        val progressJob = launch(Dispatchers.IO) {
            var lastBytes = downloaded.get()
            var lastTime = System.currentTimeMillis()
            var lastPercent = -1
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                val d = downloaded.get()
                val now = System.currentTimeMillis()
                val speed = (d - lastBytes) * 1000 / (now - lastTime).coerceAtLeast(1)
                val percent = ((d * 100) / total).toInt().coerceIn(0, 100)
                if (percent != lastPercent) {
                    downloadRepository.updateProgress(
                        downloadId, DownloadStatus.DOWNLOADING, percent, d, total, speed
                    )
                    lastPercent = percent
                }
                lastBytes = d
                lastTime = now
            }
        }

        val results = segments.filter { it.first !in done }.map { (start, end) ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    if (isStopped) return@withPermit false
                    fetchSegment(url, destFile, start, end) { downloaded.addAndGet(it.toLong()) }
                    if (isStopped) return@withPermit false
                    partsMutex.withLock { partsFile.appendText("$start\n") }
                    true
                }
            }
        }.awaitAll()

        progressJob.cancel()
        if (isStopped || results.any { it == false }) return@coroutineScope false

        runCatching { partsFile.delete() }
        downloadRepository.updateProgress(
            downloadId, DownloadStatus.DOWNLOADING, 100, total, total, 0
        )
        true
    }

    /** Downloads one byte range into [destFile] at its offset. Requires a 206. */
    private fun fetchSegment(
        url: String,
        destFile: File,
        start: Long,
        end: Long,
        onBytes: (Int) -> Unit
    ) {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Range", "bytes=$start-$end")
        if (isTikTokCdn(url)) builder.header("Referer", "https://www.tiktok.com/")

        okHttpClient.newCall(builder.build()).execute().use { resp ->
            // Parallel writes require partial content; a 200 would overwrite the file.
            if (resp.code != 206) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Empty body")
            RandomAccessFile(destFile, "rw").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(BUFFER_SIZE)
                body.byteStream().use { input ->
                    while (true) {
                        if (isStopped) return
                        val read = input.read(buffer)
                        if (read == -1) break
                        raf.write(buffer, 0, read)
                        onBytes(read)
                    }
                }
            }
        }
    }

    /**
     * Downloads [url] into [destFile] in fixed-size **Range chunks**. YouTube (and
     * some CDNs) throttle a single long-lived connection; requesting the file in
     * chunks keeps each request near full speed. Resuming is automatic: it always
     * continues from the current file length, so a killed worker picks up where it
     * left off instead of restarting.
     *
     * @return true when finished, false if the run was stopped/paused.
     */
    private suspend fun downloadFile(
        url: String,
        destFile: File,
        downloadId: Long,
        title: String,
        notificationId: Int
    ): Boolean = withContext(Dispatchers.IO) {
        var downloaded = if (destFile.exists()) destFile.length() else 0L
        var total = -1L
        val raf = RandomAccessFile(destFile, "rw")
        raf.seek(downloaded)

        val buffer = ByteArray(BUFFER_SIZE)
        var lastTick = 0L
        var lastBytes = downloaded
        var lastPercent = -1

        try {
            while (total < 0 || downloaded < total) {
                if (isStopped) return@withContext false

                val rangeStart = downloaded
                val rangeEnd = rangeStart + CHUNK_SIZE - 1
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", BROWSER_UA)
                    .header("Range", "bytes=$rangeStart-$rangeEnd")
                if (isTikTokCdn(url)) builder.header("Referer", "https://www.tiktok.com/")

                val response = okHttpClient.newCall(builder.build()).execute()
                var streamedWhole = false
                var chunkBytes = 0L

                response.use { resp ->
                    when (resp.code) {
                        416 -> { total = downloaded; return@use } // past EOF: done
                        200 -> {
                            // Server ignored Range and is sending the whole file.
                            streamedWhole = true
                            raf.setLength(0); raf.seek(0); downloaded = 0
                            total = resp.body?.contentLength()?.takeIf { it > 0 } ?: -1
                        }
                        206 -> {
                            if (total < 0) {
                                total = parseContentRangeTotal(resp.header("Content-Range"))
                                    ?: resp.body?.contentLength()?.takeIf { it > 0 }
                                        ?.let { rangeStart + it } ?: -1
                            }
                        }
                        else -> throw IllegalStateException("HTTP ${resp.code}")
                    }

                    val input = (resp.body ?: throw IllegalStateException("Empty body")).byteStream()
                    input.use {
                        while (true) {
                            if (isStopped) return@withContext false
                            val read = input.read(buffer)
                            if (read == -1) break
                            raf.write(buffer, 0, read)
                            downloaded += read
                            chunkBytes += read

                            val now = System.currentTimeMillis()
                            if (now - lastTick >= PROGRESS_INTERVAL_MS) {
                                val speed = if (lastTick == 0L) 0
                                else (downloaded - lastBytes) * 1000 / (now - lastTick).coerceAtLeast(1)
                                val percent = if (total > 0) ((downloaded * 100) / total).toInt() else 0
                                if (percent != lastPercent) {
                                    downloadRepository.updateProgress(
                                        downloadId, DownloadStatus.DOWNLOADING,
                                        percent, downloaded, total.coerceAtLeast(0), speed
                                    )
                                    lastPercent = percent
                                }
                                lastTick = now
                                lastBytes = downloaded
                            }
                        }
                    }
                }

                // End conditions: whole file already streamed, reached total, or the
                // last chunk came up short (EOF) when the total was never advertised.
                if (streamedWhole) break
                if (total in 0..downloaded) break
                if (chunkBytes < CHUNK_SIZE) { total = downloaded; break }
            }

            downloadRepository.updateProgress(
                downloadId, DownloadStatus.DOWNLOADING, 100, downloaded,
                total.coerceAtLeast(downloaded), 0
            )
            true
        } finally {
            runCatching { raf.close() }
        }
    }

    /** Parses the total size from a `Content-Range: bytes start-end/total` header. */
    private fun parseContentRangeTotal(header: String?): Long? {
        val slash = header?.lastIndexOf('/') ?: return null
        if (slash < 0) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    /**
     * Downloads a video-only and an audio-only stream, then muxes them into
     * [destFile]. Temp files are kept between runs so a stopped/killed worker
     * resumes each part instead of restarting. Returns false if stopped/paused.
     */
    private suspend fun downloadAndMux(
        videoUrl: String,
        audioUrl: String,
        destFile: File,
        downloadId: Long,
        title: String,
        notificationId: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val videoTmp = File(destFile.parentFile, destFile.name + ".video.part")
        val audioTmp = File(destFile.parentFile, destFile.name + ".audio.part")

        if (!downloadSmart(videoUrl, videoTmp, downloadId, title)) {
            return@withContext false
        }
        if (!downloadSmart(audioUrl, audioTmp, downloadId, title)) {
            return@withContext false
        }

        // Merge phase — bytes are in, now the device muxes. Report real progress
        // (derived from sample timestamps) via a reporter coroutine so the row
        // shows it advancing instead of sitting frozen at 100%.
        downloadRepository.updateProgress(downloadId, DownloadStatus.PROCESSING, 0, 0, 0, 0)
        val muxPct = java.util.concurrent.atomic.AtomicInteger(0)
        val merged = coroutineScope {
            val reporter = launch(Dispatchers.IO) {
                while (isActive) {
                    downloadRepository.updateProgress(
                        downloadId, DownloadStatus.PROCESSING, muxPct.get(), 0, 0, 0
                    )
                    delay(400)
                }
            }
            val ok = VideoMuxer.mux(videoTmp, audioTmp, destFile) { p -> muxPct.set(p) }
            reporter.cancel()
            downloadRepository.updateProgress(
                downloadId, DownloadStatus.PROCESSING, if (ok) 100 else muxPct.get(), 0, 0, 0
            )
            ok
        }
        videoTmp.delete()
        audioTmp.delete()
        if (!merged) throw IllegalStateException("Failed to merge video and audio")
        true
    }

    /** Audio-only: use a dedicated audio stream when available, else extract it. */
    private suspend fun downloadAudioOnly(
        download: com.myvideolibrary.app.data.local.entity.DownloadEntity,
        destFile: File,
        downloadId: Long
    ): Boolean {
        val audioUrl = download.audioUrl
        if (!audioUrl.isNullOrBlank()) {
            return downloadSmart(audioUrl, destFile, downloadId, download.title)
        }
        val src = File(destFile.parentFile, destFile.name + ".src")
        if (!downloadSmart(download.downloadUrl!!, src, downloadId, download.title)) return false
        markProcessing(downloadId)
        val ok = withContext(Dispatchers.IO) { VideoMuxer.extractAudio(src, destFile) }
        src.delete()
        if (!ok) throw IllegalStateException("Failed to extract audio")
        return true
    }

    /** Video-only: use the video-only stream when available, else strip the audio. */
    private suspend fun downloadVideoOnly(
        download: com.myvideolibrary.app.data.local.entity.DownloadEntity,
        destFile: File,
        downloadId: Long
    ): Boolean {
        if (!download.audioUrl.isNullOrBlank()) {
            // downloadUrl is already a video-only stream (YouTube quality path).
            return downloadSmart(download.downloadUrl!!, destFile, downloadId, download.title)
        }
        val src = File(destFile.parentFile, destFile.name + ".src")
        if (!downloadSmart(download.downloadUrl!!, src, downloadId, download.title)) return false
        markProcessing(downloadId)
        val ok = withContext(Dispatchers.IO) { VideoMuxer.stripAudio(src, destFile) }
        src.delete()
        if (!ok) throw IllegalStateException("Failed to remove audio")
        return true
    }

    /**
     * Slideshow: fetch every picture (and the music) of a TikTok photo post, then
     * compose them into a single video on the device so it plays like the original.
     */
    private suspend fun buildSlideshow(
        download: com.myvideolibrary.app.data.local.entity.DownloadEntity,
        destFile: File,
        downloadId: Long
    ): Boolean {
        val urls = download.imageUrls
            ?.split("\n")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()
        if (urls.isEmpty()) throw IllegalStateException("No images for this post")

        val dir = destFile.parentFile
        val rawFiles = ArrayList<File>()
        val frameFiles = ArrayList<File>()
        var audioFile: File? = null
        var preparedAudio: File? = null
        try {
            // Fetch every picture, then re-encode each to an identical JPEG canvas
            // so the encoder gets uniform frames (mixed sizes/WEBP break some
            // device encoders — the cause of the build failing at ~40%).
            withContext(Dispatchers.IO) {
                urls.forEachIndexed { i, u ->
                    coroutineContext.ensureActive()
                    val raw = File(dir, "${destFile.name}.raw$i")
                    if (!fetchToFile(u, raw)) {
                        throw IllegalStateException("Couldn't fetch image ${i + 1}")
                    }
                    rawFiles.add(raw)
                    val frame = File(dir, "${destFile.name}.f$i.jpg")
                    if (!normalizeFrame(raw, frame)) throw IllegalStateException("Couldn't read image ${i + 1}")
                    frameFiles.add(frame)
                }
            }
            if (frameFiles.isEmpty()) throw IllegalStateException("Couldn't read the images")

            download.audioUrl?.takeIf { it.isNotBlank() }?.let { a ->
                val f = File(dir, "${destFile.name}.audio")
                audioFile = f
                if (!withContext(Dispatchers.IO) { fetchToFile(a, f) }) {
                    throw IllegalStateException("Couldn't fetch post audio")
                }
                val converted = File(dir, "${destFile.name}.audio.m4a")
                preparedAudio = converted
                withContext(Dispatchers.IO) { converted.delete() }
                com.myvideolibrary.app.util.SlideshowAudio.prepare(applicationContext, f, converted)
            }

            val encodePercent = java.util.concurrent.atomic.AtomicInteger(0)
            val error = coroutineScope {
                val reporter = launch {
                    while (isActive) {
                        val p = 40 + encodePercent.get() * 60 / 100
                        downloadRepository.updateProgress(
                            downloadId, DownloadStatus.DOWNLOADING, p, 0, 0, 0
                        )
                        delay(700)
                    }
                }
                try {
                    runSlideshow(frameFiles, preparedAudio, destFile, encodePercent)
                } finally { reporter.cancel() }
            }
            if (error != null) throw IllegalStateException("Video build failed — $error")
            return true
        } finally {
            rawFiles.forEach { runCatching { it.delete() } }
            frameFiles.forEach { runCatching { it.delete() } }
            audioFile?.let { runCatching { it.delete() } }
            preparedAudio?.let { runCatching { it.delete() } }
        }
    }

    /** @return null on success, else a short error describing the failure. */
    private suspend fun runSlideshow(
        frames: List<File>,
        audio: File?,
        output: File,
        progress: java.util.concurrent.atomic.AtomicInteger
    ): String? {
        suspend fun attempt(withAudio: File?): String? {
            val stage = java.util.concurrent.atomic.AtomicReference("start")
            return com.myvideolibrary.app.util.SlideshowAttempt.run(
                timeoutMs = 8 * 60 * 1000L,
                stage = { stage.get() }
            ) {
                withContext(Dispatchers.IO) {
                    // Low-level MediaCodec/MediaMuxer encoder — no Media3, no GL.
                    com.myvideolibrary.app.util.SlideshowEncoder.encode(
                        frames = frames,
                        audio = withAudio,
                        output = output,
                        stage = stage
                    ) { p -> progress.set(p) }
                }
            }
        }

        // A post with music must not silently become a successful muted video.
        return attempt(audio)
    }

    /**
     * Decodes [src] (JPEG/PNG/WEBP, any size) and paints it letterboxed onto a
     * fixed 720x1280 black canvas saved as a plain JPEG — a uniform frame every
     * encoder accepts.
     */
    private fun normalizeFrame(src: File, dst: File): Boolean = runCatching {
        val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath) ?: return false
        val w = 720
        val h = 1280
        val canvasBmp = android.graphics.Bitmap.createBitmap(
            w, h, android.graphics.Bitmap.Config.ARGB_8888
        )
        val canvas = android.graphics.Canvas(canvasBmp)
        canvas.drawColor(android.graphics.Color.BLACK)
        val scale = minOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val left = (w - dw) / 2f
        val top = (h - dh) / 2f
        val rect = android.graphics.RectF(left, top, left + dw, top + dh)
        canvas.drawBitmap(bmp, null, rect, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        dst.outputStream().use { out ->
            canvasBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        }
        bmp.recycle()
        canvasBmp.recycle()
        dst.length() > 0
    }.getOrDefault(false)

    /** Simple, non-resumable fetch of a whole URL into [dest]. */
    private fun fetchToFile(url: String, dest: File): Boolean = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
        okHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return false
            val body = resp.body ?: return false
            dest.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        dest.length() > 0
    }.getOrDefault(false)

    /**
     * Verifies the downloaded bytes really are what the user picked and renames
     * the file to the matching extension (jpg/png/webp, m4a/mp3, mp4):
     * - image only: an image is kept as-is; if the server sent a video instead,
     *   a still frame is extracted from it and saved as JPEG (never the video);
     * - audio only: must contain audio and no picture track;
     * - video only: must be a video with its audio track removed.
     */
    private suspend fun enforceKind(
        file: File,
        kind: com.myvideolibrary.app.data.model.DownloadKind
    ): File = withContext(Dispatchers.IO) {
        val detected = MediaSniffer.sniff(file)
        when (kind) {
            com.myvideolibrary.app.data.model.DownloadKind.IMAGE_ONLY -> when (detected.category) {
                MediaSniffer.Category.IMAGE -> renameTo(file, detected.extension)
                MediaSniffer.Category.VIDEO -> {
                    val jpg = File(file.parentFile, file.nameWithoutExtension + ".cover.jpg")
                    if (!extractFrame(file, jpg)) throw IllegalStateException("Couldn't get the cover image")
                    file.delete()
                    renameTo(jpg, "jpg")
                }
                // Unrecognised bytes: leave it to DownloadPayloadPolicy in finalize(),
                // which rejects HTML/JSON pages and discards them for a clean retry.
                else -> file
            }
            com.myvideolibrary.app.data.model.DownloadKind.AUDIO_ONLY -> when (detected.category) {
                MediaSniffer.Category.AUDIO -> renameTo(file, detected.extension)
                MediaSniffer.Category.VIDEO -> {
                    // A muxed file slipped through: keep only its sound.
                    val m4a = File(file.parentFile, file.nameWithoutExtension + ".audio.m4a")
                    if (!VideoMuxer.extractAudio(file, m4a)) throw IllegalStateException("Failed to extract audio")
                    file.delete()
                    renameTo(m4a, "m4a")
                }
                MediaSniffer.Category.IMAGE -> throw IllegalStateException("The download has no audio")
                else -> file
            }
            com.myvideolibrary.app.data.model.DownloadKind.VIDEO_ONLY -> {
                if (detected.category == MediaSniffer.Category.IMAGE ||
                    detected.category == MediaSniffer.Category.AUDIO
                ) {
                    throw IllegalStateException("The download isn't a video")
                }
                if (detected.category == MediaSniffer.Category.UNKNOWN) {
                    file
                } else if (hasTrack(file, "audio/")) {
                    val silent = File(file.parentFile, file.nameWithoutExtension + ".silent.mp4")
                    if (!VideoMuxer.stripAudio(file, silent)) throw IllegalStateException("Failed to remove audio")
                    file.delete()
                    renameTo(silent, "mp4")
                } else renameTo(file, "mp4")
            }
            com.myvideolibrary.app.data.model.DownloadKind.FULL -> when (detected.category) {
                MediaSniffer.Category.IMAGE, MediaSniffer.Category.AUDIO ->
                    throw IllegalStateException("This link returned a non-video file")
                MediaSniffer.Category.VIDEO -> renameTo(file, detected.extension)
                else -> file
            }
            com.myvideolibrary.app.data.model.DownloadKind.SLIDESHOW -> {
                if (detected.category != MediaSniffer.Category.VIDEO) {
                    throw IllegalStateException("Slideshow output is not a video")
                }
                renameTo(file, detected.extension)
            }
        }
    }

    /**
     * Audio boost (Settings → "Boost download audio", on by default): for a full
     * video, an audio-only file or a slideshow with music, re-renders the sound
     * louder than the original with a peak limiter (see [AudioBooster]). The
     * video track is copied untouched. On any failure the original is kept.
     */
    private suspend fun maybeBoostAudio(
        file: File,
        kind: com.myvideolibrary.app.data.model.DownloadKind
    ): File {
        val boostable = kind == com.myvideolibrary.app.data.model.DownloadKind.FULL ||
            kind == com.myvideolibrary.app.data.model.DownloadKind.AUDIO_ONLY ||
            kind == com.myvideolibrary.app.data.model.DownloadKind.SLIDESHOW
        if (!boostable) return file
        val level = com.myvideolibrary.app.audio.AudioBoostSettings.level(applicationContext)
        if (level == com.myvideolibrary.app.audio.BoostLevel.OFF) return file
        if (!withContext(Dispatchers.IO) { hasTrack(file, "audio/") }) return file
        // Transformer always writes MP4: audio-only becomes .m4a (AAC), video stays .mp4.
        val outExt = if (kind == com.myvideolibrary.app.data.model.DownloadKind.AUDIO_ONLY) "m4a" else "mp4"
        val tmp = File(file.parentFile, file.nameWithoutExtension + ".boost.$outExt")
        val result = runCatching {
            com.myvideolibrary.app.audio.AudioBooster.boost(applicationContext, file, tmp, level)
        }.getOrElse { com.myvideolibrary.app.audio.AudioBooster.Result.Failed(it.message ?: "error") }
        return when (result) {
            is com.myvideolibrary.app.audio.AudioBooster.Result.Boosted -> withContext(Dispatchers.IO) {
                android.util.Log.i(
                    TAG, "Audio boosted +%.1f dB (source peak %.1f dBFS, rms %.1f dBFS)".format(
                        result.gainDb, result.before.peakDb, result.before.gatedRmsDb
                    )
                )
                val target = File(file.parentFile, file.nameWithoutExtension + ".$outExt")
                file.delete()
                if (target.exists()) target.delete()
                if (tmp.renameTo(target)) target else tmp
            }
            else -> {
                android.util.Log.w(TAG, "Audio boost not applied: $result")
                tmp.delete()
                file
            }
        }
    }

    private fun renameTo(file: File, ext: String): File {
        if (ext.isBlank() || file.extension.equals(ext, ignoreCase = true)) return file
        val base = file.name.substringBefore('.')
        val target = File(file.parentFile, "$base.$ext")
        if (target.exists()) target.delete()
        return if (file.renameTo(target)) target else file
    }

    private fun hasTrack(file: File, prefix: String): Boolean = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).any {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith(prefix) == true
            }
        } finally { ex.release() }
    }.getOrDefault(false)

    /** Saves a representative frame of [video] as a JPEG (the cover). */
    private fun extractFrame(video: File, out: File): Boolean = runCatching {
        val mmr = android.media.MediaMetadataRetriever()
        try {
            mmr.setDataSource(video.absolutePath)
            val bmp = mmr.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.frameAtTime ?: return false
            out.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
            bmp.recycle()
            out.length() > 0
        } finally { runCatching { mmr.release() } }
    }.getOrDefault(false)

    private suspend fun finalize(
        downloadId: Long,
        title: String,
        destFile: File,
        kind: com.myvideolibrary.app.data.model.DownloadKind
    ) {
        val prefix = destFile.inputStream().use { input ->
            val bytes = ByteArray(32)
            bytes.copyOf(input.read(bytes).coerceAtLeast(0))
        }
        if (!DownloadPayloadPolicy.accepts(kind, prefix)) {
            // Only this uncommitted download is invalid. Discard its partial
            // bytes so a refreshed URL starts clean instead of resuming a JPEG.
            destFile.delete()
            File(destFile.parentFile, destFile.name + PARTS_SUFFIX).delete()
            throw IllegalStateException(applicationContext.getString(com.myvideolibrary.app.R.string.download_wrong_payload))
        }
        val download = downloadRepository.get(downloadId)

        val mediaType = when (kind) {
            com.myvideolibrary.app.data.model.DownloadKind.AUDIO_ONLY ->
                com.myvideolibrary.app.data.model.MediaType.AUDIO
            com.myvideolibrary.app.data.model.DownloadKind.IMAGE_ONLY ->
                com.myvideolibrary.app.data.model.MediaType.IMAGE
            else -> com.myvideolibrary.app.data.model.MediaType.VIDEO
        }

        // An image saved to the default .mp4 destination would be shared as a broken
        // video (WhatsApp: "couldn't send"). Give it the real extension for its bytes.
        val file = if (mediaType == com.myvideolibrary.app.data.model.MediaType.IMAGE) {
            ensureImageExtension(destFile)
        } else {
            destFile
        }

        val meta = if (mediaType == com.myvideolibrary.app.data.model.MediaType.IMAGE) null
        else thumbnailGenerator.readMetadata(file.absolutePath)
        val thumb = when (mediaType) {
            // The image is its own thumbnail; audio has no frame → use the cover.
            com.myvideolibrary.app.data.model.MediaType.IMAGE -> file.absolutePath
            com.myvideolibrary.app.data.model.MediaType.AUDIO -> download?.thumbnailUrl
            else -> thumbnailGenerator.generateThumbnail(file.absolutePath) ?: download?.thumbnailUrl
        }

        val videoId = videoRepository.addVideo(
            VideoEntity(
                title = title,
                thumbnailPath = thumb,
                localPath = file.absolutePath,
                source = download?.source ?: "other",
                mediaType = mediaType.id,
                sourceUrl = download?.sourceUrl,
                duration = meta?.durationMs ?: 0,
                fileSize = file.length(),
                quality = meta?.qualityLabel,
                width = meta?.width ?: 0,
                height = meta?.height ?: 0,
                createdDate = System.currentTimeMillis(),
                contentHash = "${file.length()}_${meta?.durationMs ?: 0}"
            )
        )
        download?.let {
            downloadRepository.update(
                it.copy(
                    videoId = videoId,
                    status = DownloadStatus.COMPLETED.id,
                    progress = 100,
                    destPath = file.absolutePath,
                    errorMessage = null
                )
            )
        }

        // If the user chose a save folder, drop a copy there so it also shows up
        // in their gallery / file manager. Best-effort: never fail the download.
        val saveTree = settingsRepository.getSettings().storagePath
        if (!saveTree.isNullOrBlank()) {
            withContext(Dispatchers.IO) { copyToUserFolder(file, saveTree, title) }
        }
        // Refresh the backup (and the copy of this new clip) outside the app soon.
        com.myvideolibrary.app.data.backup.AutoBackupManager.scheduleSoon(applicationContext)
    }

    /**
     * Renames [file] to carry the correct image extension detected from its first
     * bytes (magic numbers), so downstream MIME detection (share/open) is right —
     * e.g. a TikTok photo saved as ".mp4" becomes ".jpg". Returns the (possibly
     * renamed) file; leaves it untouched if the type can't be detected.
     */
    private fun ensureImageExtension(file: File): File {
        val ext = detectImageExtension(file) ?: return file
        if (file.extension.equals(ext, ignoreCase = true)) return file
        val renamed = File(file.parentFile, file.nameWithoutExtension + "." + ext)
        return if (file.renameTo(renamed)) renamed else file
    }

    private fun detectImageExtension(file: File): String? = runCatching {
        val h = ByteArray(12)
        val n = file.inputStream().use { it.read(h) }
        fun b(i: Int, v: Int) = i < n && h[i] == v.toByte()
        when {
            b(0, 0xFF) && b(1, 0xD8) && b(2, 0xFF) -> "jpg"
            b(0, 0x89) && b(1, 0x50) && b(2, 0x4E) && b(3, 0x47) -> "png"
            b(0, 0x52) && b(1, 0x49) && b(2, 0x46) && b(3, 0x46) &&
                b(8, 0x57) && b(9, 0x45) && b(10, 0x42) && b(11, 0x50) -> "webp"
            b(0, 0x47) && b(1, 0x49) && b(2, 0x46) -> "gif"
            else -> null
        }
    }.getOrNull()

    private fun copyToUserFolder(source: File, treeUriString: String, title: String) {
        runCatching {
            val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(
                applicationContext, android.net.Uri.parse(treeUriString)
            ) ?: return
            if (!tree.canWrite()) return
            val ext = source.extension.ifEmpty { "mp4" }
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext.lowercase())
                ?: when (ext.lowercase()) {
                    "m4a" -> "audio/mp4"
                    else -> "video/mp4"
                }
            val safeName = title.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_")
                .take(80).trim().ifEmpty { "video" } + ".$ext"
            // Skip if a copy with this name already exists.
            if (tree.findFile(safeName) != null) return
            val target = tree.createFile(mime, safeName) ?: return
            applicationContext.contentResolver.openOutputStream(target.uri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            }
        }
    }

    /**
     * Best-effort refresh of a download's direct URLs by re-resolving its source
     * page. Expired CDN tokens are the usual cause of mid-download 403/410 errors;
     * a fresh resolve hands the next attempt working links. Never throws.
     *
     * Crucially, when the stream URL changes we DISCARD any partial file: a fresh
     * link may serve different bytes (a different quality/encoding), and resuming
     * by byte offset across two streams produces a corrupt file that can play as
     * audio with no picture. Restarting clean guarantees a correct download.
     */
    private suspend fun refreshUrls(downloadId: Long) {
        val current = downloadRepository.get(downloadId) ?: return
        // Never re-resolve an image download: a slideshow re-resolves to its FIRST
        // picture, which would overwrite the URL of pages 2..N with the wrong image.
        if (current.kind == com.myvideolibrary.app.data.model.DownloadKind.IMAGE_ONLY.id) return
        val src = current.sourceUrl.takeIf { it.isNotBlank() } ?: return
        val provider = providerRegistry.providerForUrl(src) ?: return

        // A slideshow re-resolves its whole picture list + music for the retry.
        if (current.kind == com.myvideolibrary.app.data.model.DownloadKind.SLIDESHOW.id) {
            runCatching {
                val r = provider.resolve(src)
                if (r.isSlideshow && r.imageUrls.isNotEmpty()) {
                    downloadRepository.update(
                        current.copy(
                            imageUrls = r.imageUrls.joinToString("\n"),
                            audioUrl = r.audioUrl ?: current.audioUrl,
                            downloadUrl = r.imageUrls.first(),
                            downloadedBytes = 0,
                            progress = 0
                        )
                    )
                }
            }
            return
        }
        runCatching {
            val r = provider.resolve(src)
            if (r.directUrl.isNotBlank() && r.directUrl != current.downloadUrl) {
                current.destPath?.let { discardPartials(File(it)) }
                downloadRepository.update(
                    current.copy(
                        downloadUrl = r.directUrl,
                        audioUrl = r.audioUrl ?: current.audioUrl,
                        thumbnailUrl = r.thumbnailUrl ?: current.thumbnailUrl,
                        downloadedBytes = 0,
                        progress = 0
                    )
                )
            }
        }
    }

    /** Removes the destination and every sidecar part so a retry starts clean. */
    private fun discardPartials(destFile: File) {
        val parent = destFile.parentFile
        val name = destFile.name
        listOf(
            name, "$name$PARTS_SUFFIX",
            "$name.video.part", "$name.video.part$PARTS_SUFFIX",
            "$name.audio.part", "$name.audio.part$PARTS_SUFFIX",
            "$name.src"
        ).forEach { runCatching { File(parent, it).delete() } }
    }

    /**
     * Flags the job as PROCESSING: the bytes are downloaded and the device is now
     * muxing/extracting or building the thumbnail. The Downloads screen renders
     * this as an indeterminate "Processing…" bar so a slow finishing step doesn't
     * look like a frozen 100%. Best-effort — never fails the download.
     */
    private suspend fun markProcessing(downloadId: Long) {
        runCatching { downloadRepository.setStatus(downloadId, DownloadStatus.PROCESSING) }
    }

    private fun isTikTokCdn(url: String): Boolean {
        val u = url.lowercase()
        return listOf("tiktok", "tiktokcdn", "byteicdn", "muscdn", "ibyteimg", "ttwstatic")
            .any { u.contains(it) }
    }

    companion object {
        const val KEY_DOWNLOAD_ID = "download_id"
        private const val TAG = "DownloadWorker"
        private const val BUFFER_SIZE = 64 * 1024

        /** Per-request Range size for the sequential fallback path. */
        private const val CHUNK_SIZE = 8L * 1024 * 1024

        // Parallel download tuning: several connections defeat YouTube's
        // per-connection throttle, so the whole file arrives much faster.
        private const val SEGMENT_SIZE = 4L * 1024 * 1024
        private const val PARALLELISM = 8
        private const val MIN_PARALLEL_SIZE = 2L * 1024 * 1024
        private const val PARTS_SUFFIX = ".parts"

        private const val PROGRESS_INTERVAL_MS = 500L
        private const val MAX_ATTEMPTS = 3
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }
}
