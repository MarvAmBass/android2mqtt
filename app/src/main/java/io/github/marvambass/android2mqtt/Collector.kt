/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import kotlin.math.roundToInt

/**
 * Reads every value this app publishes.
 *
 * Nothing here needs a runtime permission except the two WiFi values, which are
 * skipped unless the user asked for them AND actually granted location. The
 * battery figures come from the sticky ACTION_BATTERY_CHANGED broadcast, so
 * they can be read on demand without keeping a receiver registered.
 */
class Collector(private val context: Context) {

    private companion object {
        /**
         * What Android substitutes for a network name it will not hand over.
         * WifiManager.UNKNOWN_SSID only became public API in 30 while this app
         * supports 28, and referencing it would be inlined to this same string
         * anyway - so the literal is both honest about the bytecode and valid
         * on every version.
         */
        const val UNKNOWN_SSID = "<unknown ssid>"
    }

    /** The last unredacted WifiInfo the system handed us. See [watchWifi]. */
    @Volatile
    private var liveWifi: WifiInfo? = null
    private var wifiWatched = false

    fun collect(withLocation: Boolean): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        battery(out)
        device(out)
        storage(out)
        network(out)
        if (withLocation && hasLocationPermission()) {
            wifi(out)
        }
        return out
    }

    /**
     * Whether the WiFi values can be read.
     *
     * Up to Android 9 the coarse permission is enough for SSID and signal
     * strength; from Android 10 the platform requires the fine one. Since
     * Android 12 the user can grant coarse only, so checking for fine alone
     * would silently report "no permission" on a device where the values are
     * in fact available.
     */
    fun hasLocationPermission(): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    // ---------------------------------------------------------------- battery

    private fun battery(out: MutableMap<String, String>) {
        val intent: Intent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ) ?: return

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) {
            out["battery_level"] = (level * 100f / scale).roundToInt().toString()
        }

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        out["battery_state"] = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> "unknown"
        }
        out["charging"] = onOff(status == BatteryManager.BATTERY_STATUS_CHARGING)

        out["charger"] = when (intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"
            BatteryManager.BATTERY_PLUGGED_USB -> "usb"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
            0 -> "none"
            else -> "other"
        }

        // Reported in tenths of a degree, and in millivolts.
        intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE }
            ?.let { out["battery_temperature"] = (it / 10.0).toString() }

        intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE && it > 0 }
            ?.let { out["battery_voltage"] = (it / 1000.0).toString() }

        out["battery_health"] = when (intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "failure"
            else -> "unknown"
        }
    }

    // ----------------------------------------------------------------- device

    private fun device(out: MutableMap<String, String>) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        out["screen_on"] = onOff(pm.isInteractive)
        out["uptime"] = (SystemClock.elapsedRealtime() / 3_600_000.0)
            .let { String.format(java.util.Locale.ROOT, "%.2f", it) }
    }

    // ---------------------------------------------------------------- storage

    private fun storage(out: MutableMap<String, String>) {
        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val freeGb = stat.availableBytes / 1_073_741_824.0
            out["storage_free"] = String.format(java.util.Locale.ROOT, "%.2f", freeGb)
        }
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            out["memory_free"] = (info.availMem / 1_048_576L).toString()
        }
    }

    // ---------------------------------------------------------------- network

    private fun network(out: MutableMap<String, String>) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        out["network_type"] = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }

    // ------------------------------------------------- optional, location-gated

    /**
     * The network name is the one value Android keeps tightening, and getting
     * it wrong looks exactly like a missing permission.
     *
     * WifiManager.connectionInfo is deprecated and from Android 12 hands most
     * callers the literal <unknown ssid> no matter what they have been granted,
     * while the signal strength beside it comes through untouched - so the name
     * stayed empty while the dBm figure was live, which is a confusing thing to
     * stare at. The supported route is the WifiInfo carried by the network
     * capabilities, with one trap: the copy from getNetworkCapabilities() is
     * redacted even with location granted, and only the copy handed to a
     * registered callback carries the real name. From Android 12 that callback
     * has to ask for the unredacted version explicitly.
     *
     * Hence three paths, newest first, each the best available on its version.
     */
    private fun wifi(out: MutableMap<String, String>) {
        runCatching {
            val live = liveWifi
            val legacy = legacyWifiInfo()
            val ssid = pickSsid(live) ?: pickSsid(legacy)
            if (ssid != null) {
                out["wifi_ssid"] = ssid
            }
            val rssi = live?.rssi ?: legacy?.rssi
            rssi?.takeIf { it != 0 && it > -127 }?.let {
                out["wifi_signal"] = it.toString()
            }
        }
    }

    /** Null unless the name is real: blank and the <unknown ssid> stand-in are not. */
    private fun pickSsid(info: WifiInfo?): String? {
        val ssid = info?.ssid?.trim('"')
        return ssid?.takeIf { it.isNotBlank() && it != UNKNOWN_SSID }
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiInfo(): WifiInfo? = runCatching {
        (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .connectionInfo
    }.getOrNull()

    /**
     * Registered once and left running for the life of the process. The callback
     * is the only source of an unredacted name, and it costs nothing while idle
     * - it is handed the capabilities Android was going to compute anyway.
     */
    fun watchWifi() {
        if (wifiWatched || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        wifiWatched = true
        runCatching {
            val cm = context.applicationContext
                .getSystemService(ConnectivityManager::class.java) ?: return
            val cb = object : ConnectivityManager.NetworkCallback(
                FLAG_INCLUDE_LOCATION_INFO,
            ) {
                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) {
                    liveWifi = caps.transportInfo as? WifiInfo
                }

                override fun onLost(network: Network) {
                    liveWifi = null
                }
            }
            cm.registerDefaultNetworkCallback(cb)
        }
    }

    /**
     * The device's own IPv4 address on the active network, for showing the
     * scrape URL. Null when offline or only reachable over IPv6.
     *
     * Needs no permission: an app may always read the link properties of the
     * network it is itself using.
     */
    fun localIpv4(): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val link = cm.activeNetwork?.let { cm.getLinkProperties(it) } ?: return null
        return link.linkAddresses
            .map { it.address }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
    }

    private fun onOff(value: Boolean) = if (value) "ON" else "OFF"
}
