package com.github.darel919.hopbridge.hotspot

import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.SystemClock
import com.github.darel919.hopbridge.proxy.DEFAULT_PROXY_PORT
import com.github.darel919.hopbridge.proxy.ProxyDiagnosticSnapshot
import com.github.darel919.hopbridge.proxy.ProxyDiagnostics
import com.github.darel919.hopbridge.proxy.ProxyEvent
import java.util.concurrent.ThreadLocalRandom

internal class LocalOnlyHotspotSession(
    private val adapter: HotspotAdapter,
    private val wifiManager: WifiManager,
    private val connectivityManager: ConnectivityManager,
    private val callbackHandler: Handler,
    private val onSnapshot: (HotspotSnapshot) -> Unit,
    recordTraffic: (String, String, String, Int) -> Unit,
    recordFailure: (String, String, String, String) -> Unit,
) {
    private val diagnostics = ProxyDiagnostics(SystemClock::elapsedRealtime)
    private val runtime = SharingRuntime(
        connectivityManager,
        callbackHandler,
        diagnostics,
        ::onRuntimeEvent,
        ::onSetupObservation,
        recordTraffic,
        recordFailure,
    )
    private val bandwidthRateCalculator = BandwidthRateCalculator()
    private val epoch = SessionEpoch()
    private var currentSnapshot: HotspotSnapshot = HotspotSnapshot.Idle
    private var startupOptions: StartupOptions? = null
    private var interfaceBaseline = InterfaceSnapshot(emptyMap(), emptySet())
    private var binding: HotspotInterfaceBinding? = null
    private var localAddresses: Set<java.net.InetAddress> = emptySet()
    private var sessionSsid: String? = null
    private var sessionPassphrase: String? = null
    private var sessionCustomCredentialsConfirmed = false
    private var sessionStartedAt = 0L
    private var runtimeReady: RuntimeReady? = null
    private var uplink: UplinkSelection? = null
    private var sessionByteLimit: Long? = null
    private var listenerRecoveryAttempted = false
    private var retryAttempt = 0
    private var retryTask: Runnable? = null
    private val cleanupObserver = SessionCleanupObserver(callbackHandler, adapter::hasOwnedResources)

    fun snapshot(): HotspotSnapshot = currentSnapshot

    fun hasOwnedHotspotResources(): Boolean = adapter.hasOwnedResources()

    fun failBeforeStart(message: String) {
        cleanupObserver.cancel()
        cancelRetry()
        val sessionId = epoch.advance()
        runtime.close()
        diagnostics.clear()
        val releaseFailure = adapter.stop()
        clearSessionSecrets()
        publishReleaseOutcome(
            sessionId,
            releaseFailure ?: message,
            HotspotSnapshot.Failed(message),
        )
    }

    fun start(
        prerequisiteMessage: String?,
        settings: HotspotSettings,
        allowMetered: Boolean,
        byteLimit: Long?,
        verificationEndpoint: String?,
        pacEnabled: Boolean,
        plainHttpForwardingEnabled: Boolean,
        requireGuestApproval: Boolean,
        socks5ForwardingEnabled: Boolean = false,
    ) {
        if (currentSnapshot == HotspotSnapshot.Starting || currentSnapshot is HotspotSnapshot.Active) return
        val sessionId = epoch.advance()
        runtime.close()
        cleanupObserver.cancel()
        cancelRetry()
        val releaseFailure = adapter.stop()
        if (releaseFailure != null) {
            clearSessionSecrets()
            diagnostics.clear()
            publishReleaseOutcome(
                sessionId,
                prerequisiteMessage?.let { "$it $releaseFailure" } ?: releaseFailure,
                HotspotSnapshot.Failed(prerequisiteMessage ?: "The previous guest network is released. You can try again."),
            )
            return
        }
        if (settings.sharingMode == SharingMode.ENHANCED) {
            publishPreflightFailure(sessionId, ENHANCED_SHARING_UNAVAILABLE_MESSAGE)
            return
        }
        if (prerequisiteMessage != null) {
            publishPreflightFailure(sessionId, prerequisiteMessage)
            return
        }
        listenerRecoveryAttempted = false
        val startupContext = collectStartupContext(sessionId, settings, allowMetered) ?: return
        diagnostics.clear()
        startupOptions = StartupOptions(
            sessionId = sessionId,
            allowMetered = allowMetered,
            byteLimit = byteLimit,
            verificationEndpoint = verificationEndpoint?.takeIf(String::isNotBlank),
            pacEnabled = pacEnabled,
            plainHttpForwardingEnabled = plainHttpForwardingEnabled,
            socks5ForwardingEnabled = socks5ForwardingEnabled,
            requireGuestApproval = requireGuestApproval,
            initialUplink = startupContext.initialUplink,
            credentials = startupContext.credentials,
            initialWifiNetworks = startupContext.initialWifiNetworks,
            accessMode = startupContext.accessMode,
            customCredentialsRequested = settings.customCredentialsRequested,
            sharingMode = settings.sharingMode,
            upstreamPolicy = settings.upstreamPolicy,
        )
        sessionByteLimit = byteLimit
        retryAttempt = 0
        uplink = startupContext.initialUplink
        interfaceBaseline = HotspotInterfaceResolver.capture(connectivityManager)
        publishIfCurrent(sessionId, HotspotSnapshot.Starting)
        startHotspotAttempt(sessionId)
    }

    private fun startHotspotAttempt(sessionId: Long) {
        if (!epoch.isCurrent(sessionId) || currentSnapshot != HotspotSnapshot.Starting) return
        val options = startupOptions?.takeIf { it.sessionId == sessionId } ?: return
        if (!UplinkSelector.wifiNetworks(connectivityManager).containsAll(options.initialWifiNetworks)) {
            fail(sessionId, "The existing Wi-Fi connection was lost while the hotspot was starting. The hotspot reservation was released.")
            return
        }
        val accepted = adapter.start(options.accessMode, options.credentials, options.initialWifiNetworks) { event ->
            onAdapterEvent(sessionId, event)
        }
        if (!accepted) {
            fail(sessionId, "A previous hotspot reservation is still owned. Stop the session before retrying.")
        }
    }

    private fun collectStartupContext(
        sessionId: Long,
        settings: HotspotSettings,
        allowMetered: Boolean,
    ): StartupContext? {
        val availability = HotspotCustomizationAvailability.current()
        val credentials = when (val validation = HotspotSettingsValidator.validateForStart(settings, availability.available)) {
            HotspotSettingsValidation.UseAndroidCredentials -> null
            is HotspotSettingsValidation.Custom -> validation.credentials
            is HotspotSettingsValidation.Invalid -> {
                publishPreflightFailure(sessionId, validation.message)
                return null
            }
        }
        val wifiStart = captureWifiNetworksForStart(sessionId, settings) ?: return null
        val initialUplink = (UplinkSelector.current(connectivityManager) as? UplinkCheck.Ready)?.selection
        if (initialUplink != null && (initialUplink.metered || initialUplink.costUnknown) && !allowMetered) {
            publishPreflightFailure(sessionId, "This upstream may use metered data or hide its cost. Confirm data sharing before starting.")
            return null
        }
        return StartupContext(credentials, wifiStart.networks, initialUplink, wifiStart.accessMode)
    }

    private fun captureWifiNetworksForStart(sessionId: Long, settings: HotspotSettings): WifiStartOptions? {
        val networks = UplinkSelector.wifiNetworks(connectivityManager)
        val concurrencySupported = runCatching { wifiManager.isStaApConcurrencySupported }.getOrElse {
            publishPreflightFailure(
                sessionId,
                "Android could not verify whether the existing Wi-Fi connection can remain active. The hotspot was not started.",
            )
            return null
        }
        val accessMode = if (networks.isNotEmpty() && !concurrencySupported) {
            if (settings.customCredentialsRequested) {
                publishPreflightFailure(
                    sessionId,
                    "Wi-Fi Direct fallback uses a separate guest Wi-Fi name and password. Clear the custom name and password before starting with the current Wi-Fi connection.",
                )
                return null
            }
            if (!adapter.supportsWifiDirectGroupOwner()) {
                publishPreflightFailure(
                    sessionId,
                    "Android reports that Wi-Fi and hotspot cannot run together, and this device does not expose Wi-Fi Direct. Keep the current Wi-Fi connection and use a device that supports Wi-Fi Direct guest access.",
                )
                return null
            }
            HotspotAccessMode.WifiDirectGroupOwner
        } else {
            HotspotAccessMode.LocalHotspot
        }
        return WifiStartOptions(networks, accessMode)
    }

    fun resume(allowMetered: Boolean) {
        val paused = currentSnapshot as? HotspotSnapshot.Paused ?: return
        if (paused.limitReached) return
        val currentSessionId = epoch.current()
        val selection = when (val check = UplinkSelector.current(connectivityManager)) {
            is UplinkCheck.Ready -> check.selection
            is UplinkCheck.Blocked -> {
                publishIfCurrent(currentSessionId, paused.copy(reason = check.message))
                return
            }
        }
        if ((selection.metered || selection.costUnknown) && !allowMetered) {
            publishIfCurrent(
                currentSessionId,
                paused.copy(reason = "This upstream may use metered data or hide its cost. Confirm data sharing to resume."),
            )
            return
        }
        val currentWifiNetworks = UplinkSelector.wifiNetworks(connectivityManager)
        val options = startupOptions?.takeIf { it.sessionId == paused.sessionId }
        if (options != null && options.initialWifiNetworks.isNotEmpty() &&
            !currentWifiNetworks.containsAll(options.initialWifiNetworks)
        ) {
            fail(currentSessionId, "The Wi-Fi connection used by this session was lost. Resume was canceled; mobile data will not replace it.")
            return
        }
        if (options?.accessMode != HotspotAccessMode.WifiDirectGroupOwner && currentWifiNetworks.isNotEmpty() &&
            !runCatching { wifiManager.isStaApConcurrencySupported }.getOrDefault(false)
        ) {
            fail(currentSessionId, "This device does not report Wi-Fi and hotspot concurrency support. The hotspot was released to protect the Wi-Fi connection.")
            return
        }
        if (!runtime.isBindingOwned()) {
            fail(currentSessionId, "The hotspot interface changed or disappeared. Stop and start a new session.")
            return
        }
        val sessionId = epoch.advance()
        uplink = selection
        val result = runtime.resume(
            sessionId,
            selection,
            options?.initialWifiNetworks ?: currentWifiNetworks,
            allowMetered,
        )
        if (result.isFailure) {
            fail(sessionId, result.exceptionOrNull()?.message ?: "The proxy could not resume.")
            return
        }
        runtimeReady = result.getOrThrow()
        publishActive(sessionId, selection, paused.sessionId, sampleBandwidth = true)
    }

    fun approvePendingPeer(): Boolean {
        val approved = runtime.approvePendingPeer()
        if (approved) refresh()
        return approved
    }

    fun rejectPendingPeer(): Boolean {
        val rejected = runtime.rejectPendingPeer()
        if (rejected) refresh()
        return rejected
    }

    fun setPacEnabled(enabled: Boolean) {
        runtime.setPacEnabled(enabled)
        when (val snapshot = currentSnapshot) {
            is HotspotSnapshot.Active -> refresh()
            is HotspotSnapshot.Paused -> publishIfCurrent(
                epoch.current(),
                snapshot.copy(setup = runtime.setupStatus()),
            )
            else -> Unit
        }
    }

    fun setPlainHttpForwardingEnabled(enabled: Boolean) {
        runtime.setPlainHttpForwardingEnabled(enabled)
        when (val snapshot = currentSnapshot) {
            is HotspotSnapshot.Active -> refresh()
            is HotspotSnapshot.Paused -> publishIfCurrent(
                epoch.current(),
                snapshot.copy(setup = runtime.setupStatus()),
            )
            else -> Unit
        }
    }

    fun setSocks5ForwardingEnabled(enabled: Boolean) {
        runtime.setSocks5ForwardingEnabled(enabled)
        when (val snapshot = currentSnapshot) {
            is HotspotSnapshot.Active -> refresh()
            is HotspotSnapshot.Paused -> publishIfCurrent(
                epoch.current(),
                snapshot.copy(setup = runtime.setupStatus()),
            )
            else -> Unit
        }
    }

    fun refresh(sampleBandwidth: Boolean = false) {
        val active = currentSnapshot as? HotspotSnapshot.Active ?: return
        val currentUplink = uplink ?: return
        publishActive(epoch.current(), currentUplink, active.sessionId, sampleBandwidth)
    }

    fun stop() {
        val sessionId = epoch.advance()
        cleanupObserver.cancel()
        cancelRetry()
        val hadStarted = sessionStartedAt > 0L
        val elapsed = if (hadStarted) elapsedMillis() else 0L
        runtime.pause()
        val metrics = runtime.proxySnapshot()
        val finalDiagnostics = diagnostics.snapshot()
        runtime.close()
        diagnostics.clear()
        val releaseFailure = adapter.stop()
        clearSessionSecrets()
        val finished = if (hadStarted) {
            HotspotSnapshot.Finished(
                bytesToInternet = metrics?.bytesToInternet ?: 0L,
                bytesFromInternet = metrics?.bytesFromInternet ?: 0L,
                elapsedMillis = elapsed,
                diagnostics = finalDiagnostics,
            )
        } else {
            HotspotSnapshot.Idle
        }
        publishReleaseOutcome(sessionId, releaseFailure, finished)
    }

    private fun onAdapterEvent(sessionId: Long, event: LocalHotspotEvent) {
        if (!epoch.isCurrent(sessionId)) return
        when (event) {
            is LocalHotspotEvent.Ready -> startSharing(sessionId, event)
            is LocalHotspotEvent.Failed -> {
                when {
                    event.fallbackToWifiDirect -> startWifiDirectFallback(sessionId, event.message)
                    event.retryable -> scheduleRetry(sessionId, event.message)
                    else -> fail(sessionId, event.message)
                }
            }
        }
    }

    private fun startWifiDirectFallback(sessionId: Long, localHotspotFailure: String) {
        val options = startupOptions?.takeIf { it.sessionId == sessionId } ?: run {
            fail(sessionId, localHotspotFailure)
            return
        }
        if (options.initialWifiNetworks.isEmpty()) {
            fail(sessionId, localHotspotFailure)
            return
        }
        if (options.customCredentialsRequested) {
            fail(
                sessionId,
                "Android could not start the local hotspot in the current Wi-Fi mode. Wi-Fi Direct fallback uses a separate guest Wi-Fi name and password; clear the custom name and password before retrying.",
            )
            return
        }
        if (!adapter.supportsWifiDirectGroupOwner()) {
            fail(
                sessionId,
                "Android could not start a local hotspot while Wi-Fi is connected, and this device does not report Wi-Fi Direct support. Keep the current Wi-Fi connection and use a device that supports Wi-Fi Direct guest access.",
            )
            return
        }
        startupOptions = options.copy(accessMode = HotspotAccessMode.WifiDirectGroupOwner)
        val accepted = adapter.start(
            HotspotAccessMode.WifiDirectGroupOwner,
            credentials = null,
            requiredWifiNetworks = options.initialWifiNetworks,
        ) { event -> onAdapterEvent(sessionId, event) }
        if (!accepted) fail(sessionId, "A Wi-Fi Direct group is still owned by this session. Stop sharing before retrying.")
    }

    private fun startSharing(sessionId: Long, event: LocalHotspotEvent.Ready) {
        val options = startupOptions?.takeIf { it.sessionId == sessionId } ?: run {
            fail(sessionId, "The hotspot startup options expired. Stop and start a new session.")
            return
        }
        val uplinkCheck = UplinkSelector.current(connectivityManager)
        val selected = (uplinkCheck as? UplinkCheck.Ready)?.selection
        if (!UplinkSelector.wifiNetworks(connectivityManager).containsAll(options.initialWifiNetworks)) {
            fail(sessionId, "The existing Wi-Fi connection was lost while the hotspot was starting. The hotspot reservation was released.")
            return
        }
        if (options.initialUplink != null && selected?.network != options.initialUplink.network) {
            fail(sessionId, "The upstream network changed while Android was starting the hotspot. The hotspot reservation was released; confirm the current network before starting again.")
            return
        }
        if (event.accessMode != options.accessMode) {
            fail(sessionId, "Android started a different guest network mode than requested. The network was released.")
            return
        }
        val resolution = event.binding?.let { binding ->
            if (binding.stillOwned()) InterfaceResolution.Resolved(binding, event.localAddresses) else InterfaceResolution.Ambiguous
        } ?: HotspotInterfaceResolver.resolve(interfaceBaseline)
        if (resolution !is InterfaceResolution.Resolved) {
            fail(sessionId, "Android did not expose one distinct local hotspot address. The proxy stayed off.")
            return
        }
        binding = resolution.binding
        localAddresses = resolution.localAddresses
        sessionSsid = event.ssid
        sessionPassphrase = event.passphrase
        sessionCustomCredentialsConfirmed = options.credentials?.let {
            it.ssid == event.ssid && it.passphrase == event.passphrase
        } == true
        sessionStartedAt = SystemClock.elapsedRealtime()
        val upstreamBlock = startupUpstreamBlock(options, uplinkCheck)
        if (upstreamBlock != null) {
            startLocalSetupOnly(sessionId, options, resolution.binding, resolution.localAddresses, selected, upstreamBlock)
            return
        }
        val activeUplink = checkNotNull(selected)
        val result = runtime.start(
            sessionId,
            resolution.binding,
            resolution.localAddresses,
            activeUplink,
            options.initialWifiNetworks,
            options.allowMetered,
            options.byteLimit,
            options.verificationEndpoint,
            options.pacEnabled,
            options.requireGuestApproval,
            options.plainHttpForwardingEnabled,
            options.socks5ForwardingEnabled,
        )
        if (result.isFailure) {
            fail(sessionId, result.exceptionOrNull()?.message ?: "The local proxy could not start.")
            return
        }
        runtimeReady = result.getOrThrow()
        uplink = activeUplink
        publishActive(sessionId, activeUplink, sampleBandwidth = true)
    }

    private fun startupUpstreamBlock(
        options: StartupOptions,
        check: UplinkCheck,
    ): String? {
        if (check is UplinkCheck.Blocked) return check.message
        val selected = (check as UplinkCheck.Ready).selection
        return UplinkStartupPolicy.blockReason(
            UplinkStartupFacts(
                initialUplinkRecorded = options.initialUplink != null,
                selectedNetworkChanged = options.initialUplink?.network?.let { it != selected.network } ?: false,
                metered = selected.metered,
                costUnknown = selected.costUnknown,
                allowMetered = options.allowMetered,
            ),
        )
    }

    private fun startLocalSetupOnly(
        sessionId: Long,
        options: StartupOptions,
        currentBinding: HotspotInterfaceBinding,
        addresses: Set<java.net.InetAddress>,
        selected: UplinkSelection?,
        reason: String,
    ) {
        binding = currentBinding
        localAddresses = addresses
        uplink = selected
        runtimeReady = null
        val setup = runtime.startLocalSetupOnly(
            sessionId = sessionId,
            binding = currentBinding,
            localAddresses = addresses,
            byteLimit = options.byteLimit,
            verificationEndpoint = options.verificationEndpoint,
            pacEnabled = options.pacEnabled,
            requireGuestApproval = options.requireGuestApproval,
            plainHttpForwardingEnabled = options.plainHttpForwardingEnabled,
            socks5ForwardingEnabled = options.socks5ForwardingEnabled,
        )
        val unavailableMessage = setup.unavailableReason?.let { " $it" }.orEmpty()
        val metrics = checkNotNull(runtime.proxySnapshot())
        publishIfCurrent(
            sessionId,
            HotspotSnapshot.Paused(
                usageSessionId = runtime.usageSessionId,
                sessionId = sessionId,
                ssid = checkNotNull(sessionSsid),
                passphrase = checkNotNull(sessionPassphrase),
                accessMode = options.accessMode,
                customCredentialsConfirmed = sessionCustomCredentialsConfirmed,
                proxyHost = currentBinding.hostAddress,
                proxyPort = DEFAULT_PROXY_PORT,
                helpUrl = setup.setupUrl.orEmpty(),
                reason = reason + unavailableMessage,
                uplinkLabel = selected?.label ?: "No validated upstream",
                metered = selected?.metered == true,
                upstreamCostUnknown = selected?.costUnknown == true,
                bytesToInternet = metrics.bytesToInternet,
                bytesFromInternet = metrics.bytesFromInternet,
                byteLimit = options.byteLimit,
                proxyReady = false,
                verificationEnabled = options.verificationEndpoint != null,
                externalObservation = null,
                limitReached = false,
                elapsedMillis = elapsedMillis(),
                diagnostics = metrics.diagnostics,
                setup = setup,
            ),
        )
    }

    private fun onRuntimeEvent(sessionId: Long, event: ProxyEvent, message: String?) {
        if (!epoch.isCurrent(sessionId)) return
        when (event) {
            ProxyEvent.AccessChanged -> refresh()
            ProxyEvent.TunnelStarted -> refresh()
            ProxyEvent.ListenerFailed -> recoverListener(sessionId, message)
            ProxyEvent.HotspotInterfaceLost -> pause(message ?: "The hotspot interface changed or disappeared.")
            ProxyEvent.ByteLimitReached -> pause("Session data limit reached.")
            ProxyEvent.ExternalObservationChanged -> refresh()
            ProxyEvent.ExternalAddressChanged -> pause(message ?: "External address changed. Sharing paused.")
            ProxyEvent.ExternalProbeFailed -> pause(message ?: "The external source check failed. Sharing paused.")
            is ProxyEvent.UpstreamChanged -> {
                if (event.wifiAssociationLost) {
                    fail(sessionId, message ?: event.reason)
                } else {
                    val wasActive = currentSnapshot is HotspotSnapshot.Active
                    pause(message ?: event.reason)
                    if (wasActive) scheduleUpstreamRecovery(sessionId)
                }
            }
        }
    }

    private fun recoverListener(sessionId: Long, message: String?) {
        if (currentSnapshot !is HotspotSnapshot.Active) return
        pause(message ?: "The proxy listener stopped accepting connections.")
        if (listenerRecoveryAttempted || !runtime.isBindingOwned()) return
        listenerRecoveryAttempted = true
        scheduleUpstreamRecovery(sessionId)
    }

    private fun scheduleUpstreamRecovery(sessionId: Long) {
        callbackHandler.postDelayed({ recoverUpstream(sessionId, remainingRetries = 10) }, 500L)
    }

    private fun recoverUpstream(sessionId: Long, remainingRetries: Int) {
        if (!epoch.isCurrent(sessionId) || currentSnapshot !is HotspotSnapshot.Paused) return
        val check = UplinkSelector.current(connectivityManager)
        if (check is UplinkCheck.Ready) {
            resume(startupOptions?.allowMetered == true)
        } else if (remainingRetries > 0) {
            callbackHandler.postDelayed({ recoverUpstream(sessionId, remainingRetries - 1) }, 1_000L)
        }
    }

    private fun onSetupObservation(sessionId: Long) {
        if (!epoch.isCurrent(sessionId)) return
        when (val current = currentSnapshot) {
            is HotspotSnapshot.Active -> refresh()
            is HotspotSnapshot.Paused -> publishIfCurrent(
                sessionId,
                current.copy(setup = runtime.setupStatus()),
            )
            else -> Unit
        }
    }

    private fun pause(reason: String) {
        val active = currentSnapshot as? HotspotSnapshot.Active ?: return
        runtime.pause()
        runtimeReady = null
        val currentUplink = (UplinkSelector.current(connectivityManager) as? UplinkCheck.Ready)?.selection ?: uplink
        val metrics = runtime.proxySnapshot()
        val setup = runtime.setupStatus()
        publishIfCurrent(
            epoch.current(),
            HotspotSnapshot.Paused(
                usageSessionId = runtime.usageSessionId,
                sessionId = active.sessionId,
                ssid = active.ssid,
                passphrase = active.passphrase,
                accessMode = active.accessMode,
                customCredentialsConfirmed = active.customCredentialsConfirmed,
                proxyHost = active.proxyHost,
                proxyPort = active.proxyPort,
                helpUrl = setup.setupUrl.orEmpty(),
                reason = reason,
                uplinkLabel = currentUplink?.label ?: active.uplinkLabel,
                metered = currentUplink?.metered ?: active.metered,
                upstreamCostUnknown = currentUplink?.costUnknown ?: active.upstreamCostUnknown,
                bytesToInternet = metrics?.bytesToInternet ?: active.bytesToInternet,
                bytesFromInternet = metrics?.bytesFromInternet ?: active.bytesFromInternet,
                byteLimit = sessionByteLimit,
                proxyReady = metrics?.trafficEnabled == true,
                verificationEnabled = runtime.verificationEnabled(),
                externalObservation = runtime.externalObservation(),
                limitReached = metrics?.byteLimitReached == true,
                elapsedMillis = elapsedMillis(),
                diagnostics = runtime.lastDiagnostics(),
                setup = setup,
            ),
        )
    }

    private fun publishActive(
        sessionId: Long,
        selected: UplinkSelection,
        existingSessionId: Long = sessionId,
        sampleBandwidth: Boolean = false,
    ) {
        val ready = runtimeReady ?: return
        val metrics = runtime.proxySnapshot()
        if (metrics == null) {
            pause("Proxy listener stopped. Sharing is paused.")
            return
        }
        val setup = runtime.setupStatus()
        val options = startupOptions
        val previousActive = (currentSnapshot as? HotspotSnapshot.Active)
            ?.takeIf { it.sessionId == existingSessionId }
        val bandwidthRates = if (sampleBandwidth || previousActive == null) {
            bandwidthRateCalculator.sample(
                nextGeneration = sessionId,
                nextBytesToInternet = metrics.bytesToInternet,
                nextBytesFromInternet = metrics.bytesFromInternet,
                nowNanos = SystemClock.elapsedRealtimeNanos(),
            )
        } else {
            BandwidthRates(
                downloadBytesPerSecond = previousActive.downloadBytesPerSecond,
                uploadBytesPerSecond = previousActive.uploadBytesPerSecond,
            )
        }
        publishIfCurrent(
            sessionId,
            HotspotSnapshot.Active(
                sessionId = existingSessionId,
                usageSessionId = runtime.usageSessionId,
                ssid = checkNotNull(sessionSsid),
                passphrase = checkNotNull(sessionPassphrase),
                accessMode = startupOptions?.accessMode ?: HotspotAccessMode.LocalHotspot,
                customCredentialsConfirmed = sessionCustomCredentialsConfirmed,
                proxyHost = ready.proxyHost,
                proxyPort = ready.proxyPort,
                helpUrl = setup.setupUrl.orEmpty(),
                byteLimit = sessionByteLimit,
                proxyReady = metrics.trafficEnabled,
                verificationEnabled = runtime.verificationEnabled(),
                externalObservation = runtime.externalObservation(),
                approvalPending = metrics.access.approvalPending,
                approvalAgeMillis = metrics.access.pendingAgeMillis,
                peerApproved = metrics.access.peerApproved,
                activeStreams = metrics.activeStreams,
                bytesToInternet = metrics.bytesToInternet,
                bytesFromInternet = metrics.bytesFromInternet,
                downloadBytesPerSecond = bandwidthRates.downloadBytesPerSecond,
                uploadBytesPerSecond = bandwidthRates.uploadBytesPerSecond,
                elapsedMillis = elapsedMillis(),
                uplinkLabel = selected.label,
                metered = selected.metered,
                upstreamCostUnknown = selected.costUnknown,
                diagnostics = metrics.diagnostics,
                setup = setup,
                socksPort = metrics.socksPort,
                sharingMode = when (options?.sharingMode) {
                    SharingMode.AUTOMATIC, null -> SharingMode.STANDARD
                    else -> options.sharingMode
                },
                upstreamPolicy = options?.upstreamPolicy ?: UpstreamPolicy.VPN_REQUIRED,
            ),
        )
    }

    private fun fail(sessionId: Long, message: String) {
        if (!epoch.isCurrent(sessionId)) return
        cleanupObserver.cancel()
        cancelRetry()
        runtime.close()
        diagnostics.clear()
        val releaseFailure = adapter.stop()
        clearSessionSecrets()
        val finalMessage = releaseFailure?.let { "$message $it" } ?: message
        publishReleaseOutcome(sessionId, finalMessage, HotspotSnapshot.Failed(message))
    }

    private fun publishReleaseOutcome(
        sessionId: Long,
        pendingMessage: String?,
        completedSnapshot: HotspotSnapshot,
    ) {
        if (!adapter.hasOwnedResources()) {
            publishIfCurrent(sessionId, pendingMessage?.let { HotspotSnapshot.Failed(it) } ?: completedSnapshot)
            return
        }
        publishIfCurrent(
            sessionId,
            HotspotSnapshot.Failed(
                pendingMessage ?: "Android is still releasing the guest Wi-Fi group. Tap Retry stop to check cleanup.",
                cleanupRequired = true,
            ),
        )
        cleanupObserver.watch(
            isCurrent = { epoch.isCurrent(sessionId) },
            onCleanupComplete = {
                publishIfCurrent(sessionId, completedSnapshot)
            },
        )
    }

    private fun clearSessionSecrets() {
        sessionSsid = null
        sessionPassphrase = null
        sessionCustomCredentialsConfirmed = false
        runtimeReady = null
        binding = null
        localAddresses = emptySet()
        uplink = null
        interfaceBaseline = InterfaceSnapshot(emptyMap(), emptySet())
        sessionStartedAt = 0L
        sessionByteLimit = null
        retryAttempt = 0
        startupOptions = null
    }

    private fun elapsedMillis(): Long = (SystemClock.elapsedRealtime() - sessionStartedAt).coerceAtLeast(0L)

    private fun publishPreflightFailure(sessionId: Long, message: String) {
        diagnostics.clear()
        clearSessionSecrets()
        publishIfCurrent(sessionId, HotspotSnapshot.Failed(message))
    }

    private fun scheduleRetry(sessionId: Long, message: String) {
        if (retryAttempt >= MAX_RETRIES) {
            fail(sessionId, message)
            return
        }
        retryAttempt += 1
        val delay = (1L shl (retryAttempt - 1)) * 1_000L + ThreadLocalRandom.current().nextLong(250L)
        cancelRetry()
        retryTask = Runnable {
            retryTask = null
            startHotspotAttempt(sessionId)
        }
        callbackHandler.postDelayed(checkNotNull(retryTask), delay)
    }

    private fun cancelRetry() {
        retryTask?.let(callbackHandler::removeCallbacks)
        retryTask = null
    }

    private data class StartupOptions(
        val sessionId: Long,
        val allowMetered: Boolean,
        val byteLimit: Long?,
        val verificationEndpoint: String?,
        val pacEnabled: Boolean,
        val plainHttpForwardingEnabled: Boolean,
        val socks5ForwardingEnabled: Boolean,
        val requireGuestApproval: Boolean,
        val initialUplink: UplinkSelection?,
        val credentials: HotspotCredentials?,
        val initialWifiNetworks: Set<Network>,
        val accessMode: HotspotAccessMode,
        val customCredentialsRequested: Boolean,
        val sharingMode: SharingMode = SharingMode.AUTOMATIC,
        val upstreamPolicy: UpstreamPolicy = UpstreamPolicy.VPN_REQUIRED,
    )

    private data class StartupContext(
        val credentials: HotspotCredentials?,
        val initialWifiNetworks: Set<Network>,
        val initialUplink: UplinkSelection?,
        val accessMode: HotspotAccessMode,
    )

    private data class WifiStartOptions(
        val networks: Set<Network>,
        val accessMode: HotspotAccessMode,
    )

    private fun publishIfCurrent(sessionId: Long, snapshot: HotspotSnapshot) {
        if (!epoch.isCurrent(sessionId)) return
        currentSnapshot = snapshot
        onSnapshot(snapshot)
    }

    private companion object {
        const val MAX_RETRIES = 3
    }
}
