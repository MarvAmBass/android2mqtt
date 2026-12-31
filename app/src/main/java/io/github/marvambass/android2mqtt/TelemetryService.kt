/*
 * android2mqtt - publish Android device telemetry to MQTT
 * Copyright (C) 2026 MarvAmBass
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.marvambass.android2mqtt

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.IBinder
import android.util.Log
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Foreground service that collects, publishes and serves.
 *
 * Push and pull are independent. Either alone is a valid setup, so each is
 * started only if its own section is switched on and complete, and a failure of
 * one does not stop the other.
 *
 * It has to be a foreground service with a visible notification: anything else
 * is suspended by Doze within minutes, and a battery reading that silently
 * stops updating is worse than none - an automation acting on a stale value
 * would leave a charger off and let the phone run flat.
 *
 * Settings are re-read on every tick, so changes in the app take effect without
 * restarting anything.
 */
class TelemetryService : Service() {

    private lateinit var collector: Collector
    private var publisher: Publisher? = null
    private var server: MetricsServer? = null
    private var scheduler: ScheduledExecutorService? = null
    private var task: ScheduledFuture<*>? = null
    private var applied: Settings.Config? = null
    private var receiverRegistered = false

    /** Battery and screen changes are published at once, not at the next tick. */
    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            scheduler?.execute { tick() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        collector = Collector(this)
        // Registered as the service starts, so the first publish already has a
        // network name rather than an empty one that fills in a tick later.
        collector.watchWifi()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = Settings.load(this)
        if (!config.isUsable) {
            Log.w(TAG, "nothing switched on, stopping")
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_connecting)))

        // Saving the settings starts the service again, so everything below is
        // reached more than once per process. Measured on a device, repeated
        // saves produce neither a second filter set nor an extra thread, so
        // this is not repairing an observed fault - it is making the
        // requirement explicit, because nothing in the old shape said that
        // calling it twice had to be safe, and the next change here would have
        // had to rediscover that by hand.
        if (!receiverRegistered) {
            registerReceiver(
                eventReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_CHANGED)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                },
            )
            receiverRegistered = true
        }

        task?.cancel(false)
        scheduler?.shutdownNow()
        scheduler = Executors.newSingleThreadScheduledExecutor()

        // Forget what is already applied, so the tick that follows treats every
        // setting as new.
        //
        // Saving already restarted the HTTP server before this line existed:
        // the tick that a restart schedules runs with no initial delay and
        // syncHttp compares against the previous config. What this adds is that
        // the restart no longer depends on that comparison being right. It is
        // the one place where the user has explicitly said "apply this", and
        // paying for one redundant reconnect there is cheaper than a setting
        // that quietly fails to take hold because some field was left out of
        // the comparison.
        applied = null

        reschedule(config.intervalSeconds)
        Settings.setRunning(this, true)
        return START_STICKY
    }

    private fun reschedule(seconds: Int) {
        task?.cancel(false)
        task = scheduler?.scheduleWithFixedDelay(
            { tick() },
            0L,
            seconds.toLong(),
            TimeUnit.SECONDS,
        )
    }

    /** One cycle. Runs on the scheduler thread only. */
    private fun tick() {
        val config = Settings.load(this)
        if (!config.isUsable) return
        val previous = applied

        if (previous?.intervalSeconds != null &&
            previous.intervalSeconds != config.intervalSeconds
        ) {
            reschedule(config.intervalSeconds)
        }

        val values = collector.collect(withLocation = config.needsLocation)
        syncHttp(config, previous)
        publishMqtt(config, previous, values)
        applied = config
        updateNotification(config, values)
    }

    // -------------------------------------------------------------- pull

    private fun syncHttp(config: Settings.Config, previous: Settings.Config?) {
        val changed = previous == null ||
            previous.httpUsable != config.httpUsable ||
            previous.httpPort != config.httpPort ||
            previous.httpUseAuth != config.httpUseAuth ||
            previous.httpUsername != config.httpUsername ||
            previous.httpPassword != config.httpPassword ||
            previous.deviceName != config.deviceName

        if (!changed && server?.isRunning == true) return
        if (!changed && !config.httpUsable) return

        server?.stop()
        server = null
        ServiceStatus.httpPort = 0
        ServiceStatus.httpError = null
        if (!config.httpUsable) return

        try {
            val s = MetricsServer(
                port = config.httpPort,
                username = if (config.httpUseAuth) config.httpUsername else "",
                password = if (config.httpUseAuth) config.httpPassword else "",
                body = {
                    // Collected fresh per scrape rather than served from the
                    // last tick, so a slow publish interval does not make the
                    // endpoint stale.
                    val cfg = Settings.load(this)
                    Exposition.render(
                        Metrics.selected(cfg),
                        collector.collect(withLocation = cfg.needsLocation),
                        cfg.deviceId,
                    )
                },
            )
            s.start()
            server = s
            ServiceStatus.httpPort = config.httpPort
            Log.i(TAG, "serving metrics on port ${config.httpPort}")
        } catch (t: Throwable) {
            ServiceStatus.httpError = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "http server failed: ${ServiceStatus.httpError}")
        }
    }

    // -------------------------------------------------------------- push

    private fun publishMqtt(
        config: Settings.Config,
        previous: Settings.Config?,
        values: Map<String, String>,
    ) {
        if (!config.mqttUsable) {
            publisher?.disconnect()
            publisher = null
            ServiceStatus.mqttConnected = false
            ServiceStatus.mqttError = null
            return
        }
        try {
            val needsReconnect = previous == null ||
                !previous.mqttUsable ||
                previous.host != config.host ||
                previous.port != config.port ||
                previous.baseTopic != config.baseTopic ||
                previous.clientId != config.clientId ||
                previous.useAuth != config.useAuth ||
                previous.effectiveUsername != config.effectiveUsername ||
                previous.effectivePassword != config.effectivePassword ||
                previous.intervalSeconds != config.intervalSeconds

            var pub = publisher
            if (needsReconnect || pub == null || !pub.isConnected) {
                pub?.disconnect()
                pub = Publisher(config)
                pub.connect()
                publisher = pub
                publishDiscovery(pub, config)
            } else if (previous.selectedKeys != config.selectedKeys) {
                publishDiscovery(pub, config)
            }

            val selected = Metrics.selected(config).map { it.key }.toSet()
            val payload = values.filterKeys { it in selected }
            try {
                // A ping first when the link has been idle. PINGRESP is the only
                // answer that proves the broker is still there; a bare write
                // would disappear into the kernel buffer and look like success.
                if (!needsReconnect) pub.ping()
                pub.publishState(payload)
            } catch (stale: IOException) {
                // The broker closed the connection while we believed it open -
                // a phone sleeping through a keep alive window does this
                // routinely. Giving up here would skip the whole cycle and
                // leave the values stale for a full interval, by which time the
                // broker has published the will and Home Assistant shows the
                // device as unavailable on nothing but our own bookkeeping.
                // Reconnecting and sending once more costs milliseconds.
                Log.w(TAG, "publish failed (${'$'}{stale.message}), reconnecting once")
                runCatching { pub.disconnect() }
                pub = Publisher(config)
                pub.connect()
                publisher = pub
                publishDiscovery(pub, config)
                pub.publishState(payload)
                ServiceStatus.reconnects += 1
            }
            ServiceStatus.mqttConnected = true
            ServiceStatus.mqttError = null
            ServiceStatus.lastPublishEpochMs = System.currentTimeMillis()
        } catch (t: Throwable) {
            val message = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "publish failed: $message")
            ServiceStatus.mqttConnected = false
            ServiceStatus.mqttError = message
            runCatching { publisher?.disconnect() }
            publisher = null
            // Force a reconnect next tick rather than trusting the stale config.
            applied = null
        }
    }

    private fun publishDiscovery(pub: Publisher, config: Settings.Config) {
        pub.publishDiscovery(Metrics.selected(config))
        // Deselected values keep their retained discovery document until it is
        // explicitly blanked, so their entities would stay in Home Assistant.
        val gone = Metrics.unselected(config)
        if (gone.isNotEmpty()) pub.clearDiscovery(gone)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(eventReceiver) }
        receiverRegistered = false
        task?.cancel(true)
        scheduler?.shutdownNow()
        scheduler = null
        runCatching { publisher?.disconnect() }
        publisher = null
        server?.stop()
        server = null
        ServiceStatus.reset()
        super.onDestroy()
    }

    // ------------------------------------------------------------ notification

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun updateNotification(config: Settings.Config, values: Map<String, String>) {
        val text = when {
            config.mqttUsable && ServiceStatus.mqttError != null ->
                getString(R.string.notif_failed, ServiceStatus.mqttError)
            values.containsKey("battery_level") -> getString(
                R.string.notif_state,
                values["battery_level"],
                values["battery_state"] ?: "",
            )
            config.httpUsable -> getString(R.string.notif_serving, config.httpPort)
            else -> getString(R.string.notif_connecting)
        }
        notify(text)
    }

    private fun buildNotification(text: String): Notification {
        val tap = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tap)
            .build()
    }

    private fun notify(text: String) {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "android2mqtt"
        private const val CHANNEL_ID = "telemetry"
        private const val NOTIF_ID = 1
    }
}
