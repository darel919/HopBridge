package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDirectGroupReservationTest {
    @Test
    fun installedCredentialsAreSmallValidAndUnique() {
        val first = WifiDirectGroupCredentials.create()
        val second = WifiDirectGroupCredentials.create()

        assertTrue(first.isValid())
        assertTrue(second.isValid())
        assertTrue(first.networkName.toByteArray(Charsets.UTF_8).size <= 32)
        assertNotEquals(first.networkName, second.networkName)
        assertNotEquals(first.passphrase, second.passphrase)
    }

    @Test
    fun storedCredentialsCanBeReusedWithoutReusingReservationIdentity() {
        val installedCredentials = WifiDirectGroupCredentials.create()
        val restoredCredentials = WifiDirectGroupCredentialsCodec.decode(
            WifiDirectGroupCredentialsCodec.encode(installedCredentials),
        )
        val firstReservation = WifiDirectGroupReservation.from(restoredCredentials)
        val nextReservation = WifiDirectGroupReservation.from(restoredCredentials)
        val firstProof = checkNotNull(WifiDirectGroupOwnershipProof.from(firstReservation))
        val nextProof = checkNotNull(WifiDirectGroupOwnershipProof.from(nextReservation))

        assertEquals(firstReservation.networkName, nextReservation.networkName)
        assertEquals(firstReservation.passphrase, nextReservation.passphrase)
        assertNotEquals(firstReservation, nextReservation)
        assertTrue(firstProof.hasSameCredentials(nextProof))
    }
}
