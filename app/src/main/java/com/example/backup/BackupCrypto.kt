package com.example.backup

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Portable password-based authenticated encryption (PBKDF2WithHmacSHA256 + AES-256-GCM)
 * and SHA-256 integrity hashing for profile backup archives.
 *
 * Uses zero external dependencies and never falls back to plaintext secrets.
 */
object BackupCrypto {
    private const val MAGIC_HEADER = "UKB2"
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 120_000
    private val secureRandom = SecureRandom()

    class WrongPasswordOrCorruptedException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    fun encryptBytes(plainBytes: ByteArray, password: String): ByteArray {
        require(password.isNotEmpty()) { "Backup encryption password must not be empty" }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherText = cipher.doFinal(plainBytes)

        val header = MAGIC_HEADER.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(header.size + 4 + salt.size + iv.size + cipherText.size)
        var pos = 0
        System.arraycopy(header, 0, out, pos, header.size); pos += header.size
        // Store iteration count big-endian so future versions can tune it safely
        out[pos++] = (PBKDF2_ITERATIONS ushr 24).toByte()
        out[pos++] = (PBKDF2_ITERATIONS ushr 16).toByte()
        out[pos++] = (PBKDF2_ITERATIONS ushr 8).toByte()
        out[pos++] = PBKDF2_ITERATIONS.toByte()
        System.arraycopy(salt, 0, out, pos, salt.size); pos += salt.size
        System.arraycopy(iv, 0, out, pos, iv.size); pos += iv.size
        System.arraycopy(cipherText, 0, out, pos, cipherText.size)
        return out
    }

    fun decryptBytes(payload: ByteArray, password: String): ByteArray {
        if (password.isEmpty()) {
            throw WrongPasswordOrCorruptedException("Password is required to decrypt saved credentials")
        }
        val header = MAGIC_HEADER.toByteArray(Charsets.US_ASCII)
        val minSize = header.size + 4 + SALT_BYTES + IV_BYTES + 16
        if (payload.size < minSize) {
            throw WrongPasswordOrCorruptedException("Encrypted credential payload is truncated or corrupted")
        }
        for (i in header.indices) {
            if (payload[i] != header[i]) {
                throw WrongPasswordOrCorruptedException("Unsupported or corrupted encrypted credential header")
            }
        }
        var pos = header.size
        val iterations = ((payload[pos++].toInt() and 0xFF) shl 24) or
            ((payload[pos++].toInt() and 0xFF) shl 16) or
            ((payload[pos++].toInt() and 0xFF) shl 8) or
            (payload[pos++].toInt() and 0xFF)
        if (iterations !in 10_000..1_000_000) {
            throw WrongPasswordOrCorruptedException("Invalid key derivation parameters in backup archive")
        }
        val salt = payload.copyOfRange(pos, pos + SALT_BYTES); pos += SALT_BYTES
        val iv = payload.copyOfRange(pos, pos + IV_BYTES); pos += IV_BYTES
        val cipherText = payload.copyOfRange(pos, payload.size)

        val key = deriveKey(password, salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(cipherText)
        } catch (e: AEADBadTagException) {
            throw WrongPasswordOrCorruptedException("Incorrect backup password or modified credential data", e)
        } catch (e: Exception) {
            throw WrongPasswordOrCorruptedException("Unable to decrypt credentials: ${e.message}", e)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): SecretKeySpec {
        val chars = password.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, salt, iterations, KEY_BITS)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = factory.generateSecret(spec).encoded
            spec.clearPassword()
            SecretKeySpec(keyBytes, "AES")
        } finally {
            chars.fill('\u0000')
        }
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        val digest = md.digest()
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
