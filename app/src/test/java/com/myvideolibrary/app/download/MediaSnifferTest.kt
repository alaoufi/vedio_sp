package com.myvideolibrary.app.download

import com.myvideolibrary.app.download.MediaSniffer.Category
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

class MediaSnifferTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() } + ByteArray(32)

    @Test fun images() {
        assertEquals("jpg", MediaSniffer.sniff(bytes(0xFF, 0xD8, 0xFF, 0xE0)).extension)
        assertEquals("png", MediaSniffer.sniff(bytes(0x89, 'P'.code, 'N'.code, 'G'.code)).extension)
        assertEquals("webp", MediaSniffer.sniff("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()).extension)
        assertEquals(Category.IMAGE, MediaSniffer.sniff(bytes(0xFF, 0xD8, 0xFF, 0xDB)).category)
    }

    @Test fun audio() {
        assertEquals("mp3", MediaSniffer.sniff("ID3\u0004\u0000".toByteArray() + ByteArray(20)).extension)
        assertEquals("mp3", MediaSniffer.sniff(bytes(0xFF, 0xFB, 0x90, 0x64)).extension)
        assertEquals("aac", MediaSniffer.sniff(bytes(0xFF, 0xF1, 0x50, 0x80)).extension)
    }

    private fun box(type: String, body: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(); val d = DataOutputStream(o)
        d.writeInt(8 + body.size); d.writeBytes(type); d.write(body); return o.toByteArray()
    }

    private fun hdlr(handler: String) =
        box("hdlr", ByteArray(8) + handler.toByteArray() + ByteArray(12))

    private fun mp4(vararg handlers: String): File {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4) + "isommp41".toByteArray())
        val moov = box("moov", handlers.map { box("trak", box("mdia", hdlr(it))) }
            .fold(ByteArray(0)) { a, b -> a + b })
        // mdat containing the text "vide" must NOT fool the detector.
        val mdat = box("mdat", "xxvidexx".toByteArray())
        return File.createTempFile("sniff", ".bin").apply { writeBytes(ftyp + mdat + moov); deleteOnExit() }
    }

    @Test fun mp4WithVideoTrack_isVideo() {
        val d = MediaSniffer.sniff(mp4("vide", "soun"))
        assertEquals(Category.VIDEO, d.category); assertEquals("mp4", d.extension)
    }

    @Test fun mp4AudioOnly_isM4a_evenIfMdatContainsTheWordVide() {
        val d = MediaSniffer.sniff(mp4("soun"))
        assertEquals(Category.AUDIO, d.category); assertEquals("m4a", d.extension)
    }

    @Test fun emptyFile_isUnknown() {
        val f = File.createTempFile("empty", ".bin").apply { deleteOnExit() }
        assertEquals(Category.UNKNOWN, MediaSniffer.sniff(f).category)
    }
}
