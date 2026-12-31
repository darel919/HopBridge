package com.github.darel919.hopbridge.enhanced

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

internal data class PreparedTestTun(
    val interfaceName: String,
    val testNetworkHandle: Long,
)

internal class OwnedTunFileDescriptor(
    val fileDescriptor: Int,
    private val closeAction: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)

    init {
        require(fileDescriptor >= 0)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            closeAction()
        } catch (failure: Exception) {
            closed.set(false)
            throw failure
        }
    }
}

internal interface PrivilegedTestNetworkPort {
    fun createTestTun(): String
    fun duplicateTunFileDescriptor(): OwnedTunFileDescriptor
    fun awaitTestNetworkHandle(timeoutMillis: Int): Long
    fun setPreferTestNetworks(prefer: Boolean, routeEpoch: Long, networkHandle: Long)
    fun releaseTestNetwork()
}

internal interface DatapathHandoff {
    fun startBlocked(tunFileDescriptor: Int, mtu: Int)
    fun setRoute(epoch: Long, networkHandle: Long)
    fun block(epoch: Long)
    fun stop()
}

internal enum class SessionResourceState {
    IDLE,
    PREPARING,
    PREPARED,
    ACTIVE,
    STOPPING,
    CLEANUP_REQUIRED,
}

internal class SessionResources(
    private val privileged: PrivilegedTestNetworkPort,
    private val datapath: DatapathHandoff,
    private val mtu: Int = DEFAULT_MTU,
    private val availabilityTimeoutMillis: Int = DEFAULT_AVAILABILITY_TIMEOUT_MILLIS,
) {
    private var resourceState = SessionResourceState.IDLE
    private var tunFileDescriptor: OwnedTunFileDescriptor? = null
    private var remoteAcquireAttempted = false
    private var datapathStartAttempted = false
    private var preferenceMayBeEnabled = false
    private var routeEpoch: Long? = null

    val state: SessionResourceState
        @Synchronized get() = resourceState

    @Synchronized
    fun prepare(): PreparedTestTun {
        check(resourceState == SessionResourceState.IDLE) {
            "test-TUN resources are already allocated or need cleanup"
        }
        resourceState = SessionResourceState.PREPARING
        try {
            remoteAcquireAttempted = true
            val interfaceName = privileged.createTestTun().also { name ->
                check(name.isNotBlank()) { "test-TUN interface name is empty" }
            }
            val handle = privileged.awaitTestNetworkHandle(availabilityTimeoutMillis)
            check(handle > 0L) { "test-TUN network handle is invalid" }
            tunFileDescriptor = privileged.duplicateTunFileDescriptor()
            datapathStartAttempted = true
            datapath.startBlocked(requireNotNull(tunFileDescriptor).fileDescriptor, mtu)
            resourceState = SessionResourceState.PREPARED
            return PreparedTestTun(interfaceName, handle)
        } catch (failure: Exception) {
            throw failAndCleanup(failure)
        }
    }

    @Synchronized
    fun handoffDatapathTo(epoch: Long, networkHandle: Long) {
        check(resourceState == SessionResourceState.PREPARED || resourceState == SessionResourceState.ACTIVE) {
            "test-TUN resources are not ready for a datapath handoff"
        }
        require(epoch > 0L) { "route epoch must be positive" }
        require(networkHandle > 0L) { "VPN network handle must be positive" }
        val previousEpoch = routeEpoch
        check(previousEpoch == null || epoch > previousEpoch) {
            "route epoch must advance for each datapath handoff"
        }
        try {
            if (previousEpoch != null) datapath.block(previousEpoch)
            routeEpoch = epoch
            datapath.setRoute(epoch, networkHandle)
            preferenceMayBeEnabled = true
            privileged.setPreferTestNetworks(true, epoch, networkHandle)
            resourceState = SessionResourceState.ACTIVE
        } catch (failure: Exception) {
            throw failAndCleanup(failure)
        }
    }

    @Synchronized
    fun release(): List<String> = cleanup()

    private fun failAndCleanup(failure: Exception): Exception {
        cleanup().forEach { cleanupFailure -> failure.addSuppressed(IllegalStateException(cleanupFailure)) }
        return failure
    }

    private fun cleanup(): List<String> {
        if (resourceState == SessionResourceState.IDLE) return emptyList()
        resourceState = SessionResourceState.STOPPING
        val failures = mutableListOf<String>()
        routeEpoch?.let { epoch ->
            attempt(failures, "block datapath") { datapath.block(epoch) }
        }
        if (datapathStartAttempted) {
            attempt(failures, "stop datapath") { datapath.stop() } {
                datapathStartAttempted = false
                routeEpoch = null
            }
        }
        if (preferenceMayBeEnabled) {
            attempt(failures, "disable test-network preference") {
                privileged.setPreferTestNetworks(false, routeEpoch ?: 0L, 0L)
            } {
                preferenceMayBeEnabled = false
            }
        }
        if (remoteAcquireAttempted) {
            attempt(failures, "release test network") { privileged.releaseTestNetwork() } {
                remoteAcquireAttempted = false
            }
        }
        tunFileDescriptor?.let { descriptor ->
            attempt(failures, "close duplicated TUN descriptor") { descriptor.close() } {
                tunFileDescriptor = null
            }
        }
        resourceState = if (failures.isEmpty()) SessionResourceState.IDLE else SessionResourceState.CLEANUP_REQUIRED
        return failures
    }

    private inline fun attempt(
        failures: MutableList<String>,
        operation: String,
        action: () -> Unit,
        onSuccess: () -> Unit = {},
    ) {
        try {
            action()
            onSuccess()
        } catch (failure: Exception) {
            failures += "$operation: ${failure.message ?: failure.javaClass.simpleName}"
        }
    }

    private companion object {
        const val DEFAULT_MTU = 1500
        const val DEFAULT_AVAILABILITY_TIMEOUT_MILLIS = 10_000
    }
}
