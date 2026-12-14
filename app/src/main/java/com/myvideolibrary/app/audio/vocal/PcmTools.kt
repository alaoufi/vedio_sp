package com.myvideolibrary.app.audio.vocal

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Raw audio files used while isolating a voice: interleaved stereo float32,
 * little-endian, 44.1 kHz. Random access by frame so the separator can read
 * any window and the job can resume.
 */
class FloatStereoFile(val file: File, private val maxFrames: Long = Long.MAX_VALUE) {
    val frames: Long get() = minOf(file.length() / 8, maxFrames)

    /** Reads frames [start, start+n) into [out]; zeros outside the file. */
    fun read(start: Long, n: Int, out: FloatArray) {
        java.util.Arrays.fill(out, 0, n * 2, 0f)
        val total = frames
        val from = maxOf(0L, start)
        val to = minOf(total, start + n)
        if (to <= from) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(from * 8)
            val bytes = ByteArray(((to - from) * 8).toInt())
            raf.readFully(bytes)
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            fb.get(out, ((from - start) * 2).toInt(), ((to - from) * 2).toInt())
        }
    }
}

/** Appends interleaved stereo floats to a file (little-endian). */
class FloatStereoWriter(file: File, append: Boolean = false) : AutoCloseable {
    private val out = BufferedOutputStream(FileOutputStream(file, append), 1 shl 16)
    private var buf = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
    fun write(samples: FloatArray, count: Int = samples.size) {
        if (buf.capacity() < count * 4) buf = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.clear()
        for (i in 0 until count) buf.putFloat(samples[i])
        out.write(buf.array(), 0, count * 4)
    }
    override fun close() = out.close()
}

/**
 * Streaming windowed-sinc resampler (Kaiser-like window, 32 zero crossings each
 * side) for stereo; transparent for speech and music. Low-passes when going down.
 */
class StereoResampler(private val inRate: Int, private val outRate: Int, private val sink: (FloatArray, Int) -> Unit) {
    private val ratio = inRate.toDouble() / outRate
    private val cutoff = min(1.0, 1.0 / ratio) * 0.97
    private val half = 32
    private val span = (half / cutoff).toInt() + 1
    private var buf = FloatArray(1 shl 16)
    private var bufFrames = 0
    private var bufStart = 0L          // input frame index of buf[0]
    private var outIndex = 0L
    private val outBuf = FloatArray(4096 * 2)
    private var outCount = 0
    private var limit = Long.MAX_VALUE

    fun push(samples: FloatArray, frames: Int) {
        if ((bufFrames + frames) * 2 > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, (bufFrames + frames) * 2))
        System.arraycopy(samples, 0, buf, bufFrames * 2, frames * 2)
        bufFrames += frames
        produce(flushing = false)
    }

    fun finish() {
        // Pad with silence so the tail is produced, then emit exactly the expected length.
        limit = ((bufStart + bufFrames) / ratio).toLong()
        val pad = FloatArray((span + 2) * 2)
        push(pad, span + 2)
        produce(flushing = true)
    }

    private fun produce(flushing: Boolean) {
        while (outIndex < limit) {
            val x = outIndex * ratio
            val center = floor(x).toLong()
            if (center + span >= bufStart + bufFrames) break
            var l = 0.0; var r = 0.0
            for (k in center - span + 1..center + span) {
                val d = x - k
                val w = kernel(d)
                if (w == 0.0) continue
                val idx = k - bufStart
                if (idx < 0) continue
                l += buf[(idx * 2).toInt()] * w
                r += buf[(idx * 2 + 1).toInt()] * w
            }
            outBuf[outCount * 2] = l.toFloat(); outBuf[outCount * 2 + 1] = r.toFloat()
            if (++outCount * 2 == outBuf.size) flushOut()
            outIndex++
        }
        // Drop input no longer needed.
        val keepFrom = floor(outIndex * ratio).toLong() - span - 1
        val drop = (keepFrom - bufStart).coerceIn(0L, bufFrames.toLong()).toInt()
        if (drop > 0) {
            System.arraycopy(buf, drop * 2, buf, 0, (bufFrames - drop) * 2)
            bufFrames -= drop
            bufStart += drop
        }
        if (flushing) flushOut()
    }

    private fun kernel(d: Double): Double {
        val a = abs(d) * cutoff
        if (a >= half) return 0.0
        val sinc = if (a < 1e-9) 1.0 else sin(PI * a) / (PI * a)
        val t = a / half
        val win = 0.5 + 0.5 * kotlin.math.cos(PI * t) // Hann taper
        return sinc * win * cutoff
    }

    private fun flushOut() {
        if (outCount > 0) sink(outBuf, outCount * 2)
        outCount = 0
    }
}

object PcmTools {

    /**
     * Decodes the first audio track of [input] to [out] as 44.1 kHz stereo float.
     * Mono is duplicated; more than two channels are folded to stereo.
     * [progress] gets 0..1. Returns false when the file has no audio track.
     */
    fun decodeToStereo44k(input: File, out: File, progress: (Float) -> Unit = {}): Boolean {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(input.absolutePath)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return false
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).apply {
                configure(fmt, null, null, 0); start()
            }
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            FloatStereoWriter(out).use { writer ->
                var resampler: StereoResampler? = null
                fun sinkFor(r: Int): (FloatArray, Int) -> Unit =
                    if (r == MdxSeparator.SAMPLE_RATE) { a, n -> writer.write(a, n) }
                    else { a, n -> resampler!!.push(a, n / 2) }
                var target: (FloatArray, Int) -> Unit = sinkFor(rate)
                if (rate != MdxSeparator.SAMPLE_RATE) resampler = StereoResampler(rate, MdxSeparator.SAMPLE_RATE) { a, n -> writer.write(a, n) }
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var stereo = FloatArray(0)
                var idle = 0
                while (true) {
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) {
                                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                if (durationUs > 0) progress((ex.sampleTime.toFloat() / durationUs).coerceIn(0f, 1f))
                                codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance()
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone && ++idle > 500) break
                    when {
                        o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                            if (newRate != rate) {
                                rate = newRate
                                resampler = if (rate != MdxSeparator.SAMPLE_RATE)
                                    StereoResampler(rate, MdxSeparator.SAMPLE_RATE) { a, n -> writer.write(a, n) } else null
                                target = sinkFor(rate)
                            }
                        }
                        o >= 0 -> {
                            if (info.size > 0) {
                                val b = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                                b.position(info.offset); b.limit(info.offset + info.size)
                                val samples = if (isFloat) info.size / 4 else info.size / 2
                                val frames = samples / channels
                                if (stereo.size < frames * 2) stereo = FloatArray(frames * 2)
                                val fb = if (isFloat) b.asFloatBuffer() else null
                                val sb = if (!isFloat) b.asShortBuffer() else null
                                for (fr in 0 until frames) {
                                    var l = 0f; var r = 0f
                                    for (c in 0 until channels) {
                                        val v = fb?.get() ?: (sb!!.get() / 32768f)
                                        when {
                                            channels == 1 -> { l = v; r = v }
                                            c == 0 -> l += v
                                            c == 1 -> r += v
                                            else -> { l += v * 0.5f; r += v * 0.5f }
                                        }
                                    }
                                    stereo[fr * 2] = l; stereo[fr * 2 + 1] = r
                                }
                                target(stereo, frames * 2)
                            }
                            codec.releaseOutputBuffer(o, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        }
                    }
                }
                resampler?.finish()
            }
            progress(1f)
            return true
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { ex.release() }
        }
    }

    /** Highest absolute sample value in the file. */
    fun peak(file: FloatStereoFile): Float {
        var p = 0f
        val block = 1 shl 16
        val buf = FloatArray(block * 2)
        var s = 0L
        while (s < file.frames) {
            val n = minOf(block.toLong(), file.frames - s).toInt()
            file.read(s, n, buf)
            for (i in 0 until n * 2) p = maxOf(p, abs(buf[i]))
            s += n
        }
        return p
    }

    /** Encodes a float stereo 44.1 kHz file to AAC-LC in an .m4a, scaling by [gain]. */
    fun encodeAac(input: FloatStereoFile, out: File, gain: Float = 1f, bitrate: Int = 192_000) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, MdxSeparator.SAMPLE_RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxing = false
        try {
            val total = input.frames
            var pos = 0L
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            val tmp = FloatArray(4096 * 2)
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val ib = codec.getInputBuffer(i)!!.order(ByteOrder.nativeOrder())
                        ib.clear()
                        val n = minOf((ib.capacity() / 4).toLong(), 4096L, total - pos).toInt()
                        if (n <= 0) {
                            codec.queueInputBuffer(i, 0, 0, pos * 1_000_000L / MdxSeparator.SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            input.read(pos, n, tmp)
                            for (k in 0 until n * 2) {
                                val v = (tmp[k] * gain * 32767f).toInt().coerceIn(-32768, 32767)
                                ib.putShort(v.toShort())
                            }
                            codec.queueInputBuffer(i, 0, n * 4, pos * 1_000_000L / MdxSeparator.SAMPLE_RATE, 0)
                            pos += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat); muxer.start(); muxing = true
                    }
                    o >= 0 -> {
                        val ob = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxing) {
                            ob.position(info.offset); ob.limit(info.offset + info.size)
                            muxer.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }; runCatching { codec.release() }
            runCatching { if (muxing) muxer.stop() }; runCatching { muxer.release() }
        }
    }
}
