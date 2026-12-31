package com.github.darel919.hopbridge.setup

import com.github.darel919.hopbridge.hotspot.HotspotInterfaceBinding
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

internal class LocalSetupServer(
    private val binding: HotspotInterfaceBinding,
    private val renderer: GuestSetupPageRenderer = ExistingGuestSetupPageRenderer,
    private val preferredPort: Int = PREFERRED_PORT,
    private val onObservation: (Long) -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var serveThread: Thread? = null
    @Volatile private var sessionState: SetupSessionState? = null

    fun bind(): ListenerPort {
        check(!closed.get())
        check(listener == null)
        require(preferredPort in 0..65_535)
        val server = if (preferredPort == 0) {
            bindAt(0)
        } else {
            runCatching { bindAt(preferredPort) }.getOrElse { bindAt(0) }
        }
        listener = server
        return ListenerPort.from(server.localPort)
    }

    fun start(state: SetupSessionState) {
        val server = checkNotNull(listener)
        val initial = state.snapshot()
        check(initial.setupEndpoint.port.number == server.localPort)
        check(initial.setupListenerReady)
        check(!closed.get())
        sessionState = state
        try {
            Thread(::serve, "hopbridge-setup-page").apply {
                isDaemon = true
                serveThread = this
                start()
            }
        } catch (failure: RuntimeException) {
            close()
            throw failure
        }
    }

    fun healthCheck(): Boolean {
        if (!isReady()) return false
        val port = checkNotNull(listener).localPort
        return runCatching {
            Socket().use { socket ->
                socket.soTimeout = HEALTH_CHECK_TIMEOUT_MILLIS
                socket.connect(InetSocketAddress(binding.address, port), HEALTH_CHECK_TIMEOUT_MILLIS)
                val authority = "${binding.hostAddress}:$port"
                socket.getOutputStream().write(
                    "HEAD / HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
                )
                socket.getOutputStream().flush()
                val input = BufferedInputStream(socket.getInputStream())
                val deadline = System.nanoTime() + HEALTH_CHECK_TIMEOUT_MILLIS * 1_000_000L
                val statusLine = readLine(input, MAX_RESPONSE_LINE_BYTES, deadline) ?: return@runCatching false
                if (statusLine != "HTTP/1.1 200 OK") return@runCatching false
                var contentLength: String? = null
                var total = statusLine.length + 2
                while (true) {
                    val line = readLine(input, MAX_RESPONSE_LINE_BYTES, deadline) ?: return@runCatching false
                    total += line.length + 2
                    if (total > MAX_RESPONSE_HEADER_BYTES) return@runCatching false
                    if (line.isEmpty()) break
                    val separator = line.indexOf(':')
                    if (separator <= 0) return@runCatching false
                    if (line.substring(0, separator).equals("Content-Length", ignoreCase = true)) {
                        contentLength = line.substring(separator + 1).trim()
                    }
                }
                contentLength?.toLongOrNull()?.let { it >= 0L } == true
            }
        }.getOrDefault(false)
    }

    fun isReady(): Boolean {
        val server = listener ?: return false
        val thread = serveThread ?: return false
        return !closed.get() && !server.isClosed && server.isBound && thread.isAlive && binding.stillOwned()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener?.close() }
        runCatching { activeClient?.close() }
        listener = null
        activeClient = null
        serveThread = null
        sessionState = null
    }

    private fun serve() {
        while (!closed.get()) {
            val client = try {
                listener?.accept() ?: return
            } catch (failure: IOException) {
                if (!closed.get()) markListenerStopped()
                return
            }
            activeClient = client
            try {
                client.use(::respond)
            } catch (failure: Exception) {
                runCatching { client.close() }
            } finally {
                activeClient = null
            }
        }
    }

    private fun respond(socket: Socket) {
        socket.soTimeout = REQUEST_READ_TIMEOUT_MILLIS
        val request = readRequest(socket) ?: run {
            writeResponse(socket, HttpResponse.badRequest(), false)
            return
        }
        val currentState = sessionState?.snapshot() ?: return
        val response = when {
            request.host == null -> HttpResponse.badRequest()
            !request.host.equals(currentState.setupEndpoint.authority, ignoreCase = true) -> HttpResponse.misdirected()
            request.method != "GET" && request.method != "HEAD" -> HttpResponse.methodNotAllowed()
            !request.target.startsWith('/') || request.target.startsWith("//") -> HttpResponse.badRequest()
            !currentState.setupListenerReady || !binding.stillOwned() -> HttpResponse.unavailable()
            request.target == "/proxy.pac" -> pacResponse(currentState)
            request.target == "/" -> pageResponse(currentState, GuestSetupPage.Setup, request)
            request.target == "/help" -> pageResponse(currentState, GuestSetupPage.Help, request)
            else -> HttpResponse.notFound()
        }
        val sent = writeResponse(socket, response, request.method == "HEAD")
        if (!sent || request.method != "GET" || response.status != 200) return
        when (request.target) {
            "/", "/help" -> {
                sessionState?.recordInstructionsOpened(currentState.generation)
                onObservation(currentState.generation)
            }
            "/proxy.pac" -> {
                sessionState?.recordPacResponse(currentState.generation)
                onObservation(currentState.generation)
            }
        }
    }

    private fun pacResponse(snapshot: SetupSessionSnapshot): HttpResponse {
        if (!snapshot.pacEnabled) return HttpResponse.notFound()
        if (!snapshot.proxyReady) return HttpResponse.unavailable()
        return HttpResponse(
            status = 200,
            phrase = "OK",
            contentType = PAC_MEDIA_TYPE,
            body = PacScript.render(snapshot),
        )
    }

    private fun pageResponse(snapshot: SetupSessionSnapshot, page: GuestSetupPage, request: HttpRequest): HttpResponse {
        val hints = GuestClientHints.from(request.acceptLanguage, request.userAgent)
        val model = snapshot.guestPageModel(hints)
        val body = runCatching { renderer.render(model, page) }.getOrElse {
            return HttpResponse.internalError()
        }
        return if (body.size <= MAX_PAGE_BYTES) {
            HttpResponse(200, "OK", HTML_MEDIA_TYPE, body)
        } else {
            HttpResponse.internalError()
        }
    }

    private fun readRequest(socket: Socket): HttpRequest? {
        val input = BufferedInputStream(socket.getInputStream())
        val deadline = System.nanoTime() + REQUEST_TIMEOUT_NANOS
        val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES, deadline) ?: return null
        val parts = requestLine.split(' ', limit = 4)
        if (parts.size != 3 || parts.any(String::isEmpty) || parts[2] !in SUPPORTED_HTTP_VERSIONS) return null
        var totalBytes = requestLine.length + 2
        var host: String? = null
        var acceptLanguage: String? = null
        var userAgent: String? = null
        var headerCount = 0
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES, deadline) ?: return null
            totalBytes += line.length + 2
            headerCount += 1
            if (totalBytes > MAX_REQUEST_BYTES || headerCount > MAX_HEADER_COUNT) return null
            if (line.isEmpty()) break
            if (line.first().isWhitespace()) return null
            val separator = line.indexOf(':')
            if (separator <= 0) return null
            val name = line.substring(0, separator)
            if (!name.all { it.isLetterOrDigit() || it == '-' }) return null
            val value = line.substring(separator + 1).trim()
            if (value.any { it.code < 32 || it.code > 126 }) return null
            when (name.lowercase()) {
                "host" -> {
                    if (host != null || value.isEmpty()) return null
                    host = value
                }
                "accept-language" -> if (acceptLanguage == null) acceptLanguage = value.take(MAX_CLIENT_HINT_BYTES)
                "user-agent" -> if (userAgent == null) userAgent = value.take(MAX_CLIENT_HINT_BYTES)
                "content-length" -> if (value != "0") return null
                "transfer-encoding" -> return null
            }
        }
        return HttpRequest(parts[0], parts[1], host, acceptLanguage, userAgent)
    }

    private fun writeResponse(socket: Socket, response: HttpResponse, headOnly: Boolean): Boolean = runCatching {
        val headers = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(response.phrase).append("\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Content-Length: ").append(response.body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            if (response.contentType.startsWith("text/html")) {
                append("Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'\r\n")
            }
            append("Connection: close\r\n")
            if (response.status == 405) append("Allow: GET, HEAD\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        socket.getOutputStream().apply {
            write(headers)
            if (!headOnly) write(response.body)
            flush()
        }
        true
    }.getOrDefault(false)

    private fun markListenerStopped() {
        val state = sessionState ?: return
        val current = state.snapshot()
        state.update(
            current.copy(
                setupListenerReady = false,
                failureKind = SetupFailureKind.ListenerStopped,
            ),
        )
    }

    private fun bindAt(port: Int): ServerSocket = ServerSocket().apply {
        reuseAddress = false
        try {
            bind(InetSocketAddress(binding.address, port), MAX_PENDING_CONNECTIONS)
        } catch (failure: Exception) {
            runCatching { close() }
            throw failure
        }
    }

    private fun readLine(input: BufferedInputStream, limit: Int, deadline: Long): String? {
        val output = ByteArrayOutputStream()
        while (output.size() < limit) {
            if (System.nanoTime() >= deadline) return null
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) {
                val bytes = output.toByteArray()
                if (bytes.lastOrNull() == '\r'.code.toByte()) return bytes.copyOf(bytes.size - 1).toString(Charsets.US_ASCII)
                return null
            }
            if (next < 32 && next != '\r'.code || next > 126) return null
            output.write(next)
        }
        return null
    }

    private data class HttpRequest(
        val method: String,
        val target: String,
        val host: String?,
        val acceptLanguage: String?,
        val userAgent: String?,
    )

    private data class HttpResponse(
        val status: Int,
        val phrase: String,
        val contentType: String,
        val body: ByteArray,
    ) {
        companion object {
            fun badRequest() = text(400, "Bad Request", "Invalid request.")
            fun misdirected() = text(421, "Misdirected Request", "Unexpected host.")
            fun methodNotAllowed() = text(405, "Method Not Allowed", "Only GET and HEAD are supported.")
            fun notFound() = text(404, "Not Found", "Page not found.")
            fun unavailable() = text(503, "Service Unavailable", "Setup service unavailable.")
            fun internalError() = text(500, "Internal Server Error", "Setup page unavailable.")

            private fun text(status: Int, phrase: String, value: String) = HttpResponse(
                status,
                phrase,
                "text/plain; charset=utf-8",
                value.toByteArray(Charsets.UTF_8),
            )
        }
    }

    private companion object {
        const val PREFERRED_PORT = 8081
        const val PAC_MEDIA_TYPE = "application/x-ns-proxy-autoconfig"
        const val HTML_MEDIA_TYPE = "text/html; charset=utf-8"
        const val MAX_PENDING_CONNECTIONS = 4
        const val MAX_REQUEST_BYTES = 4 * 1024
        const val MAX_REQUEST_LINE_BYTES = 2 * 1024
        const val MAX_HEADER_LINE_BYTES = 2 * 1024
        const val MAX_HEADER_COUNT = 64
        const val MAX_CLIENT_HINT_BYTES = 256
        const val MAX_PAGE_BYTES = 64 * 1024
        const val REQUEST_READ_TIMEOUT_MILLIS = 1_000
        const val HEALTH_CHECK_TIMEOUT_MILLIS = 1_000
        const val MAX_RESPONSE_LINE_BYTES = 2 * 1024
        const val MAX_RESPONSE_HEADER_BYTES = 4 * 1024
        const val REQUEST_TIMEOUT_NANOS = 5_000_000_000L
        val SUPPORTED_HTTP_VERSIONS = setOf("HTTP/1.0", "HTTP/1.1")
    }
}
