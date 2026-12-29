package com.github.darel919.net2share.setup

import com.github.darel919.net2share.hotspot.HotspotInterfaceBinding
import java.net.Inet4Address

@JvmInline
internal value class ListenerPort private constructor(val number: Int) {
    companion object {
        fun from(value: Int): ListenerPort {
            require(value in 1..65_535)
            return ListenerPort(value)
        }
    }
}

internal data class SetupEndpoint(
    val address: Inet4Address,
    val port: ListenerPort,
) {
    val authority: String
        get() = "${address.hostAddress}:${port.number}"

    val origin: String
        get() = "http://$authority"

    val pageUrl: String
        get() = "$origin/"

    val pacUrl: String
        get() = "$origin/proxy.pac"

    companion object {
        fun from(binding: HotspotInterfaceBinding, port: Int): SetupEndpoint =
            SetupEndpoint(binding.address, ListenerPort.from(port))
    }
}

internal data class ProxyEndpoint(
    val address: Inet4Address,
    val port: ListenerPort,
) {
    val authority: String
        get() = "${address.hostAddress}:${port.number}"

    companion object {
        fun from(binding: HotspotInterfaceBinding, port: Int): ProxyEndpoint =
            ProxyEndpoint(binding.address, ListenerPort.from(port))
    }
}

internal enum class SetupApprovalState {
    AwaitingRequest,
    PendingApproval,
    Approved,
}

internal enum class SetupFailureKind {
    BindFailed,
    HealthCheckFailed,
    ListenerStopped,
}

internal data class SetupSessionSnapshot(
    val generation: Long,
    val setupEndpoint: SetupEndpoint,
    val proxyEndpoint: ProxyEndpoint,
    val setupListenerReady: Boolean,
    val proxyListenerReady: Boolean,
    val proxyTrafficReady: Boolean,
    val approvalState: SetupApprovalState,
    val pacEnabled: Boolean,
    val failureKind: SetupFailureKind? = null,
    val plainHttpForwardingEnabled: Boolean = false,
) {
    init {
        require(generation > 0L)
    }

    val proxyReady: Boolean
        get() = proxyListenerReady && proxyTrafficReady

    val pacReady: Boolean
        get() = setupListenerReady && pacEnabled && proxyReady

    fun guestPageModel(hints: GuestClientHints = GuestClientHints.from(null, null)): GuestSetupPageModel = GuestSetupPageModel(
        generation = generation,
        setupUrl = setupEndpoint.pageUrl,
        pacUrl = setupEndpoint.pacUrl.takeIf { pacEnabled },
        pacEnabled = pacEnabled,
        proxyHost = proxyEndpoint.address.hostAddress,
        proxyPort = proxyEndpoint.port.number,
        proxyReady = proxyReady,
        proxyAuthenticationRequired = true,
        proxyAuthenticationUsesStandardChallenge = true,
        proxyAuthenticationUsername = GuestSetupPageModel.PROXY_USERNAME,
        manualFallbackWhenClientCannotAuthenticate = true,
        language = hints.language,
        suggestedPlatform = hints.suggestedPlatform,
        sourceUrl = GuestSetupPageModel.SOURCE_URL,
    )

    fun serviceStatus(observations: SetupObservationSnapshot): SetupServiceStatus = SetupServiceStatus(
        generation = generation,
        setupUrl = setupEndpoint.pageUrl.takeIf { setupListenerReady },
        pacUrl = setupEndpoint.pacUrl.takeIf { setupListenerReady && pacEnabled },
        pacEnabled = pacEnabled,
        setupListenerReady = setupListenerReady,
        proxyListenerReady = proxyListenerReady,
        proxyTrafficReady = proxyTrafficReady,
        approvalState = approvalState,
        unavailableReason = failureKind?.displayMessage(),
        observations = observations,
        plainHttpForwardingEnabled = plainHttpForwardingEnabled,
    )
}

internal data class GuestSetupPageModel(
    val generation: Long,
    val setupUrl: String,
    val pacUrl: String?,
    val pacEnabled: Boolean,
    val proxyHost: String,
    val proxyPort: Int,
    val proxyReady: Boolean,
    val proxyAuthenticationRequired: Boolean,
    val proxyAuthenticationUsesStandardChallenge: Boolean,
    val proxyAuthenticationUsername: String,
    val manualFallbackWhenClientCannotAuthenticate: Boolean,
    val language: GuestSetupLanguage,
    val suggestedPlatform: GuestPlatform,
    val sourceUrl: String,
) {
    companion object {
        const val PROXY_USERNAME = "net2share"
        const val SOURCE_URL = "https://github.com/darel919/net2share"
    }
}

internal data class SetupServiceStatus(
    val generation: Long,
    val setupUrl: String?,
    val pacUrl: String?,
    val pacEnabled: Boolean,
    val setupListenerReady: Boolean,
    val proxyListenerReady: Boolean,
    val proxyTrafficReady: Boolean,
    val approvalState: SetupApprovalState,
    val unavailableReason: String?,
    val observations: SetupObservationSnapshot,
    val plainHttpForwardingEnabled: Boolean = false,
) {
    val proxyReady: Boolean
        get() = proxyListenerReady && proxyTrafficReady

    val pacReady: Boolean
        get() = setupListenerReady && pacEnabled && proxyReady
}

internal fun SetupFailureKind.displayMessage(): String = when (this) {
    SetupFailureKind.BindFailed -> "The local setup listener could not start. Use the manual proxy settings shown on the tablet."
    SetupFailureKind.HealthCheckFailed -> "The local setup listener did not pass its health check. Use the manual proxy settings shown on the tablet."
    SetupFailureKind.ListenerStopped -> "The local setup listener stopped. Use the manual proxy settings shown on the tablet."
}
