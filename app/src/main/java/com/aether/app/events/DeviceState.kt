package com.aether.app.events

import android.content.Context

/** The two device conditions that can also wake Aether through WorkManager when the app process is dead. */
enum class DeviceCondition(val key: String, val workName: String, val event: String) {
    CHARGING("charging", "app-event-charging", AppEvents.DEVICE_CHARGING),
    UNMETERED("unmetered", "app-event-unmetered", AppEvents.DEVICE_NETWORK),
}

/**
 * The last known value of each [DeviceCondition], shared by the live [DeviceEventMonitor] and the
 * [DeviceConditionWorker] so a transition to true is published once, by whoever sees it first
 * (repowiki/81-app-events.md §1.3-1.4).
 *
 * Values are `true`, `false` or unknown (null). Rules:
 * - [record] stores the observed value and returns true only when the value is true and the stored one
 *   was not (false or unknown). That is the one "emit this transition" decision; it is atomic.
 * - Observing false always stores false and never asks to emit here (the live monitor emits those itself).
 * - [seed] is the initial baseline of the live monitor and of the scheduler: a baseline of false is stored;
 *   a baseline of true is stored only while the value is unknown, so a pending false to true transition that
 *   the worker has not delivered yet stays deliverable. A baseline never produces an event.
 * - [reset] stores the value whatever was stored: the first arm of a condition takes the real value, so a stale
 *   value left by an automation that was deleted cannot turn the next baseline into a transition.
 * - [clear] forgets the value when no automation needs the condition any more, so the next baseline is fresh.
 */
class DeviceState(private val backing: Backing) {
    interface Backing {
        fun get(key: String): Boolean?
        fun put(key: String, value: Boolean)
        fun remove(key: String)
    }

    fun get(condition: DeviceCondition): Boolean? = synchronized(LOCK) { backing.get(condition.key) }

    /** Stores [value]; true when this observation is a new transition to true that nobody emitted yet. */
    fun record(condition: DeviceCondition, value: Boolean): Boolean = synchronized(LOCK) {
        val previous = backing.get(condition.key)
        backing.put(condition.key, value)
        value && previous != true
    }

    /** Baseline: false is stored, true only when nothing is known. Never emits. */
    fun seed(condition: DeviceCondition, value: Boolean) {
        synchronized(LOCK) {
            if (!value || backing.get(condition.key) == null) backing.put(condition.key, value)
        }
    }

    /** Stores [value] over whatever is known. Never emits. */
    fun reset(condition: DeviceCondition, value: Boolean) {
        synchronized(LOCK) { backing.put(condition.key, value) }
    }

    fun clear(condition: DeviceCondition) {
        synchronized(LOCK) { backing.remove(condition.key) }
    }

    /** Preferences-backed store; every write is committed so a killed process keeps it. */
    private class Prefs(context: Context) : Backing {
        private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        override fun get(key: String): Boolean? = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
        override fun put(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).commit() }
        override fun remove(key: String) { prefs.edit().remove(key).commit() }
    }

    companion object {
        private const val FILE = "aether_device_state"
        // Shared by every instance: the monitor and the worker use the same stored values.
        private val LOCK = Any()

        @Volatile private var instance: DeviceState? = null

        fun of(context: Context): DeviceState = instance ?: synchronized(LOCK) {
            instance ?: DeviceState(Prefs(context)).also { instance = it }
        }
    }
}
