/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns collected values into Home Assistant MQTT discovery and state.
 *
 * State goes out as ONE JSON document on <base>/state; Home Assistant pulls the
 * individual values out with value_template. One publish per interval instead
 * of fourteen - on a phone that is the difference between a background task you
 * notice in the battery stats and one you do not.
 *
 * org.json ships with Android, so this still costs no dependency.
 */
class Publisher(private val cfg: Settings.Config) {

    val stateTopic get() = "${cfg.baseTopic}/state"
    val availabilityTopic get() = "${cfg.baseTopic}/LWT"

    private val mqtt = Mqtt(
        host = cfg.host,
        port = cfg.port,
        clientId = cfg.clientId,
        username = cfg.effectiveUsername,
        password = cfg.effectivePassword,
        // Twice the publish interval: the broker then declares us dead after
        // 1.5x that with no traffic and publishes Offline by itself. That is
        // the staleness signal consumers need, and it costs nothing here.
        keepAliveSeconds = (cfg.intervalSeconds * 2).coerceIn(30, 65535),
        willTopic = availabilityTopic,
        willPayload = OFFLINE,
    )

    val isConnected: Boolean get() = mqtt.isConnected

    fun connect() {
        mqtt.connect()
        mqtt.publish(availabilityTopic, ONLINE, retained = true)
        Log.i(TAG, "connected to ${cfg.host}:${cfg.port} as ${cfg.clientId}")
    }

    /**
     * Prove the link is alive before trusting it with a cycle of values.
     * Delegated straight through: the staleness problem belongs to the socket,
     * not to anything this class adds on top of it.
     */
    fun ping() = mqtt.ping()

    fun disconnect() {
        runCatching {
            if (mqtt.isConnected) {
                // Retained, so a clean exit and a crash look the same to any
                // consumer: Offline either way.
                mqtt.publish(availabilityTopic, OFFLINE, retained = true)
            }
        }
        mqtt.disconnect()
    }

    fun publishState(values: Map<String, String>) {
        val json = JSONObject()
        values.forEach { (k, v) -> json.put(k, v) }
        mqtt.publish(stateTopic, json.toString(), retained = false)
    }

    /** Retained, so the entities come back by themselves after a HA restart. */
    fun publishDiscovery(metrics: List<Metric>) {
        val device = JSONObject().apply {
            put("identifiers", JSONArray().put(cfg.deviceId))
            put("name", cfg.deviceName)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("sw_version", "Android ${Build.VERSION.RELEASE}")
        }
        metrics.forEach { m ->
            mqtt.publish(configTopic(m), discoveryPayload(m, device), retained = true)
        }
        Log.i(TAG, "published discovery for ${metrics.size} metrics")
    }

    /**
     * Blank the retained discovery documents again. Without this, switching the
     * optional WiFi metrics back off would leave two entities behind for good.
     */
    fun clearDiscovery(metrics: List<Metric>) {
        metrics.forEach { m -> mqtt.publish(configTopic(m), "", retained = true) }
    }

    private fun configTopic(m: Metric): String {
        val component = if (m.binary) "binary_sensor" else "sensor"
        return "homeassistant/$component/${cfg.deviceId}/${m.key}/config"
    }

    private fun discoveryPayload(m: Metric, device: JSONObject): String =
        JSONObject().apply {
            put("name", m.name)
            put("unique_id", "${cfg.deviceId}_${m.key}")
            put("object_id", "${cfg.deviceId}_${m.key}")
            put("state_topic", stateTopic)
            put("value_template", "{{ value_json.${m.key} | default('') }}")
            put("availability_topic", availabilityTopic)
            put("payload_available", ONLINE)
            put("payload_not_available", OFFLINE)
            put("device", device)
            m.unit?.let { put("unit_of_measurement", it) }
            m.deviceClass?.let { put("device_class", it) }
            if (!m.binary) m.stateClass?.let { put("state_class", it) }
            m.icon?.let { put("icon", it) }
            if (m.diagnostic) put("entity_category", "diagnostic")
            if (m.binary) {
                put("payload_on", "ON")
                put("payload_off", "OFF")
            }
        }.toString()

    companion object {
        private const val TAG = "android2mqtt"
        // "Online"/"Offline" rather than "online"/"offline" or 1/0,
        // because it is what most MQTT firmware publishes on its LWT topic -
        // so one subscription to +/+/LWT reads every device alike.
        private const val ONLINE = "Online"
        private const val OFFLINE = "Offline"
    }
}
