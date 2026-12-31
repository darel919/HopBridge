package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertEquals
import org.junit.Test

class BandwidthRateCalculatorTest {
    @Test
    fun calculatesDirectionalRatesAndResetsForIdleGenerationAndCounterReset() {
        val calculator = BandwidthRateCalculator()

        assertRates(BandwidthRates.ZERO, calculator.sample(1L, 0L, 0L, 1_000_000_000L))
        assertRates(
            BandwidthRates(downloadBytesPerSecond = 2_000.0, uploadBytesPerSecond = 1_000.0),
            calculator.sample(1L, 1_500L, 3_000L, 2_500_000_000L),
        )
        assertRates(
            BandwidthRates.ZERO,
            calculator.sample(1L, 1_500L, 3_000L, 5_500_000_000L),
        )
        assertRates(
            BandwidthRates.ZERO,
            calculator.sample(2L, 15_000L, 30_000L, 6_500_000_000L),
        )
        assertRates(
            BandwidthRates.ZERO,
            calculator.sample(2L, 100L, 200L, 7_500_000_000L),
        )
        assertRates(
            BandwidthRates(downloadBytesPerSecond = 1_000.0, uploadBytesPerSecond = 1_000.0),
            calculator.sample(2L, 1_100L, 1_200L, 8_500_000_000L),
        )
    }

    private fun assertRates(expected: BandwidthRates, actual: BandwidthRates) {
        assertEquals(expected.downloadBytesPerSecond, actual.downloadBytesPerSecond, 0.001)
        assertEquals(expected.uploadBytesPerSecond, actual.uploadBytesPerSecond, 0.001)
    }
}
