/*
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package io.github.marvambass.android2mqtt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a fresh install publishes before the user has chosen anything.
 *
 * The point of these is the location permission: a default that selected every
 * metric would make a brand-new install ask for location and publish discovery
 * for two entities that stay empty until it is granted. That is the opposite of
 * "optional", so it is worth a test rather than a comment.
 */
class SelectionTest {

    /** A config as stored by a fresh install: no explicit selection yet. */
    private fun fresh() = Settings.Config(
        mqttEnabled = true,
        host = "broker.example",
        port = 1883,
        useAuth = false,
        username = "",
        password = "",
        deviceName = "Phone",
        baseTopic = "android2mqtt/phone",
        intervalSeconds = 60,
        selectedKeys = null,
        httpEnabled = false,
        httpPort = Settings.DEFAULT_HTTP_PORT,
        httpUseAuth = false,
        httpUsername = "",
        httpPassword = "",
        autostart = true,
    )

    @Test
    fun `location metrics are off by default`() {
        val cfg = fresh()
        assertFalse("wifi_ssid must be opt-in", cfg.isSelected("wifi_ssid"))
        assertFalse("wifi_signal must be opt-in", cfg.isSelected("wifi_signal"))
    }

    @Test
    fun `everything else is on by default`() {
        val cfg = fresh()
        val off = Metrics.ALL.filterNot { cfg.isSelected(it.key) }
        assertEquals(
            "only the location-gated metrics may default to off",
            Metrics.ALL.filter { it.needsLocation }.map { it.key },
            off.map { it.key },
        )
    }

    @Test
    fun `a fresh install does not need the location permission`() {
        assertFalse(fresh().needsLocation)
    }

    @Test
    fun `ticking a wifi value asks for the permission`() {
        val cfg = fresh().copy(selectedKeys = setOf("battery_level", "wifi_ssid"))
        assertTrue(cfg.needsLocation)
        assertTrue(cfg.isSelected("wifi_ssid"))
        assertFalse("an explicit choice is exhaustive", cfg.isSelected("battery_temperature"))
    }

    /**
     * The trap that cost two WiFi values: a full selection used to be stored as
     * null to save a few bytes, and null means "the default". Once the default
     * stopped being "everything", saving a complete selection silently threw
     * away the very values the user had just ticked.
     */
    @Test
    fun `no selection and every selection are not the same thing`() {
        val defaulted = fresh().copy(selectedKeys = null)
        val everything = fresh().copy(selectedKeys = Metrics.ALL.map { it.key }.toSet())

        assertEquals(
            "an explicit full selection must mean all of them",
            Metrics.ALL.size,
            Metrics.selected(everything).size,
        )
        assertNotEquals(
            "null must never be written back for a full selection while these differ",
            Metrics.selected(defaulted).size,
            Metrics.selected(everything).size,
        )
        assertTrue("an explicit full selection does need location", everything.needsLocation)
    }

    @Test
    fun `needsLocation only covers the two wifi values`() {
        assertTrue(Metrics.needsLocation("wifi_ssid"))
        assertTrue(Metrics.needsLocation("wifi_signal"))
        assertFalse(Metrics.needsLocation("battery_level"))
        assertFalse(Metrics.needsLocation("nonexistent"))
    }
}
