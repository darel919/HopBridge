package com.github.darel919.hopbridge.enhanced

import android.content.Context
import android.net.Network
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.annotation.Keep
import java.net.InetAddress
import java.security.MessageDigest
import kotlin.system.exitProcess

class PrivilegedTetherService @Keep constructor(
    context: Context? = null,
) : IShizukuTetherService.Stub() {

    companion object {
        const val SERVICE_TAG = "hopbridge-privileged-tether"
        const val SERVICE_VERSION = CapabilityProbe.CONTRACT_VERSION
        const val PROCESS_NAME_SUFFIX = "privileged-tether"
    }

    private var testNetworkSession: AndroidTestNetworkSession? = null
    private val testNetworkServiceAvailable = runCatching {
        context?.getSystemService("test_network") != null
    }.getOrDefault(false)
    private val tetheringServiceAvailable = runCatching {
        context?.getSystemService("tethering") != null
    }.getOrDefault(false)

    init {
        if (context != null) testNetworkSession = AndroidTestNetworkSession(context)
    }

    override fun contractVersion(): Int = SERVICE_VERSION

    override fun probe(): Int = CapabilityProbe.maskOf(presentCapabilities())

    override fun serviceInfo(): String {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        return CapabilityProbe.describe(probe()) +
            " uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} " +
            "release=${Build.VERSION.RELEASE} fingerprint=${fingerprintDigest()} abi=$abi"
    }

    @Synchronized
    override fun createTestTun(): String = session().createTestTun()

    @Synchronized
    override fun duplicateTunFileDescriptor(): ParcelFileDescriptor = session().duplicateTunFileDescriptor()

    @Synchronized
    override fun awaitTestNetworkHandle(timeoutMillis: Int): Long =
        session().awaitTestNetworkHandle(timeoutMillis)

    @Synchronized
    override fun setPreferTestNetworks(prefer: Boolean, routeEpoch: Long, networkHandle: Long) {
        session().setPreferTestNetworks(prefer, routeEpoch, networkHandle)
    }

    @Synchronized
    override fun releaseTestNetwork(): String = testNetworkSession?.releaseTestNetwork().orEmpty()

    @Synchronized
    override fun destroy() {
        runCatching { testNetworkSession?.releaseTestNetwork() }
        testNetworkSession = null
        exitProcess(0)
    }

    private fun session(): AndroidTestNetworkSession {
        check(Process.myUid() == CapabilityProbe.SHELL_UID) { "Shizuku service is not running as shell" }
        return requireNotNull(testNetworkSession) {
            "Shizuku UserService did not provide its authorized Context"
        }
    }

    private fun fingerprintDigest(): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(Build.FINGERPRINT.toByteArray())
            .take(6)
            .joinToString("") { byte -> "%02x".format(byte) }
    }.getOrDefault("unavailable")

    private fun presentCapabilities(): List<Int> {
        val present = mutableListOf<Int>()
        if (Process.myUid() == CapabilityProbe.SHELL_UID) {
            present += CapabilityProbe.CAP_SHELL_UID
        }
        val testNetworkManager = classOrNull("android.net.TestNetworkManager")
        if (testNetworkManager != null && testNetworkServiceAvailable) {
            present += CapabilityProbe.CAP_TEST_NETWORK_CLASS
        }
        if (testNetworkServiceAvailable && hasCreateTunInterface(testNetworkManager)) {
            present += CapabilityProbe.CAP_CREATE_TUN_INTERFACE
        }
        if (testNetworkServiceAvailable && hasMethod(
                testNetworkManager,
                "setupTestNetwork",
                String::class.java,
                android.os.IBinder::class.java,
            )
        ) {
            present += CapabilityProbe.CAP_SETUP_TEST_NETWORK
        }
        if (testNetworkServiceAvailable && hasMethod(testNetworkManager, "teardownTestNetwork", Network::class.java)) {
            present += CapabilityProbe.CAP_TEARDOWN_TEST_NETWORK
        }
        val testNetworkInterface = classOrNull("android.net.TestNetworkInterface")
        if (hasMethod(testNetworkInterface, "getFileDescriptor")) {
            present += CapabilityProbe.CAP_TEST_INTERFACE_FILE_DESCRIPTOR
        }
        if (hasMethod(testNetworkInterface, "getInterfaceName")) {
            present += CapabilityProbe.CAP_TEST_INTERFACE_NAME
        }
        val tetheringManager = classOrNull("android.net.TetheringManager")
        if (tetheringServiceAvailable && hasMethod(
                tetheringManager,
                "setPreferTestNetworks",
                java.lang.Boolean.TYPE,
            )
        ) {
            present += CapabilityProbe.CAP_PREFER_TEST_NETWORKS
        }
        if (hasMethod(tetheringManager, "startTethering")) {
            present += CapabilityProbe.CAP_START_TETHERING
        }
        if (hasMethod(tetheringManager, "stopTethering")) {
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

    private fun hasMethod(owner: Class<*>?, name: String): Boolean =
        runCatching { owner?.methods?.any { method -> method.name == name } == true }.getOrDefault(false)

    private fun hasMethod(owner: Class<*>?, name: String, vararg parameterTypes: Class<*>): Boolean =
        runCatching { owner?.getMethod(name, *parameterTypes) != null }.getOrDefault(false)

    private fun hasCreateTunInterface(owner: Class<*>?): Boolean = runCatching {
        owner?.methods?.any { method ->
            method.name == "createTunInterface" && method.parameterTypes.size == 1 &&
                (java.util.Collection::class.java.isAssignableFrom(method.parameterTypes[0]) ||
                    method.parameterTypes[0].isArray &&
                    method.parameterTypes[0].componentType.name == "android.net.LinkAddress")
        } == true
    }.getOrDefault(false)

    private fun hasField(owner: Class<*>?, name: String): Boolean =
        runCatching { owner?.getField(name) != null }.getOrDefault(false)

    private fun hasLinkAddressConstructor(owner: Class<*>?): Boolean =
        runCatching { owner?.getConstructor(InetAddress::class.java, java.lang.Integer.TYPE) != null }
            .getOrDefault(false)
}
