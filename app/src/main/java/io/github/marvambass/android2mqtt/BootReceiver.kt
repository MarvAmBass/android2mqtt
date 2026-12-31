/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Brings the collector back after a reboot.
 *
 * Two conditions, deliberately separate: the user must have asked for autostart
 * at all, and the service must have been running when the device went down.
 * Autostart alone would resurrect a service the user had switched off; "was
 * running" alone would take the choice away from them.
 *
 * Starting a foreground service from the background is forbidden from Android
 * 12 onwards - BOOT_COMPLETED is one of the documented exemptions, which is why
 * this works here and would not from an ordinary broadcast.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val cfg = Settings.load(context)
        if (!cfg.autostart || !cfg.isUsable) return
        if (!Settings.isRunning(context)) return
        context.startForegroundService(Intent(context, TelemetryService::class.java))
    }
}
