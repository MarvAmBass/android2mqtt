/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A publish-only MQTT 3.1.1 client, in about as little code as the protocol
 * allows.
 *
 * Why not a library: this app only ever needs CONNECT, PUBLISH and DISCONNECT.
 * A full client would add a megabyte, a licence to reason about and a pile of
 * code nobody here audits, to deliver three packet types. Everything below is
 * straight out of the OASIS MQTT 3.1.1 specification, section 3.
 *
 * It cannot subscribe, and that is the point: there is no code path by which
 * anything arriving from the broker could make this phone do something.
 *
 * Everything is published at QoS 0. The retain flag works independently of QoS,
 * so retained discovery documents still behave; and since discovery is
 * republished on every reconnect, nothing is lost by not tracking PUBACKs.
 */
class Mqtt(
    private val host: String,
    private val port: Int,
    private val clientId: String,
    private val username: String = "",
    private val password: String = "",
    /**
     * Seconds. The broker declares the client dead after 1.5x this with no
     * traffic and then publishes the will - which is exactly the staleness
     * signal a consumer needs, so the service deliberately sets this to a
     * multiple of its publish interval rather than something arbitrary.
     */
    private val keepAliveSeconds: Int,
    private val willTopic: String? = null,
    private val willPayload: String = "",
) {
    private var socket: Socket? = null
    private var out: OutputStream? = null

    val isConnected: Boolean
        get() = socket?.let { it.isConnected && !it.isClosed } == true

    fun connect(timeoutMs: Int = 15_000) {
        close()
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = timeoutMs
        val o = s.getOutputStream()

        o.write(buildConnect())
        o.flush()

        // CONNACK: 0x20, remaining length 2, session-present byte, return code.
        val input = DataInputStream(s.getInputStream())
        val type = input.readUnsignedByte()
        val len = readRemainingLength(input)
        if (type shr 4 != 2 || len != 2) {
            s.close()
            throw MqttException("Unexpected reply to CONNECT (0x${type.toString(16)})")
        }
        input.readUnsignedByte() // session present, not used: we always ask for a clean session
        when (val code = input.readUnsignedByte()) {
            0 -> Unit
            1 -> throw MqttException("Broker refused the protocol version")
            2 -> throw MqttException("Broker refused the client identifier")
            3 -> throw MqttException("Broker unavailable")
            4 -> throw MqttException("Bad username or password")
            5 -> throw MqttException("Not authorised")
            else -> throw MqttException("CONNECT refused, code $code")
        }

        socket = s
        out = o
    }

    fun publish(topic: String, payload: String, retained: Boolean) {
        val o = out ?: throw MqttException("Not connected")
        val topicBytes = topic.toByteArray(Charsets.UTF_8)
        val payloadBytes = payload.toByteArray(Charsets.UTF_8)

        val body = ByteArray(2 + topicBytes.size + payloadBytes.size)
        body[0] = (topicBytes.size shr 8).toByte()
        body[1] = (topicBytes.size and 0xFF).toByte()
        topicBytes.copyInto(body, 2)
        payloadBytes.copyInto(body, 2 + topicBytes.size)

        // PUBLISH, QoS 0, DUP 0. No packet identifier at QoS 0.
        val header = byteArrayOf((0x30 or if (retained) 0x01 else 0x00).toByte())
        synchronized(this) {
            o.write(header)
            o.write(encodeRemainingLength(body.size))
            o.write(body)
            o.flush()
        }
    }

    fun disconnect() {
        runCatching {
            out?.let {
                it.write(byteArrayOf(0xE0.toByte(), 0x00))
                it.flush()
            }
        }
        close()
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
        out = null
    }

    // ------------------------------------------------------------- packets

    private fun buildConnect(): ByteArray {
        val clientIdBytes = clientId.toByteArray(Charsets.UTF_8)
        val willTopicBytes = willTopic?.toByteArray(Charsets.UTF_8)
        val willPayloadBytes = willPayload.toByteArray(Charsets.UTF_8)
        val userBytes = username.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)
        val passBytes = password.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)

        var flags = 0x02 // clean session
        if (willTopicBytes != null) {
            // Will QoS 1 and retain, so the Offline marker survives and is not
            // dropped on a congested broker.
            flags = flags or 0x04 or 0x08 or 0x20
        }
        if (userBytes != null) flags = flags or 0x80
        if (passBytes != null) flags = flags or 0x40

        val body = ArrayList<Byte>(64)
        fun putString(b: ByteArray) {
            body.add((b.size shr 8).toByte())
            body.add((b.size and 0xFF).toByte())
            b.forEach { body.add(it) }
        }

        putString("MQTT".toByteArray(Charsets.US_ASCII)) // protocol name
        body.add(0x04)                                   // protocol level 3.1.1
        body.add(flags.toByte())
        val ka = keepAliveSeconds.coerceIn(0, 65535)
        body.add((ka shr 8).toByte())
        body.add((ka and 0xFF).toByte())

        putString(clientIdBytes)
        if (willTopicBytes != null) {
            putString(willTopicBytes)
            putString(willPayloadBytes)
        }
        userBytes?.let { putString(it) }
        passBytes?.let { putString(it) }

        val payload = body.toByteArray()
        return byteArrayOf(0x10) + encodeRemainingLength(payload.size) + payload
    }

    /** Remaining Length, spec section 2.2.3: 7 bits per byte, high bit continues. */
    private fun encodeRemainingLength(length: Int): ByteArray {
        require(length in 0..268_435_455) { "Remaining Length out of range" }
        val bytes = ArrayList<Byte>(4)
        var value = length
        do {
            var digit = value % 128
            value /= 128
            if (value > 0) digit = digit or 0x80
            bytes.add(digit.toByte())
        } while (value > 0)
        return bytes.toByteArray()
    }

    private fun readRemainingLength(input: DataInputStream): Int {
        var multiplier = 1
        var value = 0
        var digit: Int
        var count = 0
        do {
            digit = input.readUnsignedByte()
            value += (digit and 0x7F) * multiplier
            multiplier *= 128
            if (++count > 4) throw MqttException("Malformed Remaining Length")
        } while (digit and 0x80 != 0)
        return value
    }
}

class MqttException(message: String) : Exception(message)
