package com.aether.app.events

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.aether.app.AetherApp
import com.aether.app.automation.AutomationTask
import com.aether.app.automation.EventWatchController
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.TimeUnit

/** Pure decisions for the WorkManager fallback of the device events (repowiki/81-app-events.md §1.3-1.4). */
object DeviceConditionPlan {
    /** First wait before a worker looks again while the condition stays true. */
    const val RECHECK_START_MS = 3 * 60 * 60_000L
    /** The wait doubles while the condition stays true, up to this. */
    const val RECHECK_MAX_MS = 12 * 60 * 60_000L
    /** Minimum wait before the constraint applies again after a constraint run that saw false (not validated network, VPN). */
    const val CONSTRAINT_RETRY_DELAY_MS = 15 * 60_000L

    /** What the next work request of a condition waits for. */
    enum class Next {
        /** Only the WorkManager constraint (charging, unmetered network); runs when it becomes true. */
        CONSTRAINT,
        /** No constraint, a delay: looks again whether the condition ended, so the next start is seen. */
        RECHECK,
    }

    /** The next work: what it waits for, the initial delay and, for a re-check, the delay it carries to the next run. */
    data class FollowUp(val next: Next, val delayMs: Long)

    /** The re-check wait after one that saw the condition still true; [previousMs] is null after a constraint run. */
    fun nextRecheckDelayMs(previousMs: Long?): Long =
        if (previousMs == null || previousMs <= 0) RECHECK_START_MS else minOf(previousMs * 2, RECHECK_MAX_MS)

    /**
     * The work after a run that saw [actual]; there is always one. [previousRecheckMs] is the delay of the re-check that
     * ran, null for a constraint run. Still true re-checks rarely: at the longest wait while [liveInProcess] (the monitor
     * may see the condition end, but nothing guarantees this process lives on), else doubling from 3 h. False waits for
     * the constraint again; after a constraint run it first waits [CONSTRAINT_RETRY_DELAY_MS], or a met constraint with a
     * false probe would run in a tight loop.
     */
    fun followUp(actual: Boolean, previousRecheckMs: Long?, liveInProcess: Boolean): FollowUp = when {
        actual && liveInProcess -> FollowUp(Next.RECHECK, RECHECK_MAX_MS)
        actual -> FollowUp(Next.RECHECK, nextRecheckDelayMs(previousRecheckMs))
        else -> FollowUp(Next.CONSTRAINT, if (previousRecheckMs == null) CONSTRAINT_RETRY_DELAY_MS else 0L)
    }

    /** The live monitor counts only while it runs and the foreground service really keeps this process alive. */
    fun monitorLive(monitorActive: Boolean, serviceRunning: Boolean): Boolean = monitorActive && serviceRunning

    /** The monitor's re-arm replaces pending work (a 3 to 12 h re-check) but never cancels work that is running. */
    fun rearmReplaces(running: Boolean): Boolean = !running

    /** Conditions that are wanted now and were not at the previous arm; none at the first arm of a process (null). */
    fun newlyWanted(previous: Set<DeviceCondition>?, wanted: Set<DeviceCondition>): Set<DeviceCondition> =
        if (previous == null) emptySet() else wanted - previous

    /**
     * How many app watches of [event]'s name take it: the bus event reaches a watch only when all its arguments equal
     * the event's data. The worker waits for that many deliveries.
     */
    fun expectedDeliveries(tasks: List<AutomationTask>, event: AppEvent): Int =
        EventWatchController.plan(tasks).groups.count { group ->
            group.spec.server == AppEvents.SERVER && group.spec.event == event.name &&
                group.spec.args.all { (key, value) -> event.data[key] == value }
        }

    /**
     * The conditions some ACTIVE approved automation with a watch needs: a `device.charging` trigger whose
     * `charging` filter is absent or true, or a `device.network` trigger whose `unmetered` and `connected`
     * filters are absent or true. Automations beyond the watch cap are not counted.
     */
    fun wanted(tasks: List<AutomationTask>): Set<DeviceCondition> {
        val result = LinkedHashSet<DeviceCondition>()
        for (group in EventWatchController.plan(tasks).groups) {
            val spec = group.spec
            if (spec.server != AppEvents.SERVER) continue
            when (spec.event) {
                AppEvents.DEVICE_CHARGING -> if (allowsTrue(spec.args, "charging")) result += DeviceCondition.CHARGING
                AppEvents.DEVICE_NETWORK ->
                    if (allowsTrue(spec.args, "unmetered") && allowsTrue(spec.args, "connected")) result += DeviceCondition.UNMETERED
            }
        }
        return result
    }

    /** True when the filter [key] is absent or the boolean true. */
    private fun allowsTrue(args: JsonObject, key: String): Boolean {
        val value = args[key] ?: return true
        return value is JsonPrimitive && !value.isString && value.content == "true"
    }
}

/** Reads the current device state without a running monitor. */
object DeviceProbe {
    fun battery(context: Context): Intent? = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()

    /** Same definition as `AutomationNetwork`: connected means a validated internet network. */
    fun network(context: Context): NetworkState {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return NetworkState(false, false)
        val capabilities = runCatching { manager.getNetworkCapabilities(manager.activeNetwork) }.getOrNull()
        return NetworkState(
            connected = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            unmetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
        )
    }

    /** The condition as stored in [DeviceState]: charging, or connected and unmetered. */
    fun isTrue(context: Context, condition: DeviceCondition): Boolean = when (condition) {
        DeviceCondition.CHARGING -> (battery(context)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        DeviceCondition.UNMETERED -> network(context).let { it.connected && it.unmetered }
    }
}

/** Keeps the unique constraint works of [DeviceConditionWorker] in step with the automations that need them. */
object DeviceConditionScheduler {
    private fun constraints(condition: DeviceCondition): Constraints = when (condition) {
        DeviceCondition.CHARGING -> Constraints.Builder().setRequiresCharging(true).build()
        DeviceCondition.UNMETERED -> Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()
    }

    private fun request(condition: DeviceCondition, followUp: DeviceConditionPlan.FollowUp): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<DeviceConditionWorker>()
            .setInputData(
                if (followUp.next == DeviceConditionPlan.Next.RECHECK)
                    workDataOf(DeviceConditionWorker.KEY_CONDITION to condition.key, DeviceConditionWorker.KEY_RECHECK_MS to followUp.delayMs)
                else workDataOf(DeviceConditionWorker.KEY_CONDITION to condition.key),
            )
            .apply {
                if (followUp.next == DeviceConditionPlan.Next.CONSTRAINT) setConstraints(constraints(condition))
                if (followUp.delayMs > 0) setInitialDelay(followUp.delayMs, TimeUnit.MILLISECONDS)
            }
            .build()

    private val constraintNow = DeviceConditionPlan.FollowUp(DeviceConditionPlan.Next.CONSTRAINT, 0L)
    /** The conditions wanted at the previous [apply] of this process; null before the first. */
    @Volatile private var armed: Set<DeviceCondition>? = null

    /**
     * Arms the constraint work of every [wanted] condition (KEEP, so pending or running work stays) after a
     * baseline of the stored state, and cancels the work and forgets the state of the others.
     * Does nothing with WorkManager while no automation ever needed a condition.
     */
    fun apply(context: Context, wanted: Set<DeviceCondition>) {
        val state = DeviceState.of(context)
        val fresh = DeviceConditionPlan.newlyWanted(armed, wanted)
        armed = wanted
        for (condition in DeviceCondition.values()) {
            if (condition in wanted) {
                val actual = DeviceProbe.isTrue(context, condition)
                // First arm after none needed it: the real value, not a stale one an earlier automation left behind.
                if (condition in fresh) state.reset(condition, actual) else state.seed(condition, actual)
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(condition.workName, ExistingWorkPolicy.KEEP, request(condition, constraintNow))
            } else if (state.get(condition) != null) {
                WorkManager.getInstance(context).cancelUniqueWork(condition.workName)
                state.clear(condition)
            }
        }
    }

    /**
     * Called by the worker for the follow-up work. APPEND_OR_REPLACE chains it after the running work: REPLACE or
     * KEEP would cancel the caller or do nothing.
     */
    fun followUp(context: Context, condition: DeviceCondition, followUp: DeviceConditionPlan.FollowUp) {
        WorkManager.getInstance(context)
            .enqueueUniqueWork(condition.workName, ExistingWorkPolicy.APPEND_OR_REPLACE, request(condition, followUp))
    }

    /** Arms the constraint work again after the live monitor saw the condition end; replaces a pending re-check, keeps a running work. */
    fun rearm(context: Context, condition: DeviceCondition) {
        val manager = WorkManager.getInstance(context)
        val running = manager.getWorkInfosForUniqueWork(condition.workName).get().any { it.state == WorkInfo.State.RUNNING }
        val policy = if (DeviceConditionPlan.rearmReplaces(running)) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        manager.enqueueUniqueWork(condition.workName, policy, request(condition, constraintNow))
    }
}

/**
 * Wakes Aether for "started charging" and "on an unmetered network" when the process is dead (WorkManager
 * constraint work), and publishes the same app event as the live monitor. [DeviceState] makes sure a transition
 * is published once. Delivery can be late; the opposite transitions are only noticed while Aether runs.
 */
class DeviceConditionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val condition = DeviceCondition.values().firstOrNull { it.key == inputData.getString(KEY_CONDITION) } ?: return Result.failure()
        val app = applicationContext as? AetherApp ?: return Result.failure()
        val container = app.container
        if (!container.runtimePolicy.canRun()) return Result.retry()
        val state = DeviceState.of(applicationContext)
        val actual = DeviceProbe.isTrue(applicationContext, condition)
        // The one decision: only a new transition to true is published, whoever records it first.
        if (state.record(condition, actual)) {
            var published = false
            try {
                deliver(container, condition) { published = true }
            } finally {
                // Cancelled or failed before the event was published: forget the true, so the next run delivers it.
                if (!published) state.reset(condition, false)
            }
        }
        if (condition in DeviceConditionPlan.wanted(container.automation.repository.tasks.value)) {
            // The monitor stretches the re-check to the longest wait only while the foreground service keeps this process alive.
            val live = DeviceConditionPlan.monitorLive(
                container.deviceEvents.isActive(condition.event), com.aether.app.automation.EventListenerService.running)
            val previous = inputData.getLong(KEY_RECHECK_MS, 0L).takeIf { it > 0 }
            DeviceConditionScheduler.followUp(applicationContext, condition, DeviceConditionPlan.followUp(actual, previous, live))
        } else {
            state.clear(condition)
        }
        return Result.success()
    }

    private suspend fun deliver(container: com.aether.app.AppContainer, condition: DeviceCondition, onPublished: () -> Unit) {
        val watches = container.eventWatches
        val bus = container.appEvents
        // Wait for the first reconcile and for every app watch to be subscribed, or a published event is missed.
        withTimeoutOrNull(READY_WAIT_MS) {
            watches.watchesReady.first { it }
            combine(bus.subscribers, watches.appWatchCount) { subscribers: Int, appWatches: Int -> subscribers >= appWatches }
                .first { ready: Boolean -> ready }
        }
        val event = when (condition) {
            DeviceCondition.CHARGING -> {
                val battery = DeviceProbe.battery(applicationContext)
                DeviceTransitions.chargingEvent(
                    true,
                    DeviceTransitions.pluggedName(battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0),
                    DeviceTransitions.percent(
                        battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
                        battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
                    ),
                )
            }
            DeviceCondition.UNMETERED -> DeviceTransitions.networkEvent(NetworkState(connected = true, unmetered = true))
        }
        // Every matching watch reports the event id once its sinks returned; none matching means nothing to wait for.
        val expected = DeviceConditionPlan.expectedDeliveries(container.automation.repository.tasks.value, event)
        if (expected == 0) { bus.publish(event); onPublished(); return }
        var id: String? = null
        var seen = 0
        // Subscribe to the hand-off signal before publishing; the controller reports it after the sinks returned.
        withTimeoutOrNull(DELIVERY_WAIT_MS) {
            watches.delivered
                .onSubscription { id = bus.publish(event); onPublished() }
                .first { delivered ->
                    delivered.server == AppEvents.SERVER && delivered.event == condition.event &&
                        delivered.eventId == id && ++seen >= expected
                }
        }
    }

    companion object {
        const val KEY_CONDITION = "condition"
        /** The delay of the re-check that runs, so the next one can wait longer while nothing changes. */
        const val KEY_RECHECK_MS = "recheckMs"
        const val READY_WAIT_MS = 30_000L
        const val DELIVERY_WAIT_MS = 120_000L
    }
}
