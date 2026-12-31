package com.github.darel919.hopbridge.enhanced

import android.os.ParcelFileDescriptor

internal class ShizukuTestNetworkPort(
    private val service: IShizukuTetherService,
) : PrivilegedTestNetworkPort {
    private var interfaceName: String? = null

    init {
        check(CapabilityProbe.isCompatibleContract(service.contractVersion())) {
            "Shizuku service contract is incompatible"
        }
    }

    @Synchronized
    override fun createTestTun(): String {
        check(interfaceName == null) { "a test-TUN session is already allocated" }
        return service.createTestTun().also { name ->
            check(name.isNotBlank()) { "privileged service returned an empty test-TUN name" }
            interfaceName = name
        }
    }

    override fun duplicateTunFileDescriptor(): OwnedTunFileDescriptor {
        val descriptor = requireNotNull(service.duplicateTunFileDescriptor()) {
            "privileged service did not return a TUN descriptor"
        }
        return try {
            OwnedTunFileDescriptor(descriptor.fd) { descriptor.close() }
        } catch (failure: Exception) {
            runCatching { descriptor.close() }
            throw failure
        }
    }

    override fun awaitTestNetworkHandle(timeoutMillis: Int): Long =
        service.awaitTestNetworkHandle(timeoutMillis).also { handle ->
            check(handle > 0L) { "privileged service returned an invalid test-network handle" }
        }

    override fun setPreferTestNetworks(prefer: Boolean, routeEpoch: Long, networkHandle: Long) {
        service.setPreferTestNetworks(prefer, routeEpoch, networkHandle)
    }

    @Synchronized
    override fun releaseTestNetwork() {
        val message = service.releaseTestNetwork()
        if (message.isNotBlank()) throw IllegalStateException(message)
        interfaceName = null
    }
}
