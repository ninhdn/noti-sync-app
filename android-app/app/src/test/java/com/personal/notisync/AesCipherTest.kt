package com.personal.notisync

import com.personal.notisync.crypto.AesCipher
import com.personal.notisync.model.PairingPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class AesCipherTest {

    @Test
    fun encryptDecryptRoundtripPreservesVietnameseAndEmoji() {
        val key = AesCipher.generateAesKeyBase64()
        val plaintext = "Chuyển khoản +15.000.000đ từ Nguyễn Văn Ánh 🎉\nMã OTP: 482910"

        val enc1 = AesCipher.encrypt(plaintext, key)
        val enc2 = AesCipher.encrypt(plaintext, key)

        assertNotEquals("Random IV must produce distinct ciphertexts", enc1, enc2)
        assertEquals(plaintext, AesCipher.decrypt(enc1, key))
        assertEquals(plaintext, AesCipher.decrypt(enc2, key))
    }

    @Test
    fun encryptDecryptRoundtripSupportsEmptyString() {
        val key = AesCipher.generateAesKeyBase64()
        val enc = AesCipher.encrypt("", key)
        assertEquals("", AesCipher.decrypt(enc, key))
    }

    @Test
    fun decryptRejectsWrongKeyAndTamperedCiphertext() {
        val key1 = AesCipher.generateAesKeyBase64()
        val key2 = AesCipher.generateAesKeyBase64()
        val cipher = AesCipher.encrypt("Secret OTP 123456", key1)

        assertThrows(Exception::class.java) {
            AesCipher.decrypt(cipher, key2)
        }

        val bytes = Base64.getDecoder().decode(cipher)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        val tampered = Base64.getEncoder().encodeToString(bytes)

        assertThrows(Exception::class.java) {
            AesCipher.decrypt(tampered, key1)
        }
    }

    @Test
    fun contentHashNormalizesWhitespaceAndCase() {
        val h1 = AesCipher.contentHash("com.zing.zalo", "Nguyễn  A", "Xin   chào\nbạn")
        val h2 = AesCipher.contentHash("COM.ZING.ZALO", "Nguyễn A", "Xin chào bạn")
        val h3 = AesCipher.contentHash("com.zing.zalo", "Nguyễn A", "Khác nội dung")

        assertEquals(h1, h2)
        assertNotEquals(h1, h3)
    }

    @Test
    fun roomAuthTokenDerivationIsDeterministicAndKeyBound() {
        val k1 = AesCipher.generateAesKeyBase64()
        val k2 = AesCipher.generateAesKeyBase64()
        val roomId = AesCipher.generateRoomId()

        assertTrue(roomId.startsWith("room_"))
        val t1a = AesCipher.deriveRoomAuthToken(roomId, k1)
        val t1b = AesCipher.deriveRoomAuthToken(roomId, k1)
        val t2 = AesCipher.deriveRoomAuthToken(roomId, k2)

        assertEquals(t1a, t1b)
        assertNotEquals(t1a, t2)
        assertTrue(t1a.length >= 32)
    }

    @Test
    fun pairingUriRoundtripWorks() {
        val key = AesCipher.generateAesKeyBase64()
        val payload = PairingPayload(
            roomId = "room_test_1234",
            aesKeyBase64 = key,
            serverUrl = "https://noti-sync.workers.dev",
            creatorName = "POCO X4 GT",
        )
        val uri = payload.toPairingUri()
        assertTrue(uri.startsWith("notisync://pair?d="))
        val parsed = PairingPayload.fromPairingUri(uri)
        assertEquals(payload, parsed)
    }
}
