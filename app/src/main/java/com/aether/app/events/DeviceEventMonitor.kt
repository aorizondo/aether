package com.aether.app.events

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The default network as the monitor sees it. */
data class NetworkState(val connected: Boolean, val unmetered: Boolean)

/** Pure parts of the device events, so they can be tested without Android. */
object DeviceTransitions {
    const val CHARGING_DEBOUNCE_MS = 5_000L
    const val NETWORK_DEBOUNCE_MS = 10_000L

    /** Maps a `BatteryManager.EXTRA_PLUGGED` value to `ac`, `usb`, `wireless`, `dock` or `none`. */
    fun pluggedName(plugged: Int): String = when {
        plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "ac"
        plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "usb"
        plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "wireless"
        plugged and PLUGGED_DOCK != 0 -> "dock"
        else -> "none"
    }

    /** Battery percentage from the sticky intent extras, or -1 when unknown. */
    fun percent(level: Int, scale: Int): Int = if (level < 0 || scale <= 0) -1 else (level * 100 / scale).coerceIn(0, 100)

    fun chargingEvent(charging: Boolean, plugged: String, batteryPercent: Int): AppEvent = AppEvent(
        AppEvents.DEVICE_CHARGING,
        buildJsonObject {
            put("charging", charging)
            put("plugged", plugged)
            put("batteryPercent", batteryPercent)
            put("depth", 0)
        },
        0,
    )

    fun networkEvent(state: NetworkState): AppEvent = AppEvent(
        AppEvents.DEVICE_NETWORK,
        buildJsonObject {
            put("connected", state.connected)
            put("unmetered", state.unmetered)
            put("depth", 0)
        },
        0,
    )

    /** Lets a value through only when it differs from the previous one; the baseline never fires. */
    class ChangeGate<T>(initial: T) {
        private var current = initial
        fun changed(value: T): Boolean {
            if (value == current) return false
            current = value
            return true
        }
    }

    // BatteryManager.BATTERY_PLUGGED_DOCK is API 33 and the constant is stable; keep a local copy for older compile targets.
    private const val PLUGGED_DOCK = 8
}

/**
 * Observes power and network changes while at least one `device.*` watch follows (ref-counted per event).
 * Broadcast receivers are context-registered: manifest receivers for POWER_* are not delivered, and nothing
 * is noticed while the process is dead (repowiki/81-app-events.md §1.3-1.5). Starting to charge and an
 * unmetered network are also delivered by [DeviceConditionWorker] when the process is dead; [state] makes
 * sure each of those transitions is published once. The initial baseline of a watch never produces an event:
 * it is stored through [DeviceState.seed] (false is stored, true only while unknown), so a transition the
 * worker has not delivered yet is not swallowed.
 */
class DeviceEventMonitor(
    private val context: Context,
    private val emitter: AppEventEmitter,
    private val network: Flow<NetworkState>,
    private val state: DeviceState,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** Called when a condition was seen ending (false); the worker chain that skipped its re-check is re-armed here. */
    private val onEnded: (DeviceCondition) -> Unit = {},
) : DeviceWatchHost {
    private val lock = Any()
    private val counts = HashMap<String, Int>()
    private val jobs = HashMap<String, Job>()

    override fun acquire(event: String) {
        synchronized(lock) {
            val next = (counts[event] ?: 0) + 1
            counts[event] = next
            if (next == 1) start(event)?.let { jobs[event] = it }
        }
    }

    /** True while an observer for [event] runs in this process. */
    fun isActive(event: String): Boolean = synchronized(lock) { (counts[event] ?: 0) > 0 }

    override fun release(event: String) {
        synchronized(lock) {
            val next = (counts[event] ?: return) - 1
            if (next > 0) {
                counts[event] = next
            } else {
                counts.remove(event)
                jobs.remove(event)?.cancel()
            }
        }
    }

    private fun start(event: String): Job? = when (event) {
        AppEvents.DEVICE_CHARGING -> scope.launch { watchCharging() }
        AppEvents.DEVICE_NETWORK -> scope.launch { watchNetwork() }
        else -> null
    }

    @OptIn(FlowPreview::class)
    private suspend fun watchCharging() {
        val baseline = batteryIntent()?.let { isCharging(it) } ?: false
        state.seed(DeviceCondition.CHARGING, baseline)
        val gate = DeviceTransitions.ChangeGate(baseline)
        chargingChanges().debounce(DeviceTransitions.CHARGING_DEBOUNCE_MS).collect { charging ->
            if (!gate.changed(charging)) return@collect
            // A start already published by the worker is not published again; a stop is always ours.
            if (!state.record(DeviceCondition.CHARGING, charging) && charging) return@collect
            if (!charging) runCatching { onEnded(DeviceCondition.CHARGING) }
            val battery = batteryIntent()
            val plugged = DeviceTransitions.pluggedName(battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
            val percent = DeviceTransitions.percent(
                battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
                battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
            )
            emitter.emit(DeviceTransitions.chargingEvent(charging, plugged, percent))
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun watchNetwork() {
        val baseline = network.first()
        state.seed(DeviceCondition.UNMETERED, baseline.connected && baseline.unmetered)
        val gate = DeviceTransitions.ChangeGate(baseline)
        network.drop(1).debounce(DeviceTransitions.NETWORK_DEBOUNCE_MS).collect { next ->
            if (!gate.changed(next)) return@collect
            val unmetered = next.connected && next.unmetered
            // Only the worker's kind of event (unmetered started) can be a duplicate; every other change is ours.
            if (!state.record(DeviceCondition.UNMETERED, unmetered) && unmetered) return@collect
            if (!unmetered) runCatching { onEnded(DeviceCondition.UNMETERED) }
            emitter.emit(DeviceTransitions.networkEvent(next))
        }
    }

    private fun chargingChanges(): Flow<Boolean> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> trySend(true)
                    Intent.ACTION_POWER_DISCONNECTED -> trySend(false)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    }

    /** The sticky battery intent; registering with a null receiver reads it without subscribing. */
    private fun batteryIntent(): Intent? = runCatching {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }.getOrNull()

    private fun isCharging(battery: Intent): Boolean = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
}
