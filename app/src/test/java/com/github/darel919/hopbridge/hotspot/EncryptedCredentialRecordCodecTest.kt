package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedCredentialRecordCodecTest {
    @Test
    fun encryptedRecordRoundTripsNonceAndCiphertext() {
        val nonce = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(32) { (it + 12).toByte() }

        val decoded = EncryptedCredentialRecordCodec.decode(EncryptedCredentialRecordCodec.encode(nonce, ciphertext))

        assertArrayEquals(nonce, decoded.nonce)
        assertArrayEquals(ciphertext, decoded.ciphertext)
    }

    @Test
    fun malformedEncryptedRecordIsRejected() {
        val failure = runCatching { EncryptedCredentialRecordCodec.decode(byteArrayOf(1, 2, 3)) }.exceptionOrNull()

        assertTrue(failure is InvalidEncryptedCredentialRecordException)
    }
}
