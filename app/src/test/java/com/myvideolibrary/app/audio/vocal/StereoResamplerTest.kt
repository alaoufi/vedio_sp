package com.myvideolibrary.app.audio.vocal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class StereoResamplerTest {
    @Test fun resample48kTo44k_keepsTheToneClean_andTheLength() {
        val inRate = 48000; val outRate = 44100; val secs = 2
        val n = inRate * secs
        val input = FloatArray(n * 2) { i -> (0.5 * sin(2 * PI * 1000 * (i / 2) / inRate.toDouble() + (i % 2))).toFloat() }
        val out = ArrayList<Float>()
        val rs = StereoResampler(inRate, outRate) { a, cnt -> for (k in 0 until cnt) out.add(a[k]) }
        var p = 0
        while (p < n) { val m = minOf(1000, n - p); rs.push(input.copyOfRange(p * 2, (p + m) * 2), m); p += m }
        rs.finish()
        val frames = out.size / 2
        assertEquals(outRate * secs.toDouble(), frames.toDouble(), 2.0)
        // Compare with the ideal tone at 44.1 kHz (skip the edges).
        var sig = 0.0; var err = 0.0
        for (f in 2000 until frames - 2000) for (c in 0..1) {
            val ideal = 0.5 * sin(2 * PI * 1000 * f / outRate.toDouble() + c)
            val d = out[f * 2 + c] - ideal
            sig += ideal * ideal; err += d * d
        }
        val snr = 10 * log10(sig / err)
        assertTrue("SNR $snr dB", snr > 60)
    }
}
