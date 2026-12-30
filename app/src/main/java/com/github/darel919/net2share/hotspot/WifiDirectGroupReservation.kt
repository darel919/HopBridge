package com.github.darel919.net2share.hotspot

import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import java.security.SecureRandom

internal data class WifiDirectGroupReservation(
    val networkName: String,
    val passphrase: String,
) {
    override fun toString(): String = "WifiDirectGroupReservation(<redacted>)"

    fun toConfig(): WifiP2pConfig = WifiP2pConfig.Builder()
        .setNetworkName(networkName)
        .setPassphrase(passphrase)
        .enablePersistentMode(false)
        .build()

    fun matches(group: WifiP2pGroup): Boolean =
        group.isGroupOwner && group.networkName == networkName && group.passphrase == passphrase

    fun credentialsAreReadable(group: WifiP2pGroup): Boolean =
        !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()

    companion object {
        private const val CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private val random = SecureRandom()

        fun create(): WifiDirectGroupReservation = WifiDirectGroupReservation(
            networkName = "DIRECT-${randomText(2)}-net2share-${randomText(8)}",
            passphrase = randomText(24),
        )

        private fun randomText(length: Int): String = buildString(length) {
            repeat(length) { append(CHARACTERS[random.nextInt(CHARACTERS.length)]) }
        }
    }
}
