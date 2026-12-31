package com.github.darel919.hopbridge.proxy.masque

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class MasqueProxyByteBudget(
    private val byteLimit: Long?,
    private val remainingBytes: AtomicLong,
    private val bytesToInternet: AtomicLong,
    private val bytesFromInternet: AtomicLong,
    private val isTrafficAllowed: () -> Boolean,
    private val onGuestBytes: (String, String, Int) -> Unit,
    private val onByteLimit: () -> Unit,
) {
    fun reserve(
        peer: InetAddress,
        target: MasqueResolvedTarget,
        direction: MasqueDirection,
        payloadBytes: Int,
    ): MasquePayloadReservation? {
        if (payloadBytes <= 0 || !isTrafficAllowed()) return null
        if (!reserveExactBytes(payloadBytes)) {
            if (byteLimit != null && remainingBytes.get() == 0L) onByteLimit()
            return null
        }
        return Reservation(peer, target, direction, payloadBytes)
    }

    private fun reserveExactBytes(requested: Int): Boolean {
        if (byteLimit == null) return true
        val amount = requested.toLong()
        while (true) {
            val remaining = remainingBytes.get()
            if (remaining < amount) return false
            if (remainingBytes.compareAndSet(remaining, remaining - amount)) return true
        }
    }

    private inner class Reservation(
        private val peer: InetAddress,
        private val target: MasqueResolvedTarget,
        private val direction: MasqueDirection,
        private val payloadBytes: Int,
    ) : MasquePayloadReservation {
        private val state = AtomicInteger(RESERVED)

        override fun commit() {
            if (!state.compareAndSet(RESERVED, COMMITTED)) return
            if (direction == MasqueDirection.CLIENT_TO_NETWORK) {
                bytesToInternet.addAndGet(payloadBytes.toLong())
            } else {
                bytesFromInternet.addAndGet(payloadBytes.toLong())
            }
            onGuestBytes(peer.hostAddress ?: "unknown", destination(target.host, target.port), payloadBytes)
            if (byteLimit != null && remainingBytes.get() == 0L) onByteLimit()
        }

        override fun close() {
            if (state.compareAndSet(RESERVED, RELEASED) && byteLimit != null) {
                remainingBytes.addAndGet(payloadBytes.toLong())
            }
        }
    }

    private fun destination(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private companion object {
        const val RESERVED = 0
        const val COMMITTED = 1
        const val RELEASED = 2
    }
}
