package com.github.darel919.hopbridge.proxy.masque

import java.io.ByteArrayOutputStream
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal data class MasqueAuthority private constructor(
    val host: String,
    val port: Int,
) {
    val value: String
        get() = if (host.contains(':')) {
            "[$host]" + if (port == DEFAULT_HTTPS_PORT) "" else ":$port"
        } else {
            host + if (port == DEFAULT_HTTPS_PORT) "" else ":$port"
        }

    companion object {
        fun parse(value: String): MasqueAuthority? {
            if (value.isBlank() || value.any { it.code !in 0x21..0x7e || it == '@' || it == '/' || it == '?' || it == '#' }) {
                return null
            }
            val rawHost: String
            val rawPort: String?
            if (value.startsWith('[')) {
                val closingBracket = value.indexOf(']')
                if (closingBracket <= 1) return null
                rawHost = value.substring(1, closingBracket)
                val suffix = value.substring(closingBracket + 1)
                rawPort = when {
                    suffix.isEmpty() -> null
                    suffix.startsWith(':') -> suffix.drop(1)
                    else -> return null
                }
            } else {
                if (value.count { it == ':' } > 1) return null
                val separator = value.lastIndexOf(':')
                rawHost = if (separator < 0) value else value.substring(0, separator)
                rawPort = if (separator < 0) null else value.substring(separator + 1)
            }
            val port = rawPort?.takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isDigit) }
                ?.toIntOrNull() ?: if (rawPort == null) DEFAULT_HTTPS_PORT else return null
            if (port !in 1..65535) return null
            val host = normalizeAuthorityHost(rawHost) ?: return null
            return MasqueAuthority(host, port)
        }

        fun of(host: String, port: Int): MasqueAuthority? {
            if (port !in 1..65535) return null
            return normalizeAuthorityHost(host)?.let { MasqueAuthority(it, port) }
        }

        private fun normalizeAuthorityHost(value: String): String? {
            if (value.isEmpty() || value.any { it.code !in 0x21..0x7e || it == '%' || it == '@' }) return null
            if (value.contains(':')) {
                val address = runCatching { InetAddress.getByName(value) }.getOrNull() as? Inet6Address ?: return null
                return address.hostAddress.substringBefore('%').lowercase()
            }
            if (value.all { it.isDigit() || it == '.' }) {
                val parts = value.split('.')
                if (parts.size != 4 || parts.any { part ->
                        part.isEmpty() || part.length > 3 || part.length > 1 && part.startsWith('0') ||
                            part.toIntOrNull()?.let { it in 0..255 } != true
                    }
                ) return null
                return runCatching { InetAddress.getByName(value).hostAddress }.getOrNull()
            }
            val ascii = runCatching { IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).lowercase() }
                .getOrNull()?.removeSuffix(".") ?: return null
            if (ascii.isEmpty() || ascii.length > 253 || ascii.split('.').any { it.isEmpty() || it.length > 63 }) return null
            return ascii
        }

        private const val DEFAULT_HTTPS_PORT = 443
    }
}

internal data class MasqueTargetAddress(
    val host: String,
    val port: Int,
    val literalAddress: InetAddress?,
)

internal class MasqueUriTemplate private constructor(
    val value: String,
    val authority: MasqueAuthority,
    private val expandedTarget: Regex,
    private val hostGroup: Int,
    private val portGroup: Int,
) {
    fun extractTarget(requestTarget: String): MasqueTargetAddress? {
        val pathAndQuery = requestPathAndQuery(requestTarget, authority) ?: return null
        val match = expandedTarget.matchEntire(pathAndQuery) ?: return null
        val hostComponent = match.groupValues[hostGroup]
        val portComponent = match.groupValues[portGroup]
        val host = decodeComponent(hostComponent) ?: return null
        val portText = decodeComponent(portComponent) ?: return null
        if (portText.isEmpty() || portText.length > 5 || portText.any { !it.isDigit() }) return null
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val normalized = normalizeTargetHost(hostComponent, host) ?: return null
        return MasqueTargetAddress(normalized.first, port, normalized.second)
    }

    companion object {
        fun parse(value: String): MasqueUriTemplate? {
            if (value.length > MAX_TEMPLATE_BYTES || value.any { it.code !in 0x21..0x7e }) return null
            if (!value.startsWith("https://", ignoreCase = true) || '#' in value) return null
            val authorityStart = "https://".length
            val authorityEnd = value.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
            if (authorityEnd <= authorityStart) return null
            val authority = MasqueAuthority.parse(value.substring(authorityStart, authorityEnd)) ?: return null
            val pathTemplate = value.substring(authorityEnd)
            if (!pathTemplate.startsWith('/')) return null
            val expressionSpans = expressions(pathTemplate) ?: return null
            val directVariables = expressionSpans.filter { it.name == TARGET_HOST || it.name == TARGET_PORT }
            val queryExpressions = expressionSpans.filter { it.name.startsWith('?') || it.name.startsWith('&') }
            if (directVariables.size + queryExpressions.sumOf { 2 } != 2 || queryExpressions.size > 1) return null
            if (directVariables.count { it.name == TARGET_HOST } + queryExpressions.count { TARGET_HOST in it.name } != 1) return null
            if (directVariables.count { it.name == TARGET_PORT } + queryExpressions.count { TARGET_PORT in it.name } != 1) return null
            if (expressionSpans.any { it.name != TARGET_HOST && it.name != TARGET_PORT &&
                    it.name != "?$TARGET_HOST,$TARGET_PORT" && it.name != "?$TARGET_PORT,$TARGET_HOST" &&
                    it.name != "&$TARGET_HOST,$TARGET_PORT" && it.name != "&$TARGET_PORT,$TARGET_HOST"
                }
            ) return null
            if (queryExpressions.any { expression ->
                    val queryBefore = pathTemplate.substring(0, expression.start).contains('?')
                    expression.name.startsWith('?') && queryBefore || expression.name.startsWith('&') && !queryBefore
                }
            ) return null
            return compile(value, authority, pathTemplate, expressionSpans)
        }

        private fun compile(
            value: String,
            authority: MasqueAuthority,
            pathTemplate: String,
            spans: List<TemplateExpression>,
        ): MasqueUriTemplate? {
            val regex = StringBuilder("^")
            var group = 0
            var hostGroup = 0
            var portGroup = 0
            var cursor = 0
            spans.forEach { expression ->
                regex.append(Regex.escape(pathTemplate.substring(cursor, expression.start)))
                when (expression.name) {
                    TARGET_HOST -> {
                        hostGroup = ++group
                        regex.append("([^/?#&]+)")
                    }
                    TARGET_PORT -> {
                        portGroup = ++group
                        regex.append("([^/?#&]+)")
                    }
                    else -> {
                        val separator = expression.name.first()
                        val names = expression.name.drop(1).split(',')
                        regex.append(if (separator == '?') "\\?" else "&")
                        names.forEachIndexed { index, name ->
                            if (index > 0) regex.append('&')
                            regex.append(Regex.escape("$name="))
                            val nextGroup = ++group
                            if (name == TARGET_HOST) hostGroup = nextGroup else portGroup = nextGroup
                            regex.append("([^&]+)")
                        }
                    }
                }
                cursor = expression.end
            }
            regex.append(Regex.escape(pathTemplate.substring(cursor)))
            regex.append('$')
            val compiled = runCatching { Regex(regex.toString()) }.getOrNull() ?: return null
            return MasqueUriTemplate(value, authority, compiled, hostGroup, portGroup)
        }

        private fun expressions(template: String): List<TemplateExpression>? {
            val result = mutableListOf<TemplateExpression>()
            var index = 0
            while (index < template.length) {
                when (template[index]) {
                    '}' -> return null
                    '{' -> {
                        val end = template.indexOf('}', index + 1)
                        if (end < 0 || template.indexOf('{', index + 1).let { it in 0 until end }) return null
                        val name = template.substring(index + 1, end)
                        if (name.isEmpty()) return null
                        result += TemplateExpression(index, end + 1, name)
                        index = end + 1
                    }
                    else -> index += 1
                }
            }
            return result
        }

        private fun requestPathAndQuery(requestTarget: String, expectedAuthority: MasqueAuthority): String? {
            if (requestTarget.isEmpty() || requestTarget.any { it.code !in 0x21..0x7e }) return null
            val uri = runCatching { URI(requestTarget) }.getOrNull() ?: return null
            if (uri.rawFragment != null || uri.rawPath.isNullOrEmpty() || !uri.rawPath.startsWith('/')) return null
            if (uri.isAbsolute) {
                if (!uri.scheme.equals("https", ignoreCase = true)) return null
                val requestAuthority = uri.rawAuthority?.let(MasqueAuthority::parse) ?: return null
                if (requestAuthority != expectedAuthority || uri.rawUserInfo != null) return null
            } else if (uri.rawAuthority != null || !requestTarget.startsWith('/')) {
                return null
            }
            return uri.rawPath + uri.rawQuery?.let { "?$it" }.orEmpty()
        }

        private fun decodeComponent(component: String): String? {
            val bytes = ByteArrayOutputStream(component.length)
            var index = 0
            while (index < component.length) {
                val character = component[index]
                if (character == '%') {
                    if (index + 2 >= component.length) return null
                    val high = component[index + 1].digitToIntOrNull(16) ?: return null
                    val low = component[index + 2].digitToIntOrNull(16) ?: return null
                    bytes.write((high shl 4) or low)
                    index += 3
                } else {
                    if (character.code !in 0x21..0x7e) return null
                    bytes.write(character.code)
                    index += 1
                }
            }
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return runCatching { decoder.decode(ByteBuffer.wrap(bytes.toByteArray())).toString() }.getOrNull()
        }

        private fun normalizeTargetHost(encodedHost: String, decodedHost: String): Pair<String, InetAddress?>? {
            if (decodedHost.isBlank() || decodedHost.any { it.isWhitespace() || it.code < 0x21 || it.code > 0x7e }) return null
            if (':' in decodedHost) {
                if (':' in encodedHost || '%' in decodedHost) return null
                val address = runCatching { InetAddress.getByName(decodedHost) }.getOrNull() as? Inet6Address ?: return null
                return address.hostAddress.substringBefore('%').lowercase() to address
            }
            if (decodedHost.all { it.isDigit() || it == '.' }) {
                val parts = decodedHost.split('.')
                if (parts.size != 4 || parts.any { part ->
                        part.isEmpty() || part.length > 3 || part.length > 1 && part.startsWith('0') ||
                            part.toIntOrNull()?.let { it in 0..255 } != true
                    }
                ) return null
                val address = InetAddress.getByAddress(parts.map(String::toInt).map(Int::toByte).toByteArray()) as Inet4Address
                return address.hostAddress to address
            }
            val ascii = runCatching { IDN.toASCII(decodedHost, IDN.USE_STD3_ASCII_RULES).lowercase() }.getOrNull()
                ?.removeSuffix(".") ?: return null
            if (ascii.isEmpty() || ascii.length > 253 || ascii.split('.').any { it.isEmpty() || it.length > 63 }) return null
            return ascii to null
        }

        private data class TemplateExpression(val start: Int, val end: Int, val name: String)

        private const val TARGET_HOST = "target_host"
        private const val TARGET_PORT = "target_port"
        private const val DEFAULT_HTTPS_PORT = 443
        private const val MAX_TEMPLATE_BYTES = 4096
    }
}
