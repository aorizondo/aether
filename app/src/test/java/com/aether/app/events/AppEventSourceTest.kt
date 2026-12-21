package com.aether.app.events

import com.aether.app.tools.mcp.EventPosition
import com.aether.app.tools.mcp.EventUpdate
import com.aether.app.tools.mcp.EventWatchSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppEventSourceTest {
    private var now = 0L
    private val bus = AppEventBus(epoch = "ep000001")
    private val devices = object : DeviceWatchHost {
        val log = mutableListOf<String>()
        override fun acquire(event: String) { log += "+$event" }
        override fun release(event: String) { log += "-$event" }
    }
    private val source = AppEventSource(bus, devices) { now }

    private fun spec(event: String = AppEvents.RUN_FINISHED, vararg args: Pair<String, String>) =
        EventWatchSpec(AppEvents.SERVER, event, JsonObject(args.associate { it.first to JsonPrimitive(it.second) }))

    private fun emit(name: String = AppEvents.RUN_FINISHED, depth: Int = 0, session: String = "s1", extra: JsonObject = JsonObject(emptyMap())) {
        bus.emit(AppEvent(name, JsonObject(buildJsonObject { put("sessionId", session) } + extra), depth))
    }

    /**
     * Collects on the runBlocking event loop and returns once the collector is subscribed to the bus and has
     * handled any replay. Nothing here depends on an unconfined dispatcher resuming a collector inline.
     */
    private suspend fun CoroutineScope.collecting(flow: Flow<EventUpdate>, out: MutableList<EventUpdate>): Job {
        val before = bus.subscribers.value
        val job = launch { flow.collect { out += it } }
        withTimeout(5_000) { bus.subscribers.first { it > before } }
        settle()
        return job
    }

    /** Lets the collector on the event loop handle everything buffered so far. */
    private suspend fun settle() = repeat(3) { yield() }

    private fun List<EventUpdate>.events() = filterIsInstance<EventUpdate.Event>().map { it.event }

    @Test fun `only events matching the name and arguments are delivered`() = runBlocking {
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(AppEvents.RUN_FINISHED, "sessionId" to "s1"), EventPosition()), out)
        emit(session = "s2")
        emit(AppEvents.RUN_FAILED, session = "s1")
        emit(session = "s1")
        settle()
        job.cancel()
        val events = out.events()
        assertEquals(1, events.size)
        assertEquals("ep000001-3", events.single().eventId)
        assertEquals("ep000001:3", events.single().cursor)
        assertEquals(JsonPrimitive(0), (events.single().data as JsonObject)["depth"])
        assertEquals(listOf("ep000001-3"), (out.single() as EventUpdate.Event).position.seen)
    }

    @Test fun `a cursor of the same epoch replays newer ring events`() = runBlocking {
        repeat(3) { emit() }
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition("ep000001:1")), out)
        job.cancel()
        assertEquals(listOf("ep000001-2", "ep000001-3"), out.events().map { it.eventId })
    }

    @Test fun `a foreign epoch goes live only`() = runBlocking {
        repeat(2) { emit() }
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition("deadbeef:0")), out)
        assertTrue(out.isEmpty())
        emit()
        settle()
        job.cancel()
        assertEquals(listOf("ep000001-3"), out.events().map { it.eventId })
        assertNull(out.events().single().data.let { (it as JsonObject)["missed"] })
    }

    @Test fun `ids in seen are not delivered again`() = runBlocking {
        repeat(3) { emit() }
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition("ep000001:0", listOf("ep000001-2"))), out)
        job.cancel()
        assertEquals(listOf("ep000001-1", "ep000001-3"), out.events().map { it.eventId })
    }

    @Test fun `events lost before the ring start are counted as missed`() = runBlocking {
        // 66 other events, then 4 matching ones: the ring keeps seq 7..70, so seq 1..6 are gone.
        repeat(66) { emit(AppEvents.RUN_FAILED) }
        repeat(4) { emit() }
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition("ep000001:0")), out)
        job.cancel()
        val events = out.events()
        assertEquals(listOf("ep000001-67", "ep000001-68", "ep000001-69", "ep000001-70"), events.map { it.eventId })
        assertEquals(JsonPrimitive(6L), (events.first().data as JsonObject)["missed"])
        assertNull((events[1].data as JsonObject)["missed"])
    }

    @Test fun `the rate limit drops extra events and reports them on the next one`() = runBlocking {
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition()), out)
        repeat(35) { emit() }
        settle()
        assertEquals(AppEventSource.RATE_LIMIT, out.events().size)
        now += AppEventSource.RATE_WINDOW_MS
        emit()
        settle()
        job.cancel()
        val last = out.events().last()
        assertEquals(AppEventSource.RATE_LIMIT + 1, out.events().size)
        assertEquals(JsonPrimitive(5L), (last.data as JsonObject)["missed"])
    }

    @Test fun `large data is cut to 4 KiB and flagged`() = runBlocking {
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(), EventPosition()), out)
        emit(extra = buildJsonObject { put("blob", "x".repeat(10_000)); put("small", "ok") })
        settle()
        job.cancel()
        val event = out.events().single()
        assertTrue(event.truncated)
        val data = event.data as JsonObject
        assertTrue(data.toString().toByteArray().size <= AppEvents.MAX_DATA_BYTES)
        assertEquals(JsonPrimitive(0), data["depth"])
        assertEquals(JsonPrimitive("s1"), data["sessionId"])
        assertNull(data["blob"])
        assertEquals(JsonPrimitive("ok"), data["small"])
    }

    @Test fun `events deeper than the maximum are never published`() = runBlocking {
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(AppEvents.AUTOMATION_FINISHED), EventPosition()), out)
        emit(AppEvents.AUTOMATION_FINISHED, depth = AppEvents.MAX_DEPTH + 1)
        settle()
        assertTrue(out.isEmpty())
        emit(AppEvents.AUTOMATION_FINISHED, depth = AppEvents.MAX_DEPTH)
        settle()
        job.cancel()
        val event = out.events().single()
        assertEquals(JsonPrimitive(AppEvents.MAX_DEPTH), (event.data as JsonObject)["depth"])
        assertEquals("ep000001-1", event.eventId)
    }

    @Test fun `an unknown event or invalid arguments end the watch`() = runBlocking {
        val unknown = source.follow(spec("nope"), EventPosition()).toList()
        val reason = (unknown.single() as EventUpdate.Ended).reason
        assertTrue(reason.contains("Unknown Aether event"))
        // A configured MCP server named aether is shadowed by the built-in events.
        assertTrue(reason, reason.contains("reserved for built-in events"))
        val badArgs = source.follow(spec(AppEvents.RUN_FINISHED, "kind" to "weird"), EventPosition()).toList()
        assertTrue(badArgs.single() is EventUpdate.Ended)
        assertTrue(devices.log.isEmpty())
    }

    @Test fun `device watches acquire and release the monitor`() = runBlocking {
        val out = mutableListOf<EventUpdate>()
        val job = collecting(source.follow(spec(AppEvents.DEVICE_CHARGING), EventPosition()), out)
        assertEquals(listOf("+device.charging"), devices.log)
        job.cancel()
        job.join()
        assertEquals(listOf("+device.charging", "-device.charging"), devices.log)
    }

    @Test fun `publish returns the event id and drops what emit drops`() {
        val first = bus.publish(AppEvent(AppEvents.RUN_FINISHED, buildJsonObject { put("sessionId", "s1") }, 0))
        assertEquals("ep000001-1", first)
        assertNull(bus.publish(AppEvent(AppEvents.AUTOMATION_FINISHED, JsonObject(emptyMap()), AppEvents.MAX_DEPTH + 1)))
        assertEquals(listOf("ep000001-1"), bus.ringAfter(0).map { it.id })
    }

    @Test fun `the source lists the catalog only for the aether server`() = runBlocking {
        assertEquals(AppEventCatalog.names, source.listEvents(AppEvents.SERVER).map { it.name })
        assertTrue(source.listEvents("other").isEmpty())
    }
}
