/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Byte-level tests for the hand-written MQTT 3.1.1 client.
 *
 * Mqtt.kt has no Android dependencies, so these run on the plain JVM. A fake
 * broker on a loopback ServerSocket answers CONNACK and records whatever the
 * client sent, which is then checked field by field against OASIS MQTT 3.1.1
 * section 3. Rolling your own protocol is only defensible if it is pinned down
 * like this.
 */
class MqttTest {

    /** Minimal broker: accepts one connection, replies CONNACK, records bytes. */
    private class FakeBroker(
        private val connackCode: Int = 0,
        /** What to answer a PINGREQ with. Null stays silent, to test a timeout. */
        private val pingReply: ByteArray? = byteArrayOf(0xD0.toByte(), 0x00),
    ) : AutoCloseable {
        val server = ServerSocket(0)
        val packets = ArrayBlockingQueue<Pair<Int, ByteArray>>(32)
        val port get() = server.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    val s = server.accept()
                    val input = DataInputStream(s.getInputStream())
                    val out = s.getOutputStream()
                    while (true) {
                        val type = input.readUnsignedByte()
                        val len = readRemainingLength(input)
                        val body = ByteArray(len)
                        input.readFully(body)
                        packets.put(type to body)
                        if (type shr 4 == 1) { // CONNECT -> CONNACK
                            out.write(byteArrayOf(0x20, 0x02, 0x00, connackCode.toByte()))
                            out.flush()
                        }
                        if (type shr 4 == 12) { // PINGREQ -> PINGRESP
                            pingReply?.let {
                                out.write(it)
                                out.flush()
                            }
                        }
                    }
                }
            }
        }

        fun next(): Pair<Int, ByteArray> =
            packets.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("No packet received")

        override fun close() {
            runCatching { server.close() }
        }

        private fun readRemainingLength(input: DataInputStream): Int {
            var multiplier = 1
            var value = 0
            var digit: Int
            do {
                digit = input.readUnsignedByte()
                value += (digit and 0x7F) * multiplier
                multiplier *= 128
            } while (digit and 0x80 != 0)
            return value
        }
    }

    private fun client(
        port: Int,
        username: String = "",
        password: String = "",
        willTopic: String? = null,
        willPayload: String = "",
        keepAlive: Int = 120,
    ) = Mqtt(
        host = "127.0.0.1",
        port = port,
        clientId = "unit-test",
        username = username,
        password = password,
        keepAliveSeconds = keepAlive,
        willTopic = willTopic,
        willPayload = willPayload,
    )

    private fun readString(body: ByteArray, offset: Int): Pair<String, Int> {
        val len = ((body[offset].toInt() and 0xFF) shl 8) or (body[offset + 1].toInt() and 0xFF)
        val s = String(body, offset + 2, len, Charsets.UTF_8)
        return s to (offset + 2 + len)
    }

    @Test
    fun `connect carries protocol name level and clean session`() {
        FakeBroker().use { broker ->
            val c = client(broker.port)
            c.connect()
            val (type, body) = broker.next()
            assertEquals("CONNECT packet type", 1, type shr 4)

            var at = 0
            val (name, afterName) = readString(body, at); at = afterName
            assertEquals("MQTT", name)
            assertEquals("protocol level 3.1.1", 0x04, body[at].toInt()); at++
            assertEquals("clean session only", 0x02, body[at].toInt() and 0xFF); at++
            val keepAlive = ((body[at].toInt() and 0xFF) shl 8) or (body[at + 1].toInt() and 0xFF)
            assertEquals(120, keepAlive); at += 2
            val (clientId, _) = readString(body, at)
            assertEquals("unit-test", clientId)
            c.close()
        }
    }

    @Test
    fun `will flags and payload are encoded when a will is set`() {
        FakeBroker().use { broker ->
            val c = client(broker.port, willTopic = "a/LWT", willPayload = "Offline")
            c.connect()
            val (_, body) = broker.next()

            var at = 0
            at = readString(body, at).second
            at++ // protocol level
            val flags = body[at].toInt() and 0xFF; at++
            // clean session 0x02 | will 0x04 | will QoS 1 0x08 | will retain 0x20
            assertEquals(0x2E, flags)
            at += 2 // keep alive
            at = readString(body, at).second // client id
            val (willTopic, afterTopic) = readString(body, at)
            assertEquals("a/LWT", willTopic)
            val (willPayload, _) = readString(body, afterTopic)
            assertEquals("Offline", willPayload)
            c.close()
        }
    }

    @Test
    fun `credentials are only sent when supplied`() {
        FakeBroker().use { broker ->
            val c = client(broker.port, username = "user", password = "secret")
            c.connect()
            val (_, body) = broker.next()
            var at = readString(body, 0).second
            at++
            val flags = body[at].toInt() and 0xFF
            assertTrue("username flag", flags and 0x80 != 0)
            assertTrue("password flag", flags and 0x40 != 0)
            at++
            at += 2
            at = readString(body, at).second // client id
            val (user, afterUser) = readString(body, at)
            assertEquals("user", user)
            assertEquals("secret", readString(body, afterUser).first)
            c.close()
        }
    }

    @Test
    fun `publish encodes topic payload and the retain flag`() {
        FakeBroker().use { broker ->
            val c = client(broker.port)
            c.connect()
            broker.next() // CONNECT

            c.publish("tele/dev/state", """{"a":1}""", retained = false)
            val (type, body) = broker.next()
            assertEquals("PUBLISH packet type", 3, type shr 4)
            assertEquals("QoS 0, no retain", 0x30, type)
            val (topic, afterTopic) = readString(body, 0)
            assertEquals("tele/dev/state", topic)
            assertEquals("""{"a":1}""", String(body, afterTopic, body.size - afterTopic))

            c.publish("tele/dev/LWT", "Online", retained = true)
            val (retainedType, _) = broker.next()
            assertEquals("retain bit set", 0x31, retainedType)
            c.close()
        }
    }

    @Test
    fun `remaining length uses the multi byte form beyond 127 bytes`() {
        // The classic hand-rolled-MQTT bug: a payload of 128 bytes or more needs
        // a two-byte Remaining Length, and getting it wrong desynchronises the
        // stream for every packet that follows.
        FakeBroker().use { broker ->
            val c = client(broker.port)
            c.connect()
            broker.next()

            val big = "x".repeat(500)
            c.publish("t", big, retained = false)
            val (_, body) = broker.next()
            val (topic, afterTopic) = readString(body, 0)
            assertEquals("t", topic)
            assertEquals(500, body.size - afterTopic)
            assertArrayEquals(
                big.toByteArray(),
                body.copyOfRange(afterTopic, body.size),
            )

            // And the stream is still aligned afterwards.
            c.publish("t2", "after", retained = false)
            val (_, next) = broker.next()
            assertEquals("t2", readString(next, 0).first)
            c.close()
        }
    }

    @Test
    fun `a rejected connect is reported rather than silently ignored`() {
        FakeBroker(connackCode = 4).use { broker ->
            val c = client(broker.port)
            try {
                c.connect()
                fail("CONNECT with code 4 should have failed")
            } catch (e: MqttException) {
                assertTrue(e.message!!.contains("Bad username or password"))
            }
            c.close()
        }
    }

    @Test
    fun `utf8 topics and payloads are length prefixed in bytes not characters`() {
        FakeBroker().use { broker ->
            val c = client(broker.port)
            c.connect()
            broker.next()
            // "ä" is two bytes in UTF-8; a length counted in characters would
            // truncate the topic and the broker would reject or mis-route it.
            c.publish("haus/küche", "grün", retained = false)
            val (_, body) = broker.next()
            val (topic, afterTopic) = readString(body, 0)
            assertEquals("haus/küche", topic)
            assertEquals("grün", String(body, afterTopic, body.size - afterTopic, Charsets.UTF_8))
            c.close()
        }
    }
    @Test
    fun `a ping is sent as a bare PINGREQ and the connection stays usable`() {
        FakeBroker().use { broker ->
            val c = client(broker.port)
            c.connect()
            broker.next() // CONNECT

            c.ping()
            val (type, body) = broker.next()
            assertEquals("PINGREQ is packet type 12", 12, type shr 4)
            assertEquals("PINGREQ carries no payload at all", 0, body.size)

            // The point of the ping is that the link is still good afterwards.
            c.publish("after/ping", "still here", retained = false)
            val (pubType, _) = broker.next()
            assertEquals(3, pubType shr 4)
            c.close()
        }
    }

    @Test
    fun `a broker that never answers a ping is reported rather than assumed alive`() {
        // The whole reason for pinging is to find out that a connection is dead.
        // A ping that silently counts as success would be worse than no ping.
        FakeBroker(pingReply = null).use { broker ->
            val c = client(broker.port)
            c.connect(timeoutMs = 400)
            broker.next() // CONNECT
            assertThrows(java.io.IOException::class.java) { c.ping() }
            c.close()
        }
    }

    @Test
    fun `a protocol error is an IOException so one catch covers a dead link`() {
        // TelemetryService reconnects on IOException. If MqttException sat
        // outside that hierarchy, a broker talking nonsense would escape the
        // retry and skip a whole publish cycle.
        assertTrue(
            "MqttException must be an IOException",
            java.io.IOException::class.java.isAssignableFrom(MqttException::class.java),
        )
    }

}
