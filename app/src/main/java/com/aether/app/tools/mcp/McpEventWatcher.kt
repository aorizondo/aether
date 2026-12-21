package com.aether.app.tools.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** The watch cannot go on for a reason retrying will not fix (not supported, not enabled, not offered). */
class EventsUnavailableException(message: String) : Exception(message)

/** The server ended an open stream with a `notifications/events/terminated` error. */
class EventStreamTerminatedException(val code: Int, message: String) : Exception(message)

/** The consumer fell behind and the local buffer filled up; the stream is reopened from the last delivered cursor. */
class EventBufferOverflowException : IOException("The event buffer overflowed")

/** No message (not even a heartbeat) arrived within the silence deadline. */
class EventStreamSilentException(message: String) : IOException(message)

enum class ErrorAction { RELIST, END, BACKOFF }

/** Pure rules of the follow loop. */
internal object EventWatchRules {
    const val MAX_CURSOR = 4096
    const val SEEN_EVENTS = 100
    const val BUFFER = 64
    const val REPLAY_LIMIT_MS = 3_600_000L
    const val UNGRANTED_SILENCE_MS = 90_000L
    const val BACKOFF_BASE_MS = 1_000L
    const val BACKOFF_MAX_MS = 30_000L
    const val EVENT_TOO_LARGE = "event larger than 4 MiB"

    /** Upper bound of the delay before reconnect number [attempt] (0-based): 1 s doubling to 30 s. */
    fun backoffCapMs(attempt: Int): Long =
        minOf(BACKOFF_MAX_MS, BACKOFF_BASE_MS shl attempt.coerceIn(0, 10))

    /** Full jitter: uniformly between 0 and the cap; [random] is in [0, 1]. */
    fun backoffDelayMs(attempt: Int, random: Double): Long =
        (backoffCapMs(attempt) * random.coerceIn(0.0, 1.0)).toLong()

    /** 3 heartbeat periods once the server granted a period, 90 s before. */
    fun silenceTimeoutMs(heartbeatMs: Long?): Long =
        if (heartbeatMs != null && heartbeatMs > 0) 3 * heartbeatMs else UNGRANTED_SILENCE_MS

    fun classify(code: Int): ErrorAction = when (code) {
        McpEvents.ERROR_NOT_FOUND, McpEvents.ERROR_UNSUPPORTED -> ErrorAction.RELIST
        McpEvents.ERROR_FORBIDDEN, McpEvents.ERROR_INVALID_PARAMS,
        McpEvents.ERROR_MISSING_REQUIRED_CLIENT_CAPABILITY, McpEvents.ERROR_HEADER_MISMATCH,
        -> ErrorAction.END
        else -> ErrorAction.BACKOFF // includes ResourceExhausted
    }

    fun classify(error: Throwable?): ErrorAction = when (error) {
        // A failure that would replay the same event (too large to read) or cannot be fixed by retrying ends the watch.
        is EventsUnavailableException, is McpAuthRequiredException, is McpMessageTooLargeException -> ErrorAction.END
        is McpRpcException -> classify(error.code)
        is EventStreamTerminatedException -> classify(error.code)
        else -> ErrorAction.BACKOFF
    }

    /** True when any `x-mcp-header` annotation appears in the schema (not supported yet). */
    fun usesHeaderParams(schema: JsonElement?): Boolean = when (schema) {
        is JsonObject -> schema.containsKey("x-mcp-header") || schema.values.any { usesHeaderParams(it) }
        is JsonArray -> schema.any { usesHeaderParams(it) }
        else -> false
    }
}

/** What [PositionTracker.accept] decided for one notification. */
internal sealed interface TrackOutcome {
    object Ignore : TrackOutcome
    data class Emit(val update: EventUpdate) : TrackOutcome
    data class Activated(val update: EventUpdate.Position) : TrackOutcome
    data class Terminate(val code: Int, val message: String) : TrackOutcome
    data class End(val reason: String) : TrackOutcome
}

/** Cursor and dedupe bookkeeping for one watch; pure, no I/O. */
internal class PositionTracker(initial: EventPosition, private val eventName: String) {

    var position: EventPosition = initial
        private set
    var heartbeatMs: Long? = null
        private set
    private var gap = false

    /** Events were lost locally (buffer overflow): the next event is flagged truncated. */
    fun markGap() { gap = true }

    fun accept(n: EventNotification): TrackOutcome {
        val cursor = when (n) {
            is EventNotification.Active -> n.cursor
            is EventNotification.Event -> n.cursor
            is EventNotification.Heartbeat -> n.cursor
            else -> null
        }
        if ((cursor?.length ?: 0) > EventWatchRules.MAX_CURSOR) {
            return TrackOutcome.End("The MCP server sent an oversized event cursor.")
        }
        return when (n) {
            is EventNotification.Active -> {
                heartbeatMs = n.heartbeatMs
                gap = gap || (n.cursor != null && n.truncated)
                position = position.copy(cursor = n.cursor ?: position.cursor)
                TrackOutcome.Activated(EventUpdate.Position(position))
            }
            is EventNotification.Heartbeat -> move(n.cursor)
            is EventNotification.Event -> {
                if (n.name != eventName) return TrackOutcome.Ignore
                // A server replaying from an older cursor can repeat an event.
                if (n.eventId in position.seen) return move(n.cursor)
                position = EventPosition(
                    n.cursor ?: position.cursor,
                    (position.seen + n.eventId).takeLast(EventWatchRules.SEEN_EVENTS),
                )
                val truncated = gap
                gap = false
                TrackOutcome.Emit(
                    EventUpdate.Event(
                        McpPushedEvent(n.eventId, n.name, n.timestamp, n.data, n.cursor, truncated),
                        position,
                    ),
                )
            }
            is EventNotification.Error -> TrackOutcome.Ignore
            is EventNotification.Terminated -> TrackOutcome.Terminate(n.code, n.message)
        }
    }

    private fun move(cursor: String?): TrackOutcome {
        if (cursor == null || cursor == position.cursor) return TrackOutcome.Ignore
        position = position.copy(cursor = cursor)
        return TrackOutcome.Emit(EventUpdate.Position(position))
    }
}

/** The I/O side of a watch: opens one `events/stream` request at a time. */
internal interface EventStreamOpener {
    /** Returns when the server closes the stream; throws on failure. Notifications go to [onNotification]. */
    suspend fun open(params: JsonObject, onNotification: (EventNotification) -> Unit)

    /** Refreshes the event type catalog; throws [EventsUnavailableException] when events are gone. */
    suspend fun relist()
}

/**
 * Follows one event type with reconnects. Updates come in order and the flow is
 * rendezvous: a position update is only emitted once everything before it was
 * handled, so saving the position after handling gives at-least-once delivery.
 */
internal class McpEventWatcher(
    private val spec: EventWatchSpec,
    private val opener: EventStreamOpener,
    private val random: () -> Double = { Math.random() },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {

    fun follow(from: EventPosition): Flow<EventUpdate> = channelFlow {
        val tracker = PositionTracker(from, spec.event)
        var attempt = 0
        var relisted = false
        while (true) {
            // A full buffer never drops silently: the stream is closed after the buffered messages and
            // reopened from the last delivered cursor, so the server replays what did not fit.
            val inbox = Channel<EventNotification>(EventWatchRules.BUFFER)
            val cursor = tracker.position.cursor
            val params = streamParams(spec, tracker.position, if (cursor != null) EventWatchRules.REPLAY_LIMIT_MS else null)
            val streamJob = launch {
                try {
                    opener.open(params) {
                        val sent = inbox.trySend(it)
                        if (sent.isFailure && !sent.isClosed) inbox.close(EventBufferOverflowException())
                    }
                    inbox.close()
                } catch (e: CancellationException) {
                    inbox.close()
                    throw e
                } catch (e: Throwable) {
                    inbox.close(e)
                }
            }
            var activated = false
            var silence = EventWatchRules.silenceTimeoutMs(null)
            var failure: Throwable? = null
            var endReason: String? = null
            while (true) {
                val received = withTimeoutOrNull(silence) { inbox.receiveCatching() }
                if (received == null) {
                    failure = EventStreamSilentException("MCP server stopped sending event stream heartbeats")
                    break
                }
                if (received.isClosed) {
                    failure = received.exceptionOrNull() ?: IOException("MCP server closed the event stream")
                    break
                }
                val outcome = tracker.accept(received.getOrThrow())
                var stop = false
                when (outcome) {
                    TrackOutcome.Ignore -> {}
                    is TrackOutcome.Emit -> send(outcome.update)
                    is TrackOutcome.Activated -> {
                        activated = true
                        silence = EventWatchRules.silenceTimeoutMs(tracker.heartbeatMs)
                        send(outcome.update)
                    }
                    is TrackOutcome.End -> { endReason = outcome.reason; stop = true }
                    is TrackOutcome.Terminate -> {
                        failure = EventStreamTerminatedException(outcome.code, outcome.message)
                        stop = true
                    }
                }
                if (stop) break
            }
            streamJob.cancelAndJoin()
            inbox.cancel()
            // Without a cursor the server cannot replay what overflowed: say so on the next event.
            if (failure is EventBufferOverflowException && tracker.position.cursor == null) tracker.markGap()

            if (endReason != null) {
                send(EventUpdate.Ended(endReason))
                return@channelFlow
            }
            // Only a confirmed open resets the backoff, not a failed attempt.
            if (activated) {
                attempt = 0
                relisted = false
            }
            when (EventWatchRules.classify(failure)) {
                ErrorAction.END -> {
                    val reason = if (failure is McpMessageTooLargeException) EventWatchRules.EVENT_TOO_LARGE
                    else failure?.message ?: "The event stream ended."
                    send(EventUpdate.Ended(reason))
                    return@channelFlow
                }
                ErrorAction.RELIST -> {
                    if (relisted) {
                        send(EventUpdate.Ended(failure?.message ?: "The event type is no longer offered."))
                        return@channelFlow
                    }
                    relisted = true
                    try {
                        opener.relist()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: EventsUnavailableException) {
                        send(EventUpdate.Ended(e.message ?: "Events are no longer available."))
                        return@channelFlow
                    } catch (_: Exception) {
                        // Listing failed; the next attempt decides.
                    }
                }
                ErrorAction.BACKOFF -> {}
            }
            pause(EventWatchRules.backoffDelayMs(attempt, random()))
            attempt++
        }
    }.buffer(Channel.RENDEZVOUS)
}
