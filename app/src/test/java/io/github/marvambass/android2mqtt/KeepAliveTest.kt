/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The keep-alive decides when the broker declares this device dead, and the
 * figure was wrong once already in a way nothing caught.
 *
 * It used to be twice the publish interval. At a 60 s interval that gives the
 * broker a three minute grace period, and a phone on battery is put to sleep by
 * the system for longer than that routinely - so one deferred cycle was enough
 * for the broker to publish the will and for consumers to show the device as
 * unavailable while the app was merely late. These tests exist so the figure
 * cannot quietly drift back to something tidy-looking and too small.
 */
class KeepAliveTest {

    @Test
    fun `a dozing phone gets minutes of grace, not seconds`() {
        // The number that matters is what the broker waits before giving up,
        // which is 1.5x the keep-alive.
        val grace = Publisher.keepAliveFor(60) * 1.5
        assertTrue(
            "a 60 s interval must tolerate far more than one missed cycle, got ${grace}s",
            grace >= 600,
        )
    }

    @Test
    fun `the floor holds even for a very short interval`() {
        // Someone setting 10 s wants frequent values, not a connection that
        // dies 45 s after Android looks away.
        assertEquals(600, Publisher.keepAliveFor(10))
        assertEquals(600, Publisher.keepAliveFor(30))
        assertEquals(600, Publisher.keepAliveFor(60))
    }

    @Test
    fun `a long interval scales past the floor rather than being clamped to it`() {
        // At five minutes between values, ten minutes of grace would again be
        // barely two cycles.
        assertEquals(3_000, Publisher.keepAliveFor(300))
        assertTrue(
            "the grace period must stay a multiple of the interval, not a constant",
            Publisher.keepAliveFor(300) > Publisher.keepAliveFor(60),
        )
    }

    @Test
    fun `it never exceeds what the protocol can carry`() {
        // The field is two bytes in CONNECT. A silly interval must not wrap.
        assertTrue(Publisher.keepAliveFor(1_000_000) <= 65_535)
    }
}
