package com.github.darel919.net2share.proxy

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerAccessControllerTest {
    @Test
    fun requiresTokenAndOneFreshApprovalPerDisconnectedPeer() {
        var now = 100L
        val access = PeerAccessController("session-token", { now }, approvalLeaseMillis = 5_000L, pendingLeaseMillis = 1_000L)
        val first = InetAddress.getByName("192.168.44.2")
        val second = InetAddress.getByName("192.168.44.3")

        assertEquals(PeerAccessDecision.Denied, access.authorize(first, "wrong-token"))
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(first, "session-token"))
        assertEquals(PeerAccessDecision.PeerNotAllowed, access.authorize(second, "session-token"))
        assertEquals(0L, access.state().pendingAgeMillis)
        now += 75L
        assertEquals(75L, access.state().pendingAgeMillis)
        assertTrue(access.approvePending())
        assertEquals(PeerAccessDecision.Approved, access.authorize(first, "session-token"))
        assertEquals(PeerAccessDecision.PeerNotAllowed, access.authorize(second, "session-token"))

        access.complete(first)

        assertFalse(access.state().peerApproved)
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(first, "session-token"))
    }

    @Test
    fun expiresUnapprovedRequest() {
        var now = 10L
        val access = PeerAccessController("token", { now }, pendingLeaseMillis = 200L)
        val peer = InetAddress.getByName("192.168.44.8")

        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(peer, "token"))
        now += 201L

        assertFalse(access.state().approvalPending)
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(peer, "token"))
    }

    @Test
    fun rateLimitsRepeatedInvalidCredentialsWithoutDelayingRequests() {
        var now = 10L
        val access = PeerAccessController("12345678", { now })
        val peer = InetAddress.getByName("192.168.44.9")

        repeat(4) {
            assertEquals(PeerAccessDecision.Denied, access.authorize(peer, "wrong"))
        }
        assertEquals(PeerAccessDecision.RateLimited, access.authorize(peer, "wrong"))
        assertEquals(PeerAccessDecision.RateLimited, access.authorize(peer, "12345678"))

        now += PROXY_AUTH_RETRY_AFTER_SECONDS * 1_000L
        assertEquals(PeerAccessDecision.PendingApproval, access.authorize(peer, "12345678"))
    }
}
