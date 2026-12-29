package com.github.darel919.net2share.proxy

import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

internal class ProxyHttpResponseRelay(
    private val client: Socket,
    private val upstream: Socket,
    private val method: String,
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
        try {
            val responseHeader = readFinalResponseHeader()
            if (responseHeader == null || !PlainHttpResponsePolicy.accepts(responseHeader)) {
                diagnostics.record("invalid_upstream_response")
                respond(502, "Bad Gateway", "The upstream response was not a supported HTTP response.")
                return
            }
            responseStarted = true
            if (!relayBytes(responseHeader)) return
            if (hasNoResponseBody(responseHeader)) return
            val input = upstream.getInputStream()
            val output = client.getOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (!closed.get() && isTrafficAllowed()) {
                val count = input.read(buffer)
                if (count < 0) return
                if (count == 0) continue
                val allowed = reserveBytes(count)
                if (allowed == 0) {
                    onByteLimit()
                    return
                }
                if (!flowSchedulers.writeFromInternet(flow, output, buffer, 0, allowed)) return
                onBytes(false, allowed)
                if (allowed < count || limitExhausted()) {
                    onByteLimit()
                    return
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
            finish()
        }
    }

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
            val status = informationalStatus(header)
            if (status == 101) return null
            if (status != null && status in 100..199) {
                informationalResponses += 1
                if (informationalResponses > MAX_INFORMATIONAL_RESPONSES) return null
                continue
            }
            upstream.soTimeout = SOCKET_READ_TIMEOUT_MILLIS
            return header
        }
    }

    private fun informationalStatus(header: ByteArray): Int? {
        if (header.isEmpty() || header.size > ConnectRequestParser.MAX_HEADER_BYTES ||
            header.any { it < 0 || it == 0.toByte() || it.toInt() > 126 } || !hasHeaderTerminator(header)
        ) {
            return null
        }
        val status = String(header, Charsets.US_ASCII).substringBefore("\r\n").split(' ')
        if (status.size < 2 || status[0] !in setOf("HTTP/1.0", "HTTP/1.1") ||
            status[1].length != 3 || status[1].any { !it.isDigit() }
        ) {
            return null
        }
        return status[1].toIntOrNull()?.takeIf { it in 100..199 }
    }

    private fun hasHeaderTerminator(header: ByteArray): Boolean =
        header.size >= HEADER_END.size && HEADER_END.indices.all { index ->
            header[header.size - HEADER_END.size + index] == HEADER_END[index]
        }

    private fun hasNoResponseBody(headerBlock: ByteArray): Boolean {
        if (method == "HEAD") return true
        val lines = String(headerBlock, Charsets.US_ASCII).lineSequence().iterator()
        val status = lines.next().split(' ', limit = 3).getOrNull(1)?.toIntOrNull()
        if (status == 204 || status == 205 || status == 304) return true
        return lines.asSequence().any { line ->
            line.substringBefore(':').equals("content-length", ignoreCase = true) &&
                line.substringAfter(':').trim().all { it == '0' }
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
        val HEADER_END = byteArrayOf(13, 10, 13, 10)
    }
}
