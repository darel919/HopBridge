package com.github.darel919.net2share.proxy

import java.net.InetAddress
import java.security.MessageDigest

internal sealed interface PeerAccessDecision {
    data object Denied : PeerAccessDecision
    data object PendingApproval : PeerAccessDecision
    data object Approved : PeerAccessDecision
}

internal class PeerAccessController(
    sessionToken: String,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val approvalLeaseMillis: Long = 5 * 60 * 1000L,
    private val pendingLeaseMillis: Long = 60 * 1000L,
) {
    private val sessionTokenBytes = sessionToken.toByteArray(Charsets.UTF_8)
    private var pendingPeer: ByteArray? = null
    private var pendingUntil = 0L
    private var pendingSince = 0L
    private var approvedPeer: ByteArray? = null
    private var approvedUntil = 0L
    private var activeApprovedConnections = 0
    private var approvedPeerConnected = false

    @Synchronized
    fun authorize(peer: InetAddress, token: String?): PeerAccessDecision {
        expireIfNeeded()
        if (!matchesToken(token)) return PeerAccessDecision.Denied
        val address = peer.address
        val approved = approvedPeer
        if (approved != null) {
            return if (approved.contentEquals(address)) {
                activeApprovedConnections += 1
                approvedPeerConnected = true
                approvedUntil = nowMillis() + approvalLeaseMillis
                PeerAccessDecision.Approved
            } else {
                PeerAccessDecision.Denied
            }
        }
        val pending = pendingPeer
        if (pending == null) {
            pendingPeer = address.copyOf()
            pendingSince = nowMillis()
            pendingUntil = pendingSince + pendingLeaseMillis
        }
        return if (pendingPeer?.contentEquals(address) == true) {
            PeerAccessDecision.PendingApproval
        } else {
            PeerAccessDecision.Denied
        }
    }

    @Synchronized
    fun approvePending(): Boolean {
        expireIfNeeded()
        val pending = pendingPeer ?: return false
        approvedPeer = pending.copyOf()
        approvedUntil = nowMillis() + approvalLeaseMillis
        activeApprovedConnections = 0
        approvedPeerConnected = false
        clearPending()
        return true
    }

    @Synchronized
    fun rejectPending(): Boolean {
        expireIfNeeded()
        if (pendingPeer == null) return false
        clearPending()
        return true
    }

    @Synchronized
    fun state(): PeerAccessState {
        expireIfNeeded()
        val age = pendingSince.takeIf { pendingPeer != null }?.let { (nowMillis() - it).coerceAtLeast(0L) }
        return PeerAccessState(pendingPeer != null, approvedPeer != null, age)
    }

    @Synchronized
    fun complete(peer: InetAddress) {
        if (approvedPeer?.contentEquals(peer.address) != true) return
        activeApprovedConnections = (activeApprovedConnections - 1).coerceAtLeast(0)
        if (activeApprovedConnections == 0 && approvedPeerConnected) clearApproved()
    }

    @Synchronized
    fun clear() {
        sessionTokenBytes.fill(0)
        pendingPeer?.fill(0)
        approvedPeer?.fill(0)
        pendingPeer = null
        approvedPeer = null
        activeApprovedConnections = 0
        approvedPeerConnected = false
        pendingUntil = 0
        pendingSince = 0
        approvedUntil = 0
    }

    private fun matchesToken(token: String?): Boolean {
        if (token == null) return false
        return MessageDigest.isEqual(sessionTokenBytes, token.toByteArray(Charsets.UTF_8))
    }

    private fun expireIfNeeded() {
        val now = nowMillis()
        if (pendingPeer != null && now > pendingUntil) clearPending()
        if (approvedPeer != null && activeApprovedConnections == 0 && now > approvedUntil) clearApproved()
    }

    private fun clearPending() {
        pendingPeer?.fill(0)
        pendingPeer = null
        pendingUntil = 0
        pendingSince = 0
    }

    private fun clearApproved() {
        approvedPeer?.fill(0)
        approvedPeer = null
        approvedUntil = 0
        activeApprovedConnections = 0
        approvedPeerConnected = false
    }
}

internal data class PeerAccessState(
    val approvalPending: Boolean,
    val peerApproved: Boolean,
    val pendingAgeMillis: Long? = null,
)
