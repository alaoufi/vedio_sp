package com.myvideolibrary.app.audio

import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.myvideolibrary.app.audio.vocal.FloatStereoFile
import com.myvideolibrary.app.audio.vocal.FloatStereoWriter
import com.myvideolibrary.app.audio.vocal.MdxSeparator
import com.myvideolibrary.app.audio.vocal.OnnxSpectrumModel
import com.myvideolibrary.app.audio.vocal.PcmTools
import com.myvideolibrary.app.audio.vocal.VocalModelStore
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On a real Android: «عزل الصوت» end to end — decode a 48 kHz mono file to
 * 44.1 kHz stereo, run the real voice model with ONNX Runtime, save AAC, and
 * check the result plays with the right length.
 */
@RunWith(AndroidJUnit4::class)
class VocalIsolationTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(ctx.cacheDir, "vocal_test").apply { deleteRecursively(); mkdirs() }

    @Test fun decode_resamplesMono48k_toStereo44k_withTheSameLength() {
        val src = asset("voice_test.mp3")
        val pcm = File(dir, "in.f32")
        assertTrue(PcmTools.decodeToStereo44k(src, pcm))
        val seconds = FloatStereoFile(pcm).frames / 44100.0
        assertEquals(8.0, seconds, 0.15)
    }

    @Test fun isolateVoice_endToEnd_givesAPlayableAudioFile() {
        val model = runCatching { VocalModelStore.ensure(ctx, OkHttpClient()) {} }.getOrNull()
        assumeTrue("model download unavailable", model != null)
        val pcm = File(dir, "in.f32")
        assertTrue(PcmTools.decodeToStereo44k(asset("voice_test.mp3"), pcm))
        val input = FloatStereoFile(pcm)
        val voice = File(dir, "voice.f32")
        OnnxSpectrumModel(model!!).use { m ->
            val sep = MdxSeparator(m)
            FloatStereoWriter(voice).use { out ->
                for (k in 0 until sep.chunkCount(input.frames)) out.write(sep.separateChunk(input::read, input.frames, k))
            }
        }
        val out = File(dir, "voice.m4a")
        PcmTools.encodeAac(FloatStereoFile(voice, maxFrames = input.frames), out)
        assertTrue(out.length() > 10_000)
        val ms = MediaMetadataRetriever().run {
            setDataSource(out.absolutePath)
            extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong().also { release() }
        }
        assertEquals(8000.0, ms.toDouble(), 200.0)
    }

    private fun asset(name: String): File = File(dir, name).also { f ->
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
    }
}
