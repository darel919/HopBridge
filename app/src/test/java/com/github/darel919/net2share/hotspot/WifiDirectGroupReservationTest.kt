package com.github.darel919.net2share.hotspot

import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDirectGroupReservationTest {
    @Test
    fun reservationsUseDistinctValidDirectNamesAndWpaPassphrases() {
        val first = WifiDirectGroupReservation.create()
        val second = WifiDirectGroupReservation.create()

        assertTrue(Regex("DIRECT-[A-Za-z0-9]{2}-net2share-[A-Za-z0-9]{8}").matches(first.networkName))
        assertTrue(Regex("DIRECT-[A-Za-z0-9]{2}-net2share-[A-Za-z0-9]{8}").matches(second.networkName))
        assertTrue(Regex("[A-Za-z0-9]{24}").matches(first.passphrase))
        assertTrue(Regex("[A-Za-z0-9]{24}").matches(second.passphrase))
        assertNotEquals(first.networkName, second.networkName)
        assertNotEquals(first.passphrase, second.passphrase)
    }
}
