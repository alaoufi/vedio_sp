package com.myvideolibrary.app.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * Playback volume processor for ExoPlayer's audio sink: dynamic gain
 * (−12 dB … +24 dB, i.e. roughly 25% … 1600%) followed by the existing
 * look-ahead peak limiter ([GainLimiter], ceiling −0.3 dBFS), so boosting a
 * quiet clip never clips or crackles.
 *
 * Unlike the fixed-gain [GainLimiterAudioProcessor] used for exports, the gain
 * here can change mid-playback: [setGainDb] is thread-safe and the applied
 * gain glides to the new value over ~30 ms, so slider drags and applying a
 * saved per-clip level are click-free. One instance lives for the player's
 * lifetime; load the clip's saved level into it before/at playback start via
 * [ClipAudioController].
 *
 * At exactly 0 dB the limiter only touches peaks above −0.3 dBFS.
 */
@OptIn(UnstableApi::class)
class PlaybackGainAudioProcessor(initialGainDb: Double = 0.0) : BaseAudioProcessor() {

    @Volatile
    private var targetGainDb: Double =
        initialGainDb.coerceIn(ClipVolumeStore.MIN_GAIN_DB, ClipVolumeStore.MAX_GAIN_DB)

    @Volatile
    private var targetLinear: Double = GainLimiter.dbToLinear(targetGainDb)

    /** Smoothed gain actually being applied; only touched on the audio thread. */
    private var currentLinear: Double = targetLinear

    private var limiter: GainLimiter? = null
    private var floatIn = FloatArray(0)
    private var floatOut = FloatArray(0)

    val gainDb: Double get() = targetGainDb
    val gainPercent: Int get() = ClipVolumeStore.dbToPercent(targetGainDb)

    /** Sets the playback gain; safe to call from the UI thread at any time. */
    fun setGainDb(db: Double) {
        val clamped = db.coerceIn(ClipVolumeStore.MIN_GAIN_DB, ClipVolumeStore.MAX_GAIN_DB)
        targetGainDb = clamped
        targetLinear = GainLimiter.dbToLinear(clamped)
    }

    /** Percent form for sliders: 100 = normal, 500 ≈ +14 dB, 50 ≈ −6 dB. */
    fun setGainPercent(percent: Int) = setGainDb(ClipVolumeStore.percentToDb(percent))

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
        gainDb = 0.0,
        ceilingDb = CEILING_DB
    ).also { limiter = it }

    private val isFloat get() = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    private val bytesPerSample get() = if (isFloat) 4 else 2

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val channels = inputAudioFormat.channelCount
        val samples = bytes / bytesPerSample
        if (floatIn.size < samples) {
            floatIn = FloatArray(samples)
            floatOut = FloatArray(samples)
        }
        val src = inputBuffer.order(ByteOrder.nativeOrder())
        if (isFloat) {
            for (i in 0 until samples) floatIn[i] = src.getFloat()
        } else {
            for (i in 0 until samples) floatIn[i] = src.getShort() / 32768f
        }
        // Drop any trailing partial sample so the position always advances fully.
        inputBuffer.position(inputBuffer.limit())

        applySmoothedGain(samples, channels)
        val written = limiter().process(floatIn, samples, floatOut)
        writeOut(floatOut, written, prefix = null)
    }

    /** Per-frame exponential glide toward the target gain (click-free). */
    private fun applySmoothedGain(samples: Int, channels: Int) {
        val target = targetLinear
        if (currentLinear == target) {
            if (target != 1.0) {
                for (i in 0 until samples) floatIn[i] = (floatIn[i] * target).toFloat()
            }
            return
        }
        val coeff = 1.0 - exp(-1.0 / (inputAudioFormat.sampleRate * SMOOTH_SECONDS))
        var i = 0
        while (i + channels <= samples) {
            currentLinear += (target - currentLinear) * coeff
            if (kotlin.math.abs(target - currentLinear) < 0.0005) currentLinear = target
            for (c in 0 until channels) {
                floatIn[i + c] = (floatIn[i + c] * currentLinear).toFloat()
            }
            i += channels
        }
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

    override fun onFlush() {
        limiter = null
        // A seek/new clip should start at the target gain, not glide from the
        // previous clip's level.
        currentLinear = targetLinear
    }

    override fun onReset() {
        limiter = null
        floatIn = FloatArray(0)
        floatOut = FloatArray(0)
        currentLinear = targetLinear
    }

    private companion object {
        const val CEILING_DB = -0.3
        const val SMOOTH_SECONDS = 0.03
    }
}
