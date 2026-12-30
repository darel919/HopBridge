package com.github.darel919.net2share.proxy

import java.net.InetAddress
import java.security.MessageDigest
import java.util.LinkedHashMap

internal const val PROXY_AUTH_RETRY_AFTER_SECONDS = 30

internal sealed interface PeerAccessDecision {
    data object Denied : PeerAccessDecision
    data object PendingApproval : PeerAccessDecision
    data object Approved : PeerAccessDecision
    data object PeerNotAllowed : PeerAccessDecision
    data object RateLimited : PeerAccessDecision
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
    private val failedCredentialAttempts = LinkedHashMap<List<Byte>, FailedCredentialAttempts>(16, 0.75f, true)

    @Synchronized
    fun authorize(peer: InetAddress, token: String?): PeerAccessDecision {
        expireIfNeeded()
        val address = peer.address
        val peerKey = address.toList()
        val now = nowMillis()
        if (isCredentialRateLimited(peerKey, now)) return PeerAccessDecision.RateLimited
        if (!matchesToken(token)) {
            return if (recordFailedCredential(peerKey, now)) PeerAccessDecision.RateLimited else PeerAccessDecision.Denied
        }
        failedCredentialAttempts.remove(peerKey)
        val approved = approvedPeer
        if (approved != null) {
            return if (approved.contentEquals(address)) {
                activeApprovedConnections += 1
                approvedPeerConnected = true
                approvedUntil = nowMillis() + approvalLeaseMillis
                PeerAccessDecision.Approved
            } else {
                PeerAccessDecision.PeerNotAllowed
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
            PeerAccessDecision.PeerNotAllowed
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
        failedCredentialAttempts.clear()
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

    private fun isCredentialRateLimited(peer: List<Byte>, now: Long): Boolean {
        val attempts = failedCredentialAttempts[peer] ?: return false
        if (attempts.blockedUntil > now) return true
        if (attempts.blockedUntil != 0L || now - attempts.windowStartedAt >= AUTH_FAILURE_WINDOW_MILLIS) {
            failedCredentialAttempts.remove(peer)
        }
        return false
    }

    private fun recordFailedCredential(peer: List<Byte>, now: Long): Boolean {
        val attempts = failedCredentialAttempts[peer]?.takeIf {
            now - it.windowStartedAt < AUTH_FAILURE_WINDOW_MILLIS
        } ?: FailedCredentialAttempts(now).also {
            if (peer !in failedCredentialAttempts && failedCredentialAttempts.size >= MAX_TRACKED_FAILED_PEERS) {
                failedCredentialAttempts.entries.iterator().apply { next(); remove() }
            }
            failedCredentialAttempts[peer] = it
        }
        attempts.failures += 1
        if (attempts.failures < MAX_AUTH_FAILURES) return false
        attempts.blockedUntil = now + PROXY_AUTH_RETRY_AFTER_SECONDS * 1_000L
        return true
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

    private data class FailedCredentialAttempts(
        val windowStartedAt: Long,
        var failures: Int = 0,
        var blockedUntil: Long = 0L,
    )

    private companion object {
        const val AUTH_FAILURE_WINDOW_MILLIS = 60_000L
        const val MAX_AUTH_FAILURES = 5
        const val MAX_TRACKED_FAILED_PEERS = 64
    }
}

internal data class PeerAccessState(
    val approvalPending: Boolean,
    val peerApproved: Boolean,
    val pendingAgeMillis: Long? = null,
)
