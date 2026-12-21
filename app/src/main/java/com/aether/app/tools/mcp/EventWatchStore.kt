package com.aether.app.tools.mcp

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.json.Json

/**
 * Last known [EventPosition] per watch key, in its own preferences file.
 * An event position is written right after the automations handled that event;
 * heartbeat positions are written at most every 30 s (the rest wait in memory
 * until [flush]) because they only shorten a later replay.
 */
class EventWatchStore(
    private val prefs: SharedPreferences,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val pendingHeartbeat = HashMap<String, EventPosition>()
    private val lastWrite = HashMap<String, Long>()

    fun load(key: String): EventPosition = synchronized(lock) {
        prefs.getString(key, null)
            ?.let { runCatching { json.decodeFromString(EventPosition.serializer(), it) }.getOrNull() }
            ?: EventPosition()
    }

    /** Persists the position right away; call only after the event was handled. */
    fun saveAfterDelivery(key: String, position: EventPosition) = synchronized(lock) {
        pendingHeartbeat.remove(key)
        write(key, position)
    }

    /** Debounced save for cursor-only moves. */
    fun saveHeartbeat(key: String, position: EventPosition) = synchronized(lock) {
        val last = lastWrite[key] ?: 0L
        if (clock() - last >= HEARTBEAT_DEBOUNCE_MS) {
            pendingHeartbeat.remove(key)
            write(key, position)
        } else {
            pendingHeartbeat[key] = position
        }
    }

    /** Writes a heartbeat position that was held back. */
    fun flush(key: String) = synchronized(lock) {
        pendingHeartbeat.remove(key)?.let { write(key, it) }
        Unit
    }

    fun flushAll() = synchronized(lock) {
        pendingHeartbeat.toList().forEach { (key, position) -> write(key, position) }
        pendingHeartbeat.clear()
    }

    fun remove(key: String) = synchronized(lock) {
        pendingHeartbeat.remove(key)
        lastWrite.remove(key)
        prefs.edit().remove(key).apply()
    }

    private fun write(key: String, position: EventPosition) {
        lastWrite[key] = clock()
        prefs.edit().putString(key, json.encodeToString(EventPosition.serializer(), position)).apply()
    }

    companion object {
        const val FILE = "mcp_event_watches"
        const val HEARTBEAT_DEBOUNCE_MS = 30_000L
    }
}

/** [EraCacheStore] backed by its own preferences file. */
class PrefsEraCache(context: Context) : EraCacheStore {
    private val prefs = context.applicationContext.getSharedPreferences("mcp_era_cache", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)?.takeIf { it.isNotEmpty() }
    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}
