/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

/**
 * What the service is currently doing, for the dashboard to read.
 *
 * Deliberately a plain object with volatile fields rather than a bound service
 * or a broadcast: the activity and the service share a process, the dashboard
 * polls while it is visible anyway, and anything more would be ceremony around
 * four values.
 */
object ServiceStatus {
    @Volatile var mqttConnected: Boolean = false
    @Volatile var mqttError: String? = null
    @Volatile var httpPort: Int = 0
    @Volatile var httpError: String? = null
    @Volatile var lastPublishEpochMs: Long = 0L

    /**
     * How often a publish had to reconnect mid-cycle. Worth showing: a handful
     * over a day is a phone moving between sleep states, a count climbing with
     * every tick means the broker is dropping us and the interval or the keep
     * alive is wrong.
     */
    @Volatile var reconnects: Int = 0

    fun reset() {
        mqttConnected = false
        mqttError = null
        httpPort = 0
        httpError = null
        lastPublishEpochMs = 0L
        reconnects = 0
    }
}
