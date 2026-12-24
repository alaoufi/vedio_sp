package com.myvideolibrary.app.compress

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File

/**
 * Read-only inspection of a media file for compression previews and for
 * verifying an export. Never modifies the file. Blocking — call on IO.
 */
object MediaProbe {

    fun probe(file: File): MediaProbeInfo {
        if (!file.isFile) return MediaProbeInfo()
        var durationMs = 0L
        var width = 0
        var height = 0
        var rotation = 0
        var totalBitrate = 0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            totalBitrate = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_BITRATE
            )?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            // Fall through to the extractor; partial info is still useful.
        } finally {
            runCatching { retriever.release() }
        }

        var hasVideo = false
        var hasAudio = false
        var audioBitrate = 0
        var frameRate = 0f
        var videoMime: String? = null

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && !hasVideo -> {
                        hasVideo = true
                        videoMime = mime
                        if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                            width = format.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                            height = format.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            frameRate = runCatching {
                                format.getFloat(MediaFormat.KEY_FRAME_RATE)
                            }.getOrElse {
                                format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                            }
                        }
                        if (durationMs <= 0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                            durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        }
                    }
                    mime.startsWith("audio/") && !hasAudio -> {
                        hasAudio = true
                        if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            audioBitrate = format.getInteger(MediaFormat.KEY_BIT_RATE)
                        }
                        if (durationMs <= 0 && format.containsKey(MediaFormat.KEY_DURATION)) {
                            durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Keep whatever the retriever gave us.
        } finally {
            runCatching { extractor.release() }
        }

        // Display dimensions: a 90/270-degree rotation swaps width and height.
        val swapped = rotation == 90 || rotation == 270
        return MediaProbeInfo(
            durationMs = durationMs,
            width = if (swapped) height else width,
            height = if (swapped) width else height,
            rotationDegrees = rotation,
            frameRate = frameRate,
            hasVideo = hasVideo,
            hasAudio = hasAudio,
            totalBitrate = totalBitrate,
            audioBitrate = audioBitrate,
            videoMime = videoMime
        )
    }
}
