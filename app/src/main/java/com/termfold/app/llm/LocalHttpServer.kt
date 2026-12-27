package com.termfold.app.llm

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class LocalHttpRequest(
    val method: String,
    val path: String,
    val query: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun bodyText(): String = String(body, StandardCharsets.UTF_8)
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]
}

/**
 * Minimal HTTP/1.1 response writer for the loopback OpenAI server, including unbuffered SSE.
 * Every response uses `Connection: close` (local clients reconnect cheaply).
 */
class LocalHttpResponse internal constructor(
    private val socket: Socket,
    private val output: OutputStream,
) {
    @Volatile
    var headersSent: Boolean = false
        private set

    @Volatile
    var streamingSse: Boolean = false
        private set

    @Volatile
    private var closed: Boolean = false

    /**
     * Writes one complete JSON response as a single UTF-8 byte array. `Content-Length` is the
     * exact byte count (never the Kotlin char count), headers and body are flushed explicitly,
     * then the socket is shut down and closed cleanly for `Connection: close` clients.
     */
    fun sendJson(status: Int, json: String, extraHeaders: Map<String, String> = emptyMap()) {
        if (headersSent || closed) return
        headersSent = true
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            extraHeaders.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        synchronized(output) {
            output.write(head)
            output.write(bytes)
            output.flush()
        }
        finish()
    }

    fun startSse() {
        if (headersSent) return
        headersSent = true
        streamingSse = true
        val head = ("HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n" +
            "X-Accel-Buffering: no\r\n" +
            "\r\n").toByteArray(StandardCharsets.UTF_8)
        synchronized(output) {
            output.write(head)
            output.flush()
        }
    }

    /** Writes one SSE frame (`data: ...\n\n`) and flushes immediately. */
    fun sendSseRaw(frame: String) {
        if (closed) return
        if (!headersSent) startSse()
        val bytes = frame.toByteArray(StandardCharsets.UTF_8)
        synchronized(output) {
            output.write(bytes)
            output.flush()
        }
    }

    /** Flushes any pending SSE bytes, half-closes the stream and closes the socket cleanly. */
    fun end() {
        if (closed) return
        synchronized(output) {
            runCatching { output.flush() }
        }
        finish()
    }

    private fun finish() {
        synchronized(output) {
            if (closed) return
            runCatching { output.flush() }
            closed = true
        }
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Status"
    }
}

private class HttpRequestProblem(val status: Int, override val message: String) : Exception(message)

/**
 * Loopback-only HTTP server (`127.0.0.1`) used by the `:local_llm` foreground service. It never
 * binds a non-loopback interface and enforces the optional bearer token on `/v1/` endpoints.
 */
class LocalHttpServer(
    private val port: Int,
    @Volatile var token: String,
    private val handler: (LocalHttpRequest, LocalHttpResponse) -> Unit,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    private val clients = Collections.synchronizedSet(HashSet<Socket>())
    private val threadSeq = AtomicInteger(0)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "local-llm-http-${threadSeq.incrementAndGet()}").apply { isDaemon = true }
    }

    val boundPort: Int get() = serverSocket?.localPort ?: 0
    val isRunning: Boolean get() = running

    /** Binds and starts accepting. Throws if the loopback port cannot be bound. */
    @Synchronized
    fun start(): Int {
        if (running) return boundPort
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        serverSocket = socket
        running = true
        Thread({ acceptLoop(socket) }, "local-llm-http-accept").apply {
            isDaemon = true
            start()
        }
        return socket.localPort
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(clients) {
            clients.forEach { runCatching { it.close() } }
            clients.clear()
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: SocketException) {
                break
            } catch (_: IOException) {
                if (!running) break else continue
            }
            clients.add(client)
            try {
                executor.execute { serve(client) }
            } catch (_: RuntimeException) {
                runCatching { client.close() }
                clients.remove(client)
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 180_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val response = LocalHttpResponse(socket, output)
            val request = try {
                readRequest(input, output)
            } catch (problem: HttpRequestProblem) {
                response.sendJson(
                    problem.status,
                    OpenAiProtocol.errorJson(problem.message, "invalid_request_error"),
                )
                return
            } ?: return
            try {
                if (!isAuthorized(request)) {
                    response.sendJson(
                        401,
                        OpenAiProtocol.errorJson("Invalid API key", "authentication_error"),
                    )
                } else {
                    handler(request, response)
                }
            } catch (t: Throwable) {
                if (!response.headersSent) {
                    response.sendJson(
                        500,
                        OpenAiProtocol.errorJson(
                            LocalLlmErrors.fromThrowable(
                                t,
                                "Local server request failed.",
                            ).message,
                            "server_error",
                        ),
                    )
                }
            }
        } catch (_: Throwable) {
            // Client went away or sent malformed bytes; nothing to recover in this connection.
        } finally {
            runCatching { socket.close() }
            clients.remove(socket)
        }
    }

    private fun isAuthorized(request: LocalHttpRequest): Boolean {
        if (!request.path.startsWith("/v1")) return true
        val expected = token.trim()
        if (expected.isEmpty()) return true
        val auth = request.header("authorization").orEmpty().trim()
        val supplied = when {
            auth.startsWith("Bearer ", ignoreCase = true) -> auth.substring(7).trim()
            request.header("x-api-key") != null -> request.header("x-api-key").orEmpty().trim()
            else -> ""
        }
        if (supplied.length != expected.length) return false
        var diff = 0
        for (i in expected.indices) diff = diff or (supplied[i].code xor expected[i].code)
        return diff == 0
    }

    private fun readRequest(input: InputStream, output: OutputStream): LocalHttpRequest? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw HttpRequestProblem(400, "Malformed HTTP request line")
        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
            if (headers.size > 128) throw HttpRequestProblem(400, "Too many headers")
        }
        if (headers["expect"].equals("100-continue", ignoreCase = true)) {
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        }
        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw HttpRequestProblem(
                if (contentLength > MAX_BODY_BYTES) 413 else 400,
                "Request body too large",
            )
        }
        val body = ByteArray(contentLength.toInt())
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) break
            read += n
        }
        return LocalHttpRequest(
            method = method,
            path = path,
            query = query,
            headers = headers,
            body = if (read == body.size) body else body.copyOf(read),
        )
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream(128)
        var seenAny = false
        while (true) {
            val c = input.read()
            if (c < 0) return if (seenAny) bytes.toString(StandardCharsets.UTF_8.name()) else null
            seenAny = true
            if (c == '\n'.code) {
                val raw = bytes.toString(StandardCharsets.UTF_8.name())
                return raw.removeSuffix("\r")
            }
            if (bytes.size() > 16_384) return null
            bytes.write(c)
        }
    }

    companion object {
        private const val MAX_BODY_BYTES = 64L * 1024 * 1024
    }
}
