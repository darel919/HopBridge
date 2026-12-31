package com.github.darel919.net2share.proxy.masque

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

internal sealed interface MasqueHttpRequestParseResult {
    data class Valid(val requestTarget: String) : MasqueHttpRequestParseResult
    data class Rejected(val status: Int, val category: String) : MasqueHttpRequestParseResult
}

internal object MasqueHttp1RequestParser {
    const val MAX_HEADER_BYTES = 16 * 1024

    fun readHeaderBlock(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (output.size() < MAX_HEADER_BYTES) {
            val next = input.read()
            if (next < 0) return output.toByteArray().takeIf(ByteArray::isNotEmpty)
            output.write(next)
            matched = if (next.toByte() == terminator[matched]) {
                matched + 1
            } else if (next == 13) {
                1
            } else {
                0
            }
            if (matched == terminator.size) return output.toByteArray()
        }
        return null
    }

    fun parse(bytes: ByteArray, expectedAuthority: MasqueAuthority): MasqueHttpRequestParseResult {
        if (bytes.isEmpty() || bytes.size > MAX_HEADER_BYTES || bytes.any { (it.toInt() and 255) > 126 || it == 0.toByte() }) {
            return rejected(400, "invalid_header")
        }
        val header = String(bytes, StandardCharsets.US_ASCII)
        if (!header.endsWith("\r\n\r\n")) return rejected(400, "incomplete_header")
        val lines = header.removeSuffix("\r\n\r\n").split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return rejected(400, "invalid_request_line")
        if (requestLine.size != 3 || requestLine.any(String::isEmpty)) return rejected(400, "invalid_request_line")
        if (requestLine[0] != "GET") return rejected(405, "unsupported_method")
        if (requestLine[2] != "HTTP/1.1") return rejected(400, "invalid_http_version")
        val requestTarget = requestLine[1]
        val values = HashMap<String, MutableList<String>>()
        for (line in lines.drop(1)) {
            if (line.isEmpty() || line.first().isWhitespace()) return rejected(400, "invalid_header")
            val separator = line.indexOf(':')
            if (separator <= 0) return rejected(400, "invalid_header")
            val name = line.substring(0, separator)
            if (!name.all(::isTokenCharacter)) return rejected(400, "invalid_header")
            val value = line.substring(separator + 1).trim(' ', '\t')
            if (value.any { it.code < 32 && it != '\t' || it.code == 127 }) return rejected(400, "invalid_header")
            values.getOrPut(name.lowercase()) { mutableListOf() }.add(value)
        }
        if (values.containsKey("content-length") || values.containsKey("content-type") ||
            values.containsKey("transfer-encoding")
        ) return rejected(400, "request_content_not_allowed")
        val hostValues = values["host"] ?: return rejected(400, "missing_host")
        if (hostValues.size != 1 || MasqueAuthority.parse(hostValues.single()) != expectedAuthority) {
            return rejected(400, "invalid_host")
        }
        val connectionTokens = values["connection"].orEmpty().flatMap(::commaSeparatedTokens)
        if ("upgrade" !in connectionTokens) return rejected(400, "missing_connection_upgrade")
        val upgrades = values["upgrade"] ?: return rejected(400, "missing_upgrade")
        if (upgrades.size != 1 || !upgrades.single().equals("connect-udp", ignoreCase = true)) {
            return rejected(400, "invalid_upgrade")
        }
        return MasqueHttpRequestParseResult.Valid(requestTarget)
    }

    private fun commaSeparatedTokens(value: String): List<String> = value.split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map(String::lowercase)

    private fun isTokenCharacter(character: Char): Boolean =
        character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' ||
            character in "!#$%&'*+-.^_`|~"

    private fun rejected(status: Int, category: String) = MasqueHttpRequestParseResult.Rejected(status, category)
}
