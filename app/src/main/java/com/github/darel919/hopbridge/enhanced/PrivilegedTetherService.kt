package com.github.darel919.hopbridge.enhanced

import android.os.Build
import android.os.Process
import java.net.InetAddress
import kotlin.system.exitProcess

class PrivilegedTetherService : IShizukuTetherService.Stub() {

    companion object {
        const val SERVICE_TAG = "hopbridge-privileged-tether"
        const val SERVICE_VERSION = 1
        const val PROCESS_NAME_SUFFIX = "privileged-tether"
    }

    override fun probe(): Int = CapabilityProbe.maskOf(presentCapabilities())

    override fun serviceInfo(): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        return CapabilityProbe.describe(probe()) +
            " uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} " +
            "release=${Build.VERSION.RELEASE} build=${Build.ID} " +
            "fingerprint=${Build.FINGERPRINT} abi=$abi"
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun presentCapabilities(): List<Int> {
        val present = mutableListOf<Int>()
        if (Process.myUid() == CapabilityProbe.SHELL_UID) {
            present += CapabilityProbe.CAP_SHELL_UID
        }
        val testNetworkManager = classOrNull("android.net.TestNetworkManager")
        if (testNetworkManager != null) {
            present += CapabilityProbe.CAP_TEST_NETWORK_CLASS
        }
        if (hasAnyMethod(testNetworkManager, "createTunInterface")) {
            present += CapabilityProbe.CAP_CREATE_TUN_INTERFACE
        }
        if (hasAnyMethod(testNetworkManager, "setupTestNetwork")) {
            present += CapabilityProbe.CAP_SETUP_TEST_NETWORK
        }
        if (hasAnyMethod(testNetworkManager, "teardownTestNetwork")) {
            present += CapabilityProbe.CAP_TEARDOWN_TEST_NETWORK
        }
        val testNetworkInterface = classOrNull("android.net.TestNetworkInterface")
        if (hasAnyMethod(testNetworkInterface, "getFileDescriptor")) {
            present += CapabilityProbe.CAP_TEST_INTERFACE_FILE_DESCRIPTOR
        }
        if (hasAnyMethod(testNetworkInterface, "getInterfaceName")) {
            present += CapabilityProbe.CAP_TEST_INTERFACE_NAME
        }
        val tetheringManager = classOrNull("android.net.TetheringManager")
        if (hasMethod(tetheringManager, "setPreferTestNetworks", java.lang.Boolean.TYPE)) {
            present += CapabilityProbe.CAP_PREFER_TEST_NETWORKS
        }
        if (hasAnyMethod(tetheringManager, "startTethering")) {
            present += CapabilityProbe.CAP_START_TETHERING
        }
        if (hasAnyMethod(tetheringManager, "stopTethering")) {
            present += CapabilityProbe.CAP_STOP_TETHERING
        }
        val networkCapabilities = classOrNull("android.net.NetworkCapabilities")
        if (hasField(networkCapabilities, "TRANSPORT_TEST")) {
            present += CapabilityProbe.CAP_TRANSPORT_TEST_FIELD
        }
        val linkAddress = classOrNull("android.net.LinkAddress")
        if (hasLinkAddressConstructor(linkAddress)) {
            present += CapabilityProbe.CAP_LINK_ADDRESS_CONSTRUCTOR
        }
        return present
    }

    private fun classOrNull(name: String): Class<*>? =
        runCatching { Class.forName(name) }.getOrNull()

    private fun hasAnyMethod(owner: Class<*>?, name: String): Boolean =
        runCatching {
            owner != null && owner.declaredMethods.any { method -> method.name == name }
        }.getOrDefault(false)

    private fun hasMethod(owner: Class<*>?, name: String, vararg parameterTypes: Class<*>): Boolean =
        runCatching { owner?.getMethod(name, *parameterTypes) != null }.getOrDefault(false)

    private fun hasField(owner: Class<*>?, name: String): Boolean =
        runCatching { owner?.getField(name) != null }.getOrDefault(false)

    private fun hasLinkAddressConstructor(owner: Class<*>?): Boolean =
        runCatching {
            owner != null && owner.declaredConstructors.any { constructor ->
                constructor.parameterTypes.contentEquals(
                    arrayOf<Class<*>>(InetAddress::class.java, java.lang.Integer.TYPE),
                )
            }
        }.getOrDefault(false)
}
