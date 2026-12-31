/*
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package io.github.marvambass.android2mqtt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The naming invariant, because getting it wrong is invisible until someone
 * writes an automation against the wrong entity id and wonders why it never
 * fires.
 *
 * Home Assistant derives an entity id from the device name plus the entity's
 * display name. It does NOT use the `object_id` a discovery document suggests.
 * So "Charging" under a device called "Mi A1" becomes
 * `binary_sensor.mi_a1_charging` no matter what object_id we ask for - and if
 * our key were `is_charging`, the app, the MQTT payload and the Prometheus
 * output would all disagree with Home Assistant about the same value.
 */
class MetricsNamingTest {

    @Test
    fun `every display name slugifies to its key`() {
        for (m in Metrics.ALL) {
            assertEquals(
                "display name '${m.name}' does not slugify to its key",
                m.key,
                Settings.slugify(m.name),
            )
        }
    }

    @Test
    fun `keys are unique`() {
        val keys = Metrics.ALL.map { it.key }
        assertEquals("duplicate metric keys", keys.size, keys.toSet().size)
    }

    @Test
    fun `keys are safe in a topic, a label and an entity id`() {
        for (m in Metrics.ALL) {
            assertTrue(
                "key '${m.key}' is not lowercase alphanumeric with underscores",
                m.key.matches(Regex("[a-z][a-z0-9_]*")),
            )
        }
    }
}
