package com.github.darel919.hopbridge.proxy.masque

import java.io.IOException
import java.net.InetAddress

@JvmInline
internal value class MasqueGeneration(val value: Long)

internal enum class MasqueDirection {
    CLIENT_TO_NETWORK,
    NETWORK_TO_CLIENT,
}

internal sealed interface MasqueAdmission {
    data class Approved(val lease: MasquePeerLease) : MasqueAdmission
    data object Disabled : MasqueAdmission
    data object ApprovalPending : MasqueAdmission
    data object PeerRejected : MasqueAdmission
}

internal interface MasqueApprovalGate {
    val generation: MasqueGeneration
    fun authorize(peer: InetAddress): MasqueAdmission
}

internal interface MasquePeerLease : AutoCloseable {
    val generation: MasqueGeneration
    val peer: InetAddress
    fun isActive(): Boolean
    fun onRevoked(action: () -> Unit): AutoCloseable
}

internal data class MasqueResolvedTarget(
    val generation: MasqueGeneration,
    val host: String,
    val address: InetAddress,
    val port: Int,
) {
    init {
        require(host.isNotBlank())
        require(port in 1..65535)
    }
}

internal interface MasqueRoute {
    val generation: MasqueGeneration
    val localAddresses: Set<InetAddress>
    fun isCurrent(): Boolean
    fun onInvalidated(action: () -> Unit): AutoCloseable
    @Throws(IOException::class)
    fun resolve(host: String): List<InetAddress>
    @Throws(IOException::class)
    fun openConnectedDatagram(target: MasqueResolvedTarget): MasqueConnectedDatagram
}

internal interface MasqueConnectedDatagram : AutoCloseable {
    val target: MasqueResolvedTarget
    @Throws(IOException::class)
    fun send(payload: ByteArray)
    @Throws(IOException::class)
    fun receive(): ByteArray?
}

internal interface MasqueTrafficLimits {
    val generation: MasqueGeneration
    fun isTrafficAllowed(): Boolean
    fun onTrafficStopped(action: () -> Unit): AutoCloseable
    fun reserve(
        peer: InetAddress,
        target: MasqueResolvedTarget,
        direction: MasqueDirection,
        payloadBytes: Int,
    ): MasquePayloadReservation?
}

internal interface MasquePayloadReservation : AutoCloseable {
    fun commit()
}

internal interface MasqueSessionQuota {
    fun tryAcquire(): Boolean
    fun release()
}
