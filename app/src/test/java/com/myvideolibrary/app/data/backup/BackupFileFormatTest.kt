package com.myvideolibrary.app.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFileFormatTest {
    @Test
    fun passwordFreeEnvelopeRoundTripsPayload() {
        val payload = "{\"videos\":[]}".toByteArray(Charsets.UTF_8)
        val file = BackupFileFormat.encodePlain(payload)
        assertArrayEquals(payload, BackupFileFormat.plainPayload(file))
        assertFalse(BackupFileFormat.isLegacyEncrypted(file))
    }

    @Test
    fun legacyEncryptedMagicIsStillRecognized() {
        val old = "MVLBAK01".toByteArray(Charsets.US_ASCII) + byteArrayOf(1, 2, 3)
        assertTrue(BackupFileFormat.isLegacyEncrypted(old))
        assertFalse(BackupFileFormat.isLegacyEncrypted(BackupFileFormat.encodePlain(byteArrayOf())))
    }
}
