package com.github.darel919.net2share.hotspot

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotCredentialRecordCodecTest {
    @Test
    fun encryptedRecordRoundTripsNonceAndCiphertext() {
        val nonce = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(32) { (it + 12).toByte() }

        val decoded = HotspotCredentialRecordCodec.decode(HotspotCredentialRecordCodec.encode(nonce, ciphertext))

        assertArrayEquals(nonce, decoded.nonce)
        assertArrayEquals(ciphertext, decoded.ciphertext)
    }

    @Test
    fun malformedEncryptedRecordIsRejected() {
        val failure = runCatching { HotspotCredentialRecordCodec.decode(byteArrayOf(1, 2, 3)) }.exceptionOrNull()

        assertTrue(failure is InvalidHotspotCredentialRecordException)
    }
}
