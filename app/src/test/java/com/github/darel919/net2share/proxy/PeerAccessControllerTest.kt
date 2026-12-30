package com.github.darel919.net2share.proxy

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerAccessControllerTest {
    @Test
    fun defaultModeAllowsDifferentGuestAddressesWithoutApproval() {
        val access = PeerAccessController(requireGuestApproval = false)
        val first = InetAddress.getByName("192.168.44.2")
        val second = InetAddress.getByName("192.168.44.3")

        assertEquals(PeerAccessDecision.Allowed, access.authorize(first))
        assertEquals(PeerAccessDecision.Allowed, access.authorize(second))
        assertFalse(access.state().requireGuestApproval)
        assertFalse(access.state().approvalPending)
        assertFalse(access.state().peerApproved)
    }

    @Test
    fun manualApprovalAllowsOnlyThePendingGuestAndResetsAfterDisconnect() {
        var now = 100L
        val access = PeerAccessController(
            requireGuestApproval = true,
            nowMillis = { now },
            approvalLeaseMillis = 5_000L,
            pendingLeaseMillis = 1_000L,
        )
        val first = InetAddress.getByName("192.168.44.2")
        val second = InetAddress.getByName("192.168.44.3")

        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(first))
        assertEquals(PeerAccessDecision.PeerNotAllowed, access.authorize(second))
        assertEquals(0L, access.state().pendingAgeMillis)
        now += 75L
        assertEquals(75L, access.state().pendingAgeMillis)
        assertTrue(access.approvePending())
        assertEquals(PeerAccessDecision.Approved, access.authorize(first))
        assertEquals(PeerAccessDecision.PeerNotAllowed, access.authorize(second))

        access.complete(first)

        assertFalse(access.state().peerApproved)
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(first))
    }

    @Test
    fun expiresUnapprovedGuestRequest() {
        var now = 10L
        val access = PeerAccessController(requireGuestApproval = true, nowMillis = { now }, pendingLeaseMillis = 200L)
        val peer = InetAddress.getByName("192.168.44.8")

        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(peer))
        now += 201L

        assertFalse(access.state().approvalPending)
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(peer))
    }
}
