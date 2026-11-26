package com.myvideolibrary.app.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Media3 audio processor that runs decoded PCM through [GainLimiter] (gain +
 * look-ahead peak limiter) inside a Transformer export. Accepts 16-bit and
 * float PCM and outputs the same encoding, channel count and sample rate.
 */
@OptIn(UnstableApi::class)
class GainLimiterAudioProcessor(private val gainDb: Double) : BaseAudioProcessor() {

    private var limiter: GainLimiter? = null
    private var floatIn = FloatArray(0)
    private var floatOut = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    private fun limiter(): GainLimiter = limiter ?: GainLimiter(
        sampleRate = inputAudioFormat.sampleRate,
        channels = inputAudioFormat.channelCount,
        gainDb = gainDb
    ).also { limiter = it }

    private val isFloat get() = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    private val bytesPerSample get() = if (isFloat) 4 else 2

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val samples = bytes / bytesPerSample
        if (floatIn.size < samples) { floatIn = FloatArray(samples); floatOut = FloatArray(samples) }
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        if (isFloat) {
            for (i in 0 until samples) floatIn[i] = src.getFloat()
        } else {
            for (i in 0 until samples) floatIn[i] = src.getShort() / 32768f
        }
        // Drop any trailing partial sample so the position always advances fully.
        inputBuffer.position(inputBuffer.limit())
        val written = limiter().process(floatIn, samples, floatOut)
        writeOut(floatOut, written, prefix = null)
    }

    override fun onQueueEndOfStream() {
        val lim = limiter ?: return
        val tail = FloatArray(lim.latencyFrames * inputAudioFormat.channelCount)
        val n = lim.flush(tail)
        // Keep any not-yet-consumed output in front of the tail.
        val pending = getOutput().let { b ->
            ByteArray(b.remaining()).also { b.get(it) }
        }
        writeOut(tail, n, prefix = pending)
    }

    private fun writeOut(samples: FloatArray, count: Int, prefix: ByteArray?) {
        val pre = prefix?.size ?: 0
        if (count == 0 && pre == 0) return
        val out = replaceOutputBuffer(pre + count * bytesPerSample).order(ByteOrder.nativeOrder())
        if (prefix != null) out.put(prefix)
        if (isFloat) {
            for (i in 0 until count) out.putFloat(samples[i].coerceIn(-1f, 1f))
        } else {
            for (i in 0 until count) {
                val v = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                out.putShort(v.toShort())
            }
        }
        out.flip()
    }

    override fun onFlush() { limiter = null }

    override fun onReset() {
        limiter = null
        floatIn = FloatArray(0)
        floatOut = FloatArray(0)
    }
}
