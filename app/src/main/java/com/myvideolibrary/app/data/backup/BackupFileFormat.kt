package com.myvideolibrary.app.data.backup

/** Compatibility envelope for prior password-free metadata backups and legacy encrypted files. */
internal object BackupFileFormat {
    private val PLAIN_MAGIC = "MVLPLN01".toByteArray(Charsets.US_ASCII)
    private val ENCRYPTED_MAGIC = "MVLBAK01".toByteArray(Charsets.US_ASCII)

    fun encodePlain(payload: ByteArray): ByteArray = PLAIN_MAGIC + payload

    fun plainPayload(file: ByteArray): ByteArray? =
        if (file.startsWith(PLAIN_MAGIC)) file.copyOfRange(PLAIN_MAGIC.size, file.size) else null

    fun isLegacyEncrypted(file: ByteArray): Boolean = file.startsWith(ENCRYPTED_MAGIC)

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && copyOfRange(0, prefix.size).contentEquals(prefix)
}
