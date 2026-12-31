package com.github.darel919.hopbridge.hotspot

internal data class UplinkStartupFacts(
    val initialUplinkRecorded: Boolean,
    val selectedNetworkChanged: Boolean,
    val metered: Boolean,
    val costUnknown: Boolean,
    val allowMetered: Boolean,
)

internal object UplinkStartupPolicy {
    fun blockReason(facts: UplinkStartupFacts): String? = when {
        !facts.initialUplinkRecorded ->
            "No validated upstream was available when sharing started. The proxy stayed off; review the current network and resume to enable forwarding."
        facts.selectedNetworkChanged ->
            "The upstream changed while Android was starting the hotspot. Confirm the current network before resuming."
        (facts.metered || facts.costUnknown) && !facts.allowMetered ->
            "The upstream became metered or its cost became unknown during startup. Confirm data sharing before resuming."
        else -> null
    }
}
