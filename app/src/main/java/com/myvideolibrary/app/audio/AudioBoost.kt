package com.myvideolibrary.app.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * "Audio boost" strength chosen in Settings. Each level targets a loudness and
 * guarantees a minimum gain, so the saved audio always comes out **louder than
 * the original** while a peak limiter keeps it from clipping/distorting.
 *
 * @param targetDb gated-RMS loudness target (dBFS, ≈ LUFS for music/speech).
 * @param minGainDb gain applied even if the source is already near the target.
 * @param maxGainDb ceiling on the gain so very quiet sources don't pump noise up.
 */
enum class BoostLevel(
    val id: String,
    val targetDb: Double,
    val minGainDb: Double,
    val maxGainDb: Double
) {
    OFF("off", 0.0, 0.0, 0.0),
    LOW("low", -16.0, 2.0, 8.0),
    MEDIUM("medium", -13.0, 3.0, 10.0),
    HIGH("high", -11.0, 4.0, 12.0);

    companion object {
        val DEFAULT = HIGH
        fun fromId(id: String?): BoostLevel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

/** Loudness statistics of a decoded track, in dBFS (0 = full scale). */
data class LoudnessStats(val peakDb: Double, val gatedRmsDb: Double) {
    val isSilent: Boolean get() = gatedRmsDb <= SILENCE_DB
    companion object { const val SILENCE_DB = -70.0 }
}

/**
 * Measures peak and **gated RMS** from interleaved PCM. Audio is cut into 400 ms
 * blocks (like EBU R128); blocks quieter than an absolute gate (-60 dBFS) — the
 * silence at the start/end or between phrases — are ignored so they don't drag
 * the average down and over-boost. Feed samples with [addPcm16]/[addFloat].
 */
class LoudnessMeter(private val sampleRate: Int, private val channels: Int) {
    private val blockFrames = max(1, sampleRate * 4 / 10)
    private var blockSum = 0.0
    private var blockFrameCount = 0
    private var gatedSum = 0.0
    private var gatedBlocks = 0
    private var allSum = 0.0
    private var allFrames = 0L
    private var peak = 0.0
    private var channelIndex = 0
    private var frameSum = 0.0

    fun addPcm16(samples: ShortArray, count: Int = samples.size) {
        for (i in 0 until count) addSample(samples[i] / 32768.0)
    }

    fun addFloat(samples: FloatArray, count: Int = samples.size) {
        for (i in 0 until count) addSample(samples[i].toDouble())
    }

    fun addSample(s: Double) {
        val a = abs(s)
        if (a > peak) peak = a
        frameSum += s * s
        if (++channelIndex == channels) {
            val meanSq = frameSum / channels
            blockSum += meanSq
            allSum += meanSq
            allFrames++
            frameSum = 0.0
            channelIndex = 0
            if (++blockFrameCount == blockFrames) closeBlock()
        }
    }

    private fun closeBlock() {
        if (blockFrameCount == 0) return
        val ms = blockSum / blockFrameCount
        if (toDb(sqrt(ms)) > GATE_DB) {
            gatedSum += ms
            gatedBlocks++
        }
        blockSum = 0.0
        blockFrameCount = 0
    }

    fun result(): LoudnessStats {
        // A trailing partial block only counts if it is long enough to be meaningful.
        if (blockFrameCount > blockFrames / 4) closeBlock()
        val rms = when {
            gatedBlocks > 0 -> sqrt(gatedSum / gatedBlocks)
            allFrames > 0 -> sqrt(allSum / allFrames)
            else -> 0.0
        }
        return LoudnessStats(peakDb = toDb(peak), gatedRmsDb = toDb(rms))
    }

    companion object {
        const val GATE_DB = -60.0
    }
}

/** Decides how much gain to apply. Pure + deterministic for unit tests. */
object BoostPlanner {
    /**
     * @return gain in dB (≥ level.minGainDb when boosting), or 0.0 for OFF/silence.
     * The limiter downstream handles any peaks the gain pushes over the ceiling.
     */
    fun gainDb(stats: LoudnessStats, level: BoostLevel): Double {
        if (level == BoostLevel.OFF || stats.isSilent) return 0.0
        val wanted = level.targetDb - stats.gatedRmsDb
        val gain = wanted.coerceIn(level.minGainDb, level.maxGainDb)
        // Clean, not crushed: the limiter may only shave the loudest peaks by a few
        // dB. Asking more of it (a loud song + a big fixed gain) is what made boosted
        // clips sound distorted and, squashed, no louder than the original.
        val headroom = CEILING_DB - stats.peakDb
        return min(gain, max(0.0, headroom) + MAX_LIMITING_DB).coerceAtLeast(MIN_USEFUL_DB)
    }

    /** Output peak ceiling (dBFS), shared with [GainLimiter]. */
    const val CEILING_DB = -1.0
    /** Most gain reduction the limiter is asked to apply on peaks. */
    const val MAX_LIMITING_DB = 4.0
    /** Smallest boost worth a re-encode (still clearly louder, still clean). */
    const val MIN_USEFUL_DB = 1.5

    /** True when the exported file really came out louder than the source. */
    fun isLouder(before: LoudnessStats, after: LoudnessStats): Boolean =
        after.gatedRmsDb >= before.gatedRmsDb + 1.0
}

/**
 * Applies a fixed gain followed by a stereo-linked **look-ahead peak limiter**:
 * the gain reduction starts gliding down a few milliseconds *before* a loud peak
 * arrives, so peaks are tamed smoothly instead of being clipped (no crackle or
 * distortion), and releases over ~150 ms — smooth enough not to distort bass or "pump".
 * The output is guaranteed never to exceed [ceilingDb].
 *
 * Streaming and stateful: call [process] for each buffer and [flush] once at
 * end of stream. Total output frames always equal total input frames, so the
 * audio stays in sync with the video.
 */
class GainLimiter(
    sampleRate: Int,
    private val channels: Int,
    gainDb: Double,
    ceilingDb: Double = BoostPlanner.CEILING_DB,
    lookAheadMs: Double = 8.0,
    releaseMs: Double = 150.0
) {
    private val gain = dbToLinear(gainDb)
    private val ceiling = dbToLinear(ceilingDb)
    /** Look-ahead length in frames. */
    val latencyFrames: Int = max(1, (sampleRate * lookAheadMs / 1000.0).toInt())
    private val attackCoeff = exp(-4.0 / latencyFrames)
    private val releaseCoeff = exp(-1.0 / (sampleRate * releaseMs / 1000.0))

    private val ring = Array(latencyFrames) { DoubleArray(channels) }
    private val need = DoubleArray(latencyFrames) { 1.0 }
    private var head = 0          // next write slot == oldest frame once full
    private var filled = 0
    private var smoothed = 1.0
    private val incoming = DoubleArray(channels)

    // Monotonic deque (indices into an ever-increasing frame counter) for the
    // sliding-window minimum of [need] — O(1) amortised per frame.
    private val dq = LongArray(latencyFrames + 1)
    private val dqVal = DoubleArray(latencyFrames + 1)
    private var dqHead = 0
    private var dqSize = 0
    private var frameNo = 0L

    /**
     * Processes [inCount] interleaved samples of [input] into [output] (which
     * must hold at least [inCount] samples); returns the number of samples written.
     */
    fun process(input: FloatArray, inCount: Int, output: FloatArray): Int {
        var written = 0
        var i = 0
        while (i + channels <= inCount) {
            for (c in 0 until channels) incoming[c] = input[i + c] * gain
            written += push(incoming, output, written)
            i += channels
        }
        return written
    }

    /** Drains the look-ahead tail; [output] needs room for latencyFrames*channels. */
    fun flush(output: FloatArray): Int {
        var written = 0
        for (k in 0 until filled) {
            val idx = (head - filled + k + latencyFrames) % latencyFrames
            val g = min(smoothed, need[idx])
            for (c in 0 until channels) output[written + c] = (ring[idx][c] * g).toFloat()
            written += channels
        }
        filled = 0
        dqSize = 0
        return written
    }

    private fun push(frame: DoubleArray, output: FloatArray, offset: Int): Int {
        var peak = 0.0
        for (c in 0 until channels) peak = max(peak, abs(frame[c]))
        val n = if (peak > ceiling) ceiling / peak else 1.0

        var wrote = 0
        if (filled == latencyFrames) {
            // Window minimum over the frames still in the look-ahead (oldest..newest) and the new one.
            val windowMin = min(currentMin(), n)
            smoothed = if (windowMin < smoothed) {
                windowMin + (smoothed - windowMin) * attackCoeff
            } else {
                windowMin + (smoothed - windowMin) * releaseCoeff
            }
            val oldest = ring[head]
            val g = min(smoothed, need[head]) // hard guarantee for this very frame
            for (c in 0 until channels) {
                output[offset + c] = (oldest[c] * g).toFloat()
            }
            wrote = channels
            popIfExpired(frameNo - latencyFrames)
        }
        val slot = ring[head]
        for (c in 0 until channels) slot[c] = frame[c]
        need[head] = n
        pushMin(frameNo, n)
        frameNo++
        head = (head + 1) % latencyFrames
        if (filled < latencyFrames) filled++
        return wrote
    }

    private fun pushMin(idx: Long, v: Double) {
        while (dqSize > 0 && dqVal[(dqHead + dqSize - 1) % dq.size] >= v) dqSize--
        val at = (dqHead + dqSize) % dq.size
        dq[at] = idx; dqVal[at] = v; dqSize++
    }

    private fun popIfExpired(idx: Long) {
        while (dqSize > 0 && dq[dqHead] <= idx) { dqHead = (dqHead + 1) % dq.size; dqSize-- }
    }

    private fun currentMin(): Double = if (dqSize > 0) dqVal[dqHead] else 1.0

    companion object {
        fun dbToLinear(db: Double): Double = 10.0.pow(db / 20.0)
    }
}

internal fun toDb(linear: Double): Double =
    if (linear <= 1e-9) -180.0 else 20.0 * log10(linear)
