/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

/**
 * The HTTP endpoint is hand-written too, so it is pinned down the same way the
 * MQTT encoder is: by speaking to it over a real socket and reading the bytes.
 */
class MetricsServerTest {

    private fun server(user: String = "", pass: String = "", body: String = "# ok\n") =
        MetricsServer(0, user, pass, { body })

    /** Sends a raw request and returns the whole response. */
    private fun request(port: Int, raw: String): String =
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(raw.toByteArray(Charsets.UTF_8))
            s.getOutputStream().flush()
            s.getInputStream().bufferedReader().use(BufferedReader::readText)
        }

    private fun get(port: Int, path: String, auth: String? = null): String {
        val head = StringBuilder("GET $path HTTP/1.1\r\nHost: localhost\r\n")
        if (auth != null) head.append("Authorization: Basic $auth\r\n")
        head.append("\r\n")
        return request(port, head.toString())
    }

    /**
     * A free port BELOW the ephemeral range.
     *
     * The two rebind tests note a port, stop the server and bind that very port
     * again. Asking the OS for port 0 lands inside the range it hands out to
     * OUTGOING connections - so between the stop and the rebind a client socket
     * from elsewhere in the suite can be given exactly that port, and the
     * rebind then fails with BindException for a reason that has nothing to do
     * with the server under test. That is not hypothetical: it failed on a
     * Linux runner while the same commit passed on a BSD-derived host, which is
     * the signature of a race rather than a defect.
     */
    private fun reservePort(): Int {
        for (port in 18_000..18_199) {
            val probe = ServerSocket()
            try {
                probe.reuseAddress = true
                probe.bind(InetSocketAddress(port))
                return port
            } catch (_: java.io.IOException) {
                continue
            } finally {
                runCatching { probe.close() }
            }
        }
        throw AssertionError("no free port in 18000..18199")
    }

    private fun basic(user: String, pass: String): String =
        Base64.getEncoder().encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    @Test
    fun `metrics are served with the prometheus content type`() {
        val s = server(body = "# HELP x y\n")
        s.start()
        try {
            val response = get(s.boundPort, "/metrics")
            assertTrue(response, response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response, response.contains("Content-Type: text/plain; version=0.0.4"))
            assertTrue(response, response.contains("# HELP x y"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `an unknown path is a 404`() {
        val s = server()
        s.start()
        try {
            assertTrue(get(s.boundPort, "/admin").startsWith("HTTP/1.1 404"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `anything but GET and HEAD is refused before the body matters`() {
        val s = server()
        s.start()
        try {
            val response = request(
                s.boundPort,
                "POST /metrics HTTP/1.1\r\nHost: x\r\nContent-Length: 4\r\n\r\nhalt",
            )
            assertTrue(response, response.startsWith("HTTP/1.1 405"))
            assertTrue(response, response.contains("Allow: GET, HEAD"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `without credentials configured no authentication is demanded`() {
        val s = server()
        s.start()
        try {
            assertTrue(get(s.boundPort, "/metrics").startsWith("HTTP/1.1 200"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `with credentials configured an anonymous request gets 401 and a challenge`() {
        val s = server("user", "pass")
        s.start()
        try {
            val response = get(s.boundPort, "/metrics")
            assertTrue(response, response.startsWith("HTTP/1.1 401"))
            assertTrue(response, response.contains("WWW-Authenticate: Basic realm=\"android2mqtt\""))
            // The body must not leak even partially on a refused request.
            assertFalse(response, response.contains("# ok"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `correct credentials are accepted and wrong ones are not`() {
        val s = server("user", "pass")
        s.start()
        try {
            assertTrue(get(s.boundPort, "/metrics", basic("user", "pass")).startsWith("HTTP/1.1 200"))
            assertTrue(get(s.boundPort, "/metrics", basic("user", "nope")).startsWith("HTTP/1.1 401"))
            assertTrue(get(s.boundPort, "/metrics", basic("nope", "pass")).startsWith("HTTP/1.1 401"))
            // A prefix of the right password must not pass.
            assertTrue(get(s.boundPort, "/metrics", basic("user", "pas")).startsWith("HTTP/1.1 401"))
            // Nor may garbage that is not valid base64 crash the handler.
            assertTrue(get(s.boundPort, "/metrics", "!!!not base64!!!").startsWith("HTTP/1.1 401"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `HEAD returns the headers without the body`() {
        val s = server(body = "# HELP x y\n")
        s.start()
        try {
            val response = request(s.boundPort, "HEAD /metrics HTTP/1.1\r\nHost: x\r\n\r\n")
            assertTrue(response, response.startsWith("HTTP/1.1 200"))
            assertFalse(response, response.contains("# HELP"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `an oversized request head is refused instead of being buffered`() {
        val s = server()
        s.start()
        try {
            val flood = "X-Pad: " + "a".repeat(20_000) + "\r\n"
            val response = request(s.boundPort, "GET /metrics HTTP/1.1\r\n$flood\r\n")
            assertTrue(response, response.startsWith("HTTP/1.1 431"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `a query string does not change the route`() {
        val s = server()
        s.start()
        try {
            assertTrue(get(s.boundPort, "/metrics?collect[]=all").startsWith("HTTP/1.1 200"))
        } finally {
            s.stop()
        }
    }

    @Test
    fun `stop releases the port so it can be bound again`() {
        val port = reservePort()
        val s = MetricsServer(port, "", "", { "# ok\n" })
        s.start()
        assertEquals(port, s.boundPort)
        s.stop()
        val again = MetricsServer(port, "", "", { "# ok\n" })
        try {
            again.start()
            assertEquals(port, again.boundPort)
        } finally {
            again.stop()
        }
    }
    @Test
    fun `the port can be bound again straight after serving scrapes`() {
        // Saving the settings restarts this server on an UNCHANGED port, and
        // the scrapes just before it leave finished connections in TIME_WAIT on
        // that same address - the sequence the test above never exercises,
        // because it rebinds an address nothing ever used.
        //
        // Be honest about what this proves: it was checked against a build
        // without SO_REUSEADDR and still passed, because the JVM on a BSD-
        // derived host permits the rebind anyway. So on this platform it pins
        // the behaviour rather than guarding the flag, and the flag is kept
        // because Java states the initial value of SO_REUSEADDR is undefined -
        // not because a failure was reproduced here. The case was exercised on
        // a device instead.
        val port = reservePort()
        val s = MetricsServer(port, "", "", { "# ok\n" })
        s.start()
        repeat(3) {
            assertTrue(
                "the first server must serve before the port is reused",
                get(port, "/metrics").startsWith("HTTP/1.1 200"),
            )
        }
        s.stop()

        val again = MetricsServer(port, "", "", { "# ok\n" })
        try {
            again.start()
            assertEquals("must rebind the very same port", port, again.boundPort)
            assertTrue(
                "and the restarted server must actually answer",
                get(port, "/metrics").startsWith("HTTP/1.1 200"),
            )
        } finally {
            again.stop()
        }
    }

}
