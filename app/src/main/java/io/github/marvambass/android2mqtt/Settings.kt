/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.content.Context
import android.os.Build
import java.util.Locale

/**
 * Everything the service needs, in SharedPreferences.
 *
 * There are no built-in broker addresses. A default host would only ever be
 * right for one person's network, and baking one into a published app is how
 * someone's LAN layout ends up in a public repository.
 */
object Settings {

    private const val PREFS = "android2mqtt"
    /** Sentinel for "nothing has been deselected yet", so the default is all on. */
    private const val ALL = "*"

    /** node_exporter's port, by convention, so it looks familiar in a scrape config. */
    const val DEFAULT_HTTP_PORT = 9100

    /** Binding below 1024 needs root, which an app does not have. */
    const val MIN_HTTP_PORT = 1024

    data class Config(
        // --- push ---
        val mqttEnabled: Boolean,
        val host: String,
        val port: Int,
        val useAuth: Boolean,
        val username: String,
        val password: String,
        val deviceName: String,
        val baseTopic: String,
        val intervalSeconds: Int,
        /**
         * Metric keys to publish, or null for the default: everything except
         * the values that would need a location permission.
         */
        val selectedKeys: Set<String>?,
        // --- optional pull endpoint ---
        val httpEnabled: Boolean,
        val httpPort: Int,
        val httpUseAuth: Boolean,
        val httpUsername: String,
        val httpPassword: String,
        // --- behaviour ---
        val autostart: Boolean,
    ) {
        /** Stable, topic-safe id derived from the device name. */
        val deviceId: String get() = slugify(deviceName)

        val clientId: String get() = "android2mqtt-$deviceId"

        /** Switched on AND complete enough to connect. */
        val mqttUsable: Boolean
            get() = mqttEnabled && host.isNotBlank() && port in 1..65535 &&
                deviceName.isNotBlank()

        val httpUsable: Boolean
            get() = httpEnabled && httpPort in MIN_HTTP_PORT..65535 && deviceName.isNotBlank()

        /**
         * Push and pull are independent: the service is worth running as soon
         * as EITHER is configured, so the endpoint can be used without a broker
         * and the other way round.
         */
        val isUsable: Boolean
            get() = mqttUsable || httpUsable

        /** Credentials are only sent when authentication is switched on. */
        val effectiveUsername: String get() = if (useAuth) username else ""
        val effectivePassword: String get() = if (useAuth) password else ""

        /**
         * With no explicit choice stored, everything is on EXCEPT the values
         * behind the location permission. Those are opt-in, so a fresh install
         * neither asks for location nor publishes discovery for two entities
         * that would sit there empty until it is granted.
         */
        fun isSelected(key: String): Boolean =
            selectedKeys?.contains(key) ?: !Metrics.needsLocation(key)

        /** Whether anything selected needs the location permission. */
        val needsLocation: Boolean
            get() = Metrics.ALL.any { it.needsLocation && isSelected(it.key) }
    }

    fun load(context: Context): Config {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaultName = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        val name = p.getString("device_name", null)?.takeIf { it.isNotBlank() } ?: defaultName
        val raw = p.getString("selected", ALL) ?: ALL
        return Config(
            // On by default, so that filling in a host is the whole of a
            // minimal setup.
            mqttEnabled = p.getBoolean("mqtt_enabled", true),
            host = p.getString("host", "") ?: "",
            port = p.getInt("port", 1883),
            useAuth = p.getBoolean("use_auth", false),
            username = p.getString("username", "") ?: "",
            password = p.getString("password", "") ?: "",
            deviceName = name,
            baseTopic = p.getString("base_topic", null)?.takeIf { it.isNotBlank() }
                ?: "android2mqtt/${slugify(name)}",
            intervalSeconds = p.getInt("interval", 60).coerceIn(10, 3600),
            selectedKeys = if (raw == ALL) null else raw.split(',').filter { it.isNotBlank() }.toSet(),
            httpEnabled = p.getBoolean("http_enabled", false),
            httpPort = p.getInt("http_port", DEFAULT_HTTP_PORT),
            httpUseAuth = p.getBoolean("http_use_auth", false),
            httpUsername = p.getString("http_username", "") ?: "",
            httpPassword = p.getString("http_password", "") ?: "",
            autostart = p.getBoolean("autostart", true),
        )
    }

    fun save(context: Context, c: Config) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean("mqtt_enabled", c.mqttEnabled)
            putString("host", c.host)
            putInt("port", c.port)
            putBoolean("use_auth", c.useAuth)
            putString("username", c.username)
            putString("password", c.password)
            putString("device_name", c.deviceName)
            putString("base_topic", c.baseTopic)
            putInt("interval", c.intervalSeconds.coerceIn(10, 3600))
            putString("selected", c.selectedKeys?.joinToString(",") ?: ALL)
            putBoolean("http_enabled", c.httpEnabled)
            putInt("http_port", c.httpPort)
            putBoolean("http_use_auth", c.httpUseAuth)
            putString("http_username", c.httpUsername)
            putString("http_password", c.httpPassword)
            putBoolean("autostart", c.autostart)
            apply()
        }
    }

    fun setRunning(context: Context, running: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("running", running).apply()
    }

    /** Whether the user last left the service switched on - used after a reboot. */
    fun isRunning(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("running", false)

    fun slugify(input: String): String =
        input.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifBlank { "device" }
}
