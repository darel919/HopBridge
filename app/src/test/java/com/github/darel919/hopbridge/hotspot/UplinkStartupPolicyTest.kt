package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UplinkStartupPolicyTest {
    @Test
    fun unrecordedStartupRouteWaitsForResumeEvenIfStartConsentWasGranted() {
        val facts = UplinkStartupFacts(
            initialUplinkRecorded = false,
            selectedNetworkChanged = false,
            metered = false,
            costUnknown = false,
            allowMetered = false,
        )
        val reason = UplinkStartupPolicy.blockReason(facts)

        assertNotNull(reason)
        assertTrue(reason.orEmpty().contains("resume"))
        assertNotNull(UplinkStartupPolicy.blockReason(facts.copy(allowMetered = true)))
    }

    @Test
    fun recordedUnmeteredRouteCanStartWithoutAnExtraConsentStep() {
        val reason = UplinkStartupPolicy.blockReason(
            UplinkStartupFacts(
                initialUplinkRecorded = true,
                selectedNetworkChanged = false,
                metered = false,
                costUnknown = false,
                allowMetered = false,
            ),
        )

        assertNull(reason)
    }

    @Test
    fun recordedRouteChangeBlocksForwardingDuringStartup() {
        val reason = UplinkStartupPolicy.blockReason(
            UplinkStartupFacts(
                initialUplinkRecorded = true,
                selectedNetworkChanged = true,
                metered = false,
                costUnknown = false,
                allowMetered = true,
            ),
        )

        assertNotNull(reason)
        assertTrue(reason.orEmpty().contains("changed"))
    }

    @Test
    fun unknownCostRouteRequiresExplicitConsent() {
        val facts = UplinkStartupFacts(
            initialUplinkRecorded = true,
            selectedNetworkChanged = false,
            metered = false,
            costUnknown = true,
            allowMetered = false,
        )

        assertNotNull(UplinkStartupPolicy.blockReason(facts))
        assertNull(UplinkStartupPolicy.blockReason(facts.copy(allowMetered = true)))
    }
}
