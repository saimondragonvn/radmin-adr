package com.hwightlan.app.network

import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-accelerated AES-256-GCM tunnel cipher with Zero-Allocation hot-path methods
 * (`encryptInto` / `decryptInto`) to prevent Android ART GC pause spikes during high-FPS
 * Minecraft chunk streaming.
 *
 * Wire layout: [12-byte IV][Ciphertext + 16-byte GCM Auth Tag]
 */
class RoomCrypto(sessionKeyBase64: String, peerId: Int) {
    private val keySpec: SecretKeySpec
    private val ivPrefix: Int
    private val counter = AtomicLong(1L)

    private val cipherPool = ThreadLocal.withInitial {
        Cipher.getInstance("AES/GCM/NoPadding")
    }
    private val ivScratch = ThreadLocal.withInitial { ByteArray(IV_SIZE) }

    init {
        val rawKey = Base64.getDecoder().decode(sessionKeyBase64.trim())
        require(rawKey.size == 32) { "Session key must be 32 bytes (AES-256), got ${rawKey.size}" }
        keySpec = SecretKeySpec(rawKey, "AES")

        val rng = SecureRandom()
        val salt = rng.nextInt() and 0x00FFFFFF
        ivPrefix = ((peerId and 0xFF) shl 24) or salt
    }

    /**
     * Zero-allocation hot-path encryption writing [12B IV][Ciphertext + 16B Tag] directly
     * into [dest] starting at [destOffset]. Returns total encrypted bytes written.
     */
    fun encryptInto(
        plaintext: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        dest: ByteArray,
        destOffset: Int
    ): Int {
        val iv = ivScratch.get()!!
        val seq = counter.getAndIncrement()
        writeIntBE(iv, 0, ivPrefix)
        writeLongBE(iv, 4, seq)

        System.arraycopy(iv, 0, dest, destOffset, IV_SIZE)
        val cipher = cipherPool.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, iv))
        val written = cipher.doFinal(plaintext, srcOffset, srcLength, dest, destOffset + IV_SIZE)
        return IV_SIZE + written
    }

    /**
     * Zero-allocation hot-path decryption writing plaintext directly into [dest].
     * Returns plaintext length, or -1 if authentication tag verification fails.
     */
    fun decryptInto(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        dest: ByteArray,
        destOffset: Int = 0
    ): Int {
        if (srcLength <= IV_SIZE + TAG_BYTES) return -1
        return try {
            val cipher = cipherPool.get()!!
            val spec = GCMParameterSpec(TAG_BITS, src, srcOffset, IV_SIZE)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, spec)
            cipher.doFinal(src, srcOffset + IV_SIZE, srcLength - IV_SIZE, dest, destOffset)
        } catch (_: Exception) {
            -1
        }
    }

    fun encrypt(plaintext: ByteArray, offset: Int = 0, length: Int = plaintext.size): ByteArray {
        val out = ByteArray(IV_SIZE + length + TAG_BYTES)
        val written = encryptInto(plaintext, offset, length, out, 0)
        return if (written == out.size) out else out.copyOf(written)
    }

    fun decrypt(encrypted: ByteArray): ByteArray? {
        if (encrypted.size <= IV_SIZE + TAG_BYTES) return null
        val out = ByteArray(encrypted.size - IV_SIZE)
        val plainLen = decryptInto(encrypted, 0, encrypted.size, out, 0)
        return if (plainLen < 0) null else out.copyOf(plainLen)
    }

    private fun writeIntBE(buf: ByteArray, off: Int, v: Int) {
        buf[off] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 3] = (v and 0xFF).toByte()
    }

    private fun writeLongBE(buf: ByteArray, off: Int, v: Long) {
        buf[off] = ((v ushr 56) and 0xFF).toByte()
        buf[off + 1] = ((v ushr 48) and 0xFF).toByte()
        buf[off + 2] = ((v ushr 40) and 0xFF).toByte()
        buf[off + 3] = ((v ushr 32) and 0xFF).toByte()
        buf[off + 4] = ((v ushr 24) and 0xFF).toByte()
        buf[off + 5] = ((v ushr 16) and 0xFF).toByte()
        buf[off + 6] = ((v ushr 8) and 0xFF).toByte()
        buf[off + 7] = (v and 0xFF).toByte()
    }

    companion object {
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
    }
}
