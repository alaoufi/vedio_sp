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
 * Encrypted archives written now use chunked AES-256-GCM frames
 * ([CHUNKED_MAGIC] | salt | baseIv | length-prefixed 1 MiB frames), so a
 * 1.6 GB library is encrypted/decrypted file-by-file in bounded memory.
 * The older whole-archive layout ([ENCRYPTED_MAGIC] | salt | iv |
 * AES-GCM(ZIP)) stays readable; a single GCM stream over a whole library
 * is exactly what buffered hundreds of MB and OOM-crashed auto-backup.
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

    /** Chunked-frame encrypted archive (bounded-memory streaming). */
    val CHUNKED_MAGIC = "MVLBAK3E".toByteArray(Charsets.US_ASCII)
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

    /** Plaintext bytes per independently-authenticated encryption frame. */
    const val CHUNK_BYTES = 1024 * 1024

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
        magic.contentEquals(ENCRYPTED_MAGIC) || magic.contentEquals(CHUNKED_MAGIC)

    fun isChunkedFormat(magic: ByteArray): Boolean =
        magic.contentEquals(CHUNKED_MAGIC)

    fun isLegacyFormat1(magic: ByteArray): Boolean =
        magic.contentEquals(LEGACY_MAGIC)

    fun isPlainFormat(magic: ByteArray): Boolean =
        magic.contentEquals(PLAIN_MAGIC)

    /**
     * Wraps [out] so everything written to the returned stream lands in [out]
     * as a chunked encrypted archive. At most one [CHUNK_BYTES] frame is
     * held in memory, however large the library. Closing finishes the last
     * frame (plus an authenticated empty final frame, so truncation is
     * detectable) and closes [out].
     */
    fun encryptingStream(out: OutputStream, password: String): OutputStream {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val baseIv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        out.write(CHUNKED_MAGIC)
        out.write(salt)
        out.write(baseIv)
        out.flush()
        return ChunkedEncryptingStream(out, deriveKey(password, salt), baseIv)
    }

    private fun frameIv(baseIv: ByteArray, counter: Long): ByteArray {
        val iv = baseIv.copyOf()
        for (i in 0 until 8) {
            iv[IV_LEN - 1 - i] =
                (iv[IV_LEN - 1 - i].toInt() xor (counter ushr (8 * i)).toInt()).toByte()
        }
        return iv
    }

    private fun frameAad(counter: Long, final: Boolean): ByteArray {
        val aad = ByteArray(CHUNKED_MAGIC.size + 9)
        CHUNKED_MAGIC.copyInto(aad)
        for (i in 0 until 8) {
            aad[CHUNKED_MAGIC.size + i] = (counter ushr (56 - 8 * i)).toByte()
        }
        aad[aad.size - 1] = if (final) 1 else 0
        return aad
    }

    private class ChunkedEncryptingStream(
        private val out: OutputStream,
        private val key: SecretKeySpec,
        private val baseIv: ByteArray
    ) : OutputStream() {
        private val buffer = ByteArray(CHUNK_BYTES)
        private var filled = 0
        private var counter = 0L
        private var closed = false

        override fun write(b: Int) {
            buffer[filled++] = b.toByte()
            if (filled == buffer.size) flushFrame(final = false)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            var remaining = len
            while (remaining > 0) {
                val take = minOf(remaining, buffer.size - filled)
                b.copyInto(buffer, filled, pos, pos + take)
                filled += take; pos += take; remaining -= take
                if (filled == buffer.size) flushFrame(final = false)
            }
        }

        private fun flushFrame(final: Boolean) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE, key,
                GCMParameterSpec(TAG_BITS, frameIv(baseIv, counter))
            )
            cipher.updateAAD(frameAad(counter, final))
            val sealed = cipher.doFinal(buffer, 0, filled)
            out.write(
                byteArrayOf(
                    (sealed.size ushr 24).toByte(), (sealed.size ushr 16).toByte(),
                    (sealed.size ushr 8).toByte(), sealed.size.toByte()
                )
            )
            out.write(sealed)
            filled = 0
            counter++
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (filled > 0) flushFrame(final = false)
                flushFrame(final = true)
                out.flush()
            } finally {
                out.close()
            }
        }
    }

    /**
     * Decrypts an encrypted archive [file] into [dest], streaming frame by
     * frame (chunked format) or in small cipher updates (legacy whole
     * archive). Throws [BackupPasswordRequiredException] on a wrong
     * password or a corrupt/truncated file.
     */
    fun decryptToFile(file: File, password: String?, dest: File) {
        if (password.isNullOrEmpty()) throw BackupPasswordRequiredException()
        try {
            FileInputStream(file).use { input ->
                val header = ByteArray(ENCRYPTED_MAGIC.size + SALT_LEN + IV_LEN)
                readFully(input, header)
                val magic = header.copyOfRange(0, ENCRYPTED_MAGIC.size)
                val salt = header.copyOfRange(
                    ENCRYPTED_MAGIC.size, ENCRYPTED_MAGIC.size + SALT_LEN
                )
                val iv = header.copyOfRange(
                    ENCRYPTED_MAGIC.size + SALT_LEN,
                    ENCRYPTED_MAGIC.size + SALT_LEN + IV_LEN
                )
                val key = deriveKey(password, salt)
                FileOutputStream(dest).use { output ->
                    when {
                        isChunkedFormat(magic) ->
                            decryptChunked(input, key, iv, output)
                        isEncryptedFormat2(magic) -> {
                            val cipher = Cipher.getInstance(TRANSFORMATION)
                            cipher.init(
                                Cipher.DECRYPT_MODE, key,
                                GCMParameterSpec(TAG_BITS, iv)
                            )
                            val buf = ByteArray(BUFFER)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) cipher.update(buf, 0, n)
                                    ?.let { output.write(it) }
                            }
                            output.write(cipher.doFinal())
                        }
                        else -> throw BackupException("Not an encrypted backup")
                    }
                }
            }
            // Chunked frames are each GCM-authenticated, so no ZIP-magic
            // sanity check is needed (or wanted) for them.
            val plainMagic = sniffMagic(dest)
            if (!isChunkedFormat(BackupArchive.sniffMagic(file)) &&
                (plainMagic.size < 4 ||
                plainMagic[0] != 'P'.code.toByte() ||
                plainMagic[1] != 'K'.code.toByte())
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

    private fun decryptChunked(
        input: InputStream,
        key: SecretKeySpec,
        baseIv: ByteArray,
        output: OutputStream
    ) {
        var counter = 0L
        while (true) {
            val lenBytes = ByteArray(4)
            readFully(input, lenBytes)
            val sealedLen = ((lenBytes[0].toInt() and 0xFF) shl 24) or
                ((lenBytes[1].toInt() and 0xFF) shl 16) or
                ((lenBytes[2].toInt() and 0xFF) shl 8) or
                (lenBytes[3].toInt() and 0xFF)
            require(sealedLen in (TAG_BITS / 8)..(CHUNK_BYTES + TAG_BITS / 8)) {
                "Corrupt backup: bad frame size"
            }
            val sealed = ByteArray(sealedLen)
            readFully(input, sealed)
            // The final frame is empty plaintext; try final first only when
            // the frame can be empty, otherwise it is a data frame.
            val plain = try {
                decryptFrame(key, baseIv, counter, sealed, final = false)
            } catch (e: Exception) {
                decryptFrame(key, baseIv, counter, sealed, final = true)
                    .also {
                        require(it.isEmpty()) { "Corrupt backup: bad final frame" }
                        return
                    }
            }
            output.write(plain)
            counter++
        }
    }

    private fun decryptFrame(
        key: SecretKeySpec,
        baseIv: ByteArray,
        counter: Long,
        sealed: ByteArray,
        final: Boolean
    ): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(TAG_BITS, frameIv(baseIv, counter))
        )
        cipher.updateAAD(frameAad(counter, final))
        return cipher.doFinal(sealed)
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) throw BackupException("Corrupt backup: truncated file")
            read += n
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

    /**
     * Streaming legacy format-1 decryption into [dest]: the payload is
     * metadata JSON, but it is still never loaded whole — cipher updates
     * run in [BUFFER] slices file-to-file. Candidates: built-in passphrase,
     * then [password]. Throws [BackupPasswordRequiredException] if none
     * opens the file.
     */
    fun decryptLegacyToFile(file: File, password: String?, dest: File) {
        val candidates = listOfNotNull(
            BUILTIN_PASSPHRASE,
            password?.takeIf { it.isNotEmpty() }
        ).distinct()
        var lastError: Exception? = null
        for (candidate in candidates) {
            try {
                FileInputStream(file).use { input ->
                    val header = ByteArray(LEGACY_MAGIC.size + SALT_LEN + IV_LEN)
                    readFully(input, header)
                    require(
                        header.copyOfRange(0, LEGACY_MAGIC.size)
                            .contentEquals(LEGACY_MAGIC)
                    ) { "Not a valid backup" }
                    val salt = header.copyOfRange(
                        LEGACY_MAGIC.size, LEGACY_MAGIC.size + SALT_LEN
                    )
                    val iv = header.copyOfRange(
                        LEGACY_MAGIC.size + SALT_LEN,
                        LEGACY_MAGIC.size + SALT_LEN + IV_LEN
                    )
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        deriveKey(candidate, salt),
                        GCMParameterSpec(TAG_BITS, iv)
                    )
                    FileOutputStream(dest).use { output ->
                        val buf = ByteArray(BUFFER)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) cipher.update(buf, 0, n)
                                ?.let { output.write(it) }
                        }
                        output.write(cipher.doFinal())
                    }
                }
                return
            } catch (e: Exception) {
                lastError = e
                dest.delete()
            }
        }
        throw BackupPasswordRequiredException(
            "Cannot decrypt backup (wrong password or corrupt file)"
        ).apply { initCause(lastError) }
    }

    /**
     * Streaming legacy format-1 encryption of a plain file into [out]
     * (metadata JSON only), in [BUFFER] slices — no whole-payload arrays.
     */
    fun encryptLegacyFile(plain: File, out: OutputStream, password: String) {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        out.write(LEGACY_MAGIC); out.write(salt); out.write(iv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE, deriveKey(password, salt),
            GCMParameterSpec(TAG_BITS, iv)
        )
        FileInputStream(plain).use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) cipher.update(buf, 0, n)?.let { out.write(it) }
            }
        }
        out.write(cipher.doFinal())
        out.flush()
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
    fun copyWithHash(
        input: InputStream,
        output: OutputStream,
        onBytes: ((Long) -> Unit)? = null
    ): Pair<Long, String> {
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
            onBytes?.invoke(total)
        }
        return total to digest.digest().toHex()
    }

    /** Counts and hashes everything written through it, streaming. */
    class CountingHashOutputStream(private val out: OutputStream) : OutputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        var size: Long = 0
            private set
        val sha256: String get() = digest.digest().toHex()
        override fun write(b: Int) {
            out.write(b); digest.update(b.toByte()); size++
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len); digest.update(b, off, len); size += len
        }
        override fun flush() = out.flush()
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
