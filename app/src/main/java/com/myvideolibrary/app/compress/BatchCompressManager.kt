package com.myvideolibrary.app.compress

import android.content.Context
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.media.TransformerExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.math.abs

/**
 * Safe batch compression.
 *
 * Guarantees:
 *  - The original file and its library row are **never** modified, replaced or
 *    deleted. Every success is a brand-new file plus a brand-new row.
 *  - Exports go to a unique temporary file first and are only renamed to their
 *    final name after verification (size, duration, tracks). A failed or
 *    cancelled item deletes only its own temporary file.
 *  - If the result is not smaller than the original it is discarded and the
 *    item is marked [CompressStatus.SKIPPED] (unless the request opted into
 *    keeping it), so a batch never wastes space.
 *  - One export runs at a time (encoder/heat friendly); the rest queue.
 *  - Work runs on an application-level scope, not an Activity scope, so it
 *    continues in the background after the screen closes. Pair it with
 *    [BatchCompressService] for a foreground notification.
 *  - Every file has its own progress and can be cancelled individually or
 *    all at once.
 *
 * The two lambdas decouple this class from the app's repository/storage types:
 * [insertRecord] should insert the new row and return its id (or 0 if the
 * repository does not expose one), and [newOutputFile] should return a fresh
 * file inside the library storage, e.g. `storageManager.newVideoFile("mp4")`.
 */
class BatchCompressManager(
    private val appContext: Context,
    private val insertRecord: suspend (VideoEntity) -> Long,
    private val newOutputFile: () -> File
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Any()
    private val queue = ArrayDeque<QueuedItem>()
    private var workerJob: Job? = null
    private var runningItemId: String? = null
    private var runningSourcePath: String? = null
    private var runningJob: Job? = null

    private val _items = MutableStateFlow<List<CompressItemState>>(emptyList())
    /** All known items (queued, running and finished) in enqueue order. */
    val items: StateFlow<List<CompressItemState>> = _items.asStateFlow()

    private data class QueuedItem(val state: CompressItemState, val request: CompressRequest)

    val hasActiveWork: Boolean
        get() = _items.value.any { !it.isTerminal }

    /** Overall 0..100 across non-terminal items, or 100 when idle. */
    val overallPercent: Int
        get() {
            val active = _items.value.filter { !it.isTerminal }
            if (active.isEmpty()) return 100
            return active.sumOf { it.progressPercent } / active.size
        }

    // ---- Preview ----------------------------------------------------------

    /**
     * Estimates the output size for each request **before** anything runs.
     * Read-only: probes files on IO, writes nothing.
     */
    suspend fun preview(requests: List<CompressRequest>): List<CompressPreview> =
        withContext(Dispatchers.IO) { requests.map { previewOne(it) } }

    private fun previewOne(request: CompressRequest): CompressPreview {
        val entity = request.source
        val warnings = mutableListOf<CompressWarning>()
        val path = entity.localPath
        val isLocalFile = !entity.isLinkOnly &&
            !path.startsWith("http") && !path.startsWith("content://")
        if (!isLocalFile) warnings += CompressWarning.NOT_A_LOCAL_FILE
        val file = File(path)
        if (isLocalFile && !file.isFile) warnings += CompressWarning.SOURCE_MISSING
        val originalBytes = if (file.isFile) file.length() else entity.fileSize
        val probe = if (file.isFile) MediaProbe.probe(file) else MediaProbeInfo()
        if (file.isFile && !probe.hasVideo && !probe.hasAudio) {
            warnings += CompressWarning.NO_VIDEO_OR_AUDIO
        }
        if (probe.durationMs <= 0) warnings += CompressWarning.DURATION_UNKNOWN
        val plan = CompressionPlanner.plan(probe, request.preset, originalBytes)
        val estimated = plan.estimatedBytes
        if (estimated != null && estimated >= originalBytes && !request.keepEvenIfLarger) {
            warnings += CompressWarning.NO_GAIN_EXPECTED
        }
        if (estimated != null && file.isFile) {
            // Output normally lands in the same library storage as the source;
            // checking the source volume avoids reserving an output file just
            // to preview. The export itself still fails safe if space runs out.
            val usable = runCatching {
                file.absoluteFile.parentFile?.usableSpace ?: Long.MAX_VALUE
            }.getOrDefault(Long.MAX_VALUE)
            if (usable < estimated + FREE_SPACE_MARGIN_BYTES) {
                warnings += CompressWarning.LOW_FREE_SPACE
            }
        }
        return CompressPreview(
            videoId = entity.id,
            title = entity.title,
            preset = request.preset,
            originalBytes = originalBytes,
            estimatedBytes = estimated,
            targetWidth = plan.targetWidth,
            targetHeight = plan.targetHeight,
            targetVideoBitrate = plan.videoBitrate,
            targetAudioBitrate = plan.audioBitrate,
            warnings = warnings
        )
    }

    // ---- Queue control ------------------------------------------------------

    /**
     * Queues [requests] and starts processing in the background.
     * Duplicate sources within the pending queue are skipped. Returns batch id.
     */
    fun enqueue(requests: List<CompressRequest>): String {
        val batchId = UUID.randomUUID().toString()
        synchronized(lock) {
            val pendingPaths = queue.map { canonical(it.request.source.localPath) }.toMutableSet()
            runningSourcePath?.let { pendingPaths += it }
            val newStates = mutableListOf<CompressItemState>()
            for (request in requests) {
                val key = canonical(request.source.localPath)
                val duplicate = !pendingPaths.add(key)
                val state = CompressItemState(
                    itemId = UUID.randomUUID().toString(),
                    batchId = batchId,
                    videoId = request.source.id,
                    title = request.source.title,
                    preset = request.preset,
                    status = if (duplicate) CompressStatus.SKIPPED else CompressStatus.QUEUED,
                    originalBytes = request.source.fileSize,
                    errorMessage = if (duplicate) "duplicate in queue" else null
                )
                newStates += state
                if (!duplicate) queue.addLast(QueuedItem(state, request))
            }
            _items.update { it + newStates }
        }
        ensureWorker()
        return batchId
    }

    /** Cancels one queued or running item; others keep going. */
    fun cancel(itemId: String) {
        var jobToCancel: Job? = null
        synchronized(lock) {
            val queued = queue.firstOrNull { it.state.itemId == itemId }
            if (queued != null) {
                queue.remove(queued)
                updateItem(itemId) {
                    it.copy(status = CompressStatus.CANCELLED, errorMessage = "cancelled")
                }
                return
            }
            if (runningItemId == itemId) {
                updateItem(itemId) { it.copy(status = CompressStatus.CANCELLING) }
                jobToCancel = runningJob
            }
        }
        jobToCancel?.cancel()
    }

    /** Cancels everything queued and the running item. */
    fun cancelAll() {
        val jobToCancel: Job?
        synchronized(lock) {
            val queuedIds = queue.map { it.state.itemId }.toSet()
            queue.clear()
            _items.update { list ->
                list.map {
                    if (it.itemId in queuedIds) {
                        it.copy(status = CompressStatus.CANCELLED, errorMessage = "cancelled")
                    } else it
                }
            }
            runningItemId?.let { id ->
                updateItem(id) { it.copy(status = CompressStatus.CANCELLING) }
            }
            jobToCancel = runningJob
        }
        jobToCancel?.cancel()
    }

    /** Drops finished items from [items] (e.g. when the screen is dismissed). */
    fun clearFinished() {
        _items.update { list -> list.filter { !it.isTerminal } }
    }

    // ---- Worker -------------------------------------------------------------

    private fun ensureWorker() {
        synchronized(lock) {
            if (workerJob?.isActive == true) return
            workerJob = scope.launch { runQueue() }
        }
    }

    private suspend fun runQueue() {
        val self = currentCoroutineContext()[Job]
        while (true) {
            val next = synchronized(lock) {
                val item = if (queue.isEmpty()) null else queue.removeFirst()
                if (item == null) {
                    // Clear under the same lock enqueue() uses, so an item added
                    // while this worker exits always starts a fresh worker.
                    if (workerJob === self) workerJob = null
                } else {
                    runningItemId = item.state.itemId
                    runningSourcePath = canonical(item.request.source.localPath)
                }
                item
            } ?: return
            val job = scope.launch { process(next) }
            synchronized(lock) { runningJob = job }
            job.join()
            synchronized(lock) {
                runningJob = null
                runningItemId = null
                runningSourcePath = null
            }
        }
    }

    private suspend fun process(item: QueuedItem) {
        val itemId = item.state.itemId
        val request = item.request
        val entity = request.source
        var tempFile: File? = null
        try {
            if (isCancelling(itemId)) throw CancellationException("cancelled before start")
            updateItem(itemId) { it.copy(status = CompressStatus.PROBING) }
            val preview = withContext(Dispatchers.IO) { previewOne(request) }
            updateItem(itemId) {
                it.copy(originalBytes = preview.originalBytes, estimatedBytes = preview.estimatedBytes)
            }
            if (preview.hasBlockingWarning) {
                updateItem(itemId) {
                    it.copy(
                        status = CompressStatus.SKIPPED,
                        errorMessage = preview.warnings.first { w -> w.blocking }.name
                    )
                }
                return
            }
            if (CompressWarning.NO_GAIN_EXPECTED in preview.warnings) {
                updateItem(itemId) {
                    it.copy(status = CompressStatus.SKIPPED, errorMessage = "no gain expected")
                }
                return
            }

            val sourceFile = File(entity.localPath)
            val sourceSizeBefore = sourceFile.length()
            val sourceModifiedBefore = sourceFile.lastModified()
            val sourceProbe = withContext(Dispatchers.IO) { MediaProbe.probe(sourceFile) }
            val plan = CompressionPlanner.plan(sourceProbe, request.preset, sourceSizeBefore)

            if (isCancelling(itemId)) throw CancellationException("cancelled before export")
            val plannedFinal = uniqueOutputFile()
            val temp = File(
                plannedFinal.absoluteFile.parentFile,
                plannedFinal.nameWithoutExtension + ".part-" + UUID.randomUUID() + ".mp4"
            )
            tempFile = temp

            updateItem(itemId) {
                it.copy(status = CompressStatus.RUNNING, progressPercent = 0)
            }
            TransformerExport.export(
                context = appContext,
                input = sourceFile,
                output = temp,
                spec = TransformerExport.Spec(
                    videoBitrate = if (sourceProbe.hasVideo) plan.videoBitrate else null,
                    audioBitrate = if (sourceProbe.hasAudio && plan.audioBitrate > 0) {
                        plan.audioBitrate
                    } else {
                        null
                    },
                    maxHeight = if (sourceProbe.hasVideo &&
                        request.preset.maxHeight != null &&
                        sourceProbe.height > request.preset.maxHeight
                    ) {
                        request.preset.maxHeight
                    } else {
                        null
                    },
                    preferHevc = true
                ),
                onProgress = { percent ->
                    updateItem(itemId) { state ->
                        if (state.status == CompressStatus.RUNNING) {
                            state.copy(progressPercent = percent)
                        } else {
                            state
                        }
                    }
                }
            )

            // The original must be byte-for-byte the file we started from.
            if (sourceFile.length() != sourceSizeBefore ||
                sourceFile.lastModified() != sourceModifiedBefore
            ) {
                throw IllegalStateException("source changed during compression")
            }

            val outputBytes = temp.length()
            if (!request.keepEvenIfLarger && outputBytes >= sourceSizeBefore) {
                runCatching { temp.delete() }
                tempFile = null
                updateItem(itemId) {
                    it.copy(
                        status = CompressStatus.SKIPPED,
                        progressPercent = 100,
                        outputBytes = outputBytes,
                        errorMessage = "result not smaller than original"
                    )
                }
                return
            }

            val outputProbe = withContext(Dispatchers.IO) { MediaProbe.probe(temp) }
            verifyOutput(sourceProbe, outputProbe)

            withContext(Dispatchers.IO) {
                if (!temp.renameTo(plannedFinal)) {
                    temp.copyTo(plannedFinal, overwrite = false)
                    temp.delete()
                }
            }
            tempFile = null

            val newRow = buildRecord(entity, request.preset, plannedFinal, outputProbe)
            val newId = try {
                insertRecord(newRow)
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    // Copy exists but has no record yet; surface its path.
                    updateItem(itemId) {
                        it.copy(outputBytes = outputBytes, outputPath = plannedFinal.absolutePath)
                    }
                    throw t
                }
                // The encoded copy is good; keep it and report its path instead
                // of deleting user data because the record insert failed.
                updateItem(itemId) {
                    it.copy(
                        status = CompressStatus.FAILED,
                        progressPercent = 100,
                        outputBytes = outputBytes,
                        outputPath = plannedFinal.absolutePath,
                        errorMessage = "record insert failed: ${t.message}"
                    )
                }
                return
            }

            updateItem(itemId) {
                it.copy(
                    status = CompressStatus.SUCCEEDED,
                    progressPercent = 100,
                    outputBytes = outputBytes,
                    outputPath = plannedFinal.absolutePath,
                    newVideoId = newId.takeIf { id -> id > 0 }
                )
            }
        } catch (e: CancellationException) {
            runCatching { tempFile?.delete() }
            updateItem(itemId) {
                it.copy(status = CompressStatus.CANCELLED, errorMessage = "cancelled")
            }
            // Do not rethrow: the worker loop must continue with the next item.
            // (This coroutine is a dedicated child job per item.)
        } catch (t: Throwable) {
            runCatching { tempFile?.delete() }
            updateItem(itemId) {
                it.copy(
                    status = CompressStatus.FAILED,
                    errorMessage = t.message ?: t.javaClass.simpleName
                )
            }
        }
    }

    private fun verifyOutput(source: MediaProbeInfo, output: MediaProbeInfo) {
        if (source.hasVideo && !output.hasVideo) {
            throw IllegalStateException("output has no video track")
        }
        if (source.hasAudio && !output.hasAudio) {
            throw IllegalStateException("output has no audio track")
        }
        if (source.durationMs > 0 && output.durationMs > 0) {
            val tolerance = maxOf(2_000L, source.durationMs * 3 / 100)
            if (abs(output.durationMs - source.durationMs) > tolerance) {
                throw IllegalStateException("output duration differs from source")
            }
        }
    }

    /**
     * The new library row for a compressed copy. Organisation and privacy flags
     * are inherited so a copy of a locked/private clip stays locked/private;
     * playback history, source URL and content hash are reset because this is a
     * different file.
     */
    private fun buildRecord(
        source: VideoEntity,
        preset: CompressionPreset,
        output: File,
        probe: MediaProbeInfo
    ): VideoEntity = VideoEntity(
        title = source.title + " (" + preset.labelAr + ")",
        description = source.description,
        thumbnailPath = source.thumbnailPath,
        localPath = output.absolutePath,
        source = source.source,
        mediaType = source.mediaType,
        sourceUrl = null,
        folderId = source.folderId,
        category = source.category,
        tags = source.tags,
        duration = if (probe.durationMs > 0) probe.durationMs else source.duration,
        fileSize = output.length(),
        quality = qualityLabel(probe.height) ?: source.quality,
        width = probe.width,
        height = probe.height,
        createdDate = System.currentTimeMillis(),
        lastPlayedPosition = 0,
        lastPlayedDate = null,
        isFavorite = false,
        isLocked = source.isLocked,
        isPrivate = source.isPrivate,
        isLinkOnly = false,
        playCount = 0,
        contentHash = null
    )

    private fun qualityLabel(height: Int): String? = when {
        height <= 0 -> null
        height >= 2160 -> "2160p"
        height >= 1440 -> "1440p"
        height >= 1080 -> "1080p"
        height >= 720 -> "720p"
        height >= 480 -> "480p"
        height >= 360 -> "360p"
        else -> "${height}p"
    }

    /** A fresh output file that does not exist yet (never overwrites). */
    private fun uniqueOutputFile(): File {
        val candidate = newOutputFile()
        if (!candidate.exists()) return candidate
        // Some storage helpers reserve the name by creating an empty file;
        // that empty reservation is ours to reclaim. A non-empty file is
        // never overwritten — fall through to a unique sibling name.
        if (candidate.length() == 0L && candidate.delete()) return candidate
        val parent = candidate.absoluteFile.parentFile
        val base = candidate.nameWithoutExtension
        val ext = candidate.extension.ifBlank { "mp4" }
        var attempt = 1
        while (true) {
            val next = File(parent, "$base-${UUID.randomUUID()}.$ext")
            if (!next.exists()) return next
            attempt++
            if (attempt > 10) return next
        }
    }

    private fun isCancelling(itemId: String): Boolean =
        _items.value.firstOrNull { it.itemId == itemId }?.status == CompressStatus.CANCELLING

    private fun updateItem(itemId: String, transform: (CompressItemState) -> CompressItemState) {
        _items.update { list ->
            list.map { if (it.itemId == itemId) transform(it) else it }
        }
    }

    private fun canonical(path: String): String =
        runCatching { File(path).canonicalPath }.getOrDefault(path)

    companion object {
        private const val FREE_SPACE_MARGIN_BYTES = 50L * 1024 * 1024

        @Volatile
        private var sharedInstance: BatchCompressManager? = null

        /**
         * Process-wide manager used by [BatchCompressService]. Configure once
         * (e.g. in Application.onCreate or before first use) with the app's
         * repository/storage; later calls return the existing instance.
         */
        fun configure(
            context: Context,
            insertRecord: suspend (VideoEntity) -> Long,
            newOutputFile: () -> File
        ): BatchCompressManager =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: BatchCompressManager(
                    context.applicationContext, insertRecord, newOutputFile
                ).also { sharedInstance = it }
            }

        fun shared(): BatchCompressManager? = sharedInstance
    }
}
