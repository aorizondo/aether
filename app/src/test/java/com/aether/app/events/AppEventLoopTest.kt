package com.aether.app.events

import com.aether.app.automation.AutomationEventInput
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppEventLoopTest {
    private fun input(server: String, event: String, data: JsonElement) = AutomationEventInput(
        server = server, event = event, id = "e1", timestamp = "2026-01-01T00:00:00Z", data = data, truncated = false)

    private fun finishedInput(automationId: String, depth: Int, server: String = AppEvents.SERVER) =
        input(server, AppEvents.AUTOMATION_FINISHED, buildJsonObject { put("automationId", automationId); put("depth", depth) })

    @Test fun `R2 excludes only the automations own finished event`() {
        assertTrue(AppEvents.excludes("a1", finishedInput("a1", 1)))
        assertFalse(AppEvents.excludes("b1", finishedInput("a1", 1)))
    }

    @Test fun `R2 does not exclude other events or other servers`() {
        assertFalse(AppEvents.excludes("a1", input(AppEvents.SERVER, AppEvents.RUN_FINISHED, buildJsonObject { put("automationId", "a1") })))
        assertFalse(AppEvents.excludes("a1", finishedInput("a1", 1, server = "beeper")))
        assertFalse(AppEvents.excludes("a1", input(AppEvents.SERVER, AppEvents.AUTOMATION_FINISHED, JsonPrimitive("x"))))
    }

    @Test fun `R3 depth is one for fires not caused by an app event`() {
        assertEquals(1, RunEvents.automationDepth(null))
        assertEquals(1, RunEvents.automationDepth(input("beeper", "message.received",
            buildJsonObject { put("depth", 5) })))
        assertEquals(1, RunEvents.automationDepth(input(AppEvents.SERVER, AppEvents.RUN_FINISHED, buildJsonObject { put("depth", 0) })))
    }

    @Test fun `R3 depth grows by one along an automation chain`() {
        val first = RunEvents.automationFinished("a", "A", "every", "FIRED", "COMPLETED", "ok", null, null)
        assertEquals(1, first.depth)
        val second = RunEvents.automationFinished("b", "B", "event", "FIRED", "COMPLETED", "ok", null, asInput(first))
        assertEquals(2, second.depth)
        val third = RunEvents.automationFinished("a", "A", "event", "FIRED", "COMPLETED", "ok", null, asInput(second))
        assertEquals(3, third.depth)
        assertTrue(third.depth > AppEvents.MAX_DEPTH)
        assertTrue(second.depth <= AppEvents.MAX_DEPTH)
    }

    @Test fun `depth in the data matches the event depth`() {
        val event = RunEvents.automationFinished("b", "B", "event", "FIRED", "IDLE", null, null,
            finishedInput("a", 2))
        assertEquals(3, event.depth)
        assertEquals(JsonPrimitive(3), (event.data as JsonObject)["depth"])
    }

    private fun asInput(event: AppEvent) = input(AppEvents.SERVER, event.name, event.data)
}
