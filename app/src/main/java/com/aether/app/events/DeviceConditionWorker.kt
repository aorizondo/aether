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
    /** How long a worker waits before it looks again while the condition stays true. */
    const val RECHECK_DELAY_MS = 30 * 60_000L

    /** What the next work request of a condition waits for. */
    enum class Next {
        /** Only the WorkManager constraint (charging, unmetered network); runs when it becomes true. */
        CONSTRAINT,
        /** No constraint, a delay: looks again whether the condition ended, so the next start is seen. */
        RECHECK,
    }

    /** After a run that saw [actual]: still true keeps re-checking, false waits for the constraint again. */
    fun nextAfter(actual: Boolean): Next = if (actual) Next.RECHECK else Next.CONSTRAINT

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

    private fun request(condition: DeviceCondition, next: DeviceConditionPlan.Next): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<DeviceConditionWorker>()
            .setInputData(workDataOf(DeviceConditionWorker.KEY_CONDITION to condition.key))
            .apply {
                when (next) {
                    DeviceConditionPlan.Next.CONSTRAINT -> setConstraints(constraints(condition))
                    DeviceConditionPlan.Next.RECHECK -> setInitialDelay(DeviceConditionPlan.RECHECK_DELAY_MS, TimeUnit.MILLISECONDS)
                }
            }
            .build()

    /**
     * Arms the constraint work of every [wanted] condition (KEEP, so pending or running work stays) after a
     * baseline of the stored state, and cancels the work and forgets the state of the others.
     * Does nothing with WorkManager while no automation ever needed a condition.
     */
    fun apply(context: Context, wanted: Set<DeviceCondition>) {
        val state = DeviceState.of(context)
        for (condition in DeviceCondition.values()) {
            if (condition in wanted) {
                state.seed(condition, DeviceProbe.isTrue(context, condition))
                WorkManager.getInstance(context)
                    .enqueueUniqueWork(condition.workName, ExistingWorkPolicy.KEEP, request(condition, DeviceConditionPlan.Next.CONSTRAINT))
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
    fun followUp(context: Context, condition: DeviceCondition, next: DeviceConditionPlan.Next) {
        WorkManager.getInstance(context)
            .enqueueUniqueWork(condition.workName, ExistingWorkPolicy.APPEND_OR_REPLACE, request(condition, next))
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
        if (state.record(condition, actual)) deliver(container, condition)
        if (condition in DeviceConditionPlan.wanted(container.automation.repository.tasks.value)) {
            DeviceConditionScheduler.followUp(applicationContext, condition, DeviceConditionPlan.nextAfter(actual))
        } else {
            state.clear(condition)
        }
        return Result.success()
    }

    private suspend fun deliver(container: com.aether.app.AppContainer, condition: DeviceCondition) {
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
        // Subscribe to the hand-off signal before publishing; the controller reports it after the sinks returned.
        withTimeoutOrNull(DELIVERY_WAIT_MS) {
            watches.delivered.onSubscription { bus.emit(event) }.first { it.server == AppEvents.SERVER && it.event == condition.event }
        }
    }

    companion object {
        const val KEY_CONDITION = "condition"
        const val READY_WAIT_MS = 30_000L
        const val DELIVERY_WAIT_MS = 120_000L
    }
}
