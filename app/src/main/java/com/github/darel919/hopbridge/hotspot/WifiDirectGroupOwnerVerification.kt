package com.github.darel919.hopbridge.hotspot

import android.net.wifi.p2p.WifiP2pGroup

internal data class WifiDirectGroupOwnerObservation(
    val isGroupOwner: Boolean,
    val networkName: String?,
    val passphrase: String?,
    val identity: WifiDirectGroupIdentity?,
) {
    override fun toString(): String = "WifiDirectGroupOwnerObservation(<redacted>)"
}

internal sealed interface WifiDirectGroupOwnerVerification {
    data object Absent : WifiDirectGroupOwnerVerification
    data object Different : WifiDirectGroupOwnerVerification
    data object Unverifiable : WifiDirectGroupOwnerVerification
    data class Owned(val identity: WifiDirectGroupIdentity) : WifiDirectGroupOwnerVerification
}

internal object WifiDirectGroupOwnerVerifier {
    fun verify(
        proof: WifiDirectGroupOwnershipProof,
        expectedIdentity: WifiDirectGroupIdentity?,
        observation: WifiDirectGroupOwnerObservation?,
    ): WifiDirectGroupOwnerVerification {
        if (observation == null) return WifiDirectGroupOwnerVerification.Absent
        if (!observation.isGroupOwner) return WifiDirectGroupOwnerVerification.Different
        if (!observation.networkName.isNullOrBlank() && observation.networkName != proof.networkName) {
            return WifiDirectGroupOwnerVerification.Different
        }
        val passphrase = observation.passphrase?.takeIf(String::isNotBlank)
            ?: return WifiDirectGroupOwnerVerification.Unverifiable
        val networkName = observation.networkName?.takeIf(String::isNotBlank)
            ?: return WifiDirectGroupOwnerVerification.Unverifiable
        if (!proof.matchesCredentials(networkName, passphrase)) {
            return WifiDirectGroupOwnerVerification.Different
        }
        val identity = observation.identity ?: return WifiDirectGroupOwnerVerification.Unverifiable
        if (expectedIdentity != null && expectedIdentity != identity) {
            return WifiDirectGroupOwnerVerification.Different
        }
        return WifiDirectGroupOwnerVerification.Owned(identity)
    }
}

internal fun WifiP2pGroup.toObservation(): WifiDirectGroupOwnerObservation = WifiDirectGroupOwnerObservation(
    isGroupOwner = isGroupOwner,
    networkName = networkName,
    passphrase = passphrase,
    identity = WifiDirectGroupIdentity.from(this),
)
