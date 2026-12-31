package com.github.darel919.hopbridge.proxy

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

internal class ProxyHttpResponseRelay(
    private val client: Socket,
    private val upstream: Socket,
    private val method: String,
    private val webSocketHandshake: PlainWebSocketHandshake?,
    private val relayExecutor: ThreadPoolExecutor,
    private val flow: ProxyFlow,
    private val flowSchedulers: ProxyFlowSchedulers,
    private val isClosed: () -> Boolean,
    private val isTrafficAllowed: () -> Boolean,
    private val reserveBytes: (Int) -> Int,
    private val limitExhausted: () -> Boolean,
    private val onBytes: (toInternet: Boolean, count: Int) -> Unit,
    private val onByteLimit: () -> Unit,
    private val diagnostics: ProxyDiagnostics,
    private val onWebSocketUpgrade: () -> Boolean,
    private val onComplete: () -> Unit,
) {
    private val closed = AtomicBoolean(false)

    fun start() {
        try {
            relayExecutor.execute(::relay)
        } catch (failure: RejectedExecutionException) {
            diagnostics.record("relay_capacity_rejected")
            finish()
        } catch (failure: RuntimeException) {
            diagnostics.record("relay_capacity_rejected")
            finish()
        }
    }

    private fun relay() {
        var responseStarted = false
        var upgraded = false
        try {
            val responseHeader = readFinalResponseHeader()
            val responseHead = responseHeader?.let {
                PlainHttpResponsePolicy.parse(it, method, webSocketHandshake)
            }
            if (responseHeader == null || responseHead == null) {
                diagnostics.record("invalid_upstream_response")
                respond(502, "Bad Gateway", "The upstream response was not a supported HTTP response.")
                return
            }
            responseStarted = true
            if (!relayBytes(responseHeader)) return
            val input = upstream.getInputStream()
            when (responseHead.bodyMode) {
                PlainHttpResponseBodyMode.NO_BODY -> Unit
                PlainHttpResponseBodyMode.FIXED_LENGTH -> relayFixedLength(input, responseHead.contentLength)
                PlainHttpResponseBodyMode.CHUNKED -> relayChunked(input)
                PlainHttpResponseBodyMode.CLOSE_DELIMITED -> relayUntilClose(input)
                PlainHttpResponseBodyMode.WEB_SOCKET -> {
                    upgraded = onWebSocketUpgrade()
                    if (upgraded) flowSchedulers.cancel(flow) else diagnostics.record("relay_capacity_rejected")
                }
            }
        } catch (failure: SocketTimeoutException) {
            if (!flow.isCancelled()) {
                diagnostics.record("request_timeout")
                if (!responseStarted) respond(504, "Gateway Timeout", "The upstream response timed out.")
            }
        } catch (failure: IOException) {
            if (!isClosed() && !flow.isCancelled()) diagnostics.record("connection_failure")
            if (!responseStarted && !flow.isCancelled()) respond(502, "Bad Gateway", "The upstream response failed.")
        } finally {
            if (!upgraded) finish()
        }
    }

    private fun relayFixedLength(input: InputStream, contentLength: Long): Boolean {
        var remaining = contentLength
        val buffer = ByteArray(BUFFER_SIZE)
        while (remaining > 0L && !closed.get() && isTrafficAllowed()) {
            val requested = minOf(buffer.size.toLong(), remaining).toInt()
            val count = input.read(buffer, 0, requested)
            if (count < 0) {
                diagnostics.record("invalid_upstream_response")
                return false
            }
            if (count == 0) continue
            if (!relayBodyBytes(buffer, count)) return false
            remaining -= count
        }
        return remaining == 0L
    }

    private fun relayUntilClose(input: InputStream): Boolean {
        val buffer = ByteArray(BUFFER_SIZE)
        while (!closed.get() && isTrafficAllowed()) {
            val count = input.read(buffer)
            if (count < 0) return true
            if (count == 0) continue
            if (!relayBodyBytes(buffer, count)) return false
        }
        return false
    }

    private fun relayChunked(input: InputStream): Boolean {
        while (!closed.get() && isTrafficAllowed()) {
            val chunkLine = readBoundedLine(input, MAX_CHUNK_LINE_BYTES) ?: return invalidChunkedResponse()
            val chunkText = String(chunkLine, 0, chunkLine.size - CRLF.size, Charsets.US_ASCII)
            val chunkSizeText = chunkText.substringBefore(';')
            if (chunkSizeText.isEmpty() || chunkSizeText.any { !it.isHexDigit() } ||
                chunkText.substringAfter(';', "").any { it.code !in 32..126 }
            ) {
                return invalidChunkedResponse()
            }
            val chunkSize = chunkSizeText.toLongOrNull(16) ?: return invalidChunkedResponse()
            if (!relayBytes(chunkLine)) return false
            if (chunkSize == 0L) return relayChunkTrailers(input)
            if (!relayFixedLength(input, chunkSize)) return false
            val terminator = readExact(input, CRLF.size) ?: return invalidChunkedResponse()
            if (!terminator.contentEquals(CRLF)) return invalidChunkedResponse()
            if (!relayBytes(terminator)) return false
        }
        return false
    }

    private fun relayChunkTrailers(input: InputStream): Boolean {
        val trailers = ByteArrayOutputStream()
        while (trailers.size() <= MAX_TRAILER_BYTES) {
            val line = readBoundedLine(input, MAX_CHUNK_LINE_BYTES) ?: return invalidChunkedResponse()
            if (trailers.size() + line.size > MAX_TRAILER_BYTES) return invalidChunkedResponse()
            if (line.contentEquals(CRLF)) {
                trailers.write(line)
                return relayBytes(trailers.toByteArray())
            }
            if (!isValidTrailer(line)) return invalidChunkedResponse()
            trailers.write(line)
        }
        return invalidChunkedResponse()
    }

    private fun isValidTrailer(line: ByteArray): Boolean {
        if (line.size < CRLF.size || !line.copyOfRange(line.size - CRLF.size, line.size).contentEquals(CRLF)) {
            return false
        }
        val text = String(line, 0, line.size - CRLF.size, Charsets.US_ASCII)
        val separator = text.indexOf(':')
        if (separator <= 0) return false
        val name = text.substring(0, separator)
        if (!name.all { it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~" }) return false
        if (name.equals("content-length", ignoreCase = true) || name.equals("transfer-encoding", ignoreCase = true) ||
            name.equals("host", ignoreCase = true)
        ) {
            return false
        }
        return text.substring(separator + 1).all { it == '\t' || it.code in 32..126 }
    }

    private fun readBoundedLine(input: InputStream, maxBytes: Int): ByteArray? {
        val line = ByteArrayOutputStream()
        var previousWasCarriageReturn = false
        while (line.size() < maxBytes) {
            val next = input.read()
            if (next < 0) return null
            line.write(next)
            if (next == '\n'.code) return line.toByteArray().takeIf { previousWasCarriageReturn }
            if (previousWasCarriageReturn) return null
            if (next == '\r'.code) {
                previousWasCarriageReturn = true
            } else if (next != '\t'.code && next !in 32..126) {
                return null
            }
        }
        return null
    }

    private fun readExact(input: InputStream, length: Int): ByteArray? {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) return null
            if (count > 0) offset += count
        }
        return bytes
    }

    private fun relayBodyBytes(bytes: ByteArray, length: Int): Boolean {
        if (!isTrafficAllowed()) return false
        val allowed = reserveBytes(length)
        if (allowed == 0) {
            onByteLimit()
            return false
        }
        val output = client.getOutputStream()
        if (!flowSchedulers.writeFromInternet(flow, output, bytes, 0, allowed)) return false
        onBytes(false, allowed)
        if (allowed < length || limitExhausted()) {
            onByteLimit()
            return false
        }
        return true
    }

    private fun invalidChunkedResponse(): Boolean {
        diagnostics.record("invalid_upstream_response")
        return false
    }

    private fun Char.isHexDigit(): Boolean = isDigit() || lowercaseChar() in 'a'..'f'

    private fun relayBytes(bytes: ByteArray): Boolean {
        val allowed = reserveBytes(bytes.size)
        if (allowed < bytes.size) {
            onByteLimit()
            return false
        }
        if (!isTrafficAllowed()) return false
        val output = client.getOutputStream()
        var offset = 0
        while (offset < allowed) {
            val length = minOf(BUFFER_SIZE, allowed - offset)
            if (!flowSchedulers.writeFromInternet(flow, output, bytes, offset, length)) return false
            onBytes(false, length)
            offset += length
        }
        if (allowed < bytes.size || limitExhausted()) {
            onByteLimit()
            return false
        }
        return true
    }

    private fun readFinalResponseHeader(): ByteArray? {
        val input = upstream.getInputStream()
        val deadline = System.nanoTime() + RESPONSE_HEADER_TIMEOUT_MILLIS * 1_000_000L
        var informationalResponses = 0
        while (true) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0L) throw SocketTimeoutException("Upstream response header deadline exceeded")
            val timeoutMillis = ((remainingNanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                .coerceAtMost(RESPONSE_HEADER_TIMEOUT_MILLIS.toLong())
            upstream.soTimeout = timeoutMillis.toInt()
            val header = ConnectRequestParser.readHeaderBlock(input, timeoutMillis) ?: return null
            val status = PlainHttpResponsePolicy.statusCode(header)
            if (status == 101) {
                upstream.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
                return header
            }
            if (status != null && status in 100..199) {
                informationalResponses += 1
                if (informationalResponses > MAX_INFORMATIONAL_RESPONSES) return null
                continue
            }
            upstream.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
            return header
        }
    }

    private fun respond(status: Int, phrase: String, message: String) {
        runCatching {
            val body = message.toByteArray(Charsets.UTF_8)
            client.getOutputStream().apply {
                write("HTTP/1.1 $status $phrase\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                write(body)
                flush()
            }
        }
    }

    private fun finish() {
        if (!closed.compareAndSet(false, true)) return
        flowSchedulers.cancel(flow)
        try {
            onComplete()
        } finally {
            runCatching { client.close() }
            runCatching { upstream.close() }
        }
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        const val RESPONSE_HEADER_TIMEOUT_MILLIS = 10_000
        const val MAX_INFORMATIONAL_RESPONSES = 8
        const val SOCKET_READ_TIMEOUT_MILLIS = 30_000
        const val MAX_CHUNK_LINE_BYTES = 8 * 1024
        const val MAX_TRAILER_BYTES = ConnectRequestParser.MAX_HEADER_BYTES
        val CRLF = byteArrayOf(13, 10)
    }
}
