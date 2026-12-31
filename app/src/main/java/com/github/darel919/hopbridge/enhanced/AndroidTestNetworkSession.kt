package com.github.darel919.hopbridge.enhanced

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.lang.reflect.Array
import java.net.InetAddress

internal class AndroidTestNetworkSession(
    context: Context,
) {
    private val connectivityManager = requireNotNull(
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager,
    ) { "connectivity service is unavailable" }
    private val testNetworkManager = requireNotNull(context.getSystemService(TEST_NETWORK_SERVICE)) {
        "test-network service is unavailable"
    }
    private val tetheringManager = requireNotNull(context.getSystemService(TETHERING_SERVICE)) {
        "tethering service is unavailable"
    }
    private var active: ActiveTestNetwork? = null

    @Synchronized
    fun createTestTun(): String {
        check(active == null) { "a test-TUN session is already active" }
        val tun = createTunInterface()
        val pending = ActiveTestNetwork(tun.interfaceName, tun.fileDescriptor, Binder())
        try {
            setupTestNetwork(pending.interfaceName, pending.lifetimeToken)
            active = pending
            return pending.interfaceName
        } catch (failure: Exception) {
            runCatching { pending.fileDescriptor?.close() }
            throw failure
        }
    }

    @Synchronized
    fun duplicateTunFileDescriptor(): ParcelFileDescriptor {
        val session = requireNotNull(active) { "test-TUN has not been created" }
        return ParcelFileDescriptor.dup(requireNotNull(session.fileDescriptor).fileDescriptor)
    }

    @Synchronized
    fun awaitTestNetworkHandle(timeoutMillis: Int): Long {
        require(timeoutMillis in 1..MAX_NETWORK_WAIT_MILLIS) { "invalid test-network timeout" }
        val session = requireNotNull(active) { "test-TUN has not been created" }
        session.network?.let { return it.networkHandle }
        requestKeepAlive(session)
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            val network = connectivityManager.allNetworks.firstOrNull { candidate ->
                connectivityManager.getLinkProperties(candidate)?.interfaceName == session.interfaceName
            }
            if (network != null) {
                session.network = network
                return network.networkHandle
            }
            SystemClock.sleep(minOf(AVAILABILITY_POLL_MILLIS, deadline - SystemClock.elapsedRealtime()))
        }
        throw IllegalStateException("test-TUN network did not become available before timeout")
    }

    @Synchronized
    fun setPreferTestNetworks(prefer: Boolean, routeEpoch: Long, networkHandle: Long) {
        val session = requireNotNull(active) { "test-TUN has not been created" }
        if (prefer) {
            require(routeEpoch > 0L) { "route epoch must be positive before enabling test networks" }
            require(networkHandle > 0L) { "VPN network handle must be positive before enabling test networks" }
            check(routeEpoch > session.lastRouteEpoch) { "datapath route epoch did not advance" }
            check(session.network != null) { "test-TUN network is not available" }
            session.preferenceMayBeEnabled = true
        }
        val method = tetheringManager.javaClass.getMethod("setPreferTestNetworks", java.lang.Boolean.TYPE)
        method.invoke(tetheringManager, prefer)
        if (prefer) {
            session.lastRouteEpoch = routeEpoch
        } else {
            session.preferenceMayBeEnabled = false
        }
    }

    @Synchronized
    fun releaseTestNetwork(): String {
        val session = active ?: return ""
        val failures = mutableListOf<String>()
        if (session.preferenceMayBeEnabled) {
            attempt(failures, "disable test-network preference") {
                setPreferTestNetworks(false, 0L, 0L)
            } { session.preferenceMayBeEnabled = false }
        }
        session.keepAliveCallback?.let { callback ->
            attempt(failures, "release test-network keepalive") {
                connectivityManager.unregisterNetworkCallback(callback)
            } { session.keepAliveCallback = null }
        }
        session.network?.let { network ->
            attempt(failures, "teardown test network") { teardownTestNetwork(network) } {
                session.network = null
            }
        }
        session.fileDescriptor?.let { descriptor ->
            attempt(failures, "close test-TUN descriptor") { descriptor.close() } {
                session.fileDescriptor = null
            }
        }
        if (!session.preferenceMayBeEnabled && session.keepAliveCallback == null &&
            session.network == null && session.fileDescriptor == null
        ) {
            active = null
        }
        return failures.joinToString("; ")
    }

    private fun createTunInterface(): CreatedTun {
        val linkAddressClass = Class.forName(LINK_ADDRESS_CLASS)
        val constructor = linkAddressClass.getConstructor(InetAddress::class.java, java.lang.Integer.TYPE)
        val addresses = listOf(
            constructor.newInstance(InetAddress.getByName(IPV4_TUN_ADDRESS), IPV4_PREFIX_LENGTH),
            constructor.newInstance(InetAddress.getByName(IPV6_TUN_ADDRESS), IPV6_PREFIX_LENGTH),
        )
        val method = testNetworkManager.javaClass.methods.firstOrNull { candidate ->
            candidate.name == CREATE_TUN_METHOD && candidate.parameterTypes.size == 1 &&
                (Collection::class.java.isAssignableFrom(candidate.parameterTypes[0]) ||
                    candidate.parameterTypes[0].isArray &&
                    candidate.parameterTypes[0].componentType.isAssignableFrom(linkAddressClass))
        } ?: throw IllegalStateException("test-network TUN creation method is unavailable")
        val argument = if (method.parameterTypes[0].isArray) {
            Array.newInstance(linkAddressClass, addresses.size).also { array ->
                addresses.forEachIndexed { index, address -> Array.set(array, index, address) }
            }
        } else {
            addresses
        }
        val testInterface = requireNotNull(method.invoke(testNetworkManager, argument)) {
            "test-network service returned no TUN interface"
        }
        val interfaceName = testInterface.javaClass.getMethod("getInterfaceName")
            .invoke(testInterface) as? String
        val fileDescriptor = testInterface.javaClass.getMethod("getFileDescriptor")
            .invoke(testInterface) as? ParcelFileDescriptor
        val validName = requireNotNull(interfaceName?.takeIf { it.isNotBlank() }) {
            "test-network service returned no interface name"
        }
        val validDescriptor = requireNotNull(fileDescriptor) {
            "test-network service returned no TUN descriptor"
        }
        check(validDescriptor.fd >= 0) { "test-network service returned an invalid TUN descriptor" }
        return CreatedTun(validName, validDescriptor)
    }

    private fun setupTestNetwork(interfaceName: String, lifetimeToken: IBinder) {
        val method = testNetworkManager.javaClass.methods.firstOrNull { candidate ->
            candidate.name == SETUP_TEST_NETWORK_METHOD && candidate.parameterTypes.contentEquals(
                arrayOf(String::class.java, IBinder::class.java),
            )
        } ?: throw IllegalStateException("test-network setup method is unavailable")
        method.invoke(testNetworkManager, interfaceName, lifetimeToken)
    }

    private fun requestKeepAlive(session: ActiveTestNetwork) {
        if (session.keepAliveCallback != null) return
        val transport = NetworkCapabilities::class.java.getField(TEST_TRANSPORT_FIELD).getInt(null)
        val request = NetworkRequest.Builder()
            .clearCapabilities()
            .addTransportType(transport)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {}
        connectivityManager.requestNetwork(request, callback)
        session.keepAliveCallback = callback
    }

    private fun teardownTestNetwork(network: Network) {
        val method = testNetworkManager.javaClass.getMethod("teardownTestNetwork", Network::class.java)
        method.invoke(testNetworkManager, network)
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

    private data class CreatedTun(
        val interfaceName: String,
        val fileDescriptor: ParcelFileDescriptor,
    )

    private data class ActiveTestNetwork(
        val interfaceName: String,
        var fileDescriptor: ParcelFileDescriptor?,
        val lifetimeToken: IBinder,
        var network: Network? = null,
        var keepAliveCallback: ConnectivityManager.NetworkCallback? = null,
        var preferenceMayBeEnabled: Boolean = false,
        var lastRouteEpoch: Long = 0L,
    )

    private companion object {
        const val TEST_NETWORK_SERVICE = "test_network"
        const val TETHERING_SERVICE = "tethering"
        const val LINK_ADDRESS_CLASS = "android.net.LinkAddress"
        const val CREATE_TUN_METHOD = "createTunInterface"
        const val SETUP_TEST_NETWORK_METHOD = "setupTestNetwork"
        const val TEST_TRANSPORT_FIELD = "TRANSPORT_TEST"
        const val IPV4_TUN_ADDRESS = "192.0.2.2"
        const val IPV4_PREFIX_LENGTH = 24
        const val IPV6_TUN_ADDRESS = "2001:db8::2"
        const val IPV6_PREFIX_LENGTH = 64
        const val AVAILABILITY_POLL_MILLIS = 100L
        const val MAX_NETWORK_WAIT_MILLIS = 30_000
    }
}
