package com.hwightlan.app.network

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end AES-256-GCM tunnel cipher for HwightLAN virtual LAN packets.
 * Prevents 4G/5G ISP DPI interference and ensures the UDP Relay server cannot inspect
 * inner Minecraft IPv4 traffic.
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

    init {
        val rawKey = Base64.getDecoder().decode(sessionKeyBase64.trim())
        require(rawKey.size == 32) { "Session key must be 32 bytes (AES-256), got ${rawKey.size}" }
        keySpec = SecretKeySpec(rawKey, "AES")

        val rng = SecureRandom()
        val salt = rng.nextInt() and 0x00FFFFFF
        // Upper 8 bits embed peerId so two peers in the same room can never collide IVs
        ivPrefix = ((peerId and 0xFF) shl 24) or salt
    }

    fun encrypt(plaintext: ByteArray, offset: Int = 0, length: Int = plaintext.size): ByteArray {
        val iv = ByteArray(IV_SIZE)
        val seq = counter.getAndIncrement()
        ByteBuffer.wrap(iv).putInt(ivPrefix).putLong(seq)

        val cipher = cipherPool.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, iv))
        val cipherBytes = cipher.doFinal(plaintext, offset, length)

        val out = ByteArray(IV_SIZE + cipherBytes.size)
        System.arraycopy(iv, 0, out, 0, IV_SIZE)
        System.arraycopy(cipherBytes, 0, out, IV_SIZE, cipherBytes.size)
        return out
    }

    fun decrypt(encrypted: ByteArray): ByteArray? {
        if (encrypted.size <= IV_SIZE + TAG_BYTES) return null
        return try {
            val cipher = cipherPool.get()!!
            val spec = GCMParameterSpec(TAG_BITS, encrypted, 0, IV_SIZE)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, spec)
            cipher.doFinal(encrypted, IV_SIZE, encrypted.size - IV_SIZE)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val TAG_BYTES = 16
    }
}
