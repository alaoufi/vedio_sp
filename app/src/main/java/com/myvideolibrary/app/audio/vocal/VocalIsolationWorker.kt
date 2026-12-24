package com.myvideolibrary.app.audio.vocal

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.myvideolibrary.app.R
import com.myvideolibrary.app.data.local.dao.VideoDao
import com.myvideolibrary.app.data.local.entity.VideoEntity
import com.myvideolibrary.app.util.StorageManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.coroutineContext

/**
 * «عزل الصوت»: keeps only the human voice of a clip (music dropped, never saved)
 * and adds it to the library with the clips, titled "<title> — صوت فقط" and
 * tagged «صوت فقط» so its card and file info say so plainly.
 *
 * Runs in the background and RESUMES where it stopped: the decoded audio and
 * every separated chunk are kept on disk, so if Android stops the job (its
 * 10-minute limit, the phone restarting) the next run continues from the last
 * finished chunk instead of starting over.
 */
@HiltWorker
class VocalIsolationWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val videoDao: VideoDao,
    private val settingsRepository: com.myvideolibrary.app.data.repository.SettingsRepository,
    private val storageManager: StorageManager,
    private val okHttpClient: OkHttpClient
) : CoroutineWorker(appContext, params) {

    private val ctx get() = applicationContext
    private val notifications by lazy { ctx.getSystemService(NotificationManager::class.java) }

    override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
        val id = inputData.getLong(KEY_VIDEO_ID, -1)
        val video = videoDao.getById(id) ?: return@withContext Result.failure()
        val title = video.title
        val notifId = (NOTIF_BASE + id % 100_000).toInt()
        val strength = VocalStrength.of(inputData.getString(KEY_STRENGTH))
        val dir = File(ctx.cacheDir, "vocal/$id-${strength.name}").apply { mkdirs() }
        try {
            // The model needs ~1.4 GB while it runs; refuse clearly on a phone that
            // can't give it that, instead of being killed half-way again and again.
            val mem = android.app.ActivityManager.MemoryInfo().also {
                ctx.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it)
            }
            if (mem.totalMem < MIN_TOTAL_RAM) {
                return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_low_memory))
            }
            // 1) The model (downloaded once).
            if (!VocalModelStore.isReady(ctx)) {
                notify(notifId, title, ctx.getString(R.string.vocal_step_model), 0f)
                withContext(Dispatchers.IO) {
                    VocalModelStore.ensure(ctx, okHttpClient) { p -> notify(notifId, title, ctx.getString(R.string.vocal_step_model), p) }
                }
            }
            coroutineContext.ensureActive()

            // The original, as a plain file (clips kept in a chosen folder are content:// URIs).
            val source = localCopy(video.localPath, dir)
                ?: return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_no_audio))

            // 2) The clip's sound as 44.1 kHz stereo (kept for a resume).
            val pcm = File(dir, "input.f32")
            val decodedMark = File(dir, "input.ok")
            if (!decodedMark.exists()) {
                notify(notifId, title, ctx.getString(R.string.vocal_step_read), 0f)
                val ok = withContext(Dispatchers.IO) {
                    PcmTools.decodeToStereo44k(source, pcm) { p ->
                        notify(notifId, title, ctx.getString(R.string.vocal_step_read), p)
                    }
                }
                if (!ok) return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_no_audio))
                decodedMark.createNewFile()
            }
            val input = FloatStereoFile(pcm)
            val frames = input.frames
            if (frames == 0L) return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_no_audio))

            // 3) Separate, chunk by chunk, appending each result (resumable).
            // Stronger settings run the model a second time on its own voice
            // output, then a spectral gate pushes down the music that still
            // bleeds through (pauses, echo tails). Each stage keeps its file,
            // so a stopped job resumes at the stage and chunk it reached.
            val voiceFile = File(dir, "voice.f32")
            val chunkBytes = MdxSeparator.GEN * 8L
            suspend fun separateInto(src: FloatStereoFile, dst: File, from: Float, to: Float) {
                val doneChunks = (dst.length() / chunkBytes).toInt()
                if (dst.length() != doneChunks * chunkBytes) RandomAccessFile(dst, "rw").use { it.setLength(doneChunks * chunkBytes) }
                OnnxSpectrumModel(VocalModelStore.file(ctx)).use { model ->
                    val sep = MdxSeparator(model)
                    val count = sep.chunkCount(frames)
                    FloatStereoWriter(dst, append = true).use { out ->
                        for (k in doneChunks until count) {
                            coroutineContext.ensureActive()
                            notify(notifId, title, ctx.getString(R.string.vocal_step_separate), from + (to - from) * k / count)
                            out.write(sep.separateChunk(src::read, frames, k))
                        }
                    }
                }
            }
            if (strength.secondPass) {
                separateInto(input, voiceFile, 0f, 0.45f)
                val voice2File = File(dir, "voice2.f32")
                separateInto(FloatStereoFile(voiceFile, maxFrames = frames), voice2File, 0.45f, 0.85f)
                val cleanFile = File(dir, "clean.f32")
                if (cleanFile.length() < frames * 8) {
                    RandomAccessFile(cleanFile, "rw").use { it.setLength(0) }
                    FloatStereoWriter(cleanFile).use { out ->
                        VocalCleanup.cleanFiles(FloatStereoFile(voice2File, maxFrames = frames), input, out, frames, strength) { p ->
                            notify(notifId, title, ctx.getString(R.string.vocal_step_cleanup), 0.85f + 0.1f * p)
                        }
                    }
                }
            } else {
                separateInto(input, voiceFile, 0f, 0.85f)
                val cleanFile = File(dir, "clean.f32")
                if (cleanFile.length() < frames * 8) {
                    RandomAccessFile(cleanFile, "rw").use { it.setLength(0) }
                    FloatStereoWriter(cleanFile).use { out ->
                        VocalCleanup.cleanFiles(FloatStereoFile(voiceFile, maxFrames = frames), input, out, frames, strength) { p ->
                            notify(notifId, title, ctx.getString(R.string.vocal_step_cleanup), 0.85f + 0.1f * p)
                        }
                    }
                }
            }

            // 4) Save: level the voice, encode AAC, add it to the library.
            notify(notifId, title, ctx.getString(R.string.vocal_step_save), 1f)
            val voice = FloatStereoFile(File(dir, "clean.f32"), maxFrames = frames)
            val peak = PcmTools.peak(voice)
            if (peak < 1e-4f) return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_no_voice))
            val gain = (0.89f / peak).coerceAtMost(4f) // to -1 dBFS, at most +12 dB
            val voiceM4a = storageManager.newVideoFile("m4a")
            withContext(Dispatchers.IO) { PcmTools.encodeAac(voice, voiceM4a, gain) }
            val boosted = boost(voiceM4a)
            // A video stays a video: same picture, the voice instead of the old sound.
            val isVideo = video.mediaType != com.myvideolibrary.app.data.model.MediaType.AUDIO.id && hasVideoTrack(source)
            val finalFile = if (isVideo) {
                val mp4 = storageManager.newVideoFile("mp4")
                val ok = withContext(Dispatchers.IO) {
                    com.myvideolibrary.app.download.VideoMuxer.mux(source, boosted, mp4)
                }
                if (ok) { boosted.delete(); mp4 } else boosted // e.g. a WebM picture: keep the voice alone
            } else boosted
            val asVideo = finalFile.extension.equals("mp4", true)
            val thumb = video.thumbnailPath?.let { src ->
                runCatching {
                    val t = storageManager.newThumbnailFile()
                    File(src).copyTo(t, overwrite = true); t.absolutePath
                }.getOrNull()
            }
            val durationMs = frames * 1000 / MdxSeparator.SAMPLE_RATE
            val newTitle = uniqueTitle("$title ${ctx.getString(R.string.vocal_title_suffix)}")
            // Marker beside the file until the row is verified in the library:
            // if the process dies between file and row, startup recovery
            // re-adds it as «صوت فقط» instead of leaving an invisible orphan.
            val marker = File(finalFile.absolutePath + MARKER_SUFFIX)
            runCatching { marker.writeText(newTitle) }
            // A hidden/protected category excludes clips from the general
            // library view — the voice copy must appear with the clips.
            val settings = runCatching { settingsRepository.getSettings() }.getOrNull()
            val blocked = if (settings == null) emptySet() else
                com.myvideolibrary.app.util.CategorySecurity.parseHidden(settings.hiddenCategories) +
                com.myvideolibrary.app.util.CategorySecurity.protectedNames(settings.categoryPasswords)
            val surfaceCategory =
                com.myvideolibrary.app.util.VoiceOnlyMarker.surfaceCategory(video.category, blocked)
            val now = System.currentTimeMillis()
            val newId = videoDao.insert(
                VideoEntity(
                    title = newTitle,
                    description = video.description,
                    thumbnailPath = thumb,
                    localPath = finalFile.absolutePath,
                    source = video.source,
                    mediaType = if (asVideo) com.myvideolibrary.app.data.model.MediaType.VIDEO.id
                        else com.myvideolibrary.app.data.model.MediaType.AUDIO.id,
                    width = if (asVideo) video.width else 0,
                    height = if (asVideo) video.height else 0,
                    quality = if (asVideo) video.quality else null,
                    sourceUrl = video.sourceUrl,
                    duration = durationMs,
                    fileSize = finalFile.length(),
                    category = surfaceCategory,
                    folderId = if (surfaceCategory == null && video.category != null) null else video.folderId,
                    tags = com.myvideolibrary.app.util.VoiceOnlyMarker.withTag(video.tags),
                    createdDate = now,
                    // Surface at the top of the library immediately, whatever
                    // the current sort (last-played / custom / date-added).
                    lastPlayedDate = now,
                    isLocked = false,
                    isPrivate = false,
                    sortIndex = now,
                    contentHash = "${finalFile.length()}_$durationMs"
                )
            )
            // Never report success for a clip that is not actually in the library.
            if (videoDao.getById(newId) == null) {
                return@withContext fail(notifId, title, dir, ctx.getString(R.string.vocal_not_in_library))
            }
            marker.delete()
            dir.deleteRecursively()
            done(notifId, title, ctx.getString(R.string.vocal_done))
            com.myvideolibrary.app.data.backup.AutoBackupManager.scheduleSoon(ctx)
            Result.success(workDataOf(KEY_NEW_ID to newId, KEY_NEW_TITLE to newTitle))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // stopped by Android: the next run resumes from the saved chunks
        } catch (e: Exception) {
            android.util.Log.e(TAG, "voice isolation failed", e)
            if (runAttemptCount < 2 && e is java.io.IOException) Result.retry()
            else fail(notifId, title, dir, e.message ?: e.javaClass.simpleName)
        }
    }

    /** Same "louder, still clean" treatment as downloads, per the user's setting. */
    private suspend fun boost(file: File): File {
        val level = com.myvideolibrary.app.audio.AudioBoostSettings.level(ctx)
        if (level == com.myvideolibrary.app.audio.BoostLevel.OFF) return file
        val tmp = File(file.parentFile, file.nameWithoutExtension + ".boost.m4a")
        val r = runCatching { com.myvideolibrary.app.audio.AudioBooster.boost(ctx, file, tmp, level) }.getOrNull()
        return if (r is com.myvideolibrary.app.audio.AudioBooster.Result.Boosted && tmp.length() > 0) {
            file.delete()
            if (tmp.renameTo(file)) file else tmp
        } else { tmp.delete(); file }
    }

    private fun fail(notifId: Int, title: String, dir: File, why: String): Result {
        dir.deleteRecursively()
        done(notifId, title, ctx.getString(R.string.vocal_failed, why))
        return Result.failure(workDataOf(KEY_ERROR to why))
    }

    /** "<title> — صوت فقط", or "… صوت فقط 2", "… 3" when that name is taken. */
    private suspend fun uniqueTitle(base: String): String {
        val taken = videoDao.getAllOnce().map { it.title.trim() }.toHashSet()
        if (base !in taken) return base
        var n = 2
        while ("$base $n" in taken) n++
        return "$base $n"
    }

    private fun hasVideoTrack(f: File): Boolean = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(f.absolutePath)
            (0 until ex.trackCount).any {
                ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } finally { ex.release() }
    }.getOrDefault(false)

    /** A readable file for the clip; content:// clips are copied once into the job folder. */
    private fun localCopy(path: String, dir: File): File? {
        if (!path.startsWith("content://")) return File(path).takeIf { it.isFile }
        val copy = File(dir, "source")
        if (copy.isFile && copy.length() > 0) return copy
        return runCatching {
            ctx.contentResolver.openInputStream(android.net.Uri.parse(path))?.use { i ->
                copy.outputStream().use { i.copyTo(it) }
            }
            copy.takeIf { it.length() > 0 }
        }.getOrNull()
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT >= 26 && notifications.getNotificationChannel(CHANNEL) == null) {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.vocal_isolate), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private var lastNotify = 0L
    private fun notify(id: Int, title: String, step: String, p: Float) {
        val now = System.currentTimeMillis()
        if (now - lastNotify < 700 && p in 0.001f..0.999f) return
        lastNotify = now
        // For the progress shown on the player screen.
        runCatching { setProgressAsync(workDataOf(KEY_STEP to step, KEY_PROGRESS to (p * 100).toInt())) }
        runCatching {
            channel()
            notifications.notify(id, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(ctx.getString(R.string.vocal_isolate) + " · " + title)
                .setContentText(step)
                .setProgress(100, (p * 100).toInt(), false)
                .setOngoing(true).setOnlyAlertOnce(true).build())
        }
    }

    private fun done(id: Int, title: String, text: String) {
        runCatching {
            channel()
            notifications.notify(id, NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(ctx.getString(R.string.vocal_isolate) + " · " + title)
                .setContentText(text)
                .setAutoCancel(true).build())
        }
    }

    companion object {
        private const val TAG = "VocalIsolation"
        const val KEY_VIDEO_ID = "video_id"
        const val KEY_PROGRESS = "progress"
        const val KEY_STEP = "step"
        const val KEY_NEW_ID = "new_id"
        const val KEY_NEW_TITLE = "new_title"
        const val KEY_ERROR = "error"
        const val KEY_STRENGTH = "strength"
        const val MARKER_SUFFIX = ".voiceonly"
        private const val CHANNEL = "voice_isolation"
        private const val NOTIF_BASE = 700_000
        private const val MIN_TOTAL_RAM = 3L * 1024 * 1024 * 1024

        fun workName(videoId: Long) = "vocal_$videoId"

        fun start(context: Context, videoId: Long, strength: VocalStrength = VocalStrength.STRONG) {
            val req = OneTimeWorkRequestBuilder<VocalIsolationWorker>()
                .setInputData(workDataOf(KEY_VIDEO_ID to videoId, KEY_STRENGTH to strength.name))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(workName(videoId), ExistingWorkPolicy.KEEP, req)
        }
    }
}

/** ONNX Runtime session for the MDX-Net model. */
class OnnxSpectrumModel(modelFile: File) : SpectrumModel, AutoCloseable {
    private val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
    private val session = env.createSession(
        modelFile.absolutePath,
        ai.onnxruntime.OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 4))
            setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // Without these ONNX Runtime keeps ~2.5 GB of buffers for this model;
            // with them it peaks at ~1.35 GB at the same speed (measured).
            setCPUArenaAllocator(false)
            setMemoryPatternOptimization(false)
        }
    )
    private val name = session.inputNames.first()
    private val shape = longArrayOf(1, 4, MdxSeparator.DIM_F.toLong(), MdxSeparator.DIM_T.toLong())

    override fun run(input: FloatArray): FloatArray =
        ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(input), shape).use { t ->
            session.run(mapOf(name to t)).use { r ->
                val fb = (r[0] as ai.onnxruntime.OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }

    override fun close() = session.close()
}
