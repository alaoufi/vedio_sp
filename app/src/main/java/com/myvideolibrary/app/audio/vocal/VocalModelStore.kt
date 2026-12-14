package com.myvideolibrary.app.audio.vocal

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * The voice-isolation model (Kim_Vocal_2, MDX-Net, 67 MB) is not shipped inside
 * the app — it would make every update 67 MB bigger. It is downloaded once, the
 * first time the feature is used, checked against its SHA-256, and kept in the
 * app's files. After that the feature works offline.
 *
 * Credits / permission: Kim_Vocal_2 by KimberleyJensen (free use granted,
 * including commercial), MDX-Net by kuielab, distributed by Ultimate Vocal
 * Remover (Anjok07, aufr33).
 */
object VocalModelStore {

    const val FILE_NAME = "Kim_Vocal_2.onnx"
    const val SIZE = 66_759_214L
    const val SHA256 = "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b"
    private val URLS = listOf(
        "https://huggingface.co/aaatmy/uvr-mdx-net-onnx/resolve/main/Kim_Vocal_2.onnx",
        "https://huggingface.co/seanghay/uvr_models/resolve/main/Kim_Vocal_2.onnx",
        "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/Kim_Vocal_2.onnx"
    )

    fun file(context: Context): File = File(File(context.filesDir, "models"), FILE_NAME)

    fun isReady(context: Context): Boolean = file(context).let { it.isFile && it.length() == SIZE }

    /** Downloads and verifies the model if needed. [progress] gets 0..1. */
    fun ensure(context: Context, client: OkHttpClient, progress: (Float) -> Unit): File {
        val target = file(context)
        if (isReady(context)) return target
        target.parentFile?.mkdirs()
        var last: Exception? = null
        for (url in URLS) {
            val tmp = File(target.parentFile, "$FILE_NAME.part")
            try {
                tmp.delete()
                client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val body = resp.body ?: error("empty response")
                    val total = body.contentLength().takeIf { it > 0 } ?: SIZE
                    val md = MessageDigest.getInstance("SHA-256")
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(1 shl 16)
                            var done = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n); md.update(buf, 0, n)
                                done += n
                                progress((done.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                    val hex = md.digest().joinToString("") { "%02x".format(it) }
                    if (hex != SHA256) error("checksum mismatch")
                }
                if (!tmp.renameTo(target)) error("could not save the model")
                return target
            } catch (e: Exception) {
                tmp.delete()
                last = e
            }
        }
        throw IllegalStateException("Couldn't download the voice model: ${last?.message}", last)
    }
}
