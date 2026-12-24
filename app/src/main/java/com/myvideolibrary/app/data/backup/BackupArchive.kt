package com.myvideolibrary.app.data.backup

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.KeySpec
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Low-level archive plumbing for [BackupManager]: the internal tag, optional
 * whole-archive AES-256-GCM encryption (streaming, so large media never sits
 * in memory), SHA-256 fingerprints and atomic file replacement.
 *
 * Plain format 2 is a ZIP whose first entry is [HEADER_ENTRY] and whose ZIP
 * comment is [TAG]; the manifest repeats the tag. A backup is therefore
 * recognised by its contents, never by its file name.
 *
 * Encrypted format 2 layout: [ENCRYPTED_MAGIC] | salt | iv | AES-GCM(ZIP).
 * Legacy format 1 (`MVLBAK01`, encrypted JSON) stays readable in
 * [BackupManager]; it is never written any more except by the deprecated
 * `exportBytes` compatibility shim.
 */
internal object BackupArchive {

    const val TAG = "MVL_FULL_BACKUP"
    const val FORMAT_VERSION = 2
    const val HEADER_ENTRY = "mvl-backup-header.txt"
    const val MANIFEST_ENTRY = "manifest.json"
    const val DATA_ENTRY = "data.json"

    val ENCRYPTED_MAGIC = "MVLBAK2E".toByteArray(Charsets.US_ASCII)
    val LEGACY_MAGIC = "MVLBAK01".toByteArray(Charsets.US_ASCII)

    /** Plain (password-free) JSON payload written by build 1.0.249. */
    val PLAIN_MAGIC = "MVLPLN01".toByteArray(Charsets.US_ASCII)

    /** Manifest entry of the original app's full ZIP archive. */
    const val ORIGINAL_METADATA_ENTRY = "metadata.json"

    /**
     * Built-in passphrase the installed original app encrypts its
     * password-free backups with (same MVLBAK01 layout). It is not a secret
     * from anyone with the app; it only keeps the file from being plain
     * text, so a backup taken from the original opens here with no prompt.
     */
    const val BUILTIN_PASSPHRASE = "mvl-default-backup-key-v1"

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val PBKDF2_ITERS = 120_000
    private const val BUFFER = 128 * 1024

    /** Text of the header entry: the internal tag plus identifying fields. */
    fun headerText(backupId: String, createdAt: Long, kind: String): String =
        buildString {
            appendLine("tag=$TAG")
            appendLine("format=$FORMAT_VERSION")
            appendLine("backupId=$backupId")
            appendLine("createdAt=$createdAt")
            appendLine("kind=$kind")
        }

    /** True when [text] is a header entry carrying our tag. */
    fun isValidHeader(text: String): Boolean =
        text.lineSequence().any { it.trim() == "tag=$TAG" }

    /** Reads up to [ENCRYPTED_MAGIC] bytes from the start of [file]. */
    fun sniffMagic(file: File): ByteArray =
        FileInputStream(file).use { input ->
            val buf = ByteArray(ENCRYPTED_MAGIC.size)
            var read = 0
            while (read < buf.size) {
                val n = input.read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            buf.copyOf(read)
        }

    fun isEncryptedFormat2(magic: ByteArray): Boolean =
        magic.contentEquals(ENCRYPTED_MAGIC)

    fun isLegacyFormat1(magic: ByteArray): Boolean =
        magic.contentEquals(LEGACY_MAGIC)

    fun isPlainFormat(magic: ByteArray): Boolean =
        magic.contentEquals(PLAIN_MAGIC)

    /**
     * Wraps [out] so everything written to the returned stream lands in [out]
     * as an encrypted format-2 archive. Closing the returned stream finishes
     * the GCM tag and closes [out].
     */
    fun encryptingStream(out: OutputStream, password: String): OutputStream {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        out.write(ENCRYPTED_MAGIC)
        out.write(salt)
        out.write(iv)
        out.flush()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
        return CipherOutputStream(out, cipher)
    }

    /**
     * Decrypts an encrypted format-2 [file] into [dest] (streaming). Throws
     * [BackupPasswordRequiredException] on a wrong password — GCM tag
     * verification happens when the stream is read to the end, which this
     * always does.
     */
    fun decryptToFile(file: File, password: String?, dest: File) {
        if (password.isNullOrEmpty()) throw BackupPasswordRequiredException()
        try {
            FileInputStream(file).use { input ->
                val header = ByteArray(ENCRYPTED_MAGIC.size + SALT_LEN + IV_LEN)
                var read = 0
                while (read < header.size) {
                    val n = input.read(header, read, header.size - read)
                    if (n < 0) throw BackupException("Corrupt backup: truncated header")
                    read += n
                }
                require(header.copyOfRange(0, ENCRYPTED_MAGIC.size).contentEquals(ENCRYPTED_MAGIC)) {
                    "Not an encrypted backup"
                }
                val salt = header.copyOfRange(ENCRYPTED_MAGIC.size, ENCRYPTED_MAGIC.size + SALT_LEN)
                val iv = header.copyOfRange(
                    ENCRYPTED_MAGIC.size + SALT_LEN,
                    ENCRYPTED_MAGIC.size + SALT_LEN + IV_LEN
                )
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    deriveKey(password, salt),
                    GCMParameterSpec(TAG_BITS, iv)
                )
                CipherInputStream(input, cipher).use { plain ->
                    FileOutputStream(dest).use { output -> plain.copyTo(output, BUFFER) }
                }
            }
            // Some CipherInputStream providers swallow the GCM tag failure
            // and yield garbage instead of throwing; a real plaintext is a
            // ZIP, so anything else means wrong password or corruption.
            val plainMagic = sniffMagic(dest)
            if (plainMagic.size < 4 ||
                plainMagic[0] != 'P'.code.toByte() ||
                plainMagic[1] != 'K'.code.toByte()
            ) {
                dest.delete()
                throw BackupPasswordRequiredException(
                    "Cannot decrypt backup (wrong password or corrupt file)"
                )
            }
        } catch (e: BackupException) {
            dest.delete()
            throw e
        } catch (e: Exception) {
            dest.delete()
            throw BackupPasswordRequiredException(
                "Cannot decrypt backup (wrong password or corrupt file)"
            )
        }
    }

    /**
     * Legacy format-1 decryption (whole payload was JSON). Backups taken
     * from the installed original app are encrypted with
     * [BUILTIN_PASSPHRASE] and need no password from the user; only a file
     * that neither the built-in passphrase nor the supplied [password]
     * opens is reported as password-required.
     */
    fun decryptLegacy(data: ByteArray, password: String?): ByteArray {
        require(data.size > LEGACY_MAGIC.size + SALT_LEN + IV_LEN) { "Corrupt backup" }
        require(data.copyOfRange(0, LEGACY_MAGIC.size).contentEquals(LEGACY_MAGIC)) {
            "Not a valid backup"
        }
        var offset = LEGACY_MAGIC.size
        val salt = data.copyOfRange(offset, offset + SALT_LEN); offset += SALT_LEN
        val iv = data.copyOfRange(offset, offset + IV_LEN); offset += IV_LEN
        val cipherText = data.copyOfRange(offset, data.size)
        val candidates = listOfNotNull(
            BUILTIN_PASSPHRASE,
            password?.takeIf { it.isNotEmpty() }
        ).distinct()
        for (candidate in candidates) {
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    deriveKey(candidate, salt),
                    GCMParameterSpec(TAG_BITS, iv)
                )
                return cipher.doFinal(cipherText)
            } catch (e: Exception) {
                // Wrong candidate; try the next one.
            }
        }
        throw BackupPasswordRequiredException(
            "Cannot decrypt backup (wrong password or corrupt file)"
        )
    }

    /** Legacy format-1 encryption, only for the `exportBytes` shim. */
    fun encryptLegacy(plain: ByteArray, password: String): ByteArray {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt), GCMParameterSpec(TAG_BITS, iv))
        return LEGACY_MAGIC + salt + iv + cipher.doFinal(plain)
    }

    private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec: KeySpec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERS, KEY_BITS)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    /** Streams [input] to [output], returning (bytes, sha256 hex). */
    fun copyWithHash(input: InputStream, output: OutputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            digest.update(buffer, 0, n)
            output.write(buffer, 0, n)
            total += n
        }
        return total to digest.digest().toHex()
    }

    /** SHA-256 hex of a file, streamed. */
    fun sha256(file: File): String =
        FileInputStream(file).use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) digest.update(buffer, 0, n)
            }
            digest.digest().toHex()
        }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    /**
     * Atomically replaces [dest] with [tmp] (same directory). Uses POSIX
     * rename, which replaces the destination in one step — readers always
     * see either the old complete file or the new complete file. Falls back
     * to delete+rename only if the platform refuses.
     */
    fun atomicReplace(tmp: File, dest: File) {
        dest.parentFile?.mkdirs()
        try {
            Os.rename(tmp.absolutePath, dest.absolutePath)
            return
        } catch (e: ErrnoException) {
            // Fall through to the non-atomic fallback below.
        }
        if (dest.exists() && !dest.delete()) {
            throw BackupException("Cannot replace ${dest.name}")
        }
        if (!tmp.renameTo(dest)) {
            throw BackupException("Cannot move backup into place: ${dest.name}")
        }
    }

    /** Flushes [file] to storage so a crash cannot leave a torn backup. */
    fun fsync(file: File) {
        runCatching {
            java.io.RandomAccessFile(file, "rw").use { it.channel.force(true) }
        }
    }

    /** Safe lowercase extension (no dot) from a path/URI/name, or [fallback]. */
    fun extensionOf(pathOrName: String?, fallback: String): String {
        val name = pathOrName
            ?.substringBefore('?')
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?: return fallback
        val ext = name.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(5)
        return ext.ifEmpty { fallback }
    }

    /** True for an archive entry path that cannot escape its directory. */
    fun isSafeEntryPath(path: String): Boolean =
        path.isNotBlank() &&
            !path.startsWith("/") &&
            !path.contains('\\') &&
            path.split('/').none { it == ".." || it.isEmpty() }
}
