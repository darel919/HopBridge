package com.github.darel919.net2share.hotspot

import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler

internal class WifiDirectGroupOwnerCleanup(
    private val manager: WifiP2pManager?,
    private val callbackHandler: Handler,
    private val proofStore: WifiDirectGroupOwnerProofStore,
) {
    private var pendingReservation: WifiDirectGroupReservation? = null
    private var ownedReservation: WifiDirectGroupReservation? = null
    private var ownedProof: WifiDirectGroupOwnershipProof? = proofStore.read()
    private var ownedIdentity: WifiDirectGroupIdentity? = null
    private var creationCallbackPending: WifiDirectGroupReservation? = null
    private var creationAcceptedPending: WifiDirectGroupReservation? = null
    private var removalPending = false
    private var removalAwaitingVerification = false
    private var absenceRecheckPending = false
    private var cleanupGeneration = 0L
    private var cleanupPollCount = 0
    private var removeRequestCount = 0
    private var cleanupPollTask: Runnable? = null
    private var cleanupRequestTimeoutTask: Runnable? = null

    fun hasResources(): Boolean = pendingReservation != null || ownedProof != null || removalPending

    fun trackReservation(reservation: WifiDirectGroupReservation): Boolean {
        if (ownedProof != null || pendingReservation != null) return false
        val proof = WifiDirectGroupOwnershipProof.from(reservation) ?: return false
        if (!proofStore.write(proof)) return false
        pendingReservation = reservation
        ownedProof = proof
        creationCallbackPending = reservation
        creationAcceptedPending = null
        return true
    }

    fun creationFailed(reservation: WifiDirectGroupReservation) {
        if (ownedReservation !== reservation && pendingReservation === reservation) {
            creationCallbackPending = null
            creationAcceptedPending = null
            clearOwnership()
        }
    }

    fun creationCompleted(reservation: WifiDirectGroupReservation) {
        if (creationCallbackPending === reservation) {
            creationCallbackPending = null
            creationAcceptedPending = reservation
        }
    }

    fun confirmOwnership(reservation: WifiDirectGroupReservation, identity: WifiDirectGroupIdentity): Boolean {
        val proof = WifiDirectGroupOwnershipProof.from(reservation) ?: return false
        if (ownedProof?.hasSameCredentials(proof) != true ||
            (ownedReservation !== reservation && pendingReservation !== reservation)
        ) return false
        if (ownedReservation === reservation && ownedIdentity != null && ownedIdentity != identity) return false
        val verifiedProof = proof.copy(verified = true)
        if (ownedProof?.verified != true) {
            proofStore.write(verifiedProof)
            ownedProof = verifiedProof
        }
        pendingReservation = null
        ownedReservation = reservation
        ownedIdentity = identity
        creationCallbackPending = null
        creationAcceptedPending = null
        absenceRecheckPending = false
        return true
    }

    fun forget(reservation: WifiDirectGroupReservation) {
        if (ownedReservation === reservation || pendingReservation === reservation) clearOwnership()
    }

    fun stop(channel: WifiP2pManager.Channel): String? {
        val proof = ownedProof ?: return null
        beginRemoval(channel, pendingReservation ?: ownedReservation, proof, ownedIdentity)
        return "Android has not confirmed release of Wi-Fi Direct guest network ${proof.networkName}. Keep sharing stopped and tap Retry stop to check cleanup. Leave any group that does not match this exact reservation untouched."
    }

    fun channelLost() {
        cleanupGeneration += 1
        removalPending = false
        removalAwaitingVerification = false
        absenceRecheckPending = false
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
    }

    private fun beginRemoval(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        identity: WifiDirectGroupIdentity?,
    ) {
        if (ownedProof?.hasSameCredentials(proof) != true) return
        if (ownedReservation != null && ownedReservation !== reservation) return
        if (pendingReservation != null && pendingReservation !== reservation) return
        cleanupGeneration += 1
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
        removalPending = true
        removalAwaitingVerification = false
        absenceRecheckPending = false
        cleanupPollCount = 0
        removeRequestCount = 0
        ownedIdentity = identity ?: ownedIdentity
        inspectGroup(channel, reservation, proof, cleanupGeneration)
    }

    private fun inspectGroup(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        if (!isCurrent(reservation, proof, generation)) return
        val p2pManager = manager ?: run {
            finishRemovalAttempt(reservation, proof, generation)
            return
        }
        try {
            scheduleRequestTimeout(reservation, proof, generation)
            p2pManager.requestGroupInfo(channel) { group ->
                postGroupInfo(channel, reservation, proof, generation, group)
            }
        } catch (_: SecurityException) {
            absenceRecheckPending = false
            finishRemovalAttempt(reservation, proof, generation)
        } catch (_: RuntimeException) {
            absenceRecheckPending = false
            schedulePoll(channel, reservation, proof, generation)
        }
    }

    private fun postGroupInfo(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
        group: WifiP2pGroup?,
    ) {
        callbackHandler.post {
            if (!isCurrent(reservation, proof, generation)) return@post
            cancelRequestTimeout()
            val verification = WifiDirectGroupOwnerVerifier.verify(
                proof,
                ownedIdentity,
                group?.toObservation(),
            )
            handleGroupInfo(channel, reservation, proof, generation, verification)
        }
    }

    private fun handleGroupInfo(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
        verification: WifiDirectGroupOwnerVerification,
    ) {
        when (verification) {
            WifiDirectGroupOwnerVerification.Absent -> completeWhenCreationSettled(
                channel,
                reservation,
                proof,
                generation,
                groupWasAbsent = true,
            )
            WifiDirectGroupOwnerVerification.Different -> completeWhenCreationSettled(
                channel,
                reservation,
                proof,
                generation,
                groupWasAbsent = false,
            )
            WifiDirectGroupOwnerVerification.Unverifiable -> {
                absenceRecheckPending = false
                schedulePoll(channel, reservation, proof, generation)
            }
            is WifiDirectGroupOwnerVerification.Owned -> handleOwnedGroup(
                channel,
                reservation,
                proof,
                generation,
                verification.identity,
            )
        }
    }

    private fun completeWhenCreationSettled(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
        groupWasAbsent: Boolean,
    ) {
        if (reservation != null && creationCallbackPending === reservation) {
            absenceRecheckPending = false
            if (groupWasAbsent) schedulePoll(channel, reservation, proof, generation)
            else finishRemovalAttempt(reservation, proof, generation)
            return
        }
        val creationMayStillForm = reservation != null && creationAcceptedPending === reservation
        val restoredReservationMayStillForm = reservation == null && !proof.verified
        if (groupWasAbsent && (creationMayStillForm || restoredReservationMayStillForm)) {
            absenceRecheckPending = true
            schedulePoll(channel, reservation, proof, generation)
            return
        }
        completeRemoval(reservation, proof, generation)
    }

    private fun handleOwnedGroup(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
        identity: WifiDirectGroupIdentity,
    ) {
        if (reservation != null && !confirmOwnership(reservation, identity)) {
            finishRemovalAttempt(reservation, proof, generation)
            return
        }
        ownedIdentity = identity
        absenceRecheckPending = false
        if (removalAwaitingVerification) {
            verifyStillOwnedAfterRequest(channel, reservation, proof, generation)
        } else {
            removeGroup(channel, reservation, proof, generation)
        }
    }

    private fun verifyStillOwnedAfterRequest(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        removalAwaitingVerification = false
        if (removeRequestCount >= MAX_REMOVE_REQUESTS) {
            finishRemovalAttempt(reservation, proof, generation)
        } else {
            schedulePoll(channel, reservation, proof, generation)
        }
    }

    private fun schedulePoll(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        if (!isCurrent(reservation, proof, generation) || cleanupPollTask != null) return
        if (cleanupPollCount >= MAX_CLEANUP_POLLS) {
            if (absenceRecheckPending) completeRemoval(reservation, proof, generation)
            else finishRemovalAttempt(reservation, proof, generation)
            return
        }
        cleanupPollCount += 1
        cleanupPollTask = Runnable {
            cleanupPollTask = null
            inspectGroup(channel, reservation, proof, generation)
        }.also { callbackHandler.postDelayed(it, GROUP_INFO_POLL_MILLIS) }
    }

    private fun removeGroup(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        if (removeRequestCount >= MAX_REMOVE_REQUESTS) {
            finishRemovalAttempt(reservation, proof, generation)
            return
        }
        val p2pManager = manager ?: run {
            finishRemovalAttempt(reservation, proof, generation)
            return
        }
        removeRequestCount += 1
        removalAwaitingVerification = true
        try {
            scheduleRequestTimeout(reservation, proof, generation)
            p2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    callbackHandler.post {
                        if (!isCurrent(reservation, proof, generation)) return@post
                        cancelRequestTimeout()
                        inspectGroup(channel, reservation, proof, generation)
                    }
                }

                override fun onFailure(reason: Int) {
                    callbackHandler.post {
                        if (!isCurrent(reservation, proof, generation)) return@post
                        cancelRequestTimeout()
                        removalAwaitingVerification = false
                        if (removeRequestCount >= MAX_REMOVE_REQUESTS) {
                            finishRemovalAttempt(reservation, proof, generation)
                        } else {
                            schedulePoll(channel, reservation, proof, generation)
                        }
                    }
                }
            })
        } catch (_: SecurityException) {
            removalAwaitingVerification = false
            finishRemovalAttempt(reservation, proof, generation)
        } catch (_: RuntimeException) {
            removalAwaitingVerification = false
            if (removeRequestCount >= MAX_REMOVE_REQUESTS) {
                finishRemovalAttempt(reservation, proof, generation)
            } else {
                schedulePoll(channel, reservation, proof, generation)
            }
        }
    }

    private fun completeRemoval(
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        if (!isCurrent(reservation, proof, generation)) return
        if (!clearOwnership()) finishRemovalAttempt(reservation, proof, generation)
    }

    private fun finishRemovalAttempt(
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        if (!isCurrent(reservation, proof, generation)) return
        removalPending = false
        removalAwaitingVerification = false
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
    }

    private fun scheduleRequestTimeout(
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ) {
        cancelRequestTimeout()
        cleanupRequestTimeoutTask = Runnable {
            finishRemovalAttempt(reservation, proof, generation)
        }.also { callbackHandler.postDelayed(it, CLEANUP_REQUEST_TIMEOUT_MILLIS) }
    }

    private fun cancelRequestTimeout() {
        cleanupRequestTimeoutTask?.let(callbackHandler::removeCallbacks)
        cleanupRequestTimeoutTask = null
    }

    private fun isCurrent(
        reservation: WifiDirectGroupReservation?,
        proof: WifiDirectGroupOwnershipProof,
        generation: Long,
    ): Boolean = removalPending && cleanupGeneration == generation &&
        ownedProof?.hasSameCredentials(proof) == true &&
        (reservation == null || ownedReservation === reservation || pendingReservation === reservation)

    private fun clearOwnership(): Boolean {
        if (!proofStore.clear()) return false
        cleanupGeneration += 1
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
        pendingReservation = null
        ownedReservation = null
        ownedProof = null
        ownedIdentity = null
        creationCallbackPending = null
        creationAcceptedPending = null
        removalPending = false
        removalAwaitingVerification = false
        absenceRecheckPending = false
        cleanupPollCount = 0
        removeRequestCount = 0
        return true
    }

    private companion object {
        const val GROUP_INFO_POLL_MILLIS = 400L
        const val MAX_CLEANUP_POLLS = 50
        const val MAX_REMOVE_REQUESTS = 3
        const val CLEANUP_REQUEST_TIMEOUT_MILLIS = 5_000L
    }
}
