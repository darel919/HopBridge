package com.github.darel919.hopbridge.proxy

import java.nio.charset.StandardCharsets

internal enum class PlainHttpResponseBodyMode {
    NO_BODY,
    FIXED_LENGTH,
    CHUNKED,
    CLOSE_DELIMITED,
    WEB_SOCKET,
}

internal data class PlainHttpResponseHead(
    val statusCode: Int,
    val bodyMode: PlainHttpResponseBodyMode,
    val contentLength: Long = 0L,
)

internal object PlainHttpResponsePolicy {
    fun accepts(headerBlock: ByteArray): Boolean = parse(headerBlock, "GET", null) != null

    fun statusCode(headerBlock: ByteArray): Int? {
        if (headerBlock.isEmpty() || headerBlock.size > ConnectRequestParser.MAX_HEADER_BYTES ||
            headerBlock.any { it < 0 || it == 0.toByte() || it.toInt() > 126 }
        ) {
            return null
        }
        val status = String(headerBlock, StandardCharsets.US_ASCII)
            .substringBefore("\r\n")
            .split(' ', limit = 3)
        if (status.size < 2 || status[0] !in HTTP_VERSIONS ||
            status[1].length != 3 || status[1].any { !it.isDigit() }
        ) {
            return null
        }
        return status[1].toIntOrNull()?.takeIf { it in 100..599 }
    }

    fun parse(
        headerBlock: ByteArray,
        method: String,
        webSocketHandshake: PlainWebSocketHandshake?,
    ): PlainHttpResponseHead? {
        if (headerBlock.isEmpty() || headerBlock.size > ConnectRequestParser.MAX_HEADER_BYTES ||
            headerBlock.any { it < 0 || it == 0.toByte() }
        ) {
            return null
        }
        val text = String(headerBlock, StandardCharsets.US_ASCII)
        if (text.any { it.code > 126 } || !text.endsWith("\r\n\r\n")) return null
        val lines = text.removeSuffix("\r\n\r\n").split("\r\n")
        val statusLine = lines.firstOrNull()?.split(' ', limit = 3) ?: return null
        if (statusLine.size < 2 || statusLine[0] !in HTTP_VERSIONS ||
            statusLine[1].length != 3 || statusLine[1].any { !it.isDigit() }
        ) {
            return null
        }
        val statusCode = statusLine[1].toIntOrNull()?.takeIf { it in 100..599 } ?: return null
        val headers = parseHeaders(lines.drop(1)) ?: return null
        val contentLengthValues = headers["content-length"].orEmpty()
        val transferEncodingValues = headers["transfer-encoding"].orEmpty()
        if (contentLengthValues.size > 1 || transferEncodingValues.size > 1) return null
        val contentLength = contentLengthValues.singleOrNull()?.let(::parseContentLength)
        if (contentLengthValues.isNotEmpty() && contentLength == null) return null
        if (contentLength != null && transferEncodingValues.isNotEmpty()) return null

        if (statusCode == 101) {
            return parseWebSocketUpgrade(statusLine[0], headers, contentLength, transferEncodingValues, webSocketHandshake)
        }
        if (statusCode !in 200..599 || headers.containsKey("upgrade") || hasUpgradeToken(headers)) return null
        val transferEncoding = transferEncodingValues.singleOrNull()
        if (transferEncoding != null && !transferEncoding.equals("chunked", ignoreCase = true)) return null
        val bodyMode = when {
            method == "HEAD" || statusCode in NO_BODY_STATUSES -> PlainHttpResponseBodyMode.NO_BODY
            transferEncoding != null -> PlainHttpResponseBodyMode.CHUNKED
            contentLength != null -> PlainHttpResponseBodyMode.FIXED_LENGTH
            else -> PlainHttpResponseBodyMode.CLOSE_DELIMITED
        }
        return PlainHttpResponseHead(statusCode, bodyMode, contentLength ?: 0L)
    }

    private fun parseWebSocketUpgrade(
        version: String,
        headers: Map<String, List<String>>,
        contentLength: Long?,
        transferEncodingValues: List<String>,
        handshake: PlainWebSocketHandshake?,
    ): PlainHttpResponseHead? {
        if (version != "HTTP/1.1" || handshake == null || transferEncodingValues.isNotEmpty() ||
            contentLength?.let { it != 0L } == true
        ) {
            return null
        }
        if (headers["upgrade"]?.singleOrNull()?.equals("websocket", ignoreCase = true) != true) return null
        val connectionTokens = parseConnectionTokens(headers["connection"].orEmpty()) ?: return null
        if ("upgrade" !in connectionTokens || "close" in connectionTokens) return null
        if (headers["sec-websocket-accept"]?.singleOrNull() != handshake.expectedAccept) return null
        val selectedProtocol = headers["sec-websocket-protocol"]?.singleOrNull()
        if (selectedProtocol != null && selectedProtocol !in handshake.offeredSubprotocols) return null
        val selectedExtensions = headers["sec-websocket-extensions"].orEmpty()
        if (selectedExtensions.any { it.isBlank() } ||
            selectedExtensions.isNotEmpty() && !handshake.offeredExtensions
        ) {
            return null
        }
        return PlainHttpResponseHead(101, PlainHttpResponseBodyMode.WEB_SOCKET)
    }

    private fun parseHeaders(lines: List<String>): Map<String, List<String>>? {
        val headers = LinkedHashMap<String, MutableList<String>>()
        for (line in lines) {
            if (line.isEmpty() || line.first().isWhitespace()) return null
            val separator = line.indexOf(':')
            if (separator <= 0) return null
            val name = line.substring(0, separator)
            if (!name.all(::isTokenCharacter)) return null
            val value = line.substring(separator + 1).trim(' ', '\t')
            if (value.any { it.code < 32 && it != '\t' || it.code == 127 }) return null
            headers.getOrPut(name.lowercase()) { mutableListOf() }.add(value)
        }
        return headers
    }

    private fun parseContentLength(value: String): Long? {
        if (value.isEmpty() || value.any { !it.isDigit() }) return null
        return value.toLongOrNull()
    }

    private fun hasUpgradeToken(headers: Map<String, List<String>>): Boolean =
        parseConnectionTokens(headers["connection"].orEmpty())?.contains("upgrade") ?: true

    private fun parseConnectionTokens(values: List<String>): Set<String>? {
        if (values.isEmpty()) return emptySet()
        val tokens = values.flatMap { it.split(',').map { token -> token.trim() } }
        if (tokens.any { it.isEmpty() || !it.all(::isTokenCharacter) }) return null
        return tokens.map { it.lowercase() }.toSet()
    }

    private fun isTokenCharacter(character: Char): Boolean =
        character.isLetterOrDigit() || character in "!#$%&'*+-.^_`|~"

    private val HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")
    private val NO_BODY_STATUSES = setOf(204, 205, 304)
}
