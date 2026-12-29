package com.github.darel919.net2share.proxy

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Base64

internal sealed interface ConnectParseResult {
    data class Valid(val request: ConnectRequest) : ConnectParseResult
    data class Rejected(val status: Int, val category: String) : ConnectParseResult
}

internal data class ConnectRequest(
    val host: String,
    val port: Int,
    val credential: String?,
)

internal object ConnectRequestParser {
    const val MAX_HEADER_BYTES = 16 * 1024

    fun readHeaderBlock(input: InputStream, timeoutMillis: Long = 10_000L): ByteArray? {
        val output = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (output.size() <= MAX_HEADER_BYTES) {
            if (System.nanoTime() >= deadline) throw SocketTimeoutException("CONNECT header deadline exceeded")
            val next = input.read()
            if (next < 0) {
                return null
            }
            output.write(next)
            matched = if (next.toByte() == terminator[matched]) {
                matched + 1
            } else if (next == 13) {
                1
            } else {
                0
            }
            if (matched == terminator.size) {
                return output.toByteArray().takeIf { it.size <= MAX_HEADER_BYTES }
            }
        }
        return null
    }

    fun parse(bytes: ByteArray): ConnectParseResult {
        if (bytes.isEmpty() || bytes.size > MAX_HEADER_BYTES) {
            return ConnectParseResult.Rejected(400, "header_limit")
        }
        if (bytes.any { it < 0 || it == 0.toByte() }) {
            return ConnectParseResult.Rejected(400, "invalid_header")
        }
        return parse(String(bytes, StandardCharsets.US_ASCII))
    }

    fun parse(headerBlock: String): ConnectParseResult {
        if (headerBlock.toByteArray(StandardCharsets.US_ASCII).size > MAX_HEADER_BYTES ||
            !headerBlock.endsWith("\r\n\r\n") || headerBlock.any { it.code > 126 || it == '\u0000' }
        ) {
            return ConnectParseResult.Rejected(400, "invalid_header")
        }
        val lines = headerBlock.removeSuffix("\r\n\r\n").split("\r\n")
        if (lines.isEmpty() || lines.any { line -> line.any { it == '\n' || it == '\r' } }) {
            return ConnectParseResult.Rejected(400, "invalid_header")
        }
        val requestLine = lines.first().split(' ')
        if (requestLine.size != 3 || requestLine.any(String::isBlank)) {
            return ConnectParseResult.Rejected(400, "invalid_request_line")
        }
        if (requestLine[0] != "CONNECT") {
            return ConnectParseResult.Rejected(405, "unsupported_method")
        }
        if (requestLine[2] != "HTTP/1.1" && requestLine[2] != "HTTP/1.0") {
            return ConnectParseResult.Rejected(400, "invalid_http_version")
        }
        val authority = parseAuthority(requestLine[1])
            ?: return ConnectParseResult.Rejected(400, "invalid_authority")
        var credential: String? = null
        var hasAuthorization = false
        var hasContentLength = false
        val seenHeaders = HashSet<String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty() || line.first().isWhitespace()) {
                return ConnectParseResult.Rejected(400, "invalid_header")
            }
            val separator = line.indexOf(':')
            if (separator <= 0) {
                return ConnectParseResult.Rejected(400, "invalid_header")
            }
            val name = line.substring(0, separator)
            if (!name.all { it.isLetterOrDigit() || it == '-' }) {
                return ConnectParseResult.Rejected(400, "invalid_header")
            }
            val normalizedName = name.lowercase()
            if (!seenHeaders.add(normalizedName)) {
                return ConnectParseResult.Rejected(400, "duplicate_header")
            }
            val value = line.substring(separator + 1).trim(' ', '\t')
            if (value.any { it.code < 32 && it != '\t' || it.code == 127 }) {
                return ConnectParseResult.Rejected(400, "invalid_header")
            }
            when (normalizedName) {
                "proxy-authorization" -> {
                    hasAuthorization = true
                    credential = parseBasicCredential(value)
                        ?: return ConnectParseResult.Rejected(407, "proxy_auth_required")
                }
                "content-length" -> {
                    hasContentLength = true
                    if (value != "0") return ConnectParseResult.Rejected(400, "request_body_not_allowed")
                }
                "transfer-encoding" -> {
                    return ConnectParseResult.Rejected(400, "request_body_not_allowed")
                }
            }
        }
        return ConnectParseResult.Valid(ConnectRequest(authority.first, authority.second, if (hasAuthorization) credential else null))
    }

    private fun parseAuthority(value: String): Pair<String, Int>? {
        if (value.isBlank() || value.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' || it == '%' }) {
            return null
        }
        val host: String
        val portText: String
        if (value.startsWith('[')) {
            val close = value.indexOf(']')
            if (close <= 1 || value.getOrNull(close + 1) != ':') return null
            host = value.substring(1, close)
            if (!host.contains(':')) return null
            val literal = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (literal !is Inet6Address) return null
            portText = value.substring(close + 2)
        } else {
            val separator = value.lastIndexOf(':')
            if (separator <= 0 || value.indexOf(':') != separator) return null
            val rawHost = value.substring(0, separator)
            host = if (rawHost.all { it.isDigit() || it == '.' }) {
                if (!validIpv4Syntax(rawHost)) return null
                rawHost
            } else {
                runCatching { IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase() }
                    .getOrNull()
                    ?.takeIf { it.length <= 253 && it.split('.').all { label -> label.isNotEmpty() && label.length <= 63 } }
                    ?: return null
            }
            portText = value.substring(separator + 1)
        }
        if (portText.isEmpty() || portText.length > 5 || portText.any { !it.isDigit() }) return null
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return host to port
    }

    private fun validIpv4Syntax(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && (part == "0" || !part.startsWith('0')) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    internal fun parseBasicCredential(value: String): String? {
        val separator = value.indexOf(' ')
        if (separator <= 0 || !value.substring(0, separator).equals("Basic", ignoreCase = true)) return null
        val decoded = runCatching { Base64.getDecoder().decode(value.substring(separator + 1).trim()) }.getOrNull()
            ?: return null
        val pair = String(decoded, StandardCharsets.UTF_8)
        val colon = pair.indexOf(':')
        if (colon < 0 || pair.substring(0, colon) != "net2share") return null
        return pair.substring(colon + 1).takeIf(String::isNotEmpty)
    }
}
