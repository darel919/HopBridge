package com.github.darel919.hopbridge.proxy.socks

import java.io.ByteArrayInputStream
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Socks5WireCodecTest {
    @Test
    fun negotiatesNoAuthenticationAndRejectsUnsupportedMethods() {
        val greeting = Socks5Greeting(listOf(2, Socks5WireCodec.METHOD_NO_AUTHENTICATION))
        val unsupported = Socks5Greeting(listOf(2))

        assertArrayEquals(byteArrayOf(5, 2, 2, 0), Socks5WireCodec.encodeGreeting(greeting.methods))
        assertEquals(
            Socks5WireCodec.METHOD_NO_AUTHENTICATION,
            Socks5WireCodec.selectNoAuthenticationMethod(greeting),
        )
        assertEquals(
            Socks5WireCodec.METHOD_NO_ACCEPTABLE,
            Socks5WireCodec.selectNoAuthenticationMethod(unsupported),
        )
        assertArrayEquals(byteArrayOf(5, 255.toByte()), Socks5WireCodec.encodeMethodSelection(255))
    }

    @Test
    fun decodesConnectAndUdpAssociateWithIpv4Ipv6AndDomainAddresses() {
        val requests = listOf(
            Socks5Request(
                Socks5Command.CONNECT,
                Socks5Endpoint(ip(byteArrayOf(192.toByte(), 0, 2, 7)), 443),
            ),
            Socks5Request(
                Socks5Command.UDP_ASSOCIATE,
                Socks5Endpoint(
                    ip(byteArrayOf(0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)),
                    0,
                ),
            ),
            Socks5Request(
                Socks5Command.CONNECT,
                Socks5Endpoint(Socks5Address.Domain("dns.example"), 8443),
            ),
        )

        requests.forEach { request ->
            val decoded = Socks5WireCodec.decodeRequest(Socks5WireCodec.encodeRequest(request))
            assertEquals(Socks5DecodeResult.Decoded(request), decoded)
        }
    }

    @Test
    fun readsNegotiationFramesWithoutConsumingTheNextMessage() {
        val greeting = Socks5WireCodec.encodeGreeting(listOf(0))
        val request = Socks5WireCodec.encodeRequest(
            Socks5Request(Socks5Command.CONNECT, Socks5Endpoint(Socks5Address.Domain("example.com"), 443)),
        )
        val followingBytes = byteArrayOf(22, 3, 1)
        val input = ByteArrayInputStream(greeting + request + followingBytes)

        assertEquals(Socks5DecodeResult.Decoded(Socks5Greeting(listOf(0))), Socks5WireCodec.readGreeting(input))
        assertEquals(
            Socks5DecodeResult.Decoded(
                Socks5Request(Socks5Command.CONNECT, Socks5Endpoint(Socks5Address.Domain("example.com"), 443)),
            ),
            Socks5WireCodec.readRequest(input),
        )
        assertArrayEquals(followingBytes, input.readBytes())
    }

    @Test
    fun parsesBindAndEncodesCommandNotSupportedReply() {
        val request = Socks5Request(Socks5Command.BIND, Socks5Endpoint(Socks5Address.Domain("bind.example"), 0))
        val decoded = Socks5WireCodec.decodeRequest(Socks5WireCodec.encodeRequest(request))

        assertEquals(Socks5DecodeResult.Decoded(request), decoded)
        assertArrayEquals(
            byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0),
            Socks5WireCodec.encodeUnsupportedCommandReply(),
        )
    }

    @Test
    fun encodesRepliesAndPreservesZeroLengthUdpPayloads() {
        val successReply = Socks5Reply(
            Socks5WireCodec.REPLY_SUCCEEDED,
            Socks5Endpoint(ip(byteArrayOf(198.toByte(), 51, 100, 9)), 1080),
        )
        val datagram = Socks5UdpDatagram(
            Socks5Endpoint(Socks5Address.Domain("udp.example"), 443),
            byteArrayOf(),
        )
        val payloadDatagram = Socks5UdpDatagram(
            Socks5Endpoint(ip(byteArrayOf(203.toByte(), 0, 113, 2)), 443),
            byteArrayOf(0, 1, 255.toByte()),
        )
        val encoded = Socks5WireCodec.encodeUdpDatagram(datagram)
        val encodedPayload = Socks5WireCodec.encodeUdpDatagram(payloadDatagram)

        assertArrayEquals(
            byteArrayOf(5, 0, 0, 1, 198.toByte(), 51, 100, 9, 4, 56),
            Socks5WireCodec.encodeReply(successReply),
        )
        val decoded = Socks5WireCodec.decodeUdpDatagram(encoded) as Socks5DecodeResult.Decoded
        assertEquals(datagram.destination, decoded.value.destination)
        assertArrayEquals(byteArrayOf(), decoded.value.payload)
        assertArrayEquals(encoded, Socks5WireCodec.encodeUdpDatagram(decoded.value))
        val decodedPayload = Socks5WireCodec.decodeUdpDatagram(encodedPayload) as Socks5DecodeResult.Decoded
        assertArrayEquals(payloadDatagram.payload, decodedPayload.value.payload)
    }

    @Test
    fun rejectsFragmentsAndNonzeroReservedFields() {
        val udp = Socks5WireCodec.encodeUdpDatagram(
            Socks5UdpDatagram(Socks5Endpoint(ip(byteArrayOf(203.toByte(), 0, 113, 8)), 53), byteArrayOf(1)),
        )
        val fragmented = udp.copyOf().apply { this[2] = 1 }
        val badReserved = udp.copyOf().apply { this[1] = 1 }

        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.FRAGMENT_UNSUPPORTED),
            Socks5WireCodec.decodeUdpDatagram(fragmented),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.INVALID_RESERVED_FIELD),
            Socks5WireCodec.decodeUdpDatagram(badReserved),
        )
    }

    @Test
    fun rejectsMalformedAndTrailingFrames() {
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.INVALID_VERSION),
            Socks5WireCodec.decodeGreeting(byteArrayOf(4, 1, 0)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.INVALID_METHOD_COUNT),
            Socks5WireCodec.decodeGreeting(byteArrayOf(5, 0)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.TRUNCATED_MESSAGE),
            Socks5WireCodec.decodeGreeting(byteArrayOf(5, 2, 0)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.TRUNCATED_MESSAGE),
            Socks5WireCodec.decodeRequest(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 1, 1)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.UNSUPPORTED_ADDRESS_TYPE),
            Socks5WireCodec.decodeRequest(byteArrayOf(5, 1, 0, 9)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.INVALID_RESERVED_FIELD),
            Socks5WireCodec.decodeRequest(byteArrayOf(5, 1, 1, 1)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.INVALID_DOMAIN),
            Socks5WireCodec.decodeRequest(byteArrayOf(5, 1, 0, 3, 0)),
        )
        val validRequest = Socks5WireCodec.encodeRequest(
            Socks5Request(Socks5Command.CONNECT, Socks5Endpoint(Socks5Address.Domain("example.com"), 443)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.TRAILING_BYTES),
            Socks5WireCodec.decodeRequest(validRequest + byteArrayOf(22)),
        )
    }

    @Test
    fun rejectsOversizedFrames() {
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.MESSAGE_TOO_LARGE),
            Socks5WireCodec.decodeGreeting(ByteArray(Socks5WireCodec.MAX_GREETING_BYTES + 1)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.MESSAGE_TOO_LARGE),
            Socks5WireCodec.decodeRequest(ByteArray(Socks5WireCodec.MAX_REQUEST_BYTES + 1)),
        )
        assertEquals(
            Socks5DecodeResult.Rejected(Socks5DecodeError.MESSAGE_TOO_LARGE),
            Socks5WireCodec.decodeUdpDatagram(ByteArray(Socks5WireCodec.MAX_UDP_WIRE_BYTES + 1)),
        )
    }

    @Test
    fun acceptsMaximumLengthDomainRequestAndRejectsOversizedUdpEncoding() {
        val request = Socks5Request(
            Socks5Command.CONNECT,
            Socks5Endpoint(Socks5Address.Domain("a".repeat(Socks5WireCodec.MAX_DOMAIN_BYTES)), 1),
        )
        val result = Socks5WireCodec.decodeRequest(Socks5WireCodec.encodeRequest(request))

        assertEquals(Socks5DecodeResult.Decoded(request), result)
        val oversized = Socks5UdpDatagram(
            Socks5Endpoint(Socks5Address.Domain("x"), 1),
            ByteArray(Socks5WireCodec.MAX_UDP_WIRE_BYTES),
        )
        val rejected = runCatching { Socks5WireCodec.encodeUdpDatagram(oversized) }

        assertTrue(rejected.isFailure)
    }

    private fun ip(bytes: ByteArray): Socks5Address.Ip = Socks5Address.Ip(InetAddress.getByAddress(bytes))
}
