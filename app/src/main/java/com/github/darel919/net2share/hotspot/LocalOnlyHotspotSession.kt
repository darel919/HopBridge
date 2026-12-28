package com.github.darel919.net2share.hotspot

import android.net.ConnectivityManager
import android.os.Handler
import android.os.SystemClock
import com.github.darel919.net2share.proxy.DEFAULT_PROXY_PORT
import com.github.darel919.net2share.proxy.ProxyDiagnosticSnapshot
import com.github.darel919.net2share.proxy.ProxyDiagnostics
import com.github.darel919.net2share.proxy.ProxyEvent
import java.util.concurrent.ThreadLocalRandom

internal class LocalOnlyHotspotSession(
    private val adapter: LocalOnlyHotspotAdapter,
    private val connectivityManager: ConnectivityManager,
    private val callbackHandler: Handler,
    private val onSnapshot: (HotspotSnapshot) -> Unit,
) {
    private val diagnostics = ProxyDiagnostics(SystemClock::elapsedRealtime)
    private val runtime = SharingRuntime(
        connectivityManager,
        callbackHandler,
        diagnostics,
        ::onRuntimeEvent,
        ::onSetupObservation,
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
    private var sessionStartedAt = 0L
    private var runtimeReady: RuntimeReady? = null
    private var uplink: UplinkSelection? = null
    private var sessionByteLimit: Long? = null
    private var retryAttempt = 0
    private var retryTask: Runnable? = null

    fun snapshot(): HotspotSnapshot = currentSnapshot

    fun hasOwnedHotspotResources(): Boolean = adapter.hasOwnedResources()

    fun failBeforeStart(message: String) {
        cancelRetry()
        val sessionId = epoch.advance()
        runtime.close()
        diagnostics.clear()
        val releaseFailure = adapter.stop()
        clearSessionSecrets()
        publishIfCurrent(sessionId, HotspotSnapshot.Failed(releaseFailure ?: message))
    }

    fun start(
        prerequisiteMessage: String?,
        allowMetered: Boolean,
        byteLimit: Long?,
        verificationEndpoint: String?,
        pacEnabled: Boolean,
    ) {
        if (currentSnapshot == HotspotSnapshot.Starting || currentSnapshot is HotspotSnapshot.Active) return
        val sessionId = epoch.advance()
        runtime.close()
        cancelRetry()
        val releaseFailure = adapter.stop()
        if (releaseFailure != null) {
            clearSessionSecrets()
            diagnostics.clear()
            publishIfCurrent(sessionId, HotspotSnapshot.Failed(releaseFailure))
            return
        }
        if (prerequisiteMessage != null) {
            publishPreflightFailure(sessionId, prerequisiteMessage)
            return
        }
        val selection = (UplinkSelector.current(connectivityManager) as? UplinkCheck.Ready)?.selection
        if (selection != null && (selection.metered || selection.costUnknown) && !allowMetered) {
            publishPreflightFailure(sessionId, "This upstream may use metered data or hide its cost. Confirm data sharing before starting.")
            return
        }
        diagnostics.clear()
        startupOptions = StartupOptions(
            sessionId = sessionId,
            allowMetered = allowMetered,
            byteLimit = byteLimit,
            verificationEndpoint = verificationEndpoint?.takeIf(String::isNotBlank),
            pacEnabled = pacEnabled,
            initialUplink = selection,
        )
        sessionByteLimit = byteLimit
        retryAttempt = 0
        uplink = selection
        interfaceBaseline = HotspotInterfaceResolver.capture(connectivityManager)
        publishIfCurrent(sessionId, HotspotSnapshot.Starting)
        startHotspotAttempt(sessionId)
    }

    private fun startHotspotAttempt(sessionId: Long) {
        if (!epoch.isCurrent(sessionId) || currentSnapshot != HotspotSnapshot.Starting) return
        val accepted = adapter.start { event -> onAdapterEvent(sessionId, event) }
        if (!accepted) {
            fail(sessionId, "A previous hotspot reservation is still owned. Stop the session before retrying.")
        }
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
        if (!runtime.isBindingOwned()) {
            fail(currentSessionId, "The hotspot interface changed or disappeared. Stop and start a new session.")
            return
        }
        val sessionId = epoch.advance()
        uplink = selection
        val result = runtime.resume(sessionId, selection, allowMetered)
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

    fun refresh(sampleBandwidth: Boolean = false) {
        val active = currentSnapshot as? HotspotSnapshot.Active ?: return
        val currentUplink = uplink ?: return
        publishActive(epoch.current(), currentUplink, active.sessionId, sampleBandwidth)
    }

    fun stop() {
        val sessionId = epoch.advance()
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
        publishIfCurrent(sessionId, releaseFailure?.let { HotspotSnapshot.Failed(it) } ?: finished)
    }

    private fun onAdapterEvent(sessionId: Long, event: LocalHotspotEvent) {
        if (!epoch.isCurrent(sessionId)) return
        when (event) {
            is LocalHotspotEvent.Ready -> startSharing(sessionId, event)
            is LocalHotspotEvent.Failed -> {
                if (event.retryable) scheduleRetry(sessionId, event.message) else fail(sessionId, event.message)
            }
        }
    }

    private fun startSharing(sessionId: Long, event: LocalHotspotEvent.Ready) {
        val options = startupOptions?.takeIf { it.sessionId == sessionId } ?: run {
            fail(sessionId, "The hotspot startup options expired. Stop and start a new session.")
            return
        }
        val uplinkCheck = UplinkSelector.current(connectivityManager)
        val selected = (uplinkCheck as? UplinkCheck.Ready)?.selection
        val resolution = HotspotInterfaceResolver.resolve(interfaceBaseline)
        if (resolution !is InterfaceResolution.Resolved) {
            fail(sessionId, "Android did not expose one distinct local hotspot address. The proxy stayed off.")
            return
        }
        binding = resolution.binding
        localAddresses = resolution.localAddresses
        sessionSsid = event.ssid
        sessionPassphrase = event.passphrase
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
            options.allowMetered,
            options.byteLimit,
            options.verificationEndpoint,
            options.pacEnabled,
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
        if (options.initialUplink != null && options.initialUplink.network != selected.network) {
            return "The upstream changed while Android was starting the hotspot. Confirm the current network before resuming."
        }
        if ((selected.metered || selected.costUnknown) && !options.allowMetered) {
            return "The upstream became metered or its cost became unknown during startup. Confirm data sharing before resuming."
        }
        return null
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
        )
        val unavailableMessage = setup.unavailableReason?.let { " $it" }.orEmpty()
        val metrics = checkNotNull(runtime.proxySnapshot())
        publishIfCurrent(
            sessionId,
            HotspotSnapshot.Paused(
                sessionId = sessionId,
                ssid = checkNotNull(sessionSsid),
                passphrase = checkNotNull(sessionPassphrase),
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
            ProxyEvent.HotspotInterfaceLost -> pause(message ?: "The hotspot interface changed or disappeared.")
            ProxyEvent.ByteLimitReached -> pause("Session data limit reached.")
            ProxyEvent.ExternalObservationChanged -> refresh()
            ProxyEvent.ExternalAddressChanged -> pause(message ?: "External address changed. Sharing paused.")
            ProxyEvent.ExternalProbeFailed -> pause(message ?: "The external source check failed. Sharing paused.")
            is ProxyEvent.UpstreamChanged -> pause(message ?: event.reason)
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
                sessionId = active.sessionId,
                ssid = active.ssid,
                passphrase = active.passphrase,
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
                ssid = checkNotNull(sessionSsid),
                passphrase = checkNotNull(sessionPassphrase),
                proxyHost = ready.proxyHost,
                proxyPort = ready.proxyPort,
                proxyPassword = ready.proxyPassword,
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
            ),
        )
    }

    private fun fail(sessionId: Long, message: String) {
        if (!epoch.isCurrent(sessionId)) return
        cancelRetry()
        runtime.close()
        diagnostics.clear()
        val releaseFailure = adapter.stop()
        clearSessionSecrets()
        val finalMessage = releaseFailure ?: message
        publishIfCurrent(sessionId, HotspotSnapshot.Failed(finalMessage))
    }

    private fun clearSessionSecrets() {
        sessionSsid = null
        sessionPassphrase = null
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
        val initialUplink: UplinkSelection?,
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
