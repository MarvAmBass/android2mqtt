/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import java.util.Locale

/**
 * Renders collected values in the Prometheus text exposition format.
 *
 * No Android dependencies, so it is covered by plain JVM tests.
 *
 * **A deliberate deviation from Prometheus convention:** the values are
 * published exactly as they are, with the unit appended to the metric name
 * (`..._celsius`, `..._gigabytes`) rather than converted to base units
 * (`..._seconds`, `..._bytes`). Converting would make the HTTP endpoint report
 * different numbers than MQTT for the same reading, and two sets of figures for
 * one measurement is a worse surprise than an unconventional suffix. The names
 * stay self-describing either way.
 *
 * Text values follow the standard enum pattern: a gauge of constant 1 carrying
 * the value as a label, so `android2mqtt_battery_state{value="charging"}` can
 * be selected on directly.
 */
object Exposition {

    private const val PREFIX = "android2mqtt"

    fun render(
        metrics: List<Metric>,
        values: Map<String, String>,
        deviceId: String,
    ): String {
        val sb = StringBuilder(2048)
        val device = escapeLabel(deviceId)

        sb.append("# HELP ${PREFIX}_up Whether the collector answered this scrape.\n")
        sb.append("# TYPE ${PREFIX}_up gauge\n")
        sb.append("${PREFIX}_up{device=\"$device\"} 1\n")

        for (m in metrics) {
            val raw = values[m.key] ?: continue
            val name = PREFIX + "_" + m.key + unitSuffix(m.unit)
            sb.append("# HELP $name ${escapeHelp(m.name)}\n")
            sb.append("# TYPE $name gauge\n")
            when (m.kind) {
                Metric.Kind.NUMBER -> {
                    val number = raw.toDoubleOrNull() ?: continue
                    sb.append("$name{device=\"$device\"} ${formatNumber(number)}\n")
                }
                Metric.Kind.BOOL ->
                    sb.append("$name{device=\"$device\"} ${if (raw == "ON") 1 else 0}\n")
                Metric.Kind.TEXT ->
                    sb.append("$name{device=\"$device\",value=\"${escapeLabel(raw)}\"} 1\n")
            }
        }
        return sb.toString()
    }

    /**
     * Prometheus wants a plain decimal; Kotlin's default would print 73.0 for a
     * whole number and switch to scientific notation for large ones.
     */
    private fun formatNumber(value: Double): String =
        if (value == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            String.format(Locale.ROOT, "%.3f", value).trimEnd('0').trimEnd('.')
        }

    private fun unitSuffix(unit: String?): String = when (unit) {
        "%" -> "_percent"
        "°C" -> "_celsius"
        "V" -> "_volts"
        "h" -> "_hours"
        "GB" -> "_gigabytes"
        "MB" -> "_megabytes"
        "dBm" -> "_dbm"
        else -> ""
    }

    /** Label values escape backslash, quote and newline, per the specification. */
    private fun escapeLabel(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    /** HELP text escapes backslash and newline, but not the quote. */
    private fun escapeHelp(value: String): String =
        value.replace("\\", "\\\\").replace("\n", "\\n")
}
