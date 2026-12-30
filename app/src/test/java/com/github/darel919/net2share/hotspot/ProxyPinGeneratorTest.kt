package com.github.darel919.net2share.hotspot

import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyPinGeneratorTest {
    @Test
    fun generatesExactlyEightDigitsAndKeepsLeadingZeroes() {
        val pin = ProxyPinGenerator(FixedSecureRandom(7)).nextPin()

        assertEquals("00000007", pin)
    }

    @Test
    fun canGenerateTheLargestEightDigitPin() {
        val pin = ProxyPinGenerator(FixedSecureRandom(99_999_999)).nextPin()

        assertEquals("99999999", pin)
    }

    @Test
    fun runtimeReadyRedactsThePinFromDebugOutput() {
        val ready = RuntimeReady("192.168.44.1", 8080, "01234567")

        assertEquals("RuntimeReady(<redacted>)", ready.toString())
    }

    private class FixedSecureRandom(private val value: Int) : SecureRandom() {
        override fun nextInt(bound: Int): Int {
            assertEquals(100_000_000, bound)
            return value
        }
    }
}
