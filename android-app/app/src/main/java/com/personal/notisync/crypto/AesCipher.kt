package com.personal.notisync.crypto

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object AesCipher {
    private const val AES_KEY_BYTES = 32
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()

    fun generateAesKeyBase64(): String {
        val bytes = ByteArray(AES_KEY_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun generateRoomId(): String {
        val bytes = ByteArray(12)
        secureRandom.nextBytes(bytes)
        return "room_" + bytes.joinToString("") { "%02x".format(it) }
    }

    fun decodeKey(keyBase64: String): ByteArray {
        val decoded = Base64.getDecoder().decode(keyBase64.trim())
        require(decoded.size == AES_KEY_BYTES) {
            "AES-256 key must be $AES_KEY_BYTES bytes, got ${decoded.size}"
        }
        return decoded
    }

    /**
     * Encrypts plaintext using AES-256-GCM with a random 12-byte IV.
     * Output format: Base64(iv[12] || ciphertext || tag[16]), compatible with WebCrypto AES-GCM.
     */
    fun encrypt(plaintext: String, keyBase64: String): String {
        val keyBytes = decodeKey(keyBase64)
        val iv = ByteArray(GCM_IV_LENGTH)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, iv)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)

        val cipherWithTag = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + cipherWithTag.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherWithTag, 0, combined, iv.size, cipherWithTag.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(ciphertextBase64: String, keyBase64: String): String {
        val keyBytes = decodeKey(keyBase64)
        val combined = Base64.getDecoder().decode(ciphertextBase64.trim())
        require(combined.size >= GCM_IV_LENGTH + 16) {
            "Ciphertext too short"
        }

        val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
        val cipherWithTag = combined.copyOfRange(GCM_IV_LENGTH, combined.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, iv)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)

        val plainBytes = cipher.doFinal(cipherWithTag)
        return String(plainBytes, StandardCharsets.UTF_8)
    }

    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun contentHash(packageName: String, title: String, body: String): String {
        val normPkg = packageName.trim().lowercase()
        val normTitle = title.trim().replace(Regex("\\s+"), " ")
        val normBody = body.trim().replace(Regex("\\s+"), " ")
        return sha256Hex("$normPkg|$normTitle|$normBody")
    }

    fun computeSyncId(
        sourceDeviceId: String,
        contentHash: String,
        timestampMs: Long,
    ): String {
        val nonce = ByteArray(6).also { secureRandom.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        return sha256Hex("$sourceDeviceId|$contentHash|$timestampMs|$nonce").take(32)
    }

    /**
     * Derives a zero-knowledge room authentication token from the shared AES key and Room ID.
     * Server stores only SHA-256 of this token and never learns the AES key.
     */
    fun deriveRoomAuthToken(roomId: String, keyBase64: String): String {
        val keyBytes = decodeKey(keyBase64)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val raw = mac.doFinal("notisync-auth-v1:$roomId".toByteArray(StandardCharsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }
}
