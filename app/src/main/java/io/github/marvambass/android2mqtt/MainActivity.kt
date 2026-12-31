/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.Toast

/**
 * The shell: three tabs, the permission plumbing, and a refresh tick.
 *
 * Plain android.app.Activity with findViewById, and tabs built from a button bar
 * that swaps visibility. TabHost is deprecated and a fragment-based tab layout
 * would mean AndroidX, which would be larger than the whole app.
 *
 * Each tab is a small controller over its own part of the view tree; the
 * activity owns only what is genuinely shared - permissions, the service
 * intent, and when to redraw.
 */
class MainActivity : Activity() {

    lateinit var collector: Collector
        private set

    private lateinit var dashboard: DashboardTab
    private lateinit var values: ValuesTab
    private lateinit var settings: SettingsTab

    private lateinit var panes: List<View>
    private lateinit var tabs: List<Button>

    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            dashboard.refresh()
            values.refreshValues()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        padForSystemBars(findViewById(R.id.root))
        collector = Collector(this)

        dashboard = DashboardTab(this, findViewById(R.id.paneDashboard))
        values = ValuesTab(this, findViewById(R.id.paneValues))
        settings = SettingsTab(this, findViewById(R.id.paneSettings))

        panes = listOf(
            findViewById(R.id.paneDashboard),
            findViewById(R.id.paneValues),
            findViewById(R.id.paneSettings),
        )
        tabs = listOf(
            findViewById(R.id.tabDashboard),
            findViewById(R.id.tabValues),
            findViewById(R.id.tabSettings),
        )
        tabs.forEachIndexed { index, button ->
            button.setOnClickListener { select(index) }
        }

        // A fresh install has nothing configured, so Settings is where the user
        // needs to be; afterwards the dashboard is the useful page.
        select(if (Settings.load(this).isUsable) 0 else 2)

    }

    /**
     * From Android 15, an app targeting SDK 35 is drawn edge to edge whether it
     * asks for it or not: the content runs underneath the status and navigation
     * bars. Without this the tab bar sat behind the status bar at y=0, present
     * in the layout, invisible on screen and impossible to tap - which looked
     * for all the world like broken tabs.
     *
     * No AndroidX here, so this is the framework listener, with the pre-30
     * accessors as the fallback. The IME is included in the inset so the tab bar
     * rides above the keyboard rather than hiding behind it.
     */
    private fun padForSystemBars(root: View) {
        root.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime(),
                )
                top = bars.top
                bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, top, v.paddingRight, bottom)
            insets
        }
        root.requestApplyInsets()
    }

    private fun select(index: Int) {
        panes.forEachIndexed { i, pane ->
            pane.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        tabs.forEachIndexed { i, button ->
            button.alpha = if (i == index) 1f else 0.55f
            button.typeface = if (i == index) {
                android.graphics.Typeface.DEFAULT_BOLD
            } else {
                android.graphics.Typeface.DEFAULT
            }
        }
        if (index == 2) settings.load()
        redraw()
    }

    override fun onResume() {
        super.onResume()
        redraw()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    /** Redraw everything that reads from settings or permissions. */
    fun redraw() {
        dashboard.refresh()
        values.refresh()
    }

    // ----------------------------------------------------------- service

    fun startCollector() {
        // Asked here rather than on first launch. A permission dialog thrown up
        // over a screen the user has not read yet gets dismissed on reflex, and
        // a denied POST_NOTIFICATIONS hides the foreground-service notification
        // - so the one visible sign that the collector is alive disappears
        // before the user has even started it. At this point the request has an
        // obvious reason behind it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission()
        ) {
            requestNotificationPermission()
        }
        startForegroundService(Intent(this, TelemetryService::class.java))
        redraw()
    }

    fun stopCollector() {
        Settings.setRunning(this, false)
        stopService(Intent(this, TelemetryService::class.java))
        ServiceStatus.reset()
        redraw()
    }

    /** Applies a settings change to a running collector without a restart. */
    fun nudgeCollector() {
        if (Settings.isRunning(this) && Settings.load(this).isUsable) {
            startForegroundService(Intent(this, TelemetryService::class.java))
        }
    }

    // -------------------------------------------------------- permissions

    fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
        }
    }

    fun requestLocationPermission() {
        requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            REQ_LOCATION,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            // Fine and coarse are asked for together and either may come back
            // granted, so the authoritative answer is the collector's own check
            // rather than the first entry of grantResults.
            REQ_LOCATION -> if (!collector.hasLocationPermission()) {
                values.clearLocationMetrics()
                toast(getString(R.string.no_location))
            }
            REQ_NOTIFY -> Unit
        }
        redraw()
    }

    // --------------------------------------------------------------- doze

    fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Ask Android to exempt this app from Doze.
     *
     * resolveActivity() is not used to probe first: from Android 11 package
     * visibility makes it return null for activities this app may still start
     * perfectly well, which would skip straight to the fallback.
     *
     * The exemption only stops the SYSTEM from deferring this app.
     * Vendor-specific killers - MIUI autostart, Huawei protected apps, Samsung
     * sleeping apps - sit on top of it and must be switched off by hand.
     */
    fun requestDozeExemption() {
        try {
            startActivity(
                Intent(
                    AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        } catch (_: ActivityNotFoundException) {
            // Some builds remove the per-app dialog; fall through to the list.
        }
        try {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            toast(getString(R.string.doze_pick_manually))
        } catch (_: ActivityNotFoundException) {
            toast(getString(R.string.doze_unavailable))
        }
    }

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQ_LOCATION = 1
        const val REQ_NOTIFY = 2
        const val REFRESH_MS = 2_000L
    }
}
