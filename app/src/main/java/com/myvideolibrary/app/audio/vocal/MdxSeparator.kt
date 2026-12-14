package com.myvideolibrary.app.audio.vocal

import org.jtransforms.fft.FloatFFT_1D
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max

/**
 * One MDX-Net forward pass on a spectrogram block: input and output are
 * `[1, 4, DIM_F, DIM_T]` (left re, left im, right re, right im), flattened.
 * The app runs it with ONNX Runtime; tests can plug in a fake.
 */
fun interface SpectrumModel {
    fun run(input: FloatArray): FloatArray
}

/**
 * Isolates the human voice from music with an MDX-Net vocal model
 * (Kim_Vocal_2). Pure Kotlin around the model: STFT → model → inverse STFT,
 * chunk by chunk with overlapping edges trimmed, exactly like the reference
 * implementation (UVR / kuielab), so the voice comes out as the model was
 * trained to produce it.
 *
 * Audio is 44.1 kHz stereo, interleaved floats. Streaming: [ChunkSource] hands
 * out any window of the input (zeros outside it) and results are written in
 * order, so a long clip never has to fit in memory and the work can resume
 * at any chunk.
 */
class MdxSeparator(private val model: SpectrumModel, private val compensate: Float = COMPENSATE) {

    fun interface ChunkSource {
        /** Fills [out] (interleaved stereo, `frames*2`) with input frames [start, start+frames); zeros outside the clip. */
        fun read(start: Long, frames: Int, out: FloatArray)
    }

    private val fft = FloatFFT_1D(N_FFT.toLong())
    private val window = FloatArray(N_FFT) { (0.5 - 0.5 * cos(2 * PI * it / N_FFT)).toFloat() }
    private val winSq = FloatArray(CHUNK + N_FFT).also { w ->
        for (t in 0 until DIM_T) for (k in 0 until N_FFT) w[t * HOP + k] += window[k] * window[k]
    }

    /** Number of model passes for a clip of [frames]. */
    fun chunkCount(frames: Long): Int = ((frames + padFor(frames)) / GEN).toInt()

    private fun padFor(frames: Long): Long = GEN - frames % GEN

    /**
     * Separates chunk [index] of a clip of [totalFrames] and returns its GEN
     * output frames (interleaved stereo); the caller keeps only the first
     * `totalFrames - index*GEN` of the last one.
     */
    fun separateChunk(source: ChunkSource, totalFrames: Long, index: Int): FloatArray {
        // Virtual padded signal: TRIM zeros, the clip, then zeros.
        val chunk = FloatArray(CHUNK * 2)
        source.read(index.toLong() * GEN - TRIM, CHUNK, chunk)
        val spec = stft(chunk)
        val out = model.run(spec)
        val voice = istft(out)
        val res = FloatArray(GEN * 2)
        System.arraycopy(voice, TRIM * 2, res, 0, GEN * 2)
        if (compensate != 1f) for (i in res.indices) res[i] *= compensate
        return res
    }

    /** [CHUNK] interleaved stereo frames → model input [4, DIM_F, DIM_T]. */
    internal fun stft(chunk: FloatArray): FloatArray {
        val spec = FloatArray(4 * DIM_F * DIM_T)
        val padded = FloatArray(CHUNK + N_FFT)
        val frame = FloatArray(N_FFT)
        for (c in 0 until 2) {
            // centre=True with reflect padding, like torch.stft.
            val half = N_FFT / 2
            for (i in 0 until CHUNK) padded[half + i] = chunk[i * 2 + c]
            for (i in 1..half) {
                padded[half - i] = chunk[i * 2 + c]
                padded[half + CHUNK - 1 + i] = chunk[(CHUNK - 1 - i) * 2 + c]
            }
            for (t in 0 until DIM_T) {
                val off = t * HOP
                for (k in 0 until N_FFT) frame[k] = padded[off + k] * window[k]
                fft.realForward(frame)
                val re = (2 * c) * DIM_F * DIM_T
                val im = (2 * c + 1) * DIM_F * DIM_T
                spec[re + t] = frame[0]          // bin 0 (imaginary part is 0)
                for (f in 1 until DIM_F) {
                    spec[re + f * DIM_T + t] = frame[2 * f]
                    spec[im + f * DIM_T + t] = frame[2 * f + 1]
                }
            }
        }
        return spec
    }

    /** Model output [4, DIM_F, DIM_T] → [CHUNK] interleaved stereo frames. */
    internal fun istft(spec: FloatArray): FloatArray {
        val out = FloatArray(CHUNK * 2)
        val acc = FloatArray(CHUNK + N_FFT)
        val frame = FloatArray(N_FFT)
        val half = N_FFT / 2
        for (c in 0 until 2) {
            java.util.Arrays.fill(acc, 0f)
            val re = (2 * c) * DIM_F * DIM_T
            val im = (2 * c + 1) * DIM_F * DIM_T
            for (t in 0 until DIM_T) {
                java.util.Arrays.fill(frame, 0f)
                frame[0] = spec[re + t]
                for (f in 1 until DIM_F) {
                    frame[2 * f] = spec[re + f * DIM_T + t]
                    frame[2 * f + 1] = spec[im + f * DIM_T + t]
                }
                fft.realInverse(frame, true)
                val off = t * HOP
                for (k in 0 until N_FFT) acc[off + k] += frame[k] * window[k]
            }
            for (i in 0 until CHUNK) {
                out[i * 2 + c] = acc[half + i] / max(winSq[half + i], 1e-8f)
            }
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE = 44100
        const val N_FFT = 7680
        const val HOP = 1024
        const val DIM_F = 3072
        const val DIM_T = 256
        const val CHUNK = HOP * (DIM_T - 1)
        const val TRIM = N_FFT / 2
        const val GEN = CHUNK - 2 * TRIM
        /** Kim_Vocal_2's level correction (from the UVR model table). */
        const val COMPENSATE = 1.009f
    }
}
