/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView

/**
 * What is running, what it is reachable at, and what still needs permission.
 *
 * The checks section is the one place a user can see WHY values might have
 * stopped arriving: a suspended collector, blocked notifications or a refused
 * location are all silent failures otherwise.
 */
class DashboardTab(private val activity: MainActivity, root: View) {

    private val toggle: Button = root.findViewById(R.id.toggle)
    private val serviceState: TextView = root.findViewById(R.id.serviceState)
    private val mqttState: TextView = root.findViewById(R.id.mqttState)
    private val httpState: TextView = root.findViewById(R.id.httpState)
    private val dozeState: TextView = root.findViewById(R.id.dozeState)
    private val notifyState: TextView = root.findViewById(R.id.notifyState)
    private val locationState: TextView = root.findViewById(R.id.locationState)
    private val rowLocation: View = root.findViewById(R.id.rowLocation)
    private val fixDoze: Button = root.findViewById(R.id.fixDoze)
    private val fixNotify: Button = root.findViewById(R.id.fixNotify)
    private val fixLocation: Button = root.findViewById(R.id.fixLocation)
    private val autostart: CheckBox = root.findViewById(R.id.autostart)

    private var suppressAutostartCallback = false

    init {
        toggle.setOnClickListener {
            if (Settings.isRunning(activity)) {
                activity.stopCollector()
            } else {
                activity.startCollector()
            }
        }
        fixDoze.setOnClickListener { activity.requestDozeExemption() }
        fixNotify.setOnClickListener { activity.requestNotificationPermission() }
        fixLocation.setOnClickListener { activity.requestLocationPermission() }
        autostart.setOnCheckedChangeListener { _, checked ->
            if (suppressAutostartCallback) return@setOnCheckedChangeListener
            val cfg = Settings.load(activity)
            Settings.save(activity, cfg.copy(autostart = checked))
        }
    }

    fun refresh() {
        val cfg = Settings.load(activity)
        val running = Settings.isRunning(activity)

        toggle.setText(if (running) R.string.stop else R.string.start)
        toggle.isEnabled = cfg.isUsable || running

        serviceState.setText(
            when {
                !cfg.isUsable -> R.string.not_configured
                running -> R.string.service_running
                else -> R.string.service_stopped
            },
        )

        mqttState.text = when {
            !cfg.mqttEnabled -> activity.getString(R.string.mqtt_off)
            !cfg.mqttUsable -> activity.getString(R.string.mqtt_incomplete)
            else -> buildString {
                append("${cfg.host}:${cfg.port}")
                if (cfg.useAuth) append("  (${cfg.username})")
                append('\n')
                append("${cfg.baseTopic}/state\n")
                append("${cfg.baseTopic}/LWT\n")
                append(activity.getString(R.string.every_seconds, cfg.intervalSeconds))
                if (running) {
                    append("\n")
                    append(
                        ServiceStatus.mqttError?.let { "! $it" }
                            ?: if (ServiceStatus.mqttConnected) "✓ connected" else "…",
                    )
                    // Shown only once it has happened, so a healthy setup stays
                    // quiet. A few over a day is a phone moving through sleep
                    // states; a number climbing with every tick says the broker
                    // keeps dropping us and the keep alive or interval is wrong.
                    val reconnects = ServiceStatus.reconnects
                    if (reconnects > 0) {
                        append(activity.getString(R.string.reconnects, reconnects))
                    }
                }
            }
        }

        httpState.text = when {
            !cfg.httpEnabled -> activity.getString(R.string.http_off)
            !cfg.httpUsable -> activity.getString(R.string.need_port)
            else -> buildString {
                val ip = activity.collector.localIpv4()
                if (ip == null) {
                    append(activity.getString(R.string.http_no_address, cfg.httpPort))
                } else {
                    append("http://$ip:${cfg.httpPort}/metrics")
                }
                if (cfg.httpUseAuth) append("\n(${cfg.httpUsername})")
                if (running) {
                    append("\n")
                    append(
                        ServiceStatus.httpError?.let { "! $it" }
                            ?: if (ServiceStatus.httpPort > 0) "✓ listening" else "…",
                    )
                }
            }
        }

        // Each of the three buttons STAYS, and goes flat once there is nothing
        // left to ask for. Hiding it was ambiguous in the one direction that
        // matters: an absent button looks the same whether the permission is
        // already granted or the app cannot ask for it at all, so the screen
        // was silent exactly where it was supposed to reassure. A greyed-out
        // "Granted" says which of the two it is without a word of explanation.
        val dozeOk = activity.isIgnoringBatteryOptimizations()
        dozeState.setText(if (dozeOk) R.string.doze_ok else R.string.doze_warning)
        settle(fixDoze, dozeOk, R.string.doze_fix, R.string.doze_done)

        val notifyOk = activity.hasNotificationPermission()
        notifyState.setText(if (notifyOk) R.string.notify_ok else R.string.notify_missing)
        settle(fixNotify, notifyOk, R.string.grant, R.string.grant_done)

        // Always shown, even when nothing currently needs it. This app knows
        // exactly which permissions it can ask for, so stating where each one
        // stands beats leaving the user to guess why a value is empty - and the
        // button lets them grant it ahead of selecting the value.
        rowLocation.visibility = View.VISIBLE
        val locationOk = activity.collector.hasLocationPermission()
        locationState.setText(
            when {
                locationOk -> R.string.location_ok
                cfg.needsLocation -> R.string.location_missing
                else -> R.string.location_unused
            },
        )
        settle(fixLocation, locationOk, R.string.grant, R.string.grant_done)

        suppressAutostartCallback = true
        autostart.isChecked = cfg.autostart
        suppressAutostartCallback = false
    }
    /**
     * Leave the button in place and take the action away instead.
     *
     * Disabled rather than hidden, so the row reads the same whether a
     * permission is outstanding or settled: the label says which, and the state
     * of the button says whether anything can still be done about it.
     */
    private fun settle(button: Button, done: Boolean, todoLabel: Int, doneLabel: Int) {
        button.visibility = View.VISIBLE
        button.isEnabled = !done
        button.setText(if (done) doneLabel else todoLabel)
    }

}
