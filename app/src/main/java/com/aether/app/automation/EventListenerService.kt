package com.aether.app.automation

import android.app.Activity
import android.app.Application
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
import android.os.Bundle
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
 * Opt-in foreground service that keeps the process alive while MCP and app event
 * watches run. It owns no watches: [EventWatchController] only starts it; once
 * startForeground has run, the service stops itself when the controller reports
 * through [bind] that it is no longer wanted, and shows the watch count.
 */
internal class EventListenerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.event_listener_channel), NotificationManager.IMPORTANCE_LOW),
        )
        enterForeground()
        val flow = watchCount
        val wanted = serviceWanted
        if (flow == null || wanted == null) {
            stopSelfNow()
            return
        }
        scope.launch {
            flow.collect { n -> if (n > 0) AppNotifications.post(this@EventListenerService, ID, notification(n)) }
        }
        // startForeground has run by now, so stopping here is always legal. null means the controller
        // has not reconciled yet (its counts are not real), so only an explicit false stops the service.
        scope.launch { wanted.collect { if (it == false) stopSelfNow() } }
    }

    /** Every startForegroundService call must be answered by startForeground, also one that reaches a running service. */
    private fun enterForeground() {
        val notification = notification(watchCount?.value ?: 0)
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notification)
        running = true
    }

    // stopSelf alone: the destroy removes the notification, and no stopForeground can race a new start.
    private fun stopSelfNow() {
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { onStopRequested?.invoke() }
            stopSelf()
            return START_NOT_STICKY
        }
        enterForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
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
            .setContentText(getString(R.string.event_listener_listening, count))
            .setContentIntent(PendingIntent.getActivity(this, ID, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.event_listener_stop), stop).build())
            .build()
    }

    companion object {
        const val CHANNEL = "event_listener"
        const val ID = 9141
        private const val ACTION_STOP = "com.aether.app.automation.EVENT_LISTENER_STOP"

        /** True from a successful startForeground until onDestroy: this process is really kept alive by the service. */
        @Volatile var running: Boolean = false
            private set

        @Volatile private var watchCount: StateFlow<Int>? = null
        @Volatile private var serviceWanted: StateFlow<Boolean?>? = null
        @Volatile private var onStopRequested: (() -> Unit)? = null

        /**
         * Connects the service to the controller: [count] is its watch count, [wanted] says whether
         * the service should run (null until the controller is ready) and [onStop] runs when the user
         * taps Stop (disable the setting there).
         */
        fun bind(count: StateFlow<Int>, wanted: StateFlow<Boolean?>, onStop: () -> Unit) {
            watchCount = count
            serviceWanted = wanted
            onStopRequested = onStop
        }

        /**
         * Start handle for [EventWatchController]. A refused start (background start limits) is
         * retried the next time an activity comes to the foreground, and on the controller's next change.
         */
        fun control(context: Context): EventServiceControl {
            val app = context.applicationContext
            val control = object : EventServiceControl {
                @Volatile var refused = false

                override fun start() {
                    refused = runCatching {
                        ContextCompat.startForegroundService(app, Intent(app, EventListenerService::class.java))
                    }.isFailure
                }
            }
            (app as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (control.refused && serviceWanted?.value == true) control.start()
                }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
            return control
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
