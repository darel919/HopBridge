package com.github.darel919.hopbridge.hotspot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDirectGroupOwnerCleanupTest {
    @Test
    fun verifierDistinguishesOwnedGroupFromObservedAbsence() {
        val reservation = WifiDirectGroupReservation.from(WifiDirectGroupCredentials.create())
        val proof = checkNotNull(WifiDirectGroupOwnershipProof.from(reservation))
        val identity = WifiDirectGroupIdentity(3, "p2p-wlan0-0", reservation.networkName, reservation.passphrase)
        val stillPresent = WifiDirectGroupOwnerObservation(
            isGroupOwner = true,
            networkName = reservation.networkName,
            passphrase = reservation.passphrase,
            identity = identity,
        )

        assertEquals(
            WifiDirectGroupOwnerVerification.Owned(identity),
            WifiDirectGroupOwnerVerifier.verify(proof, identity, stillPresent),
        )
        assertEquals(
            WifiDirectGroupOwnerVerification.Absent,
            WifiDirectGroupOwnerVerifier.verify(proof, identity, null),
        )
    }

    @Test
    fun persistedProofRecognizesSameIdentityAfterReservationRecreation() {
        val credentials = WifiDirectGroupCredentials.create()
        val originalReservation = WifiDirectGroupReservation.from(credentials)
        val restoredReservation = WifiDirectGroupReservation.from(credentials)
        val proof = checkNotNull(WifiDirectGroupOwnershipProof.from(originalReservation))
        val sameIdentity = WifiDirectGroupIdentity(
            3,
            "p2p-wlan0-0",
            restoredReservation.networkName,
            restoredReservation.passphrase,
        )
        val observation = WifiDirectGroupOwnerObservation(
            isGroupOwner = true,
            networkName = restoredReservation.networkName,
            passphrase = restoredReservation.passphrase,
            identity = sameIdentity,
        )

        assertNotEquals(originalReservation, restoredReservation)
        assertEquals(
            WifiDirectGroupOwnerVerification.Owned(sameIdentity),
            WifiDirectGroupOwnerVerifier.verify(proof, null, observation),
        )
    }

    @Test
    fun ownershipProofMatchesExactCredentialsAndRoundTripsWithoutPassphrase() {
        val reservation = WifiDirectGroupReservation.from(WifiDirectGroupCredentials.create())
        val proof = checkNotNull(WifiDirectGroupOwnershipProof.from(reservation))
        val encoded = WifiDirectGroupOwnershipProofCodec.encode(proof)

        assertTrue(proof.matchesCredentials(reservation.networkName, reservation.passphrase))
        assertFalse(proof.matchesCredentials("${reservation.networkName}x", reservation.passphrase))
        assertFalse(proof.matchesCredentials(reservation.networkName, "${reservation.passphrase}x"))
        assertNotEquals(reservation.passphrase, proof.passphraseDigest)
        assertFalse(String(encoded, Charsets.UTF_8).contains(reservation.passphrase))
        assertEquals(proof, WifiDirectGroupOwnershipProofCodec.decode(encoded))
        val verifiedProof = proof.copy(verified = true)
        assertEquals(verifiedProof, WifiDirectGroupOwnershipProofCodec.decode(
            WifiDirectGroupOwnershipProofCodec.encode(verifiedProof),
        ))
    }

    @Test
    fun changedGroupIsLeftUnownedEvenWhenItsSsidUsesTheAppPrefix() {
        val reservation = WifiDirectGroupReservation.from(WifiDirectGroupCredentials.create())
        val proof = checkNotNull(WifiDirectGroupOwnershipProof.from(reservation))
        val replacement = if (reservation.networkName.endsWith("A")) "B" else "A"
        val changedName = reservation.networkName.dropLast(1) + replacement
        val changedIdentity = WifiDirectGroupIdentity(4, "p2p-wlan0-0", changedName, reservation.passphrase)
        val changedGroup = WifiDirectGroupOwnerObservation(
            isGroupOwner = true,
            networkName = changedName,
            passphrase = reservation.passphrase,
            identity = changedIdentity,
        )

        assertEquals(
            WifiDirectGroupOwnerVerification.Different,
            WifiDirectGroupOwnerVerifier.verify(proof, null, changedGroup),
        )
    }
}
