package com.github.darel919.hopbridge.proxy

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationAddressPolicyTest {
    @Test
    fun allowsPublicAddressesAndRejectsPrivateReservedAndDocumentationRanges() {
        assertTrue(DestinationAddressPolicy.accepts(InetAddress.getByName("8.8.8.8"), emptySet()))
        assertTrue(DestinationAddressPolicy.accepts(InetAddress.getByName("2606:4700:4700::1111"), emptySet()))
        assertFalse(DestinationAddressPolicy.accepts(InetAddress.getByName("192.168.1.4"), emptySet()))
        assertFalse(DestinationAddressPolicy.accepts(InetAddress.getByName("100.64.0.1"), emptySet()))
        assertFalse(DestinationAddressPolicy.accepts(InetAddress.getByName("2001:db8::1"), emptySet()))
    }

    @Test
    fun rejectsPrivateIpv4MappedAddress() {
        val bytes = ByteArray(16)
        bytes[10] = 0xff.toByte()
        bytes[11] = 0xff.toByte()
        bytes[12] = 192.toByte()
        bytes[13] = 168.toByte()
        bytes[14] = 1
        bytes[15] = 4
        val mapped = Inet6Address.getByAddress(null, bytes, 0)

        assertFalse(DestinationAddressPolicy.accepts(mapped, emptySet()))
    }

    @Test
    fun rejectsIpv4MappedAddressMatchingATabletInterface() {
        val bytes = ByteArray(16)
        bytes[10] = 0xff.toByte()
        bytes[11] = 0xff.toByte()
        bytes[12] = 8
        bytes[13] = 8
        bytes[14] = 4
        bytes[15] = 4
        val mapped = Inet6Address.getByAddress(null, bytes, 0)
        val localInterface = InetAddress.getByName("8.8.4.4")

        assertFalse(DestinationAddressPolicy.accepts(mapped, setOf(localInterface)))
    }
}
