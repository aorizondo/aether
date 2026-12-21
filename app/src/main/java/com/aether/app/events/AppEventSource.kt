package com.aether.app.events

import com.aether.app.tools.mcp.EventPosition
import com.aether.app.tools.mcp.EventUpdate
import com.aether.app.tools.mcp.EventWatchSpec
import com.aether.app.tools.mcp.McpEventSource
import com.aether.app.tools.mcp.McpEventType
import com.aether.app.tools.mcp.McpPushedEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Starts and stops the device observers while at least one watch needs them. Calls are balanced. */
interface DeviceWatchHost {
    fun acquire(event: String)
    fun release(event: String)
}

/**
 * The in-process event source behind the reserved server `aether` (repowiki/81-app-events.md §4).
 * Delivery is at least once inside one process; positions from an earlier process only go live.
 */
class AppEventSource(
    private val bus: AppEventBus,
    private val devices: DeviceWatchHost? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : McpEventSource {

    override suspend fun listEvents(server: String): List<McpEventType> =
        if (server == AppEvents.SERVER) AppEventCatalog.types() else emptyList()

    override fun follow(spec: EventWatchSpec, from: EventPosition): Flow<EventUpdate> = flow {
        try {
            AppEventCatalog.validate(spec.event, spec.args)
        } catch (e: IllegalArgumentException) {
            val message = e.message ?: "Invalid Aether event."
            // An MCP server that was configured with this name before the built-in events existed is shadowed by them.
            val note = if (message.startsWith("Unknown Aether event"))
                " The name \"${AppEvents.SERVER}\" is reserved for built-in events, so the events of an MCP server with that name are not received. Rename the server to use them." else ""
            emit(EventUpdate.Ended(message + note))
            return@flow
        }
        val device = spec.event.startsWith("device.")
        if (device) devices?.acquire(spec.event)
        try {
            val cursor = AppEventBus.parseCursor(from.cursor)
            val replayAfter = cursor?.takeIf { it.first == bus.epoch }?.second
            // The last sequence seen on the bus, before filtering; null until a live event sets the baseline.
            var lastSeq: Long? = replayAfter
            var missed = 0L
            val seen = ArrayDeque(from.seen)
            val bucket = TokenBucket(RATE_LIMIT, RATE_WINDOW_MS, nowMs)
            bus.events
                .onSubscription { if (replayAfter != null) bus.ringAfter(replayAfter).forEach { emit(it) } }
                .collect { event ->
                    val last = lastSeq
                    if (last != null) {
                        if (event.seq <= last) return@collect
                        if (event.seq > last + 1) missed += event.seq - last - 1
                    }
                    lastSeq = event.seq
                    if (event.name != spec.event || !matches(spec.args, event.data)) return@collect
                    if (event.id in seen) return@collect
                    if (!bucket.take()) { missed++; return@collect }
                    val data = if (missed > 0) JsonObject(event.data + ("missed" to JsonPrimitive(missed))) else event.data
                    missed = 0
                    seen.addLast(event.id)
                    while (seen.size > SEEN_LIMIT) seen.removeFirst()
                    emit(
                        EventUpdate.Event(
                            McpPushedEvent(event.id, event.name, event.timestamp, data, event.cursor, event.truncated),
                            EventPosition(event.cursor, seen.toList()),
                        ),
                    )
                }
        } finally {
            if (device) devices?.release(spec.event)
        }
    }

    private fun matches(args: JsonObject, data: JsonObject): Boolean = args.all { (key, value) -> data[key] == value }

    /** At most [capacity] takes per [windowMs], refilled continuously. */
    private class TokenBucket(private val capacity: Int, private val windowMs: Long, private val nowMs: () -> Long) {
        private var tokens = capacity.toDouble()
        private var last = nowMs()

        fun take(): Boolean {
            val now = nowMs()
            tokens = minOf(capacity.toDouble(), tokens + (now - last).coerceAtLeast(0) * capacity / windowMs)
            last = now
            if (tokens < 1.0) return false
            tokens -= 1.0
            return true
        }
    }

    companion object {
        const val RATE_LIMIT = 30
        const val RATE_WINDOW_MS = 10 * 60 * 1000L
        const val SEEN_LIMIT = 64
    }
}
