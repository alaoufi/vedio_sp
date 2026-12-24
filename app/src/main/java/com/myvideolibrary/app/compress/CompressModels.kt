package com.myvideolibrary.app.compress

import com.myvideolibrary.app.data.local.entity.VideoEntity
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Ready-made compression qualities. Every preset re-encodes to HEVC (with
 * encoder fallback) into a **new** file; the original is never modified,
 * replaced or deleted by this feature.
 *
 * @param maxHeight display-height cap; null keeps the source resolution.
 * @param bitsPerPixel target video bits per pixel per frame at the source
 *   frame rate — the main quality/size lever.
 * @param audioBitrate AAC target in bits/sec (capped at the source audio
 *   bitrate when that is known and lower, so audio never inflates).
 * @param maxSourceRatio the target video bitrate never exceeds this fraction
 *   of the source video bitrate when the latter is known.
 */
enum class CompressionPreset(
    val id: String,
    val labelAr: String,
    val maxHeight: Int?,
    val bitsPerPixel: Double,
    val audioBitrate: Int,
    val maxSourceRatio: Double
) {
    /** خفيفة — smallest file, capped at 480p. */
    LIGHT("light", "خفيفة", maxHeight = 480, bitsPerPixel = 0.050, audioBitrate = 96_000, maxSourceRatio = 0.55),

    /** متوازنة — good quality at up to 720p. */
    BALANCED("balanced", "متوازنة", maxHeight = 720, bitsPerPixel = 0.075, audioBitrate = 128_000, maxSourceRatio = 0.75),

    /** أصلية — same resolution, HEVC re-encode only. */
    ORIGINAL("original", "أصلية", maxHeight = null, bitsPerPixel = 0.095, audioBitrate = 160_000, maxSourceRatio = 0.85);

    companion object {
        fun fromId(id: String?): CompressionPreset =
            entries.firstOrNull { it.id == id } ?: BALANCED
    }
}

/** What the probe could read from a source file. Zero/null = unknown. */
data class MediaProbeInfo(
    val durationMs: Long = 0,
    /** Display dimensions (rotation already applied). */
    val width: Int = 0,
    val height: Int = 0,
    val rotationDegrees: Int = 0,
    val frameRate: Float = 0f,
    val hasVideo: Boolean = false,
    val hasAudio: Boolean = false,
    /** Whole-file bitrate in bits/sec when known. */
    val totalBitrate: Int = 0,
    val audioBitrate: Int = 0,
    val videoMime: String? = null
) {
    val isPortrait: Boolean get() = height > width
}

/** One file queued for compression. [source] is the existing library row. */
data class CompressRequest(
    val source: VideoEntity,
    val preset: CompressionPreset,
    /** Keep the copy even if it ends up no smaller than the original. */
    val keepEvenIfLarger: Boolean = false
)

/**
 * Pre-flight estimate shown to the user before anything runs. The estimate is
 * derived from the exact target bitrates the export will request, so it is
 * normally within ~10-15% of the real output.
 */
data class CompressPreview(
    val videoId: Long,
    val title: String,
    val preset: CompressionPreset,
    val originalBytes: Long,
    /** Null when duration is unknown and no honest estimate is possible. */
    val estimatedBytes: Long?,
    val targetWidth: Int,
    val targetHeight: Int,
    val targetVideoBitrate: Int,
    val targetAudioBitrate: Int,
    val warnings: List<CompressWarning>
) {
    /** Expected saving in percent (negative = expected to grow), or null. */
    val estimatedSavingPercent: Int?
        get() {
            val estimated = estimatedBytes ?: return null
            if (originalBytes <= 0) return null
            return ((originalBytes - estimated) * 100 / originalBytes).toInt()
        }

    val hasBlockingWarning: Boolean get() = warnings.any { it.blocking }
}

enum class CompressWarning(val blocking: Boolean) {
    SOURCE_MISSING(blocking = true),
    NOT_A_LOCAL_FILE(blocking = true),
    NO_VIDEO_OR_AUDIO(blocking = true),
    LOW_FREE_SPACE(blocking = true),
    /** Estimate says the copy will not be smaller; it will be skipped. */
    NO_GAIN_EXPECTED(blocking = false),
    DURATION_UNKNOWN(blocking = false)
}

enum class CompressStatus {
    QUEUED, PROBING, RUNNING, CANCELLING,
    SUCCEEDED, FAILED, CANCELLED, SKIPPED
}

/** Live per-file state of a batch. Emitted through a StateFlow by the manager. */
data class CompressItemState(
    /** Unique per enqueue (a video may be compressed again later). */
    val itemId: String,
    val batchId: String,
    val videoId: Long,
    val title: String,
    val preset: CompressionPreset,
    val status: CompressStatus = CompressStatus.QUEUED,
    /** 0..100 for this file. */
    val progressPercent: Int = 0,
    val originalBytes: Long = 0,
    val estimatedBytes: Long? = null,
    val outputBytes: Long? = null,
    /** Path of the new copy once it exists (also kept if record insert fails). */
    val outputPath: String? = null,
    /** Row id of the new library record, once inserted. */
    val newVideoId: Long? = null,
    val errorMessage: String? = null
) {
    val isTerminal: Boolean
        get() = status == CompressStatus.SUCCEEDED || status == CompressStatus.FAILED ||
            status == CompressStatus.CANCELLED || status == CompressStatus.SKIPPED
}

/**
 * Pure bitrate/size maths for the presets — deterministic and unit-testable.
 * The same numbers drive both the preview and the actual export.
 */
object CompressionPlanner {

    data class Plan(
        val targetWidth: Int,
        val targetHeight: Int,
        val videoBitrate: Int,
        val audioBitrate: Int,
        val estimatedBytes: Long?
    )

    fun plan(probe: MediaProbeInfo, preset: CompressionPreset, originalBytes: Long): Plan {
        val (targetWidth, targetHeight) = targetSize(probe, preset)
        val audioBitrate = when {
            !probe.hasAudio -> 0
            probe.audioBitrate > 0 -> min(preset.audioBitrate, probe.audioBitrate)
            else -> preset.audioBitrate
        }
        val videoBitrate = if (!probe.hasVideo) 0 else {
            val fps = if (probe.frameRate > 0f) probe.frameRate.coerceIn(12f, 60f) else 30f
            val pixels = max(1, targetWidth) * max(1, targetHeight)
            var target = (pixels * fps * preset.bitsPerPixel).toInt()
            val sourceVideoBitrate = sourceVideoBitrate(probe, originalBytes)
            if (sourceVideoBitrate > 0) {
                target = min(target, (sourceVideoBitrate * preset.maxSourceRatio).toInt())
            }
            target.coerceAtLeast(MIN_VIDEO_BITRATE)
        }
        val estimated = if (probe.durationMs > 0) {
            val bits = (videoBitrate.toLong() + audioBitrate) * probe.durationMs / 1000L
            (bits / 8.0 * CONTAINER_OVERHEAD).roundToLong().coerceAtLeast(1)
        } else {
            null
        }
        return Plan(targetWidth, targetHeight, videoBitrate, audioBitrate, estimated)
    }

    /** Display size after the preset cap; never upscales, dimensions stay even. */
    fun targetSize(probe: MediaProbeInfo, preset: CompressionPreset): Pair<Int, Int> {
        if (probe.width <= 0 || probe.height <= 0) return 0 to 0
        val cap = preset.maxHeight
        if (cap == null || probe.height <= cap) {
            return even(probe.width) to even(probe.height)
        }
        val scale = cap.toDouble() / probe.height
        return even((probe.width * scale).toInt()) to even(cap)
    }

    private fun sourceVideoBitrate(probe: MediaProbeInfo, originalBytes: Long): Int {
        val total = when {
            probe.totalBitrate > 0 -> probe.totalBitrate
            probe.durationMs > 0 && originalBytes > 0 ->
                (originalBytes * 8 * 1000 / probe.durationMs).toInt()
            else -> 0
        }
        if (total <= 0) return 0
        return max(0, total - probe.audioBitrate)
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value + 1

    private const val MIN_VIDEO_BITRATE = 120_000
    private const val CONTAINER_OVERHEAD = 1.03
}
