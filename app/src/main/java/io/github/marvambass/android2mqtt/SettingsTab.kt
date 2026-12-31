/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout

/**
 * Push and pull, configured independently.
 *
 * Either on its own is a valid setup - a phone that only answers scrapes, a
 * phone that only publishes, or both - so neither section gates the other and
 * the save check only insists that at least one of them is switched on.
 */
class SettingsTab(private val activity: MainActivity, root: View) {

    private val deviceName: EditText = root.findViewById(R.id.deviceName)

    private val mqttEnabled: CheckBox = root.findViewById(R.id.mqttEnabled)
    private val mqttFields: LinearLayout = root.findViewById(R.id.mqttFields)
    private val host: EditText = root.findViewById(R.id.host)
    private val port: EditText = root.findViewById(R.id.port)
    private val baseTopic: EditText = root.findViewById(R.id.baseTopic)
    private val interval: EditText = root.findViewById(R.id.interval)
    private val useAuth: CheckBox = root.findViewById(R.id.useAuth)
    private val authFields: LinearLayout = root.findViewById(R.id.authFields)
    private val username: EditText = root.findViewById(R.id.username)
    private val password: EditText = root.findViewById(R.id.password)

    private val httpEnabled: CheckBox = root.findViewById(R.id.httpEnabled)
    private val httpFields: LinearLayout = root.findViewById(R.id.httpFields)
    private val httpPort: EditText = root.findViewById(R.id.httpPort)
    private val httpUseAuth: CheckBox = root.findViewById(R.id.httpUseAuth)
    private val httpAuthFields: LinearLayout = root.findViewById(R.id.httpAuthFields)
    private val httpUsername: EditText = root.findViewById(R.id.httpUsername)
    private val httpPassword: EditText = root.findViewById(R.id.httpPassword)

    /** Whether the user has taken the base topic into their own hands. */
    private var topicEdited = false

    init {
        mqttEnabled.setOnCheckedChangeListener { _, on -> mqttFields.visibility = vis(on) }
        httpEnabled.setOnCheckedChangeListener { _, on -> httpFields.visibility = vis(on) }
        useAuth.setOnCheckedChangeListener { _, on -> authFields.visibility = vis(on) }
        httpUseAuth.setOnCheckedChangeListener { _, on -> httpAuthFields.visibility = vis(on) }

        // Renaming the device would otherwise leave the topic pointing at the
        // old name, which is the easiest way to end up with two sets of
        // entities in Home Assistant.
        baseTopic.setOnFocusChangeListener { _, focused -> if (focused) topicEdited = true }
        deviceName.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (!topicEdited) {
                    baseTopic.setText(defaultTopic(s?.toString().orEmpty()))
                }
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })

        root.findViewById<Button>(R.id.save).setOnClickListener { save() }
        load()
    }

    // SetTextI18n is deliberately suppressed here: port numbers and an
    // interval in seconds are protocol values, not prose. Formatting them for
    // the user's locale would be a bug - a port written with Arabic-Indic
    // digits does not parse back, and a thousands separator in a port is
    // nonsense.
    @android.annotation.SuppressLint("SetTextI18n")
    fun load() {
        val cfg = Settings.load(activity)
        topicEdited = cfg.baseTopic != defaultTopic(cfg.deviceName)

        deviceName.setText(cfg.deviceName)

        mqttEnabled.isChecked = cfg.mqttEnabled
        mqttFields.visibility = vis(cfg.mqttEnabled)
        host.setText(cfg.host)
        port.setText(cfg.port.toString())
        baseTopic.setText(cfg.baseTopic)
        interval.setText(cfg.intervalSeconds.toString())
        useAuth.isChecked = cfg.useAuth
        authFields.visibility = vis(cfg.useAuth)
        username.setText(cfg.username)
        password.setText(cfg.password)

        httpEnabled.isChecked = cfg.httpEnabled
        httpFields.visibility = vis(cfg.httpEnabled)
        httpPort.setText(cfg.httpPort.toString())
        httpUseAuth.isChecked = cfg.httpUseAuth
        httpAuthFields.visibility = vis(cfg.httpUseAuth)
        httpUsername.setText(cfg.httpUsername)
        httpPassword.setText(cfg.httpPassword)
    }

    private fun save() {
        val old = Settings.load(activity)
        val name = deviceName.text.toString().trim()
        val new = old.copy(
            deviceName = name,
            mqttEnabled = mqttEnabled.isChecked,
            host = host.text.toString().trim(),
            port = port.text.toString().trim().toIntOrNull() ?: 1883,
            baseTopic = baseTopic.text.toString().trim().ifBlank { defaultTopic(name) },
            intervalSeconds = interval.text.toString().trim().toIntOrNull() ?: 60,
            useAuth = useAuth.isChecked,
            username = username.text.toString().trim(),
            password = password.text.toString(),
            httpEnabled = httpEnabled.isChecked,
            httpPort = httpPort.text.toString().trim().toIntOrNull() ?: Settings.DEFAULT_HTTP_PORT,
            httpUseAuth = httpUseAuth.isChecked,
            httpUsername = httpUsername.text.toString().trim(),
            httpPassword = httpPassword.text.toString(),
        )

        val complaint = when {
            name.isBlank() -> R.string.need_name
            !new.mqttEnabled && !new.httpEnabled -> R.string.need_something
            new.mqttEnabled && new.host.isBlank() -> R.string.need_host
            new.httpEnabled && new.httpPort !in Settings.MIN_HTTP_PORT..65535 ->
                R.string.need_port
            // Both transports treat an empty user name as "no authentication at
            // all", so a ticked box with only a password would leave the
            // endpoint open while looking protected.
            new.mqttEnabled && new.useAuth && new.username.isBlank() -> R.string.need_user
            new.httpEnabled && new.httpUseAuth && new.httpUsername.isBlank() ->
                R.string.need_user
            else -> null
        }
        if (complaint != null) {
            activity.toast(activity.getString(complaint))
            return
        }

        // A changed topic or device id leaves the old retained discovery
        // documents and LWT behind under the previous name, so the collector is
        // stopped first and started again below rather than reconfigured.
        val identityChanged = new.baseTopic != old.baseTopic || new.deviceId != old.deviceId
        val wasRunning = Settings.isRunning(activity)
        if (identityChanged && wasRunning) {
            activity.stopCollector()
        }

        Settings.save(activity, new)
        if (wasRunning) {
            Settings.setRunning(activity, true)
            activity.startCollector()
        }
        load()
        activity.redraw()
        activity.toast(activity.getString(R.string.saved))
    }

    private fun defaultTopic(name: String) = "android2mqtt/${Settings.slugify(name)}"

    private fun vis(on: Boolean) = if (on) View.VISIBLE else View.GONE
}
