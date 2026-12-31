/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version. See LICENSE.
 */
package io.github.marvambass.android2mqtt

/**
 * One published value.
 *
 * Collection and the Home Assistant discovery description live in the same
 * place on purpose: a metric that is published but not described, or described
 * but never published, is the classic way these bridges rot.
 *
 * [needsLocation] marks the two values that Android gates behind the location
 * permission from 8.1 onwards. They are skipped entirely unless the user turns
 * them on, and they are never required for anything else to work.
 */
/**
 * One published value.
 *
 * **[name] must slugify to [key].** Home Assistant builds an entity id from the
 * device name plus the display name - NOT from the `object_id` the discovery
 * document suggests - so a name that slugifies to something else produces an
 * entity whose id disagrees with the key shown in the app, in the MQTT payload
 * and in the Prometheus output. MetricsNamingTest holds us to it.
 */
data class Metric(
    val key: String,
    val name: String,
    /**
     * What the value IS, independent of how Home Assistant models it.
     *
     * The Prometheus endpoint needs this: a number becomes a gauge, a boolean a
     * 0/1 gauge, and text an enum-style metric carrying the value as a label.
     * Deriving that from stateClass would couple the exposition format to a
     * Home Assistant concept that happens to correlate today.
     */
    val kind: Kind = Kind.NUMBER,
    val unit: String? = null,
    val deviceClass: String? = null,
    val stateClass: String? = "measurement",
    val icon: String? = null,
    val diagnostic: Boolean = false,
    val needsLocation: Boolean = false,
) {
    enum class Kind { NUMBER, BOOL, TEXT }

    /** Home Assistant splits sensors from binary_sensors along this line. */
    val binary: Boolean get() = kind == Kind.BOOL
}

object Metrics {

    val ALL: List<Metric> = listOf(
        // --- battery: the reason this app exists -------------------------
        Metric(
            key = "battery_level",
            name = "Battery level",
            unit = "%",
            deviceClass = "battery",
        ),
        Metric(
            key = "battery_state",
            name = "Battery state",
            kind = Metric.Kind.TEXT,
            stateClass = null,
            icon = "mdi:battery-charging",
        ),
        Metric(
            key = "charger",
            name = "Charger",
            kind = Metric.Kind.TEXT,
            stateClass = null,
            icon = "mdi:power-plug",
        ),
        Metric(
            key = "charging",
            name = "Charging",
            kind = Metric.Kind.BOOL,
            deviceClass = "battery_charging",
            stateClass = null,
        ),
        Metric(
            key = "battery_temperature",
            name = "Battery temperature",
            unit = "°C",
            deviceClass = "temperature",
        ),
        Metric(
            key = "battery_voltage",
            name = "Battery voltage",
            unit = "V",
            deviceClass = "voltage",
            diagnostic = true,
        ),
        Metric(
            key = "battery_health",
            name = "Battery health",
            kind = Metric.Kind.TEXT,
            stateClass = null,
            icon = "mdi:heart-pulse",
            diagnostic = true,
        ),

        // --- device state -------------------------------------------------
        Metric(
            key = "screen_on",
            name = "Screen on",
            kind = Metric.Kind.BOOL,
            stateClass = null,
            icon = "mdi:cellphone",
        ),
        Metric(
            key = "uptime",
            name = "Uptime",
            unit = "h",
            deviceClass = "duration",
            diagnostic = true,
        ),

        // --- storage and memory --------------------------------------------
        Metric(
            key = "storage_free",
            name = "Storage free",
            unit = "GB",
            deviceClass = "data_size",
            diagnostic = true,
        ),
        Metric(
            key = "memory_free",
            name = "Memory free",
            unit = "MB",
            deviceClass = "data_size",
            diagnostic = true,
        ),

        // --- network ---------------------------------------------------------
        Metric(
            key = "network_type",
            name = "Network type",
            kind = Metric.Kind.TEXT,
            stateClass = null,
            icon = "mdi:network",
            diagnostic = true,
        ),

        // --- optional, location-gated ----------------------------------------
        Metric(
            key = "wifi_ssid",
            name = "WiFi SSID",
            kind = Metric.Kind.TEXT,
            stateClass = null,
            icon = "mdi:wifi",
            diagnostic = true,
            needsLocation = true,
        ),
        Metric(
            key = "wifi_signal",
            name = "WiFi signal",
            unit = "dBm",
            deviceClass = "signal_strength",
            diagnostic = true,
            needsLocation = true,
        ),
    )

    /** What the user asked to publish. */
    /** Whether this key is one of the two Android gates behind a permission. */
    fun needsLocation(key: String): Boolean =
        ALL.any { it.key == key && it.needsLocation }

    fun selected(cfg: Settings.Config): List<Metric> =
        ALL.filter { cfg.isSelected(it.key) }

    /**
     * The complement. Their retained discovery documents have to be blanked,
     * otherwise deselecting a value would leave its entity behind for good.
     */
    fun unselected(cfg: Settings.Config): List<Metric> =
        ALL.filter { !cfg.isSelected(it.key) }
}
