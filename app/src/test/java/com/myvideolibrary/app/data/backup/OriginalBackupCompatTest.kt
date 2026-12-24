package com.myvideolibrary.app.data.backup

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Backups taken from the installed original app must open in the trial with
 * no password prompt: the original encrypts its whole-library JSON payload
 * (MVLBAK01) with a built-in passphrase, also wrote MVLPLN01 plain payloads
 * and full ZIP archives (metadata.json + media/<sha256>). A file only a
 * user password opens must still ask for that password.
 */
class OriginalBackupCompatTest {

    private val gson = Gson()

    /** Payload exactly as the installed original writes it (version 2). */
    private fun originalPayload(): String = """
        {"version":2,"exportedAt":1764000000000,
         "videos":[{"id":1,"title":"a","localPath":"/v/1.mp4","source":"tiktok",
           "mediaType":"video","folderId":10,"category":"Cats","createdDate":100,
           "isFavorite":true,"sortIndex":42},
          {"id":2,"title":"b","localPath":"","source":"youtube",
           "sourceUrl":"https://example.invalid/v","createdDate":101,"isLinkOnly":true}],
         "folders":[{"id":10,"name":"F","color":5,"createdDate":1}],
         "settings":{"id":1,"theme":"dark","sortOrder":"title_asc",
           "socialOpenInBrowser":false},
         "playlists":[{"id":7,"name":"P","createdDate":9}],
         "playlistVideos":[{"id":1,"playlistId":7,"videoId":1,"position":0}],
         "savedSearches":[{"id":4,"name":"S","createdDate":2,"categories":"Cats"}],
         "prefs":{"mvl_theme":{"app_theme":{"t":"s","v":"dark"}}},
         "appLocales":"ar","kind":"manual","appVersion":"1.0.264",
         "mediaFiles":{}}
    """.trimIndent()

    @Test
    fun `original password-free backup decrypts with no password`() {
        val encrypted = BackupArchive.encryptLegacy(
            originalPayload().toByteArray(Charsets.UTF_8),
            BackupArchive.BUILTIN_PASSPHRASE
        )
        assertTrue(BackupArchive.isLegacyFormat1(encrypted.copyOf(8)))
        // No password supplied, and a wrong one supplied: both open, because
        // the user was never asked for a password by the original app.
        val plain = BackupArchive.decryptLegacy(encrypted, null)
        assertEquals(originalPayload(), String(plain, Charsets.UTF_8))
        val plain2 = BackupArchive.decryptLegacy(encrypted, "not-the-password")
        assertEquals(originalPayload(), String(plain2, Charsets.UTF_8))
    }

    @Test
    fun `original payload parses whole library, not just videos`() {
        val data = parseOriginalBackupData(gson, originalPayload())
        assertEquals(2, data.version)
        assertEquals(2, data.videos.size)
        assertEquals(1, data.folders.size)
        assertEquals(1, data.playlists.size)
        assertEquals(1, data.playlistVideos.size)
        assertEquals(1, data.savedSearches.size)
        assertEquals("manual", data.kind)
        assertEquals("dark", data.settings?.theme)
        // Fields the trial entity does not know (sortIndex,
        // socialOpenInBrowser) are ignored, not fatal.
        assertEquals("a", data.videos[0].title)
    }

    @Test
    fun `user-password backup still requires its password`() {
        val encrypted = BackupArchive.encryptLegacy(
            originalPayload().toByteArray(Charsets.UTF_8),
            "user-chosen-password"
        )
        assertThrows(BackupPasswordRequiredException::class.java) {
            BackupArchive.decryptLegacy(encrypted, null)
        }
        assertThrows(BackupPasswordRequiredException::class.java) {
            BackupArchive.decryptLegacy(encrypted, "wrong-password")
        }
        val plain = BackupArchive.decryptLegacy(encrypted, "user-chosen-password")
        assertEquals(originalPayload(), String(plain, Charsets.UTF_8))
    }

    @Test
    fun `plain MVLPLN01 payload is recognised`() {
        val file = File.createTempFile("plain-original", ".mvlbak").apply {
            writeBytes(
                BackupArchive.PLAIN_MAGIC +
                    originalPayload().toByteArray(Charsets.UTF_8)
            )
            deleteOnExit()
        }
        assertTrue(BackupArchive.isPlainFormat(BackupArchive.sniffMagic(file)))
        val json = file.readBytes()
            .copyOfRange(BackupArchive.PLAIN_MAGIC.size, file.length().toInt())
        val data = parseOriginalBackupData(gson, String(json, Charsets.UTF_8))
        assertEquals(2, data.videos.size)
    }

    @Test
    fun `original full archive metadata and media refs parse`() {
        val media = "fake-media-bytes".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(media)
            .joinToString("") { "%02x".format(it) }
        val payload = originalPayload().replace(
            "\"mediaFiles\":{}",
            "\"mediaFiles\":{\"video:1\":{\"entryName\":\"media/$sha\"," +
                "\"size\":${media.size},\"sha256\":\"$sha\"," +
                "\"originalName\":\"1.mp4\",\"kind\":\"video\"}}"
        )
        val file = File.createTempFile("original-archive", ".zip").apply {
            deleteOnExit()
        }
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(BackupArchive.ORIGINAL_METADATA_ENTRY))
            zip.write(payload.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("media/$sha"))
            zip.write(media)
            zip.closeEntry()
        }
        val data = parseOriginalBackupData(gson, payload)
        val ref = data.mediaFiles.getValue("video:1")
        assertEquals("media/$sha", ref.entryName)
        assertEquals(media.size.toLong(), ref.size)
        assertEquals(sha, ref.sha256)
        assertTrue(file.length() > 0)
    }
}
