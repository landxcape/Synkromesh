package com.landxcape.synkromesh.data.datasource.mesh.security

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * High-performance hardware-accelerated AES-128-GCM payload encryption for real-time audio.
 * Eliminates passive eavesdropping on private packs while preserving lossless audio fidelity.
 */
object PayloadCipher {

    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val AES_KEY_SIZE_BYTES = 16 // 128-bit AES for sub-millisecond mobile latency

    private val cipherThreadLocal = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
    }

    fun derivePackKeyV2(packToken: String): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest("Synkromesh-v2-pack:$packToken".toByteArray(Charsets.UTF_8))
        return hash.copyOf(AES_KEY_SIZE_BYTES)
    }

    fun deriveOpenChannelKeyV2(channel: Int): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest("Synkromesh-v2-open:ch$channel".toByteArray(Charsets.UTF_8))
        return hash.copyOf(AES_KEY_SIZE_BYTES)
    }

    /**
     * Domain-separated discovery tag derived from [packToken] so BLE/Wi-Fi Direct
     * service IDs never leak bytes of the AES encryption key.
     */
    fun deriveServiceTagV2(packToken: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest("Synkromesh-v2-service-tag:$packToken".toByteArray(Charsets.UTF_8))
        return hash.take(6).joinToString("") { "%02x".format(it) }
    }

    /**
     * Derives a per-sender 128-bit AES subkey using HMAC-SHA256(baseKey, senderId).
     * Prevents cross-sender AES-GCM nonce collisions even if two peers share a 32-bit sessionId
     * and start at the same sequence number.
     */
    fun deriveSenderKeyV2(baseKey: ByteArray, senderId: String): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(baseKey, HMAC_ALGORITHM))
        mac.update("Synkromesh-sender-v3:".toByteArray(Charsets.UTF_8))
        val digest = mac.doFinal(senderId.toByteArray(Charsets.UTF_8))
        return digest.copyOf(AES_KEY_SIZE_BYTES)
    }

    fun buildNonceV2(sessionId: Int, type: Byte, seq: Long): ByteArray {
        return ByteArray(12).apply {
            this[0] = (sessionId ushr 24).toByte()
            this[1] = (sessionId ushr 16).toByte()
            this[2] = (sessionId ushr 8).toByte()
            this[3] = sessionId.toByte()
            this[4] = type
            this[5] = (seq ushr 48).toByte()
            this[6] = (seq ushr 40).toByte()
            this[7] = (seq ushr 32).toByte()
            this[8] = (seq ushr 24).toByte()
            this[9] = (seq ushr 16).toByte()
            this[10] = (seq ushr 8).toByte()
            this[11] = seq.toByte()
        }
    }

    fun encryptV2(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray
    ): ByteArray {
        val cipher = cipherThreadLocal.get() ?: Cipher.getInstance(CIPHER_TRANSFORMATION)
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(plaintext)
    }

    fun decryptV2(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray
    ): ByteArray? {
        if (ciphertext.size < 16) return null
        return try {
            val cipher = cipherThreadLocal.get() ?: Cipher.getInstance(CIPHER_TRANSFORMATION)
            val keySpec = SecretKeySpec(key, "AES")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            if (aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Derives a deterministic 128-bit AES key from [packToken] using domain-separated SHA-256.
     */
    fun deriveKey(packToken: String): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest("Synkromesh-AEAD-v1:$packToken".toByteArray(Charsets.UTF_8))
        return hash.copyOf(AES_KEY_SIZE_BYTES)
    }

    /**
     * Constructs a deterministic 12-byte (96-bit) GCM Nonce from device ID, optional session salt,
     * and sequence number. Including [salt] (e.g. packet timestamp) prevents nonce reuse across restarts.
     */
    fun buildNonce(deviceId: String, seq: Long, salt: Long = 0L): ByteArray {
        val deviceHash = deviceId.hashCode() xor (salt ushr 16).toInt() xor salt.toInt()
        return ByteBuffer.allocate(12)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(deviceHash)
            .putLong(seq)
            .array()
    }

    /**
     * Encrypts [plaintext] using AES-128-GCM, cryptographically binding [aad] (packet header).
     * Output contains the ciphertext followed by the 16-byte GCM authentication tag.
     */
    fun encrypt(
        key: ByteArray,
        deviceId: String,
        seq: Long,
        aad: ByteArray?,
        plaintext: ByteArray,
        salt: Long = 0L
    ): ByteArray {
        if (plaintext.isEmpty()) return plaintext
        val nonce = buildNonce(deviceId, seq, salt)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        val keySpec = SecretKeySpec(key, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        if (aad != null && aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }
        return cipher.doFinal(plaintext)
    }

    /**
     * Decrypts [ciphertext] and authenticates [aad] using AES-128-GCM.
     * Returns the exact plaintext bytes, or null if authentication/decryption fails (e.g. tampered or wrong key).
     */
    fun decrypt(
        key: ByteArray,
        deviceId: String,
        seq: Long,
        aad: ByteArray?,
        ciphertext: ByteArray,
        salt: Long = 0L
    ): ByteArray? {
        if (ciphertext.isEmpty()) return ciphertext
        return try {
            val nonce = buildNonce(deviceId, seq, salt)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            val keySpec = SecretKeySpec(key, "AES")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, nonce)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            if (aad != null && aad.isNotEmpty()) {
                cipher.updateAAD(aad)
            }
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        }
    }
}
