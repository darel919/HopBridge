package com.github.darel919.net2share.hotspot

import java.security.SecureRandom

internal class ProxyPinGenerator(
    private val random: SecureRandom = SecureRandom(),
) {
    fun nextPin(): String = random.nextInt(PIN_UPPER_BOUND).toString().padStart(PIN_LENGTH, '0')

    private companion object {
        const val PIN_LENGTH = 8
        const val PIN_UPPER_BOUND = 100_000_000
    }
}
