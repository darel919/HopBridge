package com.github.darel919.net2share.hotspot

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler

internal class WifiDirectGroupOwnerAdapter(
    private val context: Context,
    private val manager: WifiP2pManager?,
    private val wifiManager: WifiManager,
    private val connectivityManager: ConnectivityManager,
    private val callbackHandler: Handler,
) {
    private val credentialsStore = WifiDirectGroupCredentialsStore(context)
    private val cleanup = WifiDirectGroupOwnerCleanup(
        manager,
        callbackHandler,
        WifiDirectGroupOwnerProofStore(context),
    )
    private var channel: WifiP2pManager.Channel? = null
    private var channelGeneration = 0L
    private var requestGeneration = 0L
    private var operation: StartOperation? = null

    fun isAvailable(): Boolean = manager != null && runCatching { wifiManager.isP2pSupported }.getOrDefault(false)

    fun start(
        requiredWifiNetworks: Set<Network>,
        onEvent: (LocalHotspotEvent) -> Unit,
    ): Boolean {
        if (!isAvailable()) {
            onEvent(LocalHotspotEvent.Failed(
                "Android reports that Wi-Fi and hotspot cannot run together, and this device does not expose Wi-Fi Direct. Keep the current Wi-Fi connection and use a device that supports Wi-Fi Direct guest access.",
            ))
            return true
        }
        if (requiredWifiNetworks.isEmpty() || !UplinkSelector.wifiNetworks(connectivityManager).containsAll(requiredWifiNetworks)) {
            onEvent(LocalHotspotEvent.Failed(
                "The Wi-Fi connection needed for this guest session is no longer available. Reconnect to Wi-Fi and start again; mobile data will not replace it.",
            ))
            return true
        }
        if (hasOwnedResources()) return false
        val currentChannel = ensureChannel()
        if (currentChannel == null) {
            onEvent(LocalHotspotEvent.Failed("Android could not open Wi-Fi Direct. Keep Wi-Fi connected and try again."))
            return true
        }
        val requestId = ++requestGeneration
        val nextOperation = StartOperation(
            generation = requestId,
            requiredWifiNetworks = requiredWifiNetworks,
            onEvent = onEvent,
        )
        operation = nextOperation
        registerWifiMonitor(nextOperation)
        if (!isCurrent(nextOperation)) return true
        scheduleTimeout(nextOperation)
        credentialsStore.getOrCreateAsync { result ->
            if (!isCurrent(nextOperation)) return@getOrCreateAsync
            when (result) {
                is WifiDirectGroupCredentialsResult.Ready -> {
                    nextOperation.reservation = WifiDirectGroupReservation.from(result.credentials)
                    checkNoExistingGroup(nextOperation, currentChannel)
                }
                WifiDirectGroupCredentialsResult.Unavailable -> fail(
                    nextOperation,
                    "Android could not securely read or save the stable Wi-Fi Direct credentials. No guest group was created. Check device storage and Android Keystore, then retry.",
                )
            }
        }
        return true
    }

    private fun checkNoExistingGroup(current: StartOperation, currentChannel: WifiP2pManager.Channel) {
        try {
            manager?.requestGroupInfo(currentChannel) { group ->
                callbackHandler.post {
                    if (!isCurrent(current)) return@post
                    if (group != null) {
                        fail(
                            current,
                            "A Wi-Fi Direct group is already active. Disconnect it in Android's Wi-Fi Direct settings, or stop it in the app that started it, then retry. net2share left it unchanged.",
                        )
                    } else {
                        createGroup(current, currentChannel)
                    }
                }
            }
        } catch (failure: SecurityException) {
            fail(current, "Android denied Wi-Fi Direct access. Check precise location permission and Location Services.")
        } catch (failure: RuntimeException) {
            fail(current, "Android could not check for an existing Wi-Fi Direct group. Stop any active group and retry.")
        }
    }

    fun stop(): String? {
        operation?.let { current ->
            requestGeneration += 1
            operation = null
            cancelOperation(current)
        }
        if (!cleanup.hasResources()) return null
        val currentChannel = ensureChannel()
            ?: return "Android could not reconnect to Wi-Fi Direct to release its guest group. Keep this session open and tap Retry stop again."
        return cleanup.stop(currentChannel)
    }

    fun hasOwnedResources(): Boolean =
        operation != null || cleanup.hasResources()

    private fun createGroup(current: StartOperation, currentChannel: WifiP2pManager.Channel) {
        val reservation = current.reservation ?: return
        val p2pManager = manager ?: run {
            fail(current, "Wi-Fi Direct became unavailable before group creation.")
            return
        }
        if (!cleanup.trackReservation(reservation)) {
            fail(current, "Android could not safely record ownership of the reserved Wi-Fi Direct group. Startup was canceled.")
            return
        }
        try {
            p2pManager.createGroup(currentChannel, reservation.toConfig(), object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    callbackHandler.post {
                        val canceled = !isCurrent(current)
                        cleanup.creationCompleted(reservation)
                        if (canceled) {
                            cleanup.stop(currentChannel)
                            return@post
                        }
                        inspectGroup(current, currentChannel)
                    }
                }

                override fun onFailure(reason: Int) {
                    callbackHandler.post {
                        cleanup.creationFailed(reservation)
                        if (isCurrent(current)) fail(current, createFailure(reason))
                    }
                }
            })
        } catch (failure: SecurityException) {
            cleanup.creationFailed(reservation)
            fail(current, "Android denied Wi-Fi Direct access. Check precise location permission and Location Services.")
        } catch (failure: RuntimeException) {
            cleanup.creationFailed(reservation)
            fail(current, "Android could not create a Wi-Fi Direct guest group. Keep Wi-Fi connected and check whether another group is active.")
        }
    }

    private fun inspectGroup(current: StartOperation, currentChannel: WifiP2pManager.Channel) {
        if (!isCurrent(current)) return
        val reservation = current.reservation ?: return
        val p2pManager = manager ?: run {
            fail(current, "Wi-Fi Direct became unavailable while the guest group was starting.")
            return
        }
        try {
            p2pManager.requestGroupInfo(currentChannel) { group ->
                callbackHandler.post {
                    if (!isCurrent(current)) return@post
                    if (group == null) {
                        scheduleGroupPoll(current, currentChannel)
                    } else if (group.isGroupOwner && !reservation.credentialsAreReadable(group)) {
                        scheduleGroupPoll(current, currentChannel)
                    } else if (!reservation.matches(group)) {
                        failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                    } else {
                        val identity = WifiDirectGroupIdentity.from(group)
                        if (identity == null) {
                            scheduleGroupPoll(current, currentChannel)
                            return@post
                        }
                        val expectedIdentity = current.identity
                        if (expectedIdentity != null && expectedIdentity != identity) {
                            failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                            return@post
                        }
                        current.identity = identity
                        if (!cleanup.confirmOwnership(reservation, identity)) {
                            failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                            return@post
                        }
                        requestConnectionInfo(current, currentChannel, group)
                    }
                }
            }
        } catch (failure: SecurityException) {
            fail(current, "Android denied access to the Wi-Fi Direct group details. Check precise location permission and Location Services.")
        } catch (failure: RuntimeException) {
            scheduleGroupPoll(current, currentChannel)
        }
    }

    private fun requestConnectionInfo(
        current: StartOperation,
        currentChannel: WifiP2pManager.Channel,
        group: WifiP2pGroup,
    ) {
        val reservation = current.reservation ?: return
        val expectedIdentity = WifiDirectGroupIdentity.from(group)
        if (!reservation.matches(group) || expectedIdentity == null || current.identity != expectedIdentity) {
            failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
            return
        }
        try {
            manager?.requestConnectionInfo(currentChannel) { connectionInfo ->
                callbackHandler.post {
                    if (!isCurrent(current)) return@post
                    verifyGroupBeforeReady(current, currentChannel, connectionInfo)
                }
            }
        } catch (failure: SecurityException) {
            fail(current, "Android denied access to Wi-Fi Direct connection details. Check precise location permission and Location Services.")
        } catch (failure: RuntimeException) {
            scheduleGroupPoll(current, currentChannel)
        }
    }

    private fun verifyGroupBeforeReady(
        current: StartOperation,
        currentChannel: WifiP2pManager.Channel,
        connectionInfo: WifiP2pInfo?,
    ) {
        val reservation = current.reservation ?: return
        val p2pManager = manager ?: run {
            fail(current, "Wi-Fi Direct became unavailable while the guest group was starting.")
            return
        }
        try {
            p2pManager.requestGroupInfo(currentChannel) { group ->
                callbackHandler.post {
                    if (!isCurrent(current)) return@post
                    if (group == null) {
                        scheduleGroupPoll(current, currentChannel)
                        return@post
                    }
                    if (group.isGroupOwner && !reservation.credentialsAreReadable(group)) {
                        scheduleGroupPoll(current, currentChannel)
                        return@post
                    }
                    val identity = WifiDirectGroupIdentity.from(group)
                    if (!reservation.matches(group) || identity == null || identity != current.identity) {
                        failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                        return@post
                    }
                    if (!readyEvent(current, group, connectionInfo)) scheduleGroupPoll(current, currentChannel)
                }
            }
        } catch (failure: SecurityException) {
            fail(current, "Android denied access to the Wi-Fi Direct group details. Check precise location permission and Location Services.")
        } catch (failure: RuntimeException) {
            scheduleGroupPoll(current, currentChannel)
        }
    }

    private fun readyEvent(
        current: StartOperation,
        group: WifiP2pGroup,
        connectionInfo: WifiP2pInfo?,
    ): Boolean {
        val reservation = current.reservation ?: return false
        val identity = WifiDirectGroupIdentity.from(group)
        if (!reservation.matches(group) || identity == null || identity != current.identity) {
            failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
            return true
        }
        return when (val details = WifiDirectGroupOwnerDetailsResolver.resolve(connectivityManager, group, connectionInfo)) {
            WifiDirectGroupOwnerDetails.NotReady -> false
            WifiDirectGroupOwnerDetails.InvalidCredentials -> {
                fail(current, "Android did not provide protected, usable Wi-Fi Direct credentials. net2share is releasing the group.")
                true
            }
            is WifiDirectGroupOwnerDetails.Ready -> {
                if (details.identity != current.identity || details.ssid != reservation.networkName ||
                    details.passphrase != reservation.passphrase
                ) {
                    failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                } else if (!current.requiredWifiNetworks.all { it in UplinkSelector.wifiNetworks(connectivityManager) }) {
                    fail(current, "The existing Wi-Fi connection was lost while the guest group was starting. net2share is releasing the group; mobile data will not replace it.")
                } else {
                    current.identity = details.identity
                    if (!cleanup.confirmOwnership(reservation, details.identity)) {
                        failWithoutRemoving(current, "The Wi-Fi Direct group changed during startup. net2share left it unchanged.")
                    } else {
                        markReady(current)
                        current.onEvent(
                            LocalHotspotEvent.Ready(
                                ssid = details.ssid,
                                passphrase = details.passphrase,
                                accessMode = HotspotAccessMode.WifiDirectGroupOwner,
                                binding = details.binding,
                                localAddresses = details.localAddresses,
                            ),
                        )
                    }
                }
                true
            }
        }
    }

    private fun markReady(current: StartOperation) {
        current.pollTask?.let(callbackHandler::removeCallbacks)
        current.pollTask = null
        current.timeoutTask?.let(callbackHandler::removeCallbacks)
        current.timeoutTask = null
    }

    private fun scheduleGroupPoll(current: StartOperation, currentChannel: WifiP2pManager.Channel) {
        if (!isCurrent(current) || current.pollTask != null) return
        current.pollTask = Runnable {
            current.pollTask = null
            inspectGroup(current, currentChannel)
        }.also { callbackHandler.postDelayed(it, GROUP_INFO_POLL_MILLIS) }
    }

    private fun scheduleTimeout(current: StartOperation) {
        current.timeoutTask = Runnable {
            if (isCurrent(current)) {
                fail(current, "Android did not expose the Wi-Fi Direct group credentials and owner address in time. Startup was canceled, and net2share is checking the reserved group before retrying.")
            }
        }.also { callbackHandler.postDelayed(it, START_TIMEOUT_MILLIS) }
    }

    private fun registerWifiMonitor(current: StartOperation) {
        val monitor = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (network in current.requiredWifiNetworks) {
                    callbackHandler.post {
                        if (isCurrent(current)) {
                            fail(current, "The existing Wi-Fi connection was lost during the guest session. net2share is releasing the Wi-Fi Direct group; mobile data will not replace it.")
                        }
                    }
                }
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network in current.requiredWifiNetworks && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    callbackHandler.post {
                        if (isCurrent(current)) {
                            fail(current, "The existing Wi-Fi connection changed during the guest session. net2share is releasing the Wi-Fi Direct group.")
                        }
                    }
                }
            }
        }
        try {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                monitor,
                callbackHandler,
            )
            current.wifiMonitor = monitor
        } catch (failure: RuntimeException) {
            fail(current, "Android could not monitor the existing Wi-Fi connection. Wi-Fi Direct startup was canceled to protect the uplink.")
        }
    }

    private fun fail(current: StartOperation, message: String) {
        if (!isCurrent(current)) return
        clearOperation(current)
        current.onEvent(LocalHotspotEvent.Failed(message))
    }

    private fun failWithoutRemoving(current: StartOperation, message: String) {
        current.reservation?.let(cleanup::forget)
        clearOperation(current)
        current.onEvent(LocalHotspotEvent.Failed(message))
    }

    private fun clearOperation(current: StartOperation) {
        operation = null
        cancelOperation(current)
    }

    private fun cancelOperation(current: StartOperation) {
        current.pollTask?.let(callbackHandler::removeCallbacks)
        current.timeoutTask?.let(callbackHandler::removeCallbacks)
        current.wifiMonitor?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        current.pollTask = null
        current.timeoutTask = null
        current.wifiMonitor = null
    }

    private fun isCurrent(current: StartOperation): Boolean =
        operation === current && current.generation == requestGeneration

    private fun ensureChannel(): WifiP2pManager.Channel? {
        channel?.let { return it }
        val p2pManager = manager ?: return null
        val generation = ++channelGeneration
        return try {
            p2pManager.initialize(context, callbackHandler.looper) {
                callbackHandler.post {
                    if (channelGeneration == generation) {
                        channel = null
                        cleanup.channelLost()
                        operation?.let { fail(it, "The Wi-Fi Direct control channel stopped. Keep Wi-Fi connected and start the guest session again.") }
                    }
                }
            }.also { channel = it }
        } catch (failure: RuntimeException) {
            null
        }
    }

    private fun createFailure(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Android reports that Wi-Fi Direct is unsupported on this device. Keep the existing Wi-Fi connection and use another guest-sharing method."
        WifiP2pManager.BUSY -> "Android is using Wi-Fi Direct for another group. Disconnect it in Android's Wi-Fi Direct settings, or stop it in the app that started it, then retry; net2share did not remove it."
        else -> "Android could not create a Wi-Fi Direct guest group. Keep the current Wi-Fi connection and retry after checking device Wi-Fi availability."
    }

    private data class StartOperation(
        val generation: Long,
        val requiredWifiNetworks: Set<Network>,
        val onEvent: (LocalHotspotEvent) -> Unit,
        var reservation: WifiDirectGroupReservation? = null,
        var identity: WifiDirectGroupIdentity? = null,
        var timeoutTask: Runnable? = null,
        var pollTask: Runnable? = null,
        var wifiMonitor: ConnectivityManager.NetworkCallback? = null,
    )

    private companion object {
        const val START_TIMEOUT_MILLIS = 20_000L
        const val GROUP_INFO_POLL_MILLIS = 400L
    }
}
