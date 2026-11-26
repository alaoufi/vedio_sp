package com.myvideolibrary.app.download

import java.io.File

/**
 * Identifies a downloaded file from its first bytes (magic numbers), so it is
 * saved with the right extension and media type no matter what the URL or the
 * server's Content-Type claimed. Pure JVM — unit-tested.
 */
object MediaSniffer {

    enum class Category { IMAGE, AUDIO, VIDEO, UNKNOWN }

    data class Detected(val category: Category, val extension: String, val mime: String)

    private val UNKNOWN = Detected(Category.UNKNOWN, "", "application/octet-stream")

    fun sniff(file: File): Detected {
        if (!file.exists() || file.length() == 0L) return UNKNOWN
        val head = ByteArray(64)
        val n = file.inputStream().use { it.read(head) }
        if (n <= 0) return UNKNOWN
        // MP4/ISO-BMFF: tell audio-only (m4a) from video by its track handlers.
        if (isIsoBmff(head, n)) {
            val brand = String(head, 8, 4, Charsets.US_ASCII)
            if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("mif1") ||
                brand.startsWith("avif")
            ) {
                return if (brand.startsWith("avif")) Detected(Category.IMAGE, "avif", "image/avif")
                else Detected(Category.IMAGE, "heic", "image/heic")
            }
            return if (hasVideoHandler(file)) Detected(Category.VIDEO, "mp4", "video/mp4")
            else Detected(Category.AUDIO, "m4a", "audio/mp4")
        }
        return sniff(head.copyOf(n)).takeIf { it.category != Category.UNKNOWN } ?: UNKNOWN
    }

    /** Header-only detection (MP4 is reported as VIDEO; use [sniff] on a file to split m4a). */
    fun sniff(head: ByteArray): Detected {
        val n = head.size
        fun b(i: Int) = if (i < n) head[i].toInt() and 0xFF else -1
        fun ascii(off: Int, s: String) =
            off + s.length <= n && s.indices.all { head[off + it].toInt().toChar() == s[it] }

        return when {
            b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> Detected(Category.IMAGE, "jpg", "image/jpeg")
            b(0) == 0x89 && ascii(1, "PNG") -> Detected(Category.IMAGE, "png", "image/png")
            ascii(0, "GIF8") -> Detected(Category.IMAGE, "gif", "image/gif")
            ascii(0, "RIFF") && ascii(8, "WEBP") -> Detected(Category.IMAGE, "webp", "image/webp")
            ascii(0, "RIFF") && ascii(8, "WAVE") -> Detected(Category.AUDIO, "wav", "audio/wav")
            ascii(0, "ID3") -> Detected(Category.AUDIO, "mp3", "audio/mpeg")
            ascii(0, "OggS") -> Detected(Category.AUDIO, "ogg", "audio/ogg")
            ascii(0, "fLaC") -> Detected(Category.AUDIO, "flac", "audio/flac")
            // ADTS AAC: 0xFFF sync + layer 00.
            b(0) == 0xFF && (b(1) and 0xF6) == 0xF0 -> Detected(Category.AUDIO, "aac", "audio/aac")
            // MPEG audio frame sync (MP3 without an ID3 tag).
            b(0) == 0xFF && (b(1) and 0xE0) == 0xE0 -> Detected(Category.AUDIO, "mp3", "audio/mpeg")
            b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3 ->
                Detected(Category.VIDEO, "webm", "video/webm")
            isIsoBmff(head, n) -> Detected(Category.VIDEO, "mp4", "video/mp4")
            else -> UNKNOWN
        }
    }

    private fun isIsoBmff(head: ByteArray, n: Int): Boolean =
        n >= 12 && head[4].toInt().toChar() == 'f' && head[5].toInt().toChar() == 't' &&
            head[6].toInt().toChar() == 'y' && head[7].toInt().toChar() == 'p'

    /**
     * Walks the top-level MP4 boxes to the `moov` box and checks its track
     * handlers (`hdlr` … `vide`). Only the metadata is read, never the media data,
     * so random bytes inside `mdat` can't be mistaken for a video track.
     */
    private fun hasVideoHandler(file: File): Boolean = runCatching {
        java.io.RandomAccessFile(file, "r").use { raf ->
            var pos = 0L
            val len = raf.length()
            while (pos + 8 <= len) {
                raf.seek(pos)
                var size = raf.readInt().toLong() and 0xFFFFFFFFL
                val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
                var header = 8L
                if (size == 1L) { size = raf.readLong(); header = 16 }
                if (size == 0L) size = len - pos
                if (size < header) return false
                if (type == "moov") {
                    val bodyLen = minOf(size - header, MAX_MOOV_BYTES).toInt()
                    val body = ByteArray(bodyLen).also { raf.readFully(it) }
                    var i = indexOf(body, HDLR, 0)
                    while (i >= 0) {
                        val h = i + 4 + 8
                        if (h + 4 <= body.size &&
                            String(body, h, 4, Charsets.US_ASCII) == "vide"
                        ) return true
                        i = indexOf(body, HDLR, i + 4)
                    }
                    return false
                }
                pos += size
            }
            false
        }
    }.getOrDefault(false)

    private val HDLR = "hdlr".toByteArray(Charsets.US_ASCII)
    private const val MAX_MOOV_BYTES = 16L * 1024 * 1024

    private fun indexOf(data: ByteArray, pat: ByteArray, from: Int = 0): Int {
        outer@ for (i in from..data.size - pat.size) {
            for (j in pat.indices) if (data[i + j] != pat[j]) continue@outer
            return i
        }
        return -1
    }
}
