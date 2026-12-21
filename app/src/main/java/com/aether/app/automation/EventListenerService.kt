package com.aether.app.automation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.aether.app.AetherApp
import com.aether.app.AppNotifications
import com.aether.app.MainActivity
import com.aether.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Opt-in foreground service that keeps the process alive while MCP event
 * watches run. It owns no watches: [EventWatchController] starts and stops it,
 * and it shows how many watches the controller reports through [bind].
 */
internal class EventListenerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.event_listener_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val count = watchCount?.value ?: 0
        val notification = notification(count)
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notification)
        val flow = watchCount
        if (flow == null) {
            stopSelf()
            return
        }
        scope.launch {
            flow.collect { n ->
                if (n <= 0) stopSelf()
                else AppNotifications.post(this@EventListenerService, ID, notification(n))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { onStopRequested?.invoke() }
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(ID)
        super.onDestroy()
    }

    private fun notification(count: Int): Notification {
        val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = PendingIntent.getService(
            this, ID + 1,
            Intent(this, EventListenerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.event_listener_title))
            .setContentText(resources.getQuantityString(R.plurals.event_listener_listening, count, count))
            .setContentIntent(PendingIntent.getActivity(this, ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.event_listener_stop), stop).build())
            .build()
    }

    companion object {
        const val CHANNEL = "event_listener"
        const val ID = 9141
        private const val ACTION_STOP = "com.aether.app.automation.EVENT_LISTENER_STOP"

        @Volatile private var watchCount: StateFlow<Int>? = null
        @Volatile private var onStopRequested: (() -> Unit)? = null

        /**
         * Connects the service to the controller: [count] is its watch count and
         * [onStop] runs when the user taps Stop (disable the setting there).
         */
        fun bind(count: StateFlow<Int>, onStop: () -> Unit) {
            watchCount = count
            onStopRequested = onStop
        }

        /** Start/stop handle for [EventWatchController]; failures (background start limits) are ignored. */
        fun control(context: Context): EventServiceControl {
            val app = context.applicationContext
            return object : EventServiceControl {
                override fun start() {
                    runCatching { ContextCompat.startForegroundService(app, Intent(app, EventListenerService::class.java)) }
                }

                override fun stop() {
                    runCatching { app.stopService(Intent(app, EventListenerService::class.java)) }
                }
            }
        }
    }
}

/**
 * Wakes the app process after a reboot or an app update so the controller can
 * restart its watches (and the service, when enabled). It does nothing else:
 * building the container is what starts the controller.
 */
internal class EventListenerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action !in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        (context.applicationContext as? AetherApp)?.container
    }
}
