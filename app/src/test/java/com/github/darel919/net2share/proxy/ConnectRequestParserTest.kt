package com.github.darel919.net2share.proxy

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectRequestParserTest {
    @Test
    fun parsesAuthenticatedConnectAndBracketedIpv6() {
        val credential = Base64.getEncoder().encodeToString("net2share:session-secret".toByteArray())
        val parsed = ConnectRequestParser.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic $credential\r\n\r\n",
        ) as ConnectParseResult.Valid
        val ipv6 = ConnectRequestParser.parse(
            "CONNECT [2606:4700:4700::1111]:443 HTTP/1.1\r\nHost: [2606:4700:4700::1111]:443\r\n\r\n",
        ) as ConnectParseResult.Valid

        assertEquals("example.com", parsed.request.host)
        assertEquals(443, parsed.request.port)
        assertEquals("session-secret", parsed.request.credential)
        assertEquals("2606:4700:4700::1111", ipv6.request.host)
    }

    @Test
    fun preservesLeadingZeroesInBasicProxyPin() {
        val credential = Base64.getEncoder().encodeToString("net2share:01234567".toByteArray())
        val parsed = ConnectRequestParser.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic $credential\r\n\r\n",
        ) as ConnectParseResult.Valid

        assertEquals("01234567", parsed.request.credential)
    }

    @Test
    fun leavesMalformedBasicCredentialsForTheAuthenticationChallenge() {
        val parsed = ConnectRequestParser.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic not-base64\r\n\r\n",
        ) as ConnectParseResult.Valid

        assertNull(parsed.request.credential)
    }

    @Test
    fun rejectsUnsupportedMethodDuplicateHeadersAndAmbiguousAuthority() {
        val unsupported = ConnectRequestParser.parse("GET https://example.com/ HTTP/1.1\r\n\r\n") as ConnectParseResult.Rejected
        val duplicate = ConnectRequestParser.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nContent-Length: 0\r\ncontent-length: 0\r\n\r\n",
        ) as ConnectParseResult.Rejected
        val ambiguous = ConnectRequestParser.parse("CONNECT example.com:443:444 HTTP/1.1\r\n\r\n")

        assertEquals(405, unsupported.status)
        assertEquals("duplicate_header", duplicate.category)
        assertTrue(ambiguous is ConnectParseResult.Rejected)
    }

    @Test
    fun headerReaderLeavesTunnelBytesAfterTerminator() {
        val header = "CONNECT example.com:443 HTTP/1.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        val tunnelBytes = "client-hello".toByteArray(StandardCharsets.US_ASCII)
        val input = ByteArrayInputStream(header + tunnelBytes)

        assertArrayEquals(header, ConnectRequestParser.readHeaderBlock(input))
        assertArrayEquals(tunnelBytes, input.readBytes())
    }

    @Test
    fun rejectsRequestBodyAndMissingTerminator() {
        val body = ConnectRequestParser.parse("CONNECT example.com:443 HTTP/1.1\r\nContent-Length: 1\r\n\r\n")
        val partial = ConnectRequestParser.readHeaderBlock(ByteArrayInputStream("CONNECT example.com:443".toByteArray()))

        assertTrue(body is ConnectParseResult.Rejected)
        assertNull(partial)
    }
}
