package com.github.darel919.net2share.setup

import android.os.SystemClock
import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding

internal data class SetupRuntimeInput(
    val generation: Long,
    val binding: HotspotInterfaceBinding,
    val proxyPort: Int,
    val proxyListenerReady: Boolean,
    val proxyTrafficReady: Boolean,
    val approvalState: SetupApprovalState,
    val pacEnabled: Boolean,
    val requireGuestApproval: Boolean,
    val plainHttpForwardingEnabled: Boolean = false,
    val socks5ForwardingEnabled: Boolean = false,
)

internal class LocalSetupRuntime(
    private val onObservation: (Long) -> Unit = {},
) : AutoCloseable {
    private var server: LocalSetupServer? = null
    private var state: SetupSessionState? = null
    private var failureKind: SetupFailureKind? = null
    private var lastInput: SetupRuntimeInput? = null

    @Synchronized
    fun update(input: SetupRuntimeInput): SetupServiceStatus {
        val previousInput = lastInput
        if (previousInput != null && input.generation < previousInput.generation) {
            return currentStatus(previousInput)
        }
        lastInput = input
        val existing = server
        if (existing != null && !existing.isReady()) {
            existing.close()
            server = null
            state = null
            failureKind = SetupFailureKind.ListenerStopped
        }
        if (server == null) startListener(input)
        val currentState = state ?: return unavailableStatus(input)
        val current = currentState.snapshot()
        val next = SetupSessionSnapshot(
            generation = input.generation,
            setupEndpoint = current.setupEndpoint,
            proxyEndpoint = ProxyEndpoint.from(input.binding, input.proxyPort),
            setupListenerReady = server?.isReady() == true,
            proxyListenerReady = input.proxyListenerReady,
            proxyTrafficReady = input.proxyTrafficReady,
            approvalState = input.approvalState,
            pacEnabled = input.pacEnabled,
            requireGuestApproval = input.requireGuestApproval,
            failureKind = failureKind,
            plainHttpForwardingEnabled = input.plainHttpForwardingEnabled,
            socks5ForwardingEnabled = input.socks5ForwardingEnabled,
        )
        currentState.update(next)
        return next.serviceStatus(currentState.observations())
    }

    @Synchronized
    fun updateProxyReadiness(
        generation: Long,
        listenerReady: Boolean,
        trafficReady: Boolean,
        approvalState: SetupApprovalState,
    ) {
        val currentState = state ?: return
        val current = currentState.snapshot()
        if (current.generation != generation) return
        currentState.update(
            current.copy(
                proxyListenerReady = listenerReady,
                proxyTrafficReady = trafficReady,
                approvalState = approvalState,
            ),
        )
    }

    @Synchronized
    override fun close() {
        server?.close()
        server = null
        state = null
        failureKind = null
        lastInput = null
    }

    private fun startListener(input: SetupRuntimeInput) {
        val nextServer = LocalSetupServer(input.binding, onObservation = onObservation)
        val setupPort = runCatching { nextServer.bind() }.getOrElse {
            nextServer.close()
            failureKind = SetupFailureKind.BindFailed
            return
        }
        val initial = SetupSessionSnapshot(
            generation = input.generation,
            setupEndpoint = SetupEndpoint(input.binding.address, setupPort),
            proxyEndpoint = ProxyEndpoint.from(input.binding, input.proxyPort),
            setupListenerReady = true,
            proxyListenerReady = input.proxyListenerReady,
            proxyTrafficReady = input.proxyTrafficReady,
            approvalState = input.approvalState,
            pacEnabled = input.pacEnabled,
            requireGuestApproval = input.requireGuestApproval,
            plainHttpForwardingEnabled = input.plainHttpForwardingEnabled,
            socks5ForwardingEnabled = input.socks5ForwardingEnabled,
        )
        val nextState = SetupSessionState(initial, SystemClock::elapsedRealtime)
        val healthy = runCatching {
            nextServer.start(nextState)
            nextServer.isReady()
        }.getOrDefault(false)
        if (!healthy) {
            nextServer.close()
            failureKind = SetupFailureKind.HealthCheckFailed
            return
        }
        server = nextServer
        state = nextState
        failureKind = null
    }

    private fun currentStatus(input: SetupRuntimeInput): SetupServiceStatus {
        val currentState = state ?: return unavailableStatus(input)
        val current = currentState.snapshot()
        return current.serviceStatus(currentState.observations())
    }

    private fun unavailableStatus(input: SetupRuntimeInput): SetupServiceStatus = SetupServiceStatus(
        generation = input.generation,
        setupUrl = null,
        pacUrl = null,
        pacEnabled = input.pacEnabled,
        setupListenerReady = false,
        proxyListenerReady = input.proxyListenerReady,
        proxyTrafficReady = input.proxyTrafficReady,
        approvalState = input.approvalState,
        unavailableReason = failureKind?.displayMessage(),
        observations = SetupObservationSnapshot.empty(input.generation),
        requireGuestApproval = input.requireGuestApproval,
        plainHttpForwardingEnabled = input.plainHttpForwardingEnabled,
        socks5ForwardingEnabled = input.socks5ForwardingEnabled,
    )
}
