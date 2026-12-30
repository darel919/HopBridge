package com.github.darel919.net2share.hotspot

import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler

internal class WifiDirectGroupOwnerCleanup(
    private val manager: WifiP2pManager?,
    private val callbackHandler: Handler,
) {
    private var pendingReservation: WifiDirectGroupReservation? = null
    private var ownedReservation: WifiDirectGroupReservation? = null
    private var ownedIdentity: WifiDirectGroupIdentity? = null
    private var creationCallbackPending: WifiDirectGroupReservation? = null
    private var removalPending = false
    private var cleanupGeneration = 0L
    private var cleanupPollCount = 0
    private var cleanupPollTask: Runnable? = null
    private var cleanupRequestTimeoutTask: Runnable? = null

    fun hasResources(): Boolean = pendingReservation != null || ownedReservation != null || removalPending

    fun trackReservation(reservation: WifiDirectGroupReservation) {
        if (ownedReservation == null && pendingReservation == null) {
            pendingReservation = reservation
            creationCallbackPending = reservation
        }
    }

    fun creationFailed(reservation: WifiDirectGroupReservation) {
        if (ownedReservation != reservation && pendingReservation == reservation) clear()
    }

    fun creationCompleted(reservation: WifiDirectGroupReservation) {
        if (creationCallbackPending == reservation) creationCallbackPending = null
    }

    fun confirmOwnership(reservation: WifiDirectGroupReservation, identity: WifiDirectGroupIdentity): Boolean {
        if (ownedReservation != reservation && pendingReservation != reservation) return false
        if (ownedReservation == reservation && ownedIdentity != null && ownedIdentity != identity) return false
        pendingReservation = null
        ownedReservation = reservation
        ownedIdentity = identity
        creationCallbackPending = null
        return true
    }

    fun forget(reservation: WifiDirectGroupReservation) {
        if (ownedReservation == reservation || pendingReservation == reservation) clear()
    }

    fun stop(channel: WifiP2pManager.Channel): String? {
        val reservation = ownedReservation ?: pendingReservation ?: return null
        beginRemoval(channel, reservation, ownedIdentity)
        return "Android has not confirmed release of Wi-Fi Direct guest network ${reservation.networkName}. Keep sharing stopped and tap Retry stop to recheck. Leave any group you cannot identify as this reservation untouched."
    }

    fun channelLost() {
        cleanupGeneration += 1
        removalPending = false
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
    }

    private fun beginRemoval(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation,
        identity: WifiDirectGroupIdentity?,
    ) {
        if (ownedReservation != null && ownedReservation != reservation) return
        if (pendingReservation != null && pendingReservation != reservation) return
        if (pendingReservation == null && ownedReservation == null) pendingReservation = reservation
        if (identity != null) ownedIdentity = identity
        cleanupGeneration += 1
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
        removalPending = true
        cleanupPollCount = 0
        inspectGroup(channel, reservation, cleanupGeneration)
    }

    private fun inspectGroup(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation,
        generation: Long,
    ) {
        if (!isCurrent(reservation, generation)) return
        val p2pManager = manager ?: run {
            finishRemovalAttempt(reservation, generation)
            return
        }
        try {
            scheduleRequestTimeout(reservation, generation)
            p2pManager.requestGroupInfo(channel) { group ->
                callbackHandler.post {
                    if (!isCurrent(reservation, generation)) return@post
                    cancelRequestTimeout()
                    if (group == null) {
                        if (ownedReservation == reservation && ownedIdentity != null) clear()
                        else schedulePoll(
                            channel,
                            reservation,
                            generation,
                            clearWhenExhausted = creationCallbackPending != reservation,
                        )
                        return@post
                    }
                    if (group.isGroupOwner && !reservation.credentialsAreReadable(group)) {
                        schedulePoll(channel, reservation, generation, clearWhenExhausted = false)
                        return@post
                    }
                    if (!reservation.matches(group)) {
                        if (creationCallbackPending == reservation) finishRemovalAttempt(reservation, generation)
                        else clear()
                        return@post
                    }
                    val identity = WifiDirectGroupIdentity.from(group) ?: run {
                        schedulePoll(channel, reservation, generation, clearWhenExhausted = false)
                        return@post
                    }
                    val expectedIdentity = ownedIdentity
                    if (expectedIdentity != null && expectedIdentity != identity) {
                        finishRemovalAttempt(reservation, generation)
                        return@post
                    }
                    if (!confirmOwnership(reservation, identity)) {
                        finishRemovalAttempt(reservation, generation)
                        return@post
                    }
                    removeGroup(channel, reservation, identity, generation)
                }
            }
        } catch (failure: SecurityException) {
            finishRemovalAttempt(reservation, generation)
        } catch (failure: RuntimeException) {
            finishRemovalAttempt(reservation, generation)
        }
    }

    private fun schedulePoll(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation,
        generation: Long,
        clearWhenExhausted: Boolean,
    ) {
        if (cleanupPollTask != null) return
        if (cleanupPollCount >= MAX_CLEANUP_POLLS) {
            if (clearWhenExhausted) clear() else finishRemovalAttempt(reservation, generation)
            return
        }
        cleanupPollCount += 1
        cleanupPollTask = Runnable {
            cleanupPollTask = null
            inspectGroup(channel, reservation, generation)
        }.also { callbackHandler.postDelayed(it, GROUP_INFO_POLL_MILLIS) }
    }

    private fun finishRemovalAttempt(reservation: WifiDirectGroupReservation, generation: Long) {
        if (!isCurrent(reservation, generation)) return
        removalPending = false
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
    }

    private fun scheduleRequestTimeout(reservation: WifiDirectGroupReservation, generation: Long) {
        cancelRequestTimeout()
        cleanupRequestTimeoutTask = Runnable {
            finishRemovalAttempt(reservation, generation)
        }.also { callbackHandler.postDelayed(it, CLEANUP_REQUEST_TIMEOUT_MILLIS) }
    }

    private fun cancelRequestTimeout() {
        cleanupRequestTimeoutTask?.let(callbackHandler::removeCallbacks)
        cleanupRequestTimeoutTask = null
    }

    private fun removeGroup(
        channel: WifiP2pManager.Channel,
        reservation: WifiDirectGroupReservation,
        identity: WifiDirectGroupIdentity,
        generation: Long,
    ) {
        val p2pManager = manager ?: run {
            finishRemovalAttempt(reservation, generation)
            return
        }
        try {
            scheduleRequestTimeout(reservation, generation)
            p2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    callbackHandler.post {
                        if (!isCurrent(reservation, generation)) return@post
                        cancelRequestTimeout()
                        if (ownedIdentity == identity) clear()
                        else finishRemovalAttempt(reservation, generation)
                    }
                }

                override fun onFailure(reason: Int) {
                    callbackHandler.post {
                        if (!isCurrent(reservation, generation)) return@post
                        finishRemovalAttempt(reservation, generation)
                    }
                }
            })
        } catch (failure: RuntimeException) {
            finishRemovalAttempt(reservation, generation)
        }
    }

    private fun isCurrent(reservation: WifiDirectGroupReservation, generation: Long): Boolean =
        removalPending && cleanupGeneration == generation &&
            (ownedReservation == reservation || pendingReservation == reservation)

    private fun clear() {
        cleanupGeneration += 1
        cleanupPollTask?.let(callbackHandler::removeCallbacks)
        cleanupPollTask = null
        cancelRequestTimeout()
        pendingReservation = null
        ownedReservation = null
        ownedIdentity = null
        creationCallbackPending = null
        removalPending = false
        cleanupPollCount = 0
    }

    private companion object {
        const val GROUP_INFO_POLL_MILLIS = 400L
        const val MAX_CLEANUP_POLLS = 50
        const val CLEANUP_REQUEST_TIMEOUT_MILLIS = 5_000L
    }
}
