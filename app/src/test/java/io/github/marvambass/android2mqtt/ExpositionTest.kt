/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpositionTest {

    private fun render(values: Map<String, String>, metrics: List<Metric> = Metrics.ALL) =
        Exposition.render(metrics, values, "phone")

    @Test
    fun `numbers come out as plain decimals, not scientific or trailing zero`() {
        val out = render(
            mapOf(
                "battery_level" to "73",
                "battery_temperature" to "31.5",
                "memory_free" to "1024",
            ),
        )
        assertTrue(out, out.contains("""android2mqtt_battery_level_percent{device="phone"} 73"""))
        assertTrue(out, out.contains("""android2mqtt_battery_temperature_celsius{device="phone"} 31.5"""))
        assertTrue(out, out.contains("""android2mqtt_memory_free_megabytes{device="phone"} 1024"""))
        // 73.0 would be valid Prometheus but noisy; 1.024E3 would not parse as
        // intended by most dashboards.
        assertFalse(out, out.contains("73.0"))
        assertFalse(out, out.contains("E3"))
    }

    @Test
    fun `booleans become one and zero`() {
        val out = render(mapOf("is_charging" to "ON", "screen_on" to "OFF"))
        assertTrue(out, out.contains("""android2mqtt_is_charging{device="phone"} 1"""))
        assertTrue(out, out.contains("""android2mqtt_screen_on{device="phone"} 0"""))
    }

    @Test
    fun `text uses the enum pattern so it can be selected on`() {
        val out = render(mapOf("battery_state" to "charging"))
        assertTrue(
            out,
            out.contains("""android2mqtt_battery_state{device="phone",value="charging"} 1"""),
        )
    }

    @Test
    fun `every metric declares HELP and TYPE`() {
        val out = render(mapOf("battery_level" to "50"))
        assertTrue(out, out.contains("# HELP android2mqtt_battery_level_percent Battery level"))
        assertTrue(out, out.contains("# TYPE android2mqtt_battery_level_percent gauge"))
    }

    @Test
    fun `an up metric is always present`() {
        assertTrue(render(emptyMap()).contains("""android2mqtt_up{device="phone"} 1"""))
    }

    @Test
    fun `missing values are skipped rather than emitted empty`() {
        val out = render(mapOf("battery_level" to "50"))
        assertFalse(out, out.contains("battery_voltage"))
    }

    @Test
    fun `a non numeric value in a numeric slot is skipped, not emitted broken`() {
        // A malformed reading must not produce a line Prometheus refuses to
        // parse, because one bad line discards the whole scrape.
        val out = render(mapOf("battery_level" to "unknown"))
        assertFalse(out, out.contains("""android2mqtt_battery_level_percent{device="phone"} unknown"""))
    }

    @Test
    fun `label values escape quotes and backslashes`() {
        val out = Exposition.render(
            Metrics.ALL,
            mapOf("wifi_ssid" to """He said "hi"\done"""),
            "dev",
        )
        assertTrue(out, out.contains("""value="He said \"hi\"\\done""""))
    }

    @Test
    fun `a device id with a quote cannot break out of its label`() {
        val out = Exposition.render(Metrics.ALL, mapOf("battery_level" to "1"), """a"b""")
        assertTrue(out, out.contains("""device="a\"b""""))
        assertFalse(out, out.contains("""device="a"b""""))
    }
}
