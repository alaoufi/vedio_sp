package com.myvideolibrary.app.audio.vocal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class MdxSeparatorTest {

    private fun separateAll(sep: MdxSeparator, input: FloatArray): FloatArray {
        val frames = input.size / 2L
        val src = MdxSeparator.ChunkSource { start, n, out ->
            for (i in 0 until n) {
                val f = start + i
                val inside = f in 0 until frames
                out[i * 2] = if (inside) input[(f * 2).toInt()] else 0f
                out[i * 2 + 1] = if (inside) input[(f * 2 + 1).toInt()] else 0f
            }
        }
        val res = FloatArray(input.size)
        var written = 0
        for (k in 0 until sep.chunkCount(frames)) {
            val part = sep.separateChunk(src, frames, k)
            val take = minOf(part.size, res.size - written)
            System.arraycopy(part, 0, res, written, take)
            written += take
        }
        assertEquals(res.size, written)
        return res
    }

    @Test fun stftThenIstft_isLossless() {
        val sep = MdxSeparator({ it }, compensate = 1f)
        val chunk = FloatArray(MdxSeparator.CHUNK * 2) { i ->
            val f = (i / 2).toDouble() / MdxSeparator.SAMPLE_RATE
            (0.4 * sin(2 * PI * 440 * f) + 0.2 * sin(2 * PI * (1000 + 500 * (i % 2)) * f)).toFloat()
        }
        val back = sep.istft(sep.stft(chunk))
        // The model only sees bins below 17.6 kHz, so the reflect-padded chunk edges
        // (which the separator trims away) are not exact; the kept middle must be.
        var err = 0f
        for (i in MdxSeparator.TRIM * 2 until (MdxSeparator.CHUNK - MdxSeparator.TRIM) * 2) err = maxOf(err, abs(chunk[i] - back[i]))
        assertTrue("max error $err", err < 1e-3f)
    }

    @Test fun identityModel_returnsTheInput_acrossChunkBoundaries() {
        // 20 s spans several chunks; tones below the model's 17.6 kHz band pass untouched.
        val n = MdxSeparator.SAMPLE_RATE * 20
        val fade = MdxSeparator.SAMPLE_RATE / 2
        val input = FloatArray(n * 2) { i ->
            val f = i / 2
            val t = f.toDouble() / MdxSeparator.SAMPLE_RATE
            // Smooth start/end: a hard cut is broadband, beyond the model's band.
            val env = when {
                f < fade -> 0.5 - 0.5 * kotlin.math.cos(PI * f / fade)
                f > n - fade -> 0.5 - 0.5 * kotlin.math.cos(PI * (n - f) / fade)
                else -> 1.0
            }
            (env * (0.3 * sin(2 * PI * 220 * t) + 0.2 * sin(2 * PI * 3000 * t + i % 2))).toFloat()
        }
        val out = separateAll(MdxSeparator({ it }, compensate = 1f), input)
        var err = 0f
        for (i in input.indices) err = maxOf(err, abs(input[i] - out[i]))
        assertTrue("max error $err", err < 2e-3f)
    }

    /**
     * Real model on a real song (local check only: needs the model and a MUSDB
     * excerpt with its true vocals; skipped when they are absent).
     */
    @Test fun realModel_isolatesTheVoice() {
        val dir = System.getenv("MVL_VOX_TEST_DIR")?.let(::File)
        assumeTrue(dir != null && File(dir, "Kim_Vocal_2.onnx").isFile)
        val mix = readWav(File(dir, "mixture.wav"))
        val ref = readWav(File(dir, "vocals.wav"))
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val session = env.createSession(File(dir!!, "Kim_Vocal_2.onnx").absolutePath)
        val name = session.inputNames.first()
        val shape = longArrayOf(1, 4, MdxSeparator.DIM_F.toLong(), MdxSeparator.DIM_T.toLong())
        val model = SpectrumModel { input ->
            ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(input), shape).use { t ->
                session.run(mapOf(name to t)).use { r ->
                    val fb = (r[0] as ai.onnxruntime.OnnxTensor).floatBuffer
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        }
        val t0 = System.currentTimeMillis()
        val voice = separateAll(MdxSeparator(model), mix)
        val secs = (System.currentTimeMillis() - t0) / 1000.0
        var s = 0.0; var e = 0.0
        for (i in ref.indices) { s += ref[i] * ref[i].toDouble(); val d = ref[i] - voice[i]; e += d * d.toDouble() }
        val sdr = 10 * log10(s / e)
        println("REAL sdr=%.2f dB in %.1f s".format(sdr, secs))
        assertTrue("SDR $sdr", sdr > 7.5) // the Python reference gives 8.16 dB on this excerpt
    }

    /** Minimal 16-bit PCM stereo WAV reader. */
    private fun readWav(f: File): FloatArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        while (p + 8 <= b.limit()) {
            val id = String(ByteArray(4) { b.get(p + it) }, Charsets.US_ASCII)
            val len = b.getInt(p + 4)
            if (id == "data") {
                return FloatArray(len / 2) { b.getShort(p + 8 + it * 2) / 32768f }
            }
            p += 8 + len + (len and 1)
        }
        error("no data chunk")
    }
}
