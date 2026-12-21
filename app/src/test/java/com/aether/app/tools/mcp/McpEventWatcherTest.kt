package com.aether.app.tools.mcp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEventWatcherTest {

    private val spec = EventWatchSpec("srv", "msg", JsonObject(emptyMap()))

    private fun event(id: String, cursor: String?, name: String = "msg") =
        EventNotification.Event("1", id, name, "t", JsonNull, cursor)

    @Test
    fun `backoff caps double from one to thirty seconds`() {
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            (0..6).map { EventWatchRules.backoffCapMs(it) },
        )
        assertEquals(30_000L, EventWatchRules.backoffCapMs(500))
    }

    @Test
    fun `backoff delay is full jitter between zero and the cap`() {
        assertEquals(0L, EventWatchRules.backoffDelayMs(3, 0.0))
        assertEquals(4_000L, EventWatchRules.backoffDelayMs(2, 1.0))
        assertEquals(500L, EventWatchRules.backoffDelayMs(0, 0.5))
    }

    @Test
    fun `silence deadline is three heartbeats or ninety seconds before a grant`() {
        assertEquals(90_000L, EventWatchRules.silenceTimeoutMs(null))
        assertEquals(90_000L, EventWatchRules.silenceTimeoutMs(0))
        assertEquals(15_000L, EventWatchRules.silenceTimeoutMs(5_000))
    }

    @Test
    fun `error codes are classified`() {
        assertEquals(ErrorAction.RELIST, EventWatchRules.classify(-32023))
        assertEquals(ErrorAction.RELIST, EventWatchRules.classify(-32026))
        assertEquals(ErrorAction.END, EventWatchRules.classify(-32024))
        assertEquals(ErrorAction.END, EventWatchRules.classify(-32602))
        assertEquals(ErrorAction.BACKOFF, EventWatchRules.classify(-32025))
        assertEquals(ErrorAction.BACKOFF, EventWatchRules.classify(-32000))
        assertEquals(ErrorAction.END, EventWatchRules.classify(EventsUnavailableException("x")))
        assertEquals(ErrorAction.RELIST, EventWatchRules.classify(McpRpcException(-32023, "x")))
        assertEquals(ErrorAction.END, EventWatchRules.classify(EventStreamTerminatedException(-32024, "x")))
        assertEquals(ErrorAction.BACKOFF, EventWatchRules.classify(java.io.IOException("x")))
        assertEquals(ErrorAction.BACKOFF, EventWatchRules.classify(null as Throwable?))
    }

    @Test
    fun `x-mcp-header anywhere in a schema is detected`() {
        val plain = Json.parseToJsonElement("""{"type":"object","properties":{"a":{"type":"string"}}}""").jsonObject
        val header = Json.parseToJsonElement("""{"properties":{"a":{"type":"string","x-mcp-header":"Region"}}}""").jsonObject
        assertFalse(EventWatchRules.usesHeaderParams(plain))
        assertTrue(EventWatchRules.usesHeaderParams(header))
        assertFalse(EventWatchRules.usesHeaderParams(null))
    }

    @Test
    fun `tracker emits events in order, dedupes and keeps the last hundred ids`() {
        val t = PositionTracker(EventPosition(), "msg")
        val first = t.accept(event("a", "c1")) as TrackOutcome.Emit
        assertEquals("c1", (first.update as EventUpdate.Event).position.cursor)
        // A replayed event only moves the cursor.
        val replay = t.accept(event("a", "c2")) as TrackOutcome.Emit
        assertTrue(replay.update is EventUpdate.Position)
        assertEquals(listOf("a"), t.position.seen)
        assertEquals("c2", t.position.cursor)
        for (i in 0 until 150) t.accept(event("e$i", "k$i"))
        assertEquals(100, t.position.seen.size)
        assertEquals("e149", t.position.seen.last())
        assertFalse("a" in t.position.seen)
    }

    @Test
    fun `tracker ignores other event names and unchanged heartbeats`() {
        val t = PositionTracker(EventPosition("c0", emptyList()), "msg")
        assertTrue(t.accept(event("x", "c1", name = "other")) is TrackOutcome.Ignore)
        assertTrue(t.accept(EventNotification.Heartbeat("1", "c0")) is TrackOutcome.Ignore)
        assertTrue(t.accept(EventNotification.Heartbeat("1", null)) is TrackOutcome.Ignore)
        val moved = t.accept(EventNotification.Heartbeat("1", "c5")) as TrackOutcome.Emit
        assertEquals("c5", (moved.update as EventUpdate.Position).position.cursor)
    }

    @Test
    fun `tracker ends the watch on an oversized cursor`() {
        val t = PositionTracker(EventPosition(), "msg")
        assertTrue(t.accept(event("a", "x".repeat(4096))) is TrackOutcome.Emit)
        assertTrue(t.accept(event("b", "x".repeat(4097))) is TrackOutcome.End)
        assertTrue(t.accept(EventNotification.Heartbeat("1", "y".repeat(5000))) is TrackOutcome.End)
    }

    @Test
    fun `truncated active flags the next event once`() {
        val t = PositionTracker(EventPosition("old", emptyList()), "msg")
        assertTrue(t.accept(EventNotification.Active("1", "c1", true, 5_000)) is TrackOutcome.Activated)
        assertEquals(5_000L, t.heartbeatMs)
        val a = (t.accept(event("a", "c2")) as TrackOutcome.Emit).update as EventUpdate.Event
        val b = (t.accept(event("b", "c3")) as TrackOutcome.Emit).update as EventUpdate.Event
        assertTrue(a.event.truncated)
        assertFalse(b.event.truncated)
    }

    @Test
    fun `local overflow marks the next event truncated`() {
        val t = PositionTracker(EventPosition(), "msg")
        t.markGap()
        val a = (t.accept(event("a", "c1")) as TrackOutcome.Emit).update as EventUpdate.Event
        assertTrue(a.event.truncated)
    }

    @Test
    fun `terminated notification ends the attempt with its code`() {
        val t = PositionTracker(EventPosition(), "msg")
        val out = t.accept(EventNotification.Terminated("1", -32024, "no", null)) as TrackOutcome.Terminate
        assertEquals(-32024, out.code)
        assertTrue(t.accept(EventNotification.Error("1", -32000, "soft", null)) is TrackOutcome.Ignore)
    }

    private class ScriptedOpener(private val script: List<suspend (onNotification: (EventNotification) -> Unit) -> Unit>) : EventStreamOpener {
        var opens = 0
        var relists = 0
        val params = mutableListOf<JsonObject>()
        override suspend fun open(params: JsonObject, onNotification: (EventNotification) -> Unit) {
            this.params += params
            val index = opens++
            script[minOf(index, script.size - 1)](onNotification)
        }
        override suspend fun relist() { relists++ }
    }

    @Test
    fun `backoff resets only after an active notification`() = runBlocking {
        val delays = mutableListOf<Long>()
        var call = 0
        val opener = object : EventStreamOpener {
            val params = mutableListOf<JsonObject>()
            override suspend fun open(params: JsonObject, onNotification: (EventNotification) -> Unit) {
                this.params += params
                when (call++) {
                    0, 1 -> throw java.io.IOException("down")
                    2 -> {
                        onNotification(EventNotification.Active("1", "c1", false, 5_000))
                        onNotification(event("a", "c2"))
                    }
                    else -> throw EventsUnavailableException("gone")
                }
            }
            override suspend fun relist() {}
        }
        val updates = McpEventWatcher(spec, opener, { 1.0 }, { delays += it }).follow(EventPosition()).toList()
        // Two failed opens grow the delay; the open that became active resets it.
        assertEquals(listOf(1_000L, 2_000L, 1_000L), delays)
        assertEquals(
            listOf("Position", "Event", "Ended"),
            updates.map { it.javaClass.simpleName },
        )
        assertEquals("a", (updates[1] as EventUpdate.Event).event.eventId)
        // Reopen after the event resumes from its cursor with a replay limit.
        assertNull(opener.params[0]["cursor"])
        assertEquals("c2", opener.params[3]["cursor"]!!.toString().trim('"'))
        assertEquals("3600000", opener.params[3]["maxAgeMs"].toString())
    }

    @Test
    fun `not found is relisted once and then ends the watch`() = runBlocking {
        val opener = ScriptedOpener(listOf({ _ -> throw McpRpcException(-32023, "no such event") }))
        val updates = McpEventWatcher(spec, opener, { 0.0 }, { }).follow(EventPosition()).toList()
        assertEquals(1, opener.relists)
        assertEquals(2, opener.opens)
        assertTrue(updates.single() is EventUpdate.Ended)
    }

    @Test
    fun `forbidden ends the watch immediately and exhausted backs off`() = runBlocking {
        val forbidden = ScriptedOpener(listOf({ _ -> throw McpRpcException(-32024, "forbidden") }))
        val updates = McpEventWatcher(spec, forbidden, { 0.0 }, { }).follow(EventPosition()).toList()
        assertEquals(1, forbidden.opens)
        assertEquals("forbidden", (updates.single() as EventUpdate.Ended).reason)

        val delays = mutableListOf<Long>()
        val exhausted = ScriptedOpener(
            listOf(
                { _ -> throw McpRpcException(-32025, "slow down") },
                { _ -> throw EventsUnavailableException("stop") },
            ),
        )
        McpEventWatcher(spec, exhausted, { 1.0 }, { delays += it }).follow(EventPosition()).toList()
        assertEquals(listOf(1_000L), delays)
        assertEquals(2, exhausted.opens)
    }

    @Test
    fun `an authorization failure ends the watch instead of retrying`() {
        assertEquals(ErrorAction.END, EventWatchRules.classify(McpAuthRequiredException(null, "auth")))
    }

    @Test
    fun `an oversized event ends the watch instead of replaying it forever`() = runBlocking {
        assertEquals(ErrorAction.END, EventWatchRules.classify(McpMessageTooLargeException("big")))
        val opener = ScriptedOpener(listOf({ _ -> throw McpMessageTooLargeException("big") }))
        val updates = McpEventWatcher(spec, opener, { 0.0 }, { }).follow(EventPosition()).toList()
        assertEquals(1, opener.opens)
        assertEquals("event larger than 4 MiB", (updates.single() as EventUpdate.Ended).reason)
    }

    @Test
    fun `a buffer overflow reopens from the last delivered cursor and loses nothing`() = runBlocking {
        val total = 150
        val seenParams = mutableListOf<JsonObject>()
        var opens = 0
        val opener = object : EventStreamOpener {
            override suspend fun open(params: JsonObject, onNotification: (EventNotification) -> Unit) {
                seenParams += params
                // Bursts that do not yield: far more than the buffer holds.
                val from = if (opens++ == 0) 0 else params["cursor"]!!.toString().trim('"').removePrefix("c").toInt()
                if (from >= total) throw EventsUnavailableException("done")
                for (i in from + 1..total) onNotification(event("e$i", "c$i"))
            }
            override suspend fun relist() {}
        }
        val updates = McpEventWatcher(spec, opener, { 0.0 }, { }).follow(EventPosition()).toList()
        val events = updates.filterIsInstance<EventUpdate.Event>()
        assertEquals((1..total).map { "e$it" }, events.map { it.event.eventId })
        assertTrue(events.none { it.event.truncated })
        assertTrue(opens >= 3)
        assertNull(seenParams[0]["cursor"])
        assertTrue(seenParams[1]["cursor"] != null)
    }

    @Test
    fun `an overflow without a cursor to replay from flags the next event truncated`() = runBlocking {
        var opens = 0
        val opener = object : EventStreamOpener {
            override suspend fun open(params: JsonObject, onNotification: (EventNotification) -> Unit) {
                when (opens++) {
                    0 -> for (i in 1..200) onNotification(event("e$i", null))
                    1 -> onNotification(event("after", null))
                    else -> throw EventsUnavailableException("done")
                }
            }
            override suspend fun relist() {}
        }
        val updates = McpEventWatcher(spec, opener, { 0.0 }, { }).follow(EventPosition()).toList()
        val after = updates.filterIsInstance<EventUpdate.Event>().first { it.event.eventId == "after" }
        assertTrue(after.event.truncated)
    }

    @Test
    fun `duplicate events across reconnects are delivered once`() = runBlocking {
        val opener = ScriptedOpener(
            listOf(
                { on -> on(EventNotification.Active("1", "c0", false, null)); on(event("a", "c1")); on(event("a", "c1")) },
                { on -> on(EventNotification.Active("2", "c1", false, null)); on(event("a", "c1")); on(event("b", "c2")) },
                { _ -> throw EventsUnavailableException("stop") },
            ),
        )
        val updates = McpEventWatcher(spec, opener, { 0.0 }, { }).follow(EventPosition()).toList()
        assertEquals(listOf("a", "b"), updates.filterIsInstance<EventUpdate.Event>().map { it.event.eventId })
    }
}
