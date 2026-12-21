package com.aether.app.events

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/** An app event with its identity. [id] is `<epoch>-<seq>`, the cursor form is `<epoch>:<seq>`. */
data class BusEvent(
    val epoch: String,
    val seq: Long,
    val name: String,
    val timestamp: String,
    val data: JsonObject,
    val truncated: Boolean,
) {
    val id: String get() = "$epoch-$seq"
    val cursor: String get() = "$epoch:$seq"
}

/**
 * In-process bus for app events (repowiki/81-app-events.md §4). [emit] only uses `tryEmit`, so it never
 * blocks, suspends or throws. The shared flow has no replay; the last [RING_SIZE] events are kept in a ring
 * so a watch that restarts inside the same process can catch up.
 */
class AppEventBus(
    val epoch: String = newEpoch(),
    private val clock: () -> Instant = Instant::now,
) : AppEventEmitter {
    private val sequence = AtomicLong(0)
    private val lock = Any()
    private val ring = ArrayDeque<BusEvent>()
    private val flow = MutableSharedFlow<BusEvent>(replay = 0, extraBufferCapacity = EXTRA_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Every published event; a slow collector loses the oldest buffered ones (it sees the gap in [BusEvent.seq]). */
    val events: SharedFlow<BusEvent> = flow
    /** How many collectors are subscribed to [events] right now. */
    val subscribers: kotlinx.coroutines.flow.StateFlow<Int> get() = flow.subscriptionCount

    override fun emit(event: AppEvent) {
        publish(event)
    }

    /** Publishes [event] like [emit] and returns its [BusEvent.id], or null when it was not published. Never throws. */
    fun publish(event: AppEvent): String? {
        try {
            if (event.depth > AppEvents.MAX_DEPTH) return null
            val (data, truncated) = capped(event)
            // One lock for sequence, ring and flow keeps all three in the same order.
            return synchronized(lock) {
                val published = BusEvent(epoch, sequence.incrementAndGet(), event.name, clock().toString(), data, truncated)
                ring.addLast(published)
                while (ring.size > RING_SIZE) ring.removeFirst()
                flow.tryEmit(published)
                published.id
            }
        } catch (_: Exception) {
            // Publishing must never break the emitter.
            return null
        }
    }

    /** Events still in the ring with a sequence greater than [afterSeq], oldest first. */
    fun ringAfter(afterSeq: Long): List<BusEvent> = synchronized(lock) { ring.filter { it.seq > afterSeq } }

    /** The data with `depth` guaranteed, cut to [AppEvents.MAX_DATA_BYTES]; the flag says it was cut. */
    private fun capped(event: AppEvent): Pair<JsonObject, Boolean> {
        val depth = JsonPrimitive(event.depth)
        val full = JsonObject(LinkedHashMap<String, kotlinx.serialization.json.JsonElement>().apply {
            put("depth", depth)
            event.data.forEach { (key, value) -> if (key != "depth") put(key, value) }
        })
        if (sizeOf(full) <= AppEvents.MAX_DATA_BYTES) return full to false
        // Keep whole fields in order while they fit; `depth` always stays.
        val kept = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        kept["depth"] = depth
        for ((key, value) in full) {
            if (key == "depth") continue
            kept[key] = value
            if (sizeOf(JsonObject(kept)) > AppEvents.MAX_DATA_BYTES) kept.remove(key)
        }
        return JsonObject(kept) to true
    }

    private fun sizeOf(data: JsonObject): Int = data.toString().toByteArray(Charsets.UTF_8).size

    companion object {
        const val RING_SIZE = 64
        const val EXTRA_BUFFER = 64

        fun newEpoch(): String = "%08x".format(java.util.concurrent.ThreadLocalRandom.current().nextInt())

        /** Parses `<epoch>:<seq>`; null when it is not a cursor. */
        fun parseCursor(cursor: String?): Pair<String, Long>? {
            val text = cursor ?: return null
            val at = text.lastIndexOf(':')
            if (at <= 0) return null
            val seq = text.substring(at + 1).toLongOrNull() ?: return null
            return text.substring(0, at) to seq
        }
    }
}
