package com.aether.app.tools.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEventsTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val meta = "\"_meta\":{\"io.modelcontextprotocol/subscriptionId\":%s}"

    @Test
    fun `event types decode and malformed entries are skipped`() {
        val (types, next) = decodeEventTypes(
            obj(
                """{"events":[
                    {"name":"a","title":"A","delivery":["push"],"inputSchema":{"type":"object"}},
                    {"title":"no name"},
                    "junk",
                    {"name":"b","delivery":"not-a-list"},
                    {"name":"c","extra":1}
                ],"nextCursor":"n1"}""",
            ),
        )
        assertEquals(listOf("a", "c"), types.map { it.name })
        assertEquals("A", types[0].title)
        assertEquals(listOf("push"), types[0].delivery)
        assertEquals("n1", next)
    }

    @Test
    fun `event types tolerate a missing events array`() {
        val (types, next) = decodeEventTypes(obj("{}"))
        assertTrue(types.isEmpty())
        assertNull(next)
    }

    @Test
    fun `active notification decodes`() {
        val n = decodeEventNotification(
            McpEvents.NOTIFICATION_ACTIVE,
            obj("""{"cursor":"c1","truncated":true,"heartbeatMs":15000,${meta.format("\"s1\"")}}"""),
        )
        assertEquals(EventNotification.Active("s1", "c1", true, 15000L), n)
    }

    @Test
    fun `event notification decodes with a numeric subscription id`() {
        val n = decodeEventNotification(
            McpEvents.NOTIFICATION_EVENT,
            obj(
                """{"eventId":"e1","name":"x","timestamp":"2026-01-01T00:00:00Z",
                   "data":{"k":1},"cursor":"c2",${meta.format("42")}}""",
            ),
        ) as EventNotification.Event
        assertEquals("42", n.subscriptionId)
        assertEquals("e1", n.eventId)
        assertEquals("x", n.name)
        assertEquals("c2", n.cursor)
        assertEquals(obj("""{"k":1}"""), n.data)
    }

    @Test
    fun `event notification without an id is dropped`() {
        assertNull(decodeEventNotification(McpEvents.NOTIFICATION_EVENT, obj("""{"name":"x"}""")))
    }

    @Test
    fun `heartbeat error and terminated decode`() {
        assertEquals(
            EventNotification.Heartbeat("1", "c"),
            decodeEventNotification(
                McpEvents.NOTIFICATION_HEARTBEAT,
                obj("""{"cursor":"c",${meta.format("1")}}"""),
            ),
        )
        val err = decodeEventNotification(
            McpEvents.NOTIFICATION_ERROR,
            obj("""{"error":{"code":-32025,"message":"slow down","data":{"x":1}},${meta.format("1")}}"""),
        ) as EventNotification.Error
        assertEquals(McpEvents.ERROR_RESOURCE_EXHAUSTED, err.code)
        assertEquals("slow down", err.message)
        val term = decodeEventNotification(
            McpEvents.NOTIFICATION_TERMINATED,
            obj("""{"error":{"code":-32023,"message":"gone"},${meta.format("\"s\"")}}"""),
        ) as EventNotification.Terminated
        assertEquals(McpEvents.ERROR_NOT_FOUND, term.code)
        assertNull(term.data)
        assertNull(decodeEventNotification(McpEvents.NOTIFICATION_ERROR, obj("{}")))
    }

    @Test
    fun `unknown methods decode to null`() {
        assertNull(decodeEventNotification("notifications/other", obj("{}")))
        assertNull(decodeEventNotification("notifications/events/event", null))
    }

    @Test
    fun `subscription id is normalized from numbers and strings`() {
        assertEquals("5", subscriptionIdOf(obj("{${meta.format("5")}}")))
        assertEquals("abc", subscriptionIdOf(obj("{${meta.format("\"abc\"")}}")))
        assertNull(subscriptionIdOf(obj("{}")))
        assertNull(subscriptionIdOf(null))
    }

    @Test
    fun `stream params carry name arguments cursor and max age`() {
        val spec = EventWatchSpec("srv", "issues", buildJsonObject { put("repo", "a/b") })
        val full = streamParams(spec, EventPosition(cursor = "c9"), 60_000L)
        assertEquals(JsonPrimitive("issues"), full["name"])
        assertEquals(buildJsonObject { put("repo", "a/b") }, full["arguments"])
        assertEquals(JsonPrimitive("c9"), full["cursor"])
        assertEquals(JsonPrimitive(60_000L), full["maxAgeMs"])

        val bare = streamParams(EventWatchSpec("srv", "issues", buildJsonObject {}), EventPosition(), null)
        assertEquals(setOf("name"), bare.keys)
        assertFalse(bare.containsKey("cursor"))
    }
}
