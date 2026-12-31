package com.github.darel919.hopbridge.enhanced

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityProbeTest {

    private val allCapabilities = listOf(
        CapabilityProbe.CAP_SHELL_UID,
        CapabilityProbe.CAP_TEST_NETWORK_CLASS,
        CapabilityProbe.CAP_CREATE_TUN_INTERFACE,
        CapabilityProbe.CAP_SETUP_TEST_NETWORK,
        CapabilityProbe.CAP_TEARDOWN_TEST_NETWORK,
        CapabilityProbe.CAP_TEST_INTERFACE_FILE_DESCRIPTOR,
        CapabilityProbe.CAP_TEST_INTERFACE_NAME,
        CapabilityProbe.CAP_PREFER_TEST_NETWORKS,
        CapabilityProbe.CAP_START_TETHERING,
        CapabilityProbe.CAP_STOP_TETHERING,
        CapabilityProbe.CAP_TRANSPORT_TEST_FIELD,
        CapabilityProbe.CAP_LINK_ADDRESS_CONSTRUCTOR,
    )

    @Test
    fun serviceContractMustMatchExactly() {
        assertTrue(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION))
        assertFalse(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION - 1))
        assertFalse(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION + 1))
    }

    @Test
    fun serviceContractMustMatchExactly() {
        assertTrue(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION))
        assertFalse(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION - 1))
        assertFalse(CapabilityProbe.isCompatibleContract(CapabilityProbe.CONTRACT_VERSION + 1))
    }

    @Test
    fun fullMaskIsReady() {
        val mask = CapabilityProbe.maskOf(allCapabilities)
        assertEquals(CapabilityProbe.REQUIRED_MASK, mask)
        assertEquals(0, CapabilityProbe.missingRequired(mask))
        assertTrue(CapabilityProbe.isReady(mask))
        assertEquals(CapabilityProbe.Verdict.READY, CapabilityProbe.verdictFor(mask))
    }

    @Test
    fun emptyMaskFailsClosedAsNotShell() {
        assertFalse(CapabilityProbe.isReady(0))
        assertEquals(CapabilityProbe.REQUIRED_MASK, CapabilityProbe.missingRequired(0))
        assertEquals(CapabilityProbe.Verdict.NOT_SHELL_UID, CapabilityProbe.verdictFor(0))
    }

    @Test
    fun nonShellReportsNotShellEvenWhenEveryOtherCapabilityIsPresent() {
        val mask = CapabilityProbe.maskOf(
            allCapabilities - CapabilityProbe.CAP_SHELL_UID,
        )
        assertFalse(CapabilityProbe.isReady(mask))
        assertEquals(
            CapabilityProbe.CAP_SHELL_UID,
            CapabilityProbe.missingRequired(mask),
        )
        assertEquals(CapabilityProbe.Verdict.NOT_SHELL_UID, CapabilityProbe.verdictFor(mask))
    }

    @Test
    fun missingTestNetworkCapabilityIsReportedBeforePreference() {
        val mask = CapabilityProbe.maskOf(
            allCapabilities -
                CapabilityProbe.CAP_CREATE_TUN_INTERFACE -
                CapabilityProbe.CAP_PREFER_TEST_NETWORKS,
        )
        assertEquals(
            CapabilityProbe.CAP_CREATE_TUN_INTERFACE or CapabilityProbe.CAP_PREFER_TEST_NETWORKS,
            CapabilityProbe.missingRequired(mask),
        )
        assertEquals(
            CapabilityProbe.Verdict.MISSING_TEST_NETWORK,
            CapabilityProbe.verdictFor(mask),
        )
    }

    @Test
    fun missingPreferenceIsReportedSeparately() {
        val mask = CapabilityProbe.maskOf(
            allCapabilities - CapabilityProbe.CAP_PREFER_TEST_NETWORKS,
        )
        assertEquals(
            CapabilityProbe.CAP_PREFER_TEST_NETWORKS,
            CapabilityProbe.missingRequired(mask),
        )
        assertEquals(
            CapabilityProbe.Verdict.MISSING_PREFERENCE,
            CapabilityProbe.verdictFor(mask),
        )
    }

    @Test
    fun missingTetheringControlIsReportedSeparately() {
        val mask = CapabilityProbe.maskOf(
            allCapabilities - CapabilityProbe.CAP_STOP_TETHERING,
        )
        assertEquals(
            CapabilityProbe.CAP_STOP_TETHERING,
            CapabilityProbe.missingRequired(mask),
        )
        assertEquals(
            CapabilityProbe.Verdict.MISSING_TETHERING_CONTROL,
            CapabilityProbe.verdictFor(mask),
        )
    }

    @Test
    fun unknownBitsAloneDoNotSatisfyRequirements() {
        val unknownMask = CapabilityProbe.maskOf(listOf(1 shl 20))
        assertFalse(CapabilityProbe.isReady(unknownMask))
        assertEquals(
            CapabilityProbe.Verdict.NOT_SHELL_UID,
            CapabilityProbe.verdictFor(unknownMask),
        )
        assertEquals(
            "UNKNOWN_0x100000",
            CapabilityProbe.capabilityName(1 shl 20),
        )
    }

    @Test
    fun describeNamesVerdictAndMissingCapabilities() {
        val description = CapabilityProbe.describe(
            CapabilityProbe.maskOf(allCapabilities - CapabilityProbe.CAP_PREFER_TEST_NETWORKS),
        )
        assertTrue(description.contains("verdict=MISSING_PREFERENCE"))
        assertTrue(description.contains("ready=false"))
        assertTrue(description.contains("CAP_PREFER_TEST_NETWORKS"))
        assertTrue(description.contains("CAP_SHELL_UID"))
    }
}
