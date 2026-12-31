/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A read-only HTTP endpoint serving the current values for pull-based scraping.
 *
 * Deliberately tiny: one route that matters, no routing table, no framework.
 * `com.sun.net.httpserver` does not exist on Android, and pulling in a web
 * server to answer one GET would cost more than the rest of the app.
 *
 * **It can only be read from.** There is no path that changes anything: a
 * request other than GET is refused before the body is even looked at, and
 * nothing in the request reaches the collector. The worst a caller can do is
 * learn the values - which is why the credentials are optional but available.
 *
 * Hardening worth knowing about:
 *  - every socket has a read timeout, so a client that connects and says
 *    nothing cannot hold the server;
 *  - the request head is size-capped, so an endless header stream cannot
 *    exhaust memory;
 *  - credentials are compared in constant time, so response timing does not
 *    leak how much of a guess was right;
 *  - connections are handled by a bounded pool, so opening many at once cannot
 *    spawn unbounded threads.
 *
 * No permission is needed to listen on a socket. The port must be 1024 or
 * above: below that requires root, which an app does not have.
 *
 * The connection is plain HTTP. Basic authentication transmits the credentials
 * base64-encoded, which is encoding and not encryption - anyone able to watch
 * the network can read them. Same caveat as the MQTT side.
 *
 * [body] is injected rather than collected here, which keeps this class free of
 * Android dependencies and therefore testable on a plain JVM.
 */
class MetricsServer(
    private val port: Int,
    private val username: String,
    private val password: String,
    private val body: () -> String,
) {
    private var server: ServerSocket? = null
    private var pool: ExecutorService? = null
    private val running = AtomicBoolean(false)

    val isRunning: Boolean get() = running.get()

    /** The port actually bound, which matters when 0 was requested in a test. */
    val boundPort: Int get() = server?.localPort ?: -1

    fun start() {
        stop()
        // Bound in three steps rather than with ServerSocket(port), because the
        // one-argument constructor binds before anything can be set on the
        // socket and Java leaves the initial value of SO_REUSEADDR undefined.
        // Saving the settings restarts this server on the same port, and a
        // scrape that has just finished can still hold connections in
        // TIME_WAIT on that address - without the flag the rebind then fails
        // with "address already in use" and the endpoint stays down until
        // something else restarts it.
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        running.set(true)
        val p = Executors.newFixedThreadPool(POOL_SIZE) { r ->
            Thread(r, "android2mqtt-http").apply { isDaemon = true }
        }
        pool = p
        Thread({ acceptLoop(s, p) }, "android2mqtt-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        pool?.shutdownNow()
        pool = null
    }

    private fun acceptLoop(s: ServerSocket, p: ExecutorService) {
        while (running.get() && !s.isClosed) {
            val client = try {
                s.accept()
            } catch (_: Exception) {
                // Closing the ServerSocket is how stop() breaks this loop.
                return
            }
            runCatching { p.execute { handle(client) } }
                .onFailure { runCatching { client.close() } }
        }
    }

    private fun handle(client: Socket) {
        client.use { sock ->
            runCatching {
                sock.soTimeout = READ_TIMEOUT_MS
                val head = try {
                    readHead(sock.getInputStream())
                } catch (_: SocketTimeoutException) {
                    return@runCatching
                } ?: run {
                    respond(sock, 431, "Request Header Fields Too Large", "too large\n")
                    return@runCatching
                }

                val lines = head.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty().split(' ')
                val method = requestLine.getOrNull(0).orEmpty()
                val path = requestLine.getOrNull(1).orEmpty().substringBefore('?')

                if (method != "GET" && method != "HEAD") {
                    respond(sock, 405, "Method Not Allowed", "only GET\n", extra = "Allow: GET, HEAD\r\n")
                    return@runCatching
                }

                if (username.isNotEmpty() && !isAuthorised(lines)) {
                    respond(
                        sock,
                        401,
                        "Unauthorized",
                        "authentication required\n",
                        extra = "WWW-Authenticate: Basic realm=\"android2mqtt\", charset=\"UTF-8\"\r\n",
                    )
                    return@runCatching
                }

                when (path) {
                    "/metrics" -> respond(
                        sock,
                        200,
                        "OK",
                        body(),
                        contentType = "text/plain; version=0.0.4; charset=utf-8",
                        headOnly = method == "HEAD",
                    )
                    "/" -> respond(
                        sock,
                        200,
                        "OK",
                        "android2mqtt\n\nGET /metrics\n",
                        headOnly = method == "HEAD",
                    )
                    else -> respond(sock, 404, "Not Found", "not found\n", headOnly = method == "HEAD")
                }
            }
        }
    }

    /** Reads up to the blank line, refusing anything over [MAX_HEAD_BYTES]. */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder(512)
        var last4 = 0
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (++count > MAX_HEAD_BYTES) return null
            buf.append(b.toChar())
            last4 = (last4 shl 8 or b) and -1
            if (last4 and 0xFFFFFFFF.toInt() == CRLFCRLF) break
        }
        return buf.toString()
    }

    private fun isAuthorised(lines: List<String>): Boolean {
        val header = lines.firstOrNull {
            it.startsWith("Authorization:", ignoreCase = true)
        } ?: return false
        val token = header.substringAfter(':').trim()
        if (!token.startsWith("Basic ", ignoreCase = true)) return false
        val decoded = runCatching {
            String(Base64.getDecoder().decode(token.substring(6).trim()), Charsets.UTF_8)
        }.getOrNull() ?: return false
        val expected = "$username:$password"
        return constantTimeEquals(decoded, expected)
    }

    /**
     * Comparison whose duration does not depend on how many leading characters
     * matched. `==` on String returns early, which leaks that through timing.
     */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        var diff = x.size xor y.size
        for (i in x.indices) {
            diff = diff or (x[i].toInt() xor y[i % y.size.coerceAtLeast(1)].toInt())
        }
        return diff == 0
    }

    private fun respond(
        sock: Socket,
        code: Int,
        reason: String,
        payload: String,
        contentType: String = "text/plain; charset=utf-8",
        extra: String = "",
        headOnly: Boolean = false,
    ) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val out = BufferedOutputStream(sock.getOutputStream())
        out.write(
            buildString {
                append("HTTP/1.1 $code $reason\r\n")
                append("Content-Type: $contentType\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                // No keep-alive: one request per connection keeps this simple
                // and means a client cannot hold a pool slot open.
                append("Connection: close\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append(extra)
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII),
        )
        if (!headOnly) out.write(bytes)
        out.flush()
        drain(sock)
    }

    /**
     * Discards whatever the client is still sending before the socket closes.
     *
     * Closing a socket that still has unread data in its receive buffer makes
     * TCP send a reset, and the peer then reports "connection reset" instead of
     * reading the response that was already written. A client POSTing a body,
     * or flooding headers past the cap, would never see its 405 or 431.
     *
     * Only drains what has already arrived, so an ordinary GET - which has
     * nothing pending - costs nothing. Bounded, so this cannot be turned into a
     * way to keep a worker busy.
     */
    private fun drain(sock: Socket) {
        runCatching {
            val input = sock.getInputStream()
            val buf = ByteArray(2048)
            var total = 0
            while (input.available() > 0 && total < MAX_DRAIN_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_DRAIN_BYTES - total))
                if (n <= 0) break
                total += n
            }
        }
    }

    private companion object {
        const val POOL_SIZE = 2
        const val READ_TIMEOUT_MS = 5_000
        const val MAX_HEAD_BYTES = 8_192
        const val MAX_DRAIN_BYTES = 65_536
        const val CRLFCRLF = 0x0D0A0D0A
    }
}
