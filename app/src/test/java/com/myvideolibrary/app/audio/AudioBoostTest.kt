package com.myvideolibrary.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class AudioBoostTest {

    private val rate = 44100

    /** Interleaved stereo sine at the given amplitude. */
    private fun sine(amp: Double, seconds: Double, freq: Double = 440.0): FloatArray {
        val frames = (rate * seconds).toInt()
        return FloatArray(frames * 2) { i -> (amp * sin(2 * PI * freq * (i / 2) / rate)).toFloat() }
    }

    private fun rmsDb(x: FloatArray, n: Int = x.size): Double {
        var s = 0.0; for (i in 0 until n) s += x[i] * x[i].toDouble()
        return 20 * log10(sqrt(s / n))
    }

    private fun peakDb(x: FloatArray, n: Int = x.size): Double {
        var p = 0.0; for (i in 0 until n) p = maxOf(p, abs(x[i].toDouble()))
        return 20 * log10(p)
    }

    private fun process(input: FloatArray, gainDb: Double): FloatArray {
        val lim = GainLimiter(rate, 2, gainDb)
        val out = ArrayList<Float>(input.size)
        var i = 0
        while (i < input.size) {
            val len = minOf(2 * 1023, input.size - i)
            val buf = FloatArray(len)
            val n = lim.process(input.copyOfRange(i, i + len), len, buf)
            for (k in 0 until n) out.add(buf[k])
            i += len
        }
        val tail = FloatArray(lim.latencyFrames * 2)
        val t = lim.flush(tail)
        for (k in 0 until t) out.add(tail[k])
        return out.toFloatArray()
    }

    @Test fun meter_measuresSinePeakAndRms() {
        val s = LoudnessMeter(rate, 2).apply { addFloat(sine(0.5, 2.0)) }.result()
        assertEquals(-6.02, s.peakDb, 0.05)
        assertEquals(-9.03, s.gatedRmsDb, 0.1) // sine RMS = peak - 3.01 dB
    }

    @Test fun meter_gatesOutSilence() {
        val loud = sine(0.5, 1.0)
        val withSilence = FloatArray(loud.size * 3).also { System.arraycopy(loud, 0, it, loud.size, loud.size) }
        val s = LoudnessMeter(rate, 2).apply { addFloat(withSilence) }.result()
        // Only the partial blocks at the loud/silent edges pull it slightly down.
        assertEquals(-9.03, s.gatedRmsDb, 1.0)
    }

    @Test fun planner_alwaysBoostsAtLeastMinGain_andRespectsMax() {
        val loudSource = LoudnessStats(peakDb = -0.1, gatedRmsDb = -8.0)
        assertEquals(BoostLevel.MEDIUM.minGainDb, BoostPlanner.gainDb(loudSource, BoostLevel.MEDIUM), 1e-9)
        val quiet = LoudnessStats(peakDb = -20.0, gatedRmsDb = -40.0)
        assertEquals(BoostLevel.MEDIUM.maxGainDb, BoostPlanner.gainDb(quiet, BoostLevel.MEDIUM), 1e-9)
        val mid = LoudnessStats(peakDb = -3.0, gatedRmsDb = -20.0)
        // Wants +7 dB, but the peaks only have 2 dB of headroom: capped at 2 + 4 dB of limiting.
        assertEquals(6.0, BoostPlanner.gainDb(mid, BoostLevel.MEDIUM), 1e-9)
        assertEquals(0.0, BoostPlanner.gainDb(mid, BoostLevel.OFF), 1e-9)
        assertEquals(0.0, BoostPlanner.gainDb(LoudnessStats(-100.0, -100.0), BoostLevel.HIGH), 1e-9)
    }

    @Test fun limiter_quietSignal_isLouderByExactlyTheGain() {
        val input = sine(0.05, 1.0)
        val out = process(input, 6.0)
        assertEquals(input.size, out.size)
        assertEquals(rmsDb(input) + 6.0, rmsDb(out), 0.05)
    }

    @Test fun limiter_neverExceedsCeiling_andIsStillLouder() {
        // Program material with transient peaks near full scale (crest factor like
        // real music): +12 dB would clip badly without the limiter.
        val input = sine(0.25, 1.0)
        for (start in 0 until input.size step 8820) {
            for (i in start until minOf(start + 176, input.size)) input[i] = input[i] * 3.8f
        }
        assertTrue(peakDb(input) > -0.6)
        val out = process(input, 12.0)
        assertEquals(input.size, out.size)
        assertTrue("peak ${peakDb(out)}", peakDb(out) <= -1.0 + 1e-6)
        assertTrue("louder by ${rmsDb(out) - rmsDb(input)} dB", rmsDb(out) - rmsDb(input) > 3.0)
    }

    @Test fun limiter_transientBurst_isCaughtByLookAhead() {
        val input = sine(0.05, 1.0)
        // Sudden full-scale burst in the middle.
        for (i in 40000 until 40200) input[i] = if (i % 2 == 0) 1f else -1f
        val out = process(input, 10.0)
        assertTrue("peak ${peakDb(out)}", peakDb(out) <= -1.0 + 1e-6)
    }

    @Test fun limiter_preservesSampleCount_forTinyInputs() {
        val input = sine(0.3, 0.001) // shorter than the look-ahead
        val out = process(input, 6.0)
        assertEquals(input.size, out.size)
    }

    @Test fun levels_defaultIsHigh_andIdsRoundTrip() {
        assertEquals(BoostLevel.HIGH, BoostLevel.DEFAULT)
        for (l in BoostLevel.entries) assertEquals(l, BoostLevel.fromId(l.id))
        assertEquals(BoostLevel.DEFAULT, BoostLevel.fromId("garbage"))
    }

    @Test fun planner_loudSong_getsAModestCleanBoost_notACrush() {
        val loudSong = LoudnessStats(peakDb = 0.0, gatedRmsDb = -7.0)
        val g = BoostPlanner.gainDb(loudSong, BoostLevel.HIGH)
        assertTrue("gain $g", g >= BoostPlanner.MIN_USEFUL_DB && g <= BoostPlanner.MAX_LIMITING_DB + 1e-9)
    }

    @Test fun limiter_loudMusicLikeSignal_comesOutLouder_withoutClipping() {
        // Music-like material: a bass + mid bed with short drum hits near full scale
        // (real songs have ~10 dB between their peaks and their average level).
        val frames = rate * 2
        val hit = rate / 4
        val input = FloatArray(frames * 2) { i ->
            val f = i / 2
            val t = f.toDouble() / rate
            val bed = 0.16 * sin(2 * PI * 60 * t) + 0.10 * sin(2 * PI * 880 * t)
            val drum = if (f % hit < rate / 100) 0.68 * sin(2 * PI * 150 * t) else 0.0
            (bed + drum).toFloat()
        }
        val stats = LoudnessMeter(rate, 2).apply { addFloat(input) }.result()
        val gain = BoostPlanner.gainDb(stats, BoostLevel.HIGH)
        val out = process(input, gain)
        assertTrue("peak ${peakDb(out)}", peakDb(out) <= -1.0 + 1e-6)
        val after = LoudnessMeter(rate, 2).apply { addFloat(out) }.result()
        assertTrue("louder by ${after.gatedRmsDb - stats.gatedRmsDb}", BoostPlanner.isLouder(stats, after))
    }
}
