package com.github.darel919.hopbridge.hotspot

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import java.util.UUID
import com.github.darel919.hopbridge.proxy.AndroidOutboundNetwork
import com.github.darel919.hopbridge.proxy.DEFAULT_PROXY_PORT
import com.github.darel919.hopbridge.proxy.datagram.AndroidSocks5DatagramRoute
import com.github.darel919.hopbridge.proxy.ExternalProbeResult
import com.github.darel919.hopbridge.proxy.ExternalSourceMonitor
import com.github.darel919.hopbridge.proxy.HttpConnectProxy
import com.github.darel919.hopbridge.proxy.PeerAccessState
import com.github.darel919.hopbridge.proxy.ProxyDiagnosticSnapshot
import com.github.darel919.hopbridge.proxy.ProxyDiagnostics
import com.github.darel919.hopbridge.proxy.ProxyEvent
import com.github.darel919.hopbridge.proxy.ProxySnapshot
import com.github.darel919.hopbridge.proxy.masque.MasqueServerConfiguration
import com.github.darel919.hopbridge.setup.LocalSetupRuntime
import com.github.darel919.hopbridge.setup.SetupApprovalState
import com.github.darel919.hopbridge.setup.SetupObservationSnapshot
import com.github.darel919.hopbridge.setup.SetupRuntimeInput
import com.github.darel919.hopbridge.setup.SetupServiceStatus

internal data class RuntimeReady(
    val proxyHost: String,
    val proxyPort: Int,
    val masqueUriTemplate: String? = null,
)

internal class SharingRuntime(
    private val connectivityManager: ConnectivityManager,
    private val callbackHandler: Handler,
    private val diagnostics: ProxyDiagnostics,
    private val onEvent: (Long, ProxyEvent, String?) -> Unit,
    private val onSetupObservation: (Long) -> Unit,
    private val recordTraffic: (String, String, String, Int) -> Unit,
    private val recordFailure: (String, String, String, String) -> Unit,
) : AutoCloseable {
    var usageSessionId: String = UUID.randomUUID().toString()
        private set

    @Volatile private var sessionId = 0L
    private var binding: HotspotInterfaceBinding? = null
    private var localAddresses: Set<java.net.InetAddress> = emptySet()
    private val localSetupRuntime = LocalSetupRuntime { generation ->
        callbackHandler.post { onSetupObservation(generation) }
    }
    @Volatile private var proxy: HttpConnectProxy? = null
    private var uplinkMonitor: DefaultUplinkMonitor? = null
    private var sourceMonitor: ExternalSourceMonitor? = null
    private var lastProxyPort: Int? = null
    private var pacEnabled = true
    private var plainHttpForwardingEnabled = false
    private var socks5ForwardingEnabled = false
    private var masqueServerConfiguration: MasqueServerConfiguration? = null
    private var requireGuestApproval = false
    private var verificationEndpoint: String? = null
    @Volatile private var lastExternalAddress: java.net.InetAddress? = null
    private var externalObservation: ExternalSourceObservation? = null
    private var sessionByteLimit: Long? = null
    private var bytesToInternetBeforePause = 0L
    private var bytesFromInternetBeforePause = 0L
    private var limitReachedBeforePause = false

    fun start(
        sessionId: Long,
        binding: HotspotInterfaceBinding,
        localAddresses: Set<java.net.InetAddress>,
        uplink: UplinkSelection,
        requiredWifiNetworks: Set<Network>,
        allowMetered: Boolean,
        byteLimit: Long?,
        verificationEndpoint: String?,
        pacEnabled: Boolean,
        requireGuestApproval: Boolean,
        plainHttpForwardingEnabled: Boolean = false,
        socks5ForwardingEnabled: Boolean = false,
        masqueServerConfiguration: MasqueServerConfiguration? = null,
    ): Result<RuntimeReady> {
        this.sessionId = sessionId
        this.binding = binding
        this.localAddresses = localAddresses
        sessionByteLimit = byteLimit
        this.verificationEndpoint = verificationEndpoint?.takeIf(String::isNotBlank)
        this.pacEnabled = pacEnabled
        this.requireGuestApproval = requireGuestApproval
        this.plainHttpForwardingEnabled = plainHttpForwardingEnabled
        this.socks5ForwardingEnabled = socks5ForwardingEnabled
        this.masqueServerConfiguration = masqueServerConfiguration
        bytesToInternetBeforePause = 0L
        bytesFromInternetBeforePause = 0L
        limitReachedBeforePause = false
        lastExternalAddress = null
        externalObservation = null
        return startProxy(uplink, requiredWifiNetworks, allowMetered)
    }

    fun startLocalSetupOnly(
        sessionId: Long,
        binding: HotspotInterfaceBinding,
        localAddresses: Set<java.net.InetAddress>,
        byteLimit: Long?,
        verificationEndpoint: String?,
        pacEnabled: Boolean,
        requireGuestApproval: Boolean,
        plainHttpForwardingEnabled: Boolean = false,
        socks5ForwardingEnabled: Boolean = false,
        masqueServerConfiguration: MasqueServerConfiguration? = null,
    ): SetupServiceStatus {
        sourceMonitor?.close()
        sourceMonitor = null
        uplinkMonitor?.close()
        uplinkMonitor = null
        proxy?.close()
        proxy = null
        this.sessionId = sessionId
        this.binding = binding
        this.localAddresses = localAddresses
        sessionByteLimit = byteLimit
        this.verificationEndpoint = verificationEndpoint?.takeIf(String::isNotBlank)
        this.pacEnabled = pacEnabled
        this.requireGuestApproval = requireGuestApproval
        this.plainHttpForwardingEnabled = plainHttpForwardingEnabled
        this.socks5ForwardingEnabled = socks5ForwardingEnabled
        this.masqueServerConfiguration = masqueServerConfiguration
        lastProxyPort = DEFAULT_PROXY_PORT
        bytesToInternetBeforePause = 0L
        bytesFromInternetBeforePause = 0L
        limitReachedBeforePause = false
        lastExternalAddress = null
        externalObservation = null
        return setupStatus()
    }

    fun pause() {
        val currentProxy = proxy
        sourceMonitor?.close()
        sourceMonitor = null
        uplinkMonitor?.close()
        uplinkMonitor = null
        currentProxy?.close()
        currentProxy?.snapshot()?.let { metrics ->
            bytesToInternetBeforePause = metrics.bytesToInternet
            bytesFromInternetBeforePause = metrics.bytesFromInternet
            limitReachedBeforePause = metrics.byteLimitReached
        }
        proxy = null
        externalObservation = null
        lastExternalAddress = null
        updateSetupSnapshot()
    }

    fun resume(
        sessionId: Long,
        uplink: UplinkSelection,
        requiredWifiNetworks: Set<Network>,
        allowMetered: Boolean,
    ): Result<RuntimeReady> {
        this.sessionId = sessionId
        return startProxy(uplink, requiredWifiNetworks, allowMetered)
    }

    fun approvePendingPeer(): Boolean = proxy?.approvePendingPeer() == true

    fun rejectPendingPeer(): Boolean = proxy?.rejectPendingPeer() == true

    fun setPacEnabled(enabled: Boolean) {
        pacEnabled = enabled
        updateSetupSnapshot()
    }

    fun setPlainHttpForwardingEnabled(enabled: Boolean) {
        plainHttpForwardingEnabled = enabled
        proxy?.setPlainHttpForwardingEnabled(enabled)
        updateSetupSnapshot()
    }

    fun setSocks5ForwardingEnabled(enabled: Boolean) {
        socks5ForwardingEnabled = enabled
        proxy?.setSocks5ForwardingEnabled(enabled)
        updateSetupSnapshot()
    }

    fun setupStatus(): SetupServiceStatus {
        val input = setupInput() ?: return SetupServiceStatus(
            generation = sessionId,
            setupUrl = null,
            pacUrl = null,
            pacEnabled = pacEnabled,
            setupListenerReady = false,
            proxyListenerReady = proxy?.isListenerReady() == true,
            proxyTrafficReady = proxy?.snapshot()?.trafficEnabled == true,
            approvalState = proxy?.snapshot()?.access?.toSetupApprovalState()
                ?: if (requireGuestApproval) SetupApprovalState.AwaitingRequest else SetupApprovalState.NotRequired,
            unavailableReason = null,
            observations = SetupObservationSnapshot.empty(sessionId),
            requireGuestApproval = requireGuestApproval,
            plainHttpForwardingEnabled = plainHttpForwardingEnabled,
            socks5ForwardingEnabled = socks5ForwardingEnabled,
        )
        return localSetupRuntime.update(input)
    }

    fun proxySnapshot(): ProxySnapshot? {
        val current = proxy?.snapshot()
        return if (current == null) {
            if (binding == null) null else ProxySnapshot(
                activeStreams = 0,
                bytesToInternet = bytesToInternetBeforePause,
                bytesFromInternet = bytesFromInternetBeforePause,
                byteLimitReached = limitReachedBeforePause,
                trafficEnabled = false,
                access = PeerAccessState(false, false),
                diagnostics = diagnostics.snapshot(),
                socks5Enabled = socks5ForwardingEnabled,
            )
        } else {
            current.copy(
                bytesToInternet = bytesToInternetBeforePause + current.bytesToInternet,
                bytesFromInternet = bytesFromInternetBeforePause + current.bytesFromInternet,
                byteLimitReached = current.byteLimitReached || limitReachedBeforePause,
            )
        }
    }

    fun lastDiagnostics(): ProxyDiagnosticSnapshot = diagnostics.snapshot()

    fun externalObservation(): ExternalSourceObservation? = externalObservation?.takeIf {
        android.os.SystemClock.elapsedRealtime() - it.observedAtElapsedMillis <= OBSERVATION_MAX_AGE_MILLIS
    }

    fun verificationEnabled(): Boolean = verificationEndpoint != null

    fun isBindingOwned(): Boolean = binding?.stillOwned() == true

    override fun close() {
        usageSessionId = UUID.randomUUID().toString()
        pause()
        localSetupRuntime.close()
        lastProxyPort = null
        binding = null
        localAddresses = emptySet()
        sessionByteLimit = null
        verificationEndpoint = null
        pacEnabled = true
        requireGuestApproval = false
        masqueServerConfiguration = null
        bytesToInternetBeforePause = 0L
        bytesFromInternetBeforePause = 0L
        limitReachedBeforePause = false
    }

    private fun startProxy(
        uplink: UplinkSelection,
        requiredWifiNetworks: Set<Network>,
        allowMetered: Boolean,
    ): Result<RuntimeReady> {
        val currentBinding = binding ?: return Result.failure(IllegalStateException("The hotspot interface is unavailable."))
        if (!currentBinding.stillOwned()) {
            return Result.failure(IllegalStateException("The hotspot address changed. Stop and start a new session."))
        }
        val consumed = bytesToInternetBeforePause + bytesFromInternetBeforePause
        val remaining = sessionByteLimit?.minus(consumed)
        if (remaining != null && remaining <= 0L) {
            return Result.failure(IllegalStateException("Session data limit reached. Stop and start a new session to reset it."))
        }
        val callbackSessionId = sessionId
        val trafficSession = usageSessionId
        val nextProxy = HttpConnectProxy(
            binding = currentBinding,
            localAddresses = localAddresses,
            outboundNetwork = AndroidOutboundNetwork(uplink.network),
            preferredPort = lastProxyPort ?: DEFAULT_PROXY_PORT,
            onGuestBytes = { peer, destination, bytes -> recordTraffic(trafficSession, peer, destination, bytes) },
            onFailedRequest = { peer, destination, reason -> recordFailure(trafficSession, peer, destination, reason) },
            requireGuestApproval = requireGuestApproval,
            diagnostics = diagnostics,
            onEvent = { event -> callbackHandler.post { onEvent(callbackSessionId, event, eventMessage(event)) } },
            byteLimit = remaining,
            requireVerification = verificationEndpoint != null,
            plainHttpForwardingEnabled = plainHttpForwardingEnabled,
            socks5ForwardingEnabled = socks5ForwardingEnabled,
            socksDatagramRoute = AndroidSocks5DatagramRoute(uplink.network),
            masqueServerConfiguration = masqueServerConfiguration,
        )
        val port = runCatching { nextProxy.start() }.getOrElse {
            nextProxy.close()
            return Result.failure(it)
        }
        proxy = nextProxy
        lastProxyPort = port
        if (!nextProxy.isListenerReady()) {
            nextProxy.close()
            proxy = null
            return Result.failure(IllegalStateException("The proxy listener did not pass its readiness check."))
        }
        uplinkMonitor?.close()
        val monitorSessionId = sessionId
        uplinkMonitor = DefaultUplinkMonitor(connectivityManager, uplink.network, requiredWifiNetworks, allowMetered) { change ->
            diagnostics.record("upstream_changed")
            nextProxy.stopForwarding()
            updateProxyReadiness(monitorSessionId, nextProxy)
            val event = ProxyEvent.UpstreamChanged(change.message, change.wifiAssociationLost)
            callbackHandler.post { onEvent(monitorSessionId, event, change.message) }
        }.also { monitor ->
            runCatching { monitor.start() }.onFailure {
                monitor.close()
                nextProxy.close()
                proxy = null
                diagnostics.record("upstream_monitor_failed")
                return Result.failure(it)
            }
        }
        verificationEndpoint?.let { endpoint ->
            val monitorSessionId = sessionId
            val monitor = ExternalSourceMonitor(uplink.network, endpoint) { result ->
                val observedAddress = result.getOrNull()?.sourceAddress
                val previousAddress = lastExternalAddress
                if (result.isFailure ||
                    previousAddress != null && observedAddress != null &&
                    !previousAddress.address.contentEquals(observedAddress.address)
                ) {
                    nextProxy.stopForwarding()
                    updateProxyReadiness(monitorSessionId, nextProxy)
                }
                callbackHandler.post { onSourceProbeResult(monitorSessionId, result) }
            }
            sourceMonitor = monitor
            runCatching { monitor.start() }.onFailure {
                monitor.close()
                sourceMonitor = null
                uplinkMonitor?.close()
                uplinkMonitor = null
                nextProxy.close()
                proxy = null
                return Result.failure(it)
            }
        }
        updateSetupSnapshot()
        return Result.success(
            RuntimeReady(
                proxyHost = currentBinding.hostAddress,
                proxyPort = port,
                masqueUriTemplate = masqueServerConfiguration?.uriTemplate,
            ),
        )
    }

    private fun onSourceProbeResult(sessionId: Long, result: Result<ExternalProbeResult>) {
        if (this.sessionId != sessionId || proxy == null) return
        val observation = result.getOrElse {
            proxy?.stopForwarding()
            updateSetupSnapshot()
            diagnostics.record("source_check_failed")
            onEvent(sessionId, ProxyEvent.ExternalProbeFailed, "The external source check failed. Sharing paused.")
            return
        }
        val previous = lastExternalAddress
        if (previous != null && !previous.address.contentEquals(observation.sourceAddress.address)) {
            proxy?.stopForwarding()
            updateSetupSnapshot()
            diagnostics.record("source_address_changed")
            onEvent(sessionId, ProxyEvent.ExternalAddressChanged, "External address changed. Sharing paused.")
            return
        }
        diagnostics.record("source_check_succeeded")
        lastExternalAddress = observation.sourceAddress
        externalObservation = ExternalSourceObservation(observation.addressFamily, observation.observedAtElapsedMillis)
        proxy?.setTrafficEnabled(true)
        updateSetupSnapshot()
        onEvent(sessionId, ProxyEvent.ExternalObservationChanged, null)
    }

    private fun updateSetupSnapshot() {
        setupStatus()
    }

    private fun updateProxyReadiness(generation: Long, currentProxy: HttpConnectProxy) {
        val metrics = currentProxy.snapshot()
        localSetupRuntime.updateProxyReadiness(
            generation,
            currentProxy.isListenerReady(),
            metrics.trafficEnabled,
            metrics.access.toSetupApprovalState(),
        )
    }

    private fun setupInput(): SetupRuntimeInput? {
        val currentBinding = binding ?: return null
        val currentPort = lastProxyPort ?: return null
        val currentProxy = proxy
        val metrics = currentProxy?.snapshot()
        return SetupRuntimeInput(
            generation = sessionId,
            binding = currentBinding,
            proxyPort = currentPort,
            proxyListenerReady = currentProxy?.isListenerReady() == true,
            proxyTrafficReady = metrics?.trafficEnabled == true,
            approvalState = metrics?.access?.toSetupApprovalState() ?: SetupApprovalState.AwaitingRequest,
            pacEnabled = pacEnabled,
            requireGuestApproval = requireGuestApproval,
            plainHttpForwardingEnabled = plainHttpForwardingEnabled,
            socks5ForwardingEnabled = socks5ForwardingEnabled,
        )
    }

    private fun eventMessage(event: ProxyEvent): String? = when (event) {
        ProxyEvent.AccessChanged -> null
        ProxyEvent.TunnelStarted -> null
        ProxyEvent.ListenerFailed -> "The proxy listener stopped accepting connections."
        ProxyEvent.HotspotInterfaceLost -> "The hotspot interface changed or disappeared."
        ProxyEvent.ByteLimitReached -> "Session data limit reached."
        ProxyEvent.ExternalObservationChanged -> null
        ProxyEvent.ExternalAddressChanged -> "External address changed. Sharing paused."
        ProxyEvent.ExternalProbeFailed -> "The external source check failed. Sharing paused."
        is ProxyEvent.UpstreamChanged -> event.reason
    }

    private fun PeerAccessState.toSetupApprovalState(): SetupApprovalState = when {
        !requireGuestApproval -> SetupApprovalState.NotRequired
        approvalPending -> SetupApprovalState.PendingApproval
        peerApproved -> SetupApprovalState.Approved
        else -> SetupApprovalState.AwaitingRequest
    }

    private companion object {
        const val OBSERVATION_MAX_AGE_MILLIS = 60_000L
    }
}
