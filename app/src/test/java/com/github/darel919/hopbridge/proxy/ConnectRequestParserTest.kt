package com.github.darel919.hopbridge.proxy

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectRequestParserTest {
    @Test
    fun parsesConnectAndIgnoresPreviouslySavedProxyAuthorization() {
        val parsed = ConnectRequestParser.parse(
            "CONNECT example.com:443 HTTP/1.1\r\nProxy-Authorization: Basic stale-saved-credential\r\n\r\n",
        ) as ConnectParseResult.Valid
        val ipv6 = ConnectRequestParser.parse(
            "CONNECT [2606:4700:4700::1111]:443 HTTP/1.1\r\nHost: [2606:4700:4700::1111]:443\r\n\r\n",
        ) as ConnectParseResult.Valid

        assertEquals("example.com", parsed.request.host)
        assertEquals(443, parsed.request.port)
        assertFalse(parsed.request.toString().contains("stale-saved-credential"))
        assertEquals("2606:4700:4700::1111", ipv6.request.host)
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
