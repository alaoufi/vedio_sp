package com.myvideolibrary.app.data.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Restore must ask for a password only when the file is actually
 * encrypted: a plain passwordless backup goes straight to inspection,
 * while encrypted format-2 and legacy format-1 files are detected by
 * their magic bytes regardless of file name.
 */
class BackupFormatDetectionTest {

    private fun tempFile(bytes: ByteArray): File =
        File.createTempFile("backup-format", ".mvlbak").apply {
            writeBytes(bytes)
            deleteOnExit()
        }

    @Test
    fun `plain passwordless zip is not detected as encrypted`() {
        val file = File.createTempFile("plain-backup", ".mvlbak").apply { deleteOnExit() }
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(BackupArchive.HEADER_ENTRY))
            zip.write(BackupArchive.headerText("id", 1L, "manual").toByteArray())
            zip.closeEntry()
        }
        val magic = BackupArchive.sniffMagic(file)
        assertFalse(BackupArchive.isEncryptedFormat2(magic))
        assertFalse(BackupArchive.isLegacyFormat1(magic))
    }

    @Test
    fun `encrypted format2 is detected and requires a password`() {
        val file = tempFile(BackupArchive.ENCRYPTED_MAGIC + ByteArray(64))
        val magic = BackupArchive.sniffMagic(file)
        assertTrue(BackupArchive.isEncryptedFormat2(magic))
        assertFalse(BackupArchive.isLegacyFormat1(magic))
        val dest = File.createTempFile("plain", ".zip").apply { deleteOnExit() }
        assertThrows(BackupPasswordRequiredException::class.java) {
            BackupArchive.decryptToFile(file, null, dest)
        }
        assertThrows(BackupPasswordRequiredException::class.java) {
            BackupArchive.decryptToFile(file, "", dest)
        }
    }

    @Test
    fun `legacy format1 is detected and requires a password`() {
        val file = tempFile(BackupArchive.LEGACY_MAGIC + ByteArray(64))
        val magic = BackupArchive.sniffMagic(file)
        assertTrue(BackupArchive.isLegacyFormat1(magic))
        assertFalse(BackupArchive.isEncryptedFormat2(magic))
        assertThrows(BackupPasswordRequiredException::class.java) {
            BackupArchive.decryptLegacy(file.readBytes(), "")
        }
    }

    @Test
    fun `renamed plain file is still recognised by contents`() {
        val file = tempFile("PK".toByteArray(Charsets.US_ASCII) + ByteArray(32))
        val magic = BackupArchive.sniffMagic(file)
        assertFalse(BackupArchive.isEncryptedFormat2(magic))
        assertFalse(BackupArchive.isLegacyFormat1(magic))
    }
}
