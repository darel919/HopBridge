package com.github.darel919.hopbridge.proxy

import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

internal sealed interface PlainHttpParseResult {
    data class Valid(val request: PlainHttpForwardRequest) : PlainHttpParseResult
    data class Rejected(val status: Int, val category: String) : PlainHttpParseResult
}

internal data class PlainHttpForwardRequest(
    val method: String,
    val host: String,
    val authority: String,
    val port: Int,
    val target: String,
    val headers: List<Pair<String, String>>,
    val webSocketHandshake: PlainWebSocketHandshake?,
) {
    fun toUpstreamBytes(): ByteArray = buildString {
        append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
        append("Host: ").append(authority).append("\r\n")
        headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
        if (webSocketHandshake == null) {
            append("Connection: close\r\n")
        } else {
            append("Connection: Upgrade\r\nUpgrade: websocket\r\n")
        }
        append("\r\n")
    }.toByteArray(StandardCharsets.US_ASCII)
}

internal data class PlainWebSocketHandshake(
    val expectedAccept: String,
    val offeredSubprotocols: Set<String>,
    val offeredExtensions: Boolean,
)

internal object PlainHttpRequestParser {
    fun isCandidate(headerBlock: ByteArray): Boolean {
        val lineEnd = headerBlock.indexOf('\r'.code.toByte())
        if (lineEnd <= 0) return false
        val line = String(headerBlock, 0, lineEnd, StandardCharsets.US_ASCII)
        return line.startsWith("GET ") || line.startsWith("HEAD ")
    }

    fun parse(headerBlock: ByteArray): PlainHttpParseResult {
        if (headerBlock.isEmpty() || headerBlock.size > ConnectRequestParser.MAX_HEADER_BYTES ||
            headerBlock.any { it < 0 || it == 0.toByte() }
        ) {
            return PlainHttpParseResult.Rejected(400, "header_limit")
        }
        val text = String(headerBlock, StandardCharsets.US_ASCII)
        if (text.any { it.code > 126 }) return PlainHttpParseResult.Rejected(400, "invalid_header")
        return parse(text)
    }

    private fun parse(headerBlock: String): PlainHttpParseResult {
        if (!headerBlock.endsWith("\r\n\r\n")) return PlainHttpParseResult.Rejected(400, "invalid_header")
        val lines = headerBlock.removeSuffix("\r\n\r\n").split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ')
            ?: return PlainHttpParseResult.Rejected(400, "invalid_request_line")
        if (requestLine.size != 3 || requestLine.any(String::isBlank)) {
            return PlainHttpParseResult.Rejected(400, "invalid_request_line")
        }
        val method = requestLine[0]
        if (method != "GET" && method != "HEAD") return PlainHttpParseResult.Rejected(405, "unsupported_method")
        if (requestLine[2] != "HTTP/1.1" && requestLine[2] != "HTTP/1.0") {
            return PlainHttpParseResult.Rejected(400, "invalid_http_version")
        }
        val target = parseTarget(requestLine[1])
            ?: return PlainHttpParseResult.Rejected(400, "invalid_authority")
        val seenHeaders = HashSet<String>()
        val connectionTokens = HashSet<String>()
        val forwardedHeaders = mutableListOf<Pair<String, String>>()
        var hostHeader: ParsedAuthority? = null
        var upgradeHeader: String? = null
        var webSocketKey: String? = null
        var webSocketVersion: String? = null
        var webSocketProtocol: String? = null
        var webSocketExtensions: String? = null
        var originHeader: String? = null
        for (line in lines.drop(1)) {
            if (line.isEmpty() || line.first().isWhitespace()) {
                return PlainHttpParseResult.Rejected(400, "invalid_header")
            }
            val separator = line.indexOf(':')
            if (separator <= 0) return PlainHttpParseResult.Rejected(400, "invalid_header")
            val name = line.substring(0, separator)
            if (!name.all(::isTokenCharacter)) return PlainHttpParseResult.Rejected(400, "invalid_header")
            val normalizedName = name.lowercase()
            if (!seenHeaders.add(normalizedName)) return PlainHttpParseResult.Rejected(400, "duplicate_header")
            val value = line.substring(separator + 1).trim(' ', '\t')
            if (value.any { it.code < 32 && it != '\t' || it.code == 127 }) {
                return PlainHttpParseResult.Rejected(400, "invalid_header")
            }
            when (normalizedName) {
                "host" -> {
                    hostHeader = parseAuthority(value)
                        ?: return PlainHttpParseResult.Rejected(400, "invalid_authority")
                }
                "proxy-authorization" -> Unit
                "content-length" -> if (value != "0") {
                    return PlainHttpParseResult.Rejected(400, "request_body_not_allowed")
                }
                "transfer-encoding", "trailer", "te" ->
                    return PlainHttpParseResult.Rejected(400, "request_body_not_allowed")
                "upgrade" -> upgradeHeader = value
                "expect" -> return PlainHttpParseResult.Rejected(400, "expect_not_allowed")
                "connection" -> {
                    val tokens = value.split(',').map { it.trim().lowercase() }
                    if (tokens.any { it.isEmpty() || !it.all(::isTokenCharacter) }) {
                        return PlainHttpParseResult.Rejected(400, "invalid_header")
                    }
                    connectionTokens += tokens
                }
                "proxy-connection" -> {
                    if (value.split(',').any { it.trim().equals("upgrade", ignoreCase = true) }) {
                        return PlainHttpParseResult.Rejected(400, "upgrade_not_allowed")
                    }
                }
                "sec-websocket-key" -> webSocketKey = value
                "sec-websocket-version" -> webSocketVersion = value
                "sec-websocket-protocol" -> webSocketProtocol = value
                "sec-websocket-extensions" -> webSocketExtensions = value
                "origin" -> originHeader = value
                else -> if (normalizedName in FORWARDED_HEADERS) forwardedHeaders += normalizedName to value
            }
        }
        if (requestLine[2] == "HTTP/1.1" && hostHeader == null) {
            return PlainHttpParseResult.Rejected(400, "host_required")
        }
        if (hostHeader != null && (hostHeader.host != target.host || hostHeader.port != target.port)) {
            return PlainHttpParseResult.Rejected(400, "host_mismatch")
        }
        val hasWebSocketFields = upgradeHeader != null || webSocketKey != null || webSocketVersion != null ||
            webSocketProtocol != null || webSocketExtensions != null
        val webSocketHandshake = if (hasWebSocketFields || "upgrade" in connectionTokens) {
            if (method != "GET" || requestLine[2] != "HTTP/1.1" ||
                upgradeHeader?.equals("websocket", ignoreCase = true) != true || "upgrade" !in connectionTokens
            ) {
                return PlainHttpParseResult.Rejected(400, "upgrade_not_allowed")
            }
            if (connectionTokens.any { it in WEBSOCKET_CONNECTION_PROTECTED_HEADERS }) {
                return PlainHttpParseResult.Rejected(400, "upgrade_not_allowed")
            }
            val key = webSocketKey ?: return PlainHttpParseResult.Rejected(400, "invalid_websocket_handshake")
            val version = webSocketVersion
            if (version != "13") {
                return PlainHttpParseResult.Rejected(400, "invalid_websocket_handshake")
            }
            if (webSocketExtensions != null && webSocketExtensions.isBlank()) {
                return PlainHttpParseResult.Rejected(400, "invalid_websocket_handshake")
            }
            val expectedAccept = expectedWebSocketAccept(key)
                ?: return PlainHttpParseResult.Rejected(400, "invalid_websocket_handshake")
            val protocols = webSocketProtocol?.let(::parseWebSocketProtocols)
            if (webSocketProtocol != null && protocols == null) {
                return PlainHttpParseResult.Rejected(400, "invalid_websocket_handshake")
            }
            val handshakeHeaders = buildList {
                add("sec-websocket-key" to key)
                add("sec-websocket-version" to version)
                webSocketProtocol?.let { add("sec-websocket-protocol" to it) }
                webSocketExtensions?.let { add("sec-websocket-extensions" to it) }
                originHeader?.let { add("origin" to it) }
            }
            forwardedHeaders += handshakeHeaders
            PlainWebSocketHandshake(expectedAccept, protocols.orEmpty(), webSocketExtensions != null)
        } else {
            null
        }
        val safeHeaders = forwardedHeaders.filterNot { (name, _) -> name in connectionTokens }
        return PlainHttpParseResult.Valid(
            PlainHttpForwardRequest(
                method = method,
                host = target.host,
                authority = target.authority,
                port = target.port,
                target = target.requestTarget,
                headers = safeHeaders,
                webSocketHandshake = webSocketHandshake,
            ),
        )
    }

    private fun expectedWebSocketAccept(key: String): String? {
        val decodedKey = runCatching { Base64.getDecoder().decode(key) }.getOrNull() ?: return null
        if (decodedKey.size != 16 || Base64.getEncoder().encodeToString(decodedKey) != key) return null
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((key + WEBSOCKET_GUID).toByteArray(StandardCharsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun parseWebSocketProtocols(value: String): Set<String>? {
        val protocols = value.split(',').map { it.trim() }
        if (protocols.isEmpty() || protocols.any { it.isEmpty() || !it.all(::isTokenCharacter) }) return null
        return protocols.toSet().takeIf { it.size == protocols.size }
    }

    private fun parseTarget(value: String): ParsedTarget? {
        if (value.any { it.code !in 33..126 || it == '\\' || it == '#' } || !hasValidPercentEncoding(value)) return null
        val schemeEnd = value.indexOf("://")
        if (schemeEnd <= 0 || !value.substring(0, schemeEnd).equals("http", ignoreCase = true)) return null
        val authorityStart = schemeEnd + 3
        val authorityEnd = value.indexOfAny(charArrayOf('/', '?'), authorityStart).let { index ->
            if (index < 0) value.length else index
        }
        val authority = parseAuthority(value.substring(authorityStart, authorityEnd)) ?: return null
        val suffix = value.substring(authorityEnd)
        if (suffix.isNotEmpty() && suffix.first() != '/' && suffix.first() != '?') return null
        val requestTarget = when {
            suffix.isEmpty() -> "/"
            suffix.first() == '?' -> "/$suffix"
            else -> suffix
        }
        return ParsedTarget(authority.host, authority.rendered, authority.port, requestTarget)
    }

    private fun hasValidPercentEncoding(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            if (value[index] == '%') {
                if (index + 2 >= value.length || !value[index + 1].isHexDigit() || !value[index + 2].isHexDigit()) return false
                index += 3
            } else {
                index += 1
            }
        }
        return true
    }

    private fun parseAuthority(value: String): ParsedAuthority? {
        if (value.isEmpty() || value.any { it.isWhitespace() || it == '@' || it == '%' || it == '\\' }) return null
        if (value.startsWith('[')) {
            val closingBracket = value.indexOf(']')
            if (closingBracket <= 1) return null
            val rawHost = value.substring(1, closingBracket)
            if (!rawHost.contains(':') || !rawHost.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }) {
                return null
            }
            val address = runCatching { InetAddress.getByName(rawHost) }.getOrNull() as? Inet6Address ?: return null
            val port = parsePortSuffix(value.substring(closingBracket + 1)) ?: return null
            val host = address.hostAddress.substringBefore('%').lowercase()
            return ParsedAuthority(host, port, "[$host]")
        }
        if (value.count { it == ':' } > 1) return null
        val separator = value.lastIndexOf(':')
        val rawHost = if (separator < 0) value else value.substring(0, separator)
        val port = if (separator < 0) 80 else parsePort(value.substring(separator + 1)) ?: return null
        if (rawHost.isEmpty()) return null
        val host = if (rawHost.all { it.isDigit() || it == '.' }) {
            if (!validIpv4Syntax(rawHost)) return null
            rawHost
        } else {
            runCatching { IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase() }
                .getOrNull()
                ?.takeIf { candidate ->
                    candidate.length <= 253 && candidate.split('.').all { label -> label.isNotEmpty() && label.length <= 63 }
                }
                ?: return null
        }
        return ParsedAuthority(host, port, host)
    }

    private fun parsePortSuffix(value: String): Int? = when {
        value.isEmpty() -> 80
        value.startsWith(':') -> parsePort(value.drop(1))
        else -> null
    }

    private fun parsePort(value: String): Int? =
        value.takeIf { it == "80" }?.toIntOrNull()

    private fun validIpv4Syntax(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && (part == "0" || !part.startsWith('0')) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isTokenCharacter(character: Char): Boolean =
        character.isLetterOrDigit() || character in "!#$%&'*+-.^_`|~"

    private fun Char.isHexDigit(): Boolean = isDigit() || lowercaseChar() in 'a'..'f'

    private data class ParsedAuthority(val host: String, val port: Int, val rendered: String)
    private data class ParsedTarget(val host: String, val authority: String, val port: Int, val requestTarget: String)

    private val FORWARDED_HEADERS = setOf(
        "accept",
        "accept-encoding",
        "cache-control",
        "if-match",
        "if-modified-since",
        "if-none-match",
        "if-range",
        "if-unmodified-since",
        "range",
    )
    private val WEBSOCKET_CONNECTION_PROTECTED_HEADERS = setOf(
        "origin",
        "sec-websocket-extensions",
        "sec-websocket-key",
        "sec-websocket-protocol",
        "sec-websocket-version",
    )
    private const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
}
