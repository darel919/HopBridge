package com.github.darel919.hopbridge.enhanced

object CapabilityProbe {

    const val CONTRACT_VERSION = 2
    const val SHELL_UID = 2000

    const val CAP_SHELL_UID: Int = 1 shl 0
    const val CAP_TEST_NETWORK_CLASS: Int = 1 shl 1
    const val CAP_CREATE_TUN_INTERFACE: Int = 1 shl 2
    const val CAP_SETUP_TEST_NETWORK: Int = 1 shl 3
    const val CAP_TEARDOWN_TEST_NETWORK: Int = 1 shl 4
    const val CAP_TEST_INTERFACE_FILE_DESCRIPTOR: Int = 1 shl 5
    const val CAP_TEST_INTERFACE_NAME: Int = 1 shl 6
    const val CAP_PREFER_TEST_NETWORKS: Int = 1 shl 7
    const val CAP_START_TETHERING: Int = 1 shl 8
    const val CAP_STOP_TETHERING: Int = 1 shl 9
    const val CAP_TRANSPORT_TEST_FIELD: Int = 1 shl 10
    const val CAP_LINK_ADDRESS_CONSTRUCTOR: Int = 1 shl 11

    const val REQUIRED_MASK: Int =
        CAP_SHELL_UID or
            CAP_TEST_NETWORK_CLASS or
            CAP_CREATE_TUN_INTERFACE or
            CAP_SETUP_TEST_NETWORK or
            CAP_TEARDOWN_TEST_NETWORK or
            CAP_TEST_INTERFACE_FILE_DESCRIPTOR or
            CAP_TEST_INTERFACE_NAME or
            CAP_PREFER_TEST_NETWORKS or
            CAP_START_TETHERING or
            CAP_STOP_TETHERING or
            CAP_TRANSPORT_TEST_FIELD or
            CAP_LINK_ADDRESS_CONSTRUCTOR

    const val TEST_NETWORK_MASK: Int =
        CAP_TEST_NETWORK_CLASS or
            CAP_CREATE_TUN_INTERFACE or
            CAP_SETUP_TEST_NETWORK or
            CAP_TEARDOWN_TEST_NETWORK or
            CAP_TEST_INTERFACE_FILE_DESCRIPTOR or
            CAP_TEST_INTERFACE_NAME or
            CAP_TRANSPORT_TEST_FIELD or
            CAP_LINK_ADDRESS_CONSTRUCTOR

    const val TEST_NETWORK_PREFERENCE_MASK: Int = CAP_PREFER_TEST_NETWORKS

    const val TETHERING_CONTROL_MASK: Int = CAP_START_TETHERING or CAP_STOP_TETHERING

    enum class Verdict {
        READY,
        NOT_SHELL_UID,
        MISSING_TEST_NETWORK,
        MISSING_PREFERENCE,
        MISSING_TETHERING_CONTROL,
        INCOMPLETE,
    }

    private val BIT_NAMES: List<Pair<Int, String>> = listOf(
        CAP_SHELL_UID to "CAP_SHELL_UID",
        CAP_TEST_NETWORK_CLASS to "CAP_TEST_NETWORK_CLASS",
        CAP_CREATE_TUN_INTERFACE to "CAP_CREATE_TUN_INTERFACE",
        CAP_SETUP_TEST_NETWORK to "CAP_SETUP_TEST_NETWORK",
        CAP_TEARDOWN_TEST_NETWORK to "CAP_TEARDOWN_TEST_NETWORK",
        CAP_TEST_INTERFACE_FILE_DESCRIPTOR to "CAP_TEST_INTERFACE_FILE_DESCRIPTOR",
        CAP_TEST_INTERFACE_NAME to "CAP_TEST_INTERFACE_NAME",
        CAP_PREFER_TEST_NETWORKS to "CAP_PREFER_TEST_NETWORKS",
        CAP_START_TETHERING to "CAP_START_TETHERING",
        CAP_STOP_TETHERING to "CAP_STOP_TETHERING",
        CAP_TRANSPORT_TEST_FIELD to "CAP_TRANSPORT_TEST_FIELD",
        CAP_LINK_ADDRESS_CONSTRUCTOR to "CAP_LINK_ADDRESS_CONSTRUCTOR",
    )

    fun hasCapability(mask: Int, capability: Int): Boolean =
        capability != 0 && (mask and capability) == capability

    fun maskOf(present: Collection<Int>): Int =
        present.fold(0) { mask, capability -> mask or capability }

    fun missingRequired(mask: Int): Int = REQUIRED_MASK and mask.inv()

    fun isReady(mask: Int): Boolean = missingRequired(mask) == 0

    fun isCompatibleContract(version: Int): Boolean = version == CONTRACT_VERSION

    fun verdictFor(mask: Int): Verdict {
        val missing = missingRequired(mask)
        return when {
            !hasCapability(mask, CAP_SHELL_UID) -> Verdict.NOT_SHELL_UID
            missing and TEST_NETWORK_MASK != 0 -> Verdict.MISSING_TEST_NETWORK
            missing and TEST_NETWORK_PREFERENCE_MASK != 0 -> Verdict.MISSING_PREFERENCE
            missing and TETHERING_CONTROL_MASK != 0 -> Verdict.MISSING_TETHERING_CONTROL
            missing != 0 -> Verdict.INCOMPLETE
            else -> Verdict.READY
        }
    }

    fun capabilityName(capability: Int): String =
        BIT_NAMES.firstOrNull { it.first == capability }?.second
            ?: "UNKNOWN_0x${capability.toString(16)}"

    fun describe(mask: Int): String {
        val present = BIT_NAMES
            .filter { hasCapability(mask, it.first) }
            .map { it.second }
        val missing = BIT_NAMES
            .filter { !hasCapability(mask, it.first) }
            .map { it.second }
        return "mask=0x${mask.toString(16)} verdict=${verdictFor(mask).name} " +
            "ready=${isReady(mask)} present=${present.joinToString(",")} " +
            "missing=${missing.joinToString(",")}"
    }
}
