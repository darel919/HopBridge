package com.github.darel919.net2share.proxy

import android.net.Network
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.IDN
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject

internal data class ExternalProbeResult(
    val sourceAddress: InetAddress,
    val addressFamily: String,
    val serverTimestampMillis: Long,
    val observedAtElapsedMillis: Long,
)

internal class OperatorEndpointProbe(
    private val network: Network,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val cancelled = AtomicBoolean(false)
    private val activeSocket = AtomicReference<java.net.Socket?>(null)

    fun check(endpoint: String): ExternalProbeResult {
        requireNotCancelled()
        val uri = parseEndpoint(endpoint)
        val host = checkNotNull(uri.host)
        val destinations = network.getAllByName(host).toList()
        if (destinations.isEmpty() || destinations.size > MAX_ENDPOINT_ADDRESSES ||
            destinations.any { !DestinationAddressPolicy.accepts(it, emptySet()) }
        ) {
            throw IllegalArgumentException("The verification endpoint must resolve only to public addresses.")
        }
        val requestId = UUID.randomUUID().toString()
        val target = requestTarget(uri, requestId)
        val deadline = System.nanoTime() + CONNECT_TIMEOUT_MILLIS * 1_000_000L
        var failure: Exception? = null
        destinations.forEach { address ->
            requireNotCancelled()
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) throw SocketTimeoutException("The verification endpoint timed out.")
            val timeoutMillis = ((remainingNanos + 999_999L) / 1_000_000L)
                .coerceAtMost(CONNECT_TIMEOUT_MILLIS.toLong())
                .toInt()
            try {
                return checkAddress(address, host, target, requestId, timeoutMillis)
            } catch (error: Exception) {
                failure = error
            }
        }
        throw failure ?: IllegalStateException("The verification endpoint did not respond.")
    }

    fun cancel() {
        cancelled.set(true)
        runCatching { activeSocket.getAndSet(null)?.close() }
    }

    private fun checkAddress(
        address: InetAddress,
        host: String,
        target: String,
        requestId: String,
        timeoutMillis: Int,
    ): ExternalProbeResult {
        val tcp = network.socketFactory.createSocket()
        activeSocket.set(tcp)
        var tls: SSLSocket? = null
        try {
            requireNotCancelled()
            tcp.connect(InetSocketAddress(address, HTTPS_PORT), timeoutMillis)
            tcp.soTimeout = READ_TIMEOUT_MILLIS.toInt()
            tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(tcp, host, HTTPS_PORT, true) as SSLSocket
            configureTls(tls, host)
            tls.soTimeout = READ_TIMEOUT_MILLIS.toInt()
            tls.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, tls.session)) {
                throw IllegalStateException("The verification endpoint certificate did not match its host.")
            }
            val hostHeader = if (host.contains(':')) "[$host]" else host
            tls.getOutputStream().apply {
                write("GET $target HTTP/1.1\r\nHost: $hostHeader\r\nAccept: application/json\r\nCache-Control: no-store\r\nPragma: no-cache\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                flush()
            }
            val body = readResponseBody(tls.getInputStream(), tls)
            return parseResponse(body, requestId)
        } finally {
            runCatching { tls?.close() }
            runCatching { tcp.close() }
            activeSocket.compareAndSet(tcp, null)
        }
    }

    private fun parseEndpoint(endpoint: String): URI {
        if (endpoint.length > MAX_ENDPOINT_LENGTH) {
            throw IllegalArgumentException("The verification endpoint URL is too long.")
        }
        val uri = runCatching { URI(endpoint) }.getOrElse { throw IllegalArgumentException("Enter a valid HTTPS endpoint URL.") }
        val inputHost = uri.host?.removePrefix("[")?.removeSuffix("]")
            ?: throw IllegalArgumentException("Use a public HTTPS URL without credentials or a fragment.")
        if (uri.scheme?.equals("https", ignoreCase = true) != true || inputHost.isBlank() ||
            uri.rawUserInfo != null || uri.rawFragment != null || (uri.rawQuery?.length ?: 0) > MAX_QUERY_LENGTH ||
            (uri.port != -1 && uri.port != HTTPS_PORT) || (uri.rawPath?.length ?: 0) > MAX_PATH_LENGTH
        ) {
            throw IllegalArgumentException("Use a public HTTPS URL without credentials or a fragment.")
        }
        val host = if (inputHost.contains(':')) inputHost else runCatching {
            IDN.toASCII(inputHost, IDN.USE_STD3_ASCII_RULES)
        }.getOrElse { throw IllegalArgumentException("The endpoint host is invalid.") }
        val authorityHost = if (host.contains(':')) "[$host]" else host
        val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return runCatching { URI("https://$authorityHost:$HTTPS_PORT$path$query") }
            .getOrElse { throw IllegalArgumentException("The endpoint URL is invalid.") }
    }

    private fun requestTarget(uri: URI, requestId: String): String {
        val query = listOfNotNull(uri.rawQuery?.takeIf(String::isNotEmpty), "net2share_request_id=$requestId").joinToString("&")
        return "${uri.rawPath?.ifEmpty { "/" } ?: "/"}?$query"
    }

    private fun configureTls(socket: SSLSocket, host: String) {
        val parameters = socket.sslParameters
        parameters.endpointIdentificationAlgorithm = "HTTPS"
        if (!isIpLiteral(host)) parameters.serverNames = listOf(SNIHostName(host))
        socket.sslParameters = parameters
    }

    private fun readResponseBody(input: InputStream, socket: SSLSocket): ByteArray {
        val deadline = System.nanoTime() + READ_TIMEOUT_MILLIS * 1_000_000L
        val status = readLine(input, socket, MAX_RESPONSE_HEADER_BYTES, deadline)
            ?: throw IllegalStateException("The verification endpoint returned no status.")
        if (!status.startsWith("HTTP/1.1 200 ") && !status.startsWith("HTTP/1.0 200 ")) {
            throw IllegalStateException("The verification endpoint returned an error.")
        }
        var headerBytes = status.length + 2
        var contentLength: Int? = null
        while (true) {
            val line = readLine(input, socket, MAX_RESPONSE_HEADER_BYTES, deadline)
                ?: throw IllegalStateException("The verification response headers were incomplete.")
            headerBytes += line.length + 2
            if (headerBytes > MAX_RESPONSE_HEADER_BYTES) throw IllegalStateException("The verification response headers were too large.")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator <= 0) throw IllegalStateException("The verification response headers were invalid.")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            when (name) {
                "content-length" -> {
                    if (contentLength != null) throw IllegalStateException("The verification response framing was ambiguous.")
                    contentLength = value.toIntOrNull()
                }
                "transfer-encoding" -> throw IllegalStateException("Chunked verification responses are not supported.")
            }
        }
        val length = contentLength?.takeIf { it in 1..MAX_RESPONSE_BODY_BYTES }
            ?: throw IllegalStateException("The verification response size was invalid.")
        return ByteArray(length).also { buffer ->
            var offset = 0
            while (offset < length) {
                setTimeoutToDeadline(socket, deadline)
                val count = input.read(buffer, offset, length - offset)
                if (count < 0) throw IllegalStateException("The verification response body was incomplete.")
                offset += count
            }
        }
    }

    private fun parseResponse(body: ByteArray, requestId: String): ExternalProbeResult {
        val payload = runCatching { JSONObject(String(body, StandardCharsets.UTF_8)) }
            .getOrElse { throw IllegalStateException("The verification response JSON was invalid.") }
        if (payload.optString("requestId") != requestId) {
            throw IllegalStateException("The verification response did not match this check.")
        }
        val sourceAddress = parsePublicAddress(payload.optString("sourceAddress"))
        val family = when (sourceAddress) {
            is Inet4Address -> "IPv4"
            is Inet6Address -> "IPv6"
            else -> throw IllegalStateException("The verification response address family was unsupported.")
        }
        if (payload.optString("addressFamily") != family) {
            throw IllegalStateException("The verification response address family did not match its address.")
        }
        val timestamp = payload.optLong("timestampMillis", -1L)
        val timestampOffset = nowMillis() - timestamp
        if (timestamp <= 0L || timestampOffset !in -MAX_TIMESTAMP_AGE_MILLIS..MAX_TIMESTAMP_AGE_MILLIS) {
            throw IllegalStateException("The verification response timestamp was stale or invalid.")
        }
        return ExternalProbeResult(sourceAddress, family, timestamp, elapsedMillis())
    }

    private fun parsePublicAddress(value: String): InetAddress {
        if (value.isBlank() || value.any { it.isWhitespace() || it == '%' }) {
            throw IllegalStateException("The verification response address was invalid.")
        }
        val address = if (value.contains(':')) {
            runCatching { InetAddress.getByName(value) }
                .getOrElse { throw IllegalStateException("The verification response address was invalid.") }
        } else {
            parseIpv4(value) ?: throw IllegalStateException("The verification response address was invalid.")
        }
        if (!DestinationAddressPolicy.accepts(address, emptySet())) {
            throw IllegalStateException("The verification response did not contain a public address.")
        }
        return address
    }

    private fun parseIpv4(value: String): InetAddress? {
        val parts = value.split('.')
        if (parts.size != 4 || parts.any { part ->
                part.isEmpty() || part.length > 3 || (part.length > 1 && part.startsWith('0')) ||
                    part.any { !it.isDigit() } || part.toIntOrNull()?.let { it !in 0..255 } != false
            }
        ) return null
        return runCatching { InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()) }.getOrNull()
    }

    private fun readLine(input: InputStream, socket: SSLSocket, maxBytes: Int, deadline: Long): String? {
        val output = ByteArrayOutputStream()
        while (output.size() < maxBytes) {
            setTimeoutToDeadline(socket, deadline)
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) {
                return String(output.toByteArray(), StandardCharsets.US_ASCII).removeSuffix("\r")
            }
            if (next < 32 && next != '\r'.code || next > 126) return null
            output.write(next)
        }
        return null
    }

    private fun setTimeoutToDeadline(socket: SSLSocket, deadline: Long) {
        val remainingNanos = deadline - System.nanoTime()
        if (remainingNanos <= 0L) throw SocketTimeoutException("Verification response timed out.")
        val remainingMillis = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong())
        socket.soTimeout = remainingMillis.toInt().coerceAtLeast(1)
    }

    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    private fun requireNotCancelled() {
        if (cancelled.get()) throw IllegalStateException("The verification check was cancelled.")
    }

    private companion object {
        const val HTTPS_PORT = 443
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val READ_TIMEOUT_MILLIS = 10_000L
        const val MAX_RESPONSE_HEADER_BYTES = 16 * 1024
        const val MAX_RESPONSE_BODY_BYTES = 4 * 1024
        const val MAX_PATH_LENGTH = 2_048
        const val MAX_QUERY_LENGTH = 1_024
        const val MAX_ENDPOINT_LENGTH = 3_072
        const val MAX_ENDPOINT_ADDRESSES = 8
        const val MAX_TIMESTAMP_AGE_MILLIS = 5 * 60 * 1000L
    }
}
