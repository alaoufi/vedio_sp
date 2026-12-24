package com.myvideolibrary.app.audio.vocal

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class VocalCleanupTest {

    private fun rms(a: FloatArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from * 2 until to * 2) s += a[i] * a[i].toDouble()
        return sqrt(s / ((to - from) * 2))
    }

    /**
     * Voice in the first half, music everywhere; the model output is simulated
     * as voice + 30% of the music bleeding through. The strong gate must push
     * the bleed in the voice-free half far down without eating the voice.
     */
    @Test fun strongGate_removesMusicBleed_keepsVoice() {
        val sr = MdxSeparator.SAMPLE_RATE
        val n = sr * 4
        val voice = FloatArray(n * 2)
        val music = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val v = if (i < n / 2) 0.4 * sin(2 * PI * 150 * t) + 0.2 * sin(2 * PI * 450 * t) else 0.0
            val m = 0.3 * sin(2 * PI * 220 * t) + 0.2 * sin(2 * PI * 330 * t) + 0.15 * sin(2 * PI * 110 * t)
            voice[i * 2] = v.toFloat(); voice[i * 2 + 1] = v.toFloat()
            music[i * 2] = m.toFloat(); music[i * 2 + 1] = m.toFloat()
        }
        val mix = FloatArray(n * 2) { voice[it] + music[it] }
        val bleed = FloatArray(n * 2) { voice[it] + 0.3f * music[it] }

        val cleaned = VocalCleanup.cleanBlock(bleed, mix, n, VocalStrength.STRONG)

        val pauseBefore = rms(bleed, n * 3 / 4, n)
        val pauseAfter = rms(cleaned, n * 3 / 4, n)
        val dropDb = 20 * log10(pauseBefore / pauseAfter)
        assertTrue("music bleed in pause dropped only $dropDb dB", dropDb > 15)

        val voiceBefore = rms(bleed, sr / 2, n / 2 - sr / 2)
        val voiceAfter = rms(cleaned, sr / 2, n / 2 - sr / 2)
        val voiceDb = 20 * log10(voiceAfter / voiceBefore)
        assertTrue("voice level changed $voiceDb dB", voiceDb > -3)
    }

    @Test fun strength_defaultsToStrong() {
        assertTrue(VocalStrength.of(null) == VocalStrength.STRONG)
        assertTrue(VocalStrength.of("LIGHT") == VocalStrength.LIGHT)
        assertTrue(VocalStrength.STRONG.secondPass)
    }
}
