package com.github.darel919.hopbridge.proxy.masque

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MasqueProxyByteBudgetTest {
    @Test
    fun reservationsShareTheRemainingBudgetAndRefundFailedWrites() {
        val generation = MasqueGeneration(52)
        val peer = InetAddress.getByName("192.0.2.10")
        val target = MasqueResolvedTarget(generation, "example.test", InetAddress.getByName("8.8.8.8"), 53)
        val remaining = AtomicLong(5)
        val toInternet = AtomicLong(0)
        val fromInternet = AtomicLong(0)
        val limitEvents = AtomicInteger()
        val recorded = mutableListOf<String>()
        val budget = MasqueProxyByteBudget(
            byteLimit = 5,
            remainingBytes = remaining,
            bytesToInternet = toInternet,
            bytesFromInternet = fromInternet,
            isTrafficAllowed = { true },
            onGuestBytes = { address, destination, bytes -> recorded += "$address $destination $bytes" },
            onByteLimit = { limitEvents.incrementAndGet() },
        )

        val failedWrite = checkNotNull(budget.reserve(peer, target, MasqueDirection.CLIENT_TO_NETWORK, 4))
        assertEquals(1, remaining.get())
        failedWrite.close()
        failedWrite.close()
        assertEquals(5, remaining.get())

        val outbound = checkNotNull(budget.reserve(peer, target, MasqueDirection.CLIENT_TO_NETWORK, 3))
        outbound.commit()
        outbound.close()
        assertEquals(2, remaining.get())
        assertEquals(3, toInternet.get())
        assertEquals(0, fromInternet.get())

        assertNull(budget.reserve(peer, target, MasqueDirection.NETWORK_TO_CLIENT, 3))
        assertEquals(2, remaining.get())
        assertEquals(0, limitEvents.get())

        val inbound = checkNotNull(budget.reserve(peer, target, MasqueDirection.NETWORK_TO_CLIENT, 2))
        inbound.commit()
        inbound.close()
        assertEquals(0, remaining.get())
        assertEquals(3, toInternet.get())
        assertEquals(2, fromInternet.get())
        assertEquals(1, limitEvents.get())
        assertEquals(
            listOf("192.0.2.10 example.test:53 3", "192.0.2.10 example.test:53 2"),
            recorded,
        )
    }
}
