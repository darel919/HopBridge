package com.github.darel919.net2share.hotspot

internal data class BandwidthRates(
    val downloadBytesPerSecond: Double,
    val uploadBytesPerSecond: Double,
) {
    companion object {
        val ZERO = BandwidthRates(0.0, 0.0)
    }
}

internal class BandwidthRateCalculator {
    private var generation: Long? = null
    private var sampledAtNanos: Long? = null
    private var bytesToInternet = 0L
    private var bytesFromInternet = 0L

    fun sample(
        nextGeneration: Long,
        nextBytesToInternet: Long,
        nextBytesFromInternet: Long,
        nowNanos: Long,
    ): BandwidthRates {
        val previousAtNanos = sampledAtNanos
        val previousGeneration = generation
        val countersReset = nextBytesToInternet < bytesToInternet || nextBytesFromInternet < bytesFromInternet
        val elapsedNanos = previousAtNanos?.let { nowNanos - it }
        val rates = if (
            previousAtNanos == null ||
            previousGeneration != nextGeneration ||
            countersReset ||
            elapsedNanos == null ||
            elapsedNanos <= 0L
        ) {
            BandwidthRates.ZERO
        } else {
            BandwidthRates(
                downloadBytesPerSecond = rate(bytesFromInternet, nextBytesFromInternet, elapsedNanos),
                uploadBytesPerSecond = rate(bytesToInternet, nextBytesToInternet, elapsedNanos),
            )
        }
        generation = nextGeneration
        bytesToInternet = nextBytesToInternet
        bytesFromInternet = nextBytesFromInternet
        sampledAtNanos = nowNanos
        return rates
    }

    private fun rate(previousBytes: Long, nextBytes: Long, elapsedNanos: Long): Double =
        (nextBytes - previousBytes).toDouble() * NANOS_PER_SECOND / elapsedNanos.toDouble()

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
