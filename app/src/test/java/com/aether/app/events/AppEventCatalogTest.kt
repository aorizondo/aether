package com.aether.app.events

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppEventCatalogTest {
    private fun invalid(event: String, args: JsonObject?): String =
        try { AppEventCatalog.validate(event, args); "" } catch (e: IllegalArgumentException) { e.message.orEmpty() }

    @Test fun `the catalog lists the five v1 events as push events with schemas`() {
        val types = AppEventCatalog.types()
        assertEquals(
            listOf("run.finished", "run.failed", "automation.finished", "device.charging", "device.network"),
            types.map { it.name },
        )
        types.forEach {
            assertEquals(listOf("push"), it.delivery)
            assertTrue(it.inputSchema != null && it.payloadSchema != null)
        }
    }

    @Test fun `valid arguments and no arguments pass`() {
        AppEventCatalog.validate("run.finished", null)
        AppEventCatalog.validate("run.finished", JsonObject(emptyMap()))
        AppEventCatalog.validate("run.failed", buildJsonObject { put("kind", "code"); put("origin", "telegram"); put("sessionId", "s") })
        AppEventCatalog.validate("automation.finished", buildJsonObject { put("outcome", "FAILED"); put("automationId", "a") })
        AppEventCatalog.validate("device.charging", buildJsonObject { put("charging", true) })
        AppEventCatalog.validate("device.network", buildJsonObject { put("connected", false); put("unmetered", true) })
    }

    @Test fun `unknown events, keys, types and enum values are rejected`() {
        assertTrue(invalid("run.started", null).contains("Unknown Aether event"))
        assertTrue(invalid("run.finished", buildJsonObject { put("color", "red") }).contains("no argument \"color\""))
        assertTrue(invalid("device.charging", buildJsonObject { put("kind", "x") }).contains("no argument"))
        assertTrue(invalid("run.finished", buildJsonObject { put("kind", "voice") }).contains("one of: chat, code"))
        assertTrue(invalid("automation.finished", buildJsonObject { put("outcome", "fired") }).contains("one of"))
        assertTrue(invalid("device.charging", buildJsonObject { put("charging", "yes") }).contains("true or false"))
        assertTrue(invalid("device.charging", buildJsonObject { put("charging", 1) }).contains("true or false"))
        assertTrue(invalid("run.finished", buildJsonObject { put("sessionId", 5) }).contains("non-empty string"))
        assertTrue(invalid("run.finished", buildJsonObject { put("sessionId", "") }).contains("non-empty string"))
        assertTrue(invalid("run.finished", JsonObject(mapOf("sessionId" to JsonNull))).contains("must not be null"))
        assertTrue(invalid("run.finished", buildJsonObject { put("sessionId", buildJsonObject { }) }).contains("must not be null or a structure"))
    }

    @Test fun `labels are readable`() {
        assertEquals("When a chat run finishes in Aether", AppEventCatalog.label("run.finished", null))
        assertEquals(
            "When a chat run fails in Aether (project p1)",
            AppEventCatalog.label("run.failed", buildJsonObject { put("projectId", "p1") }),
        )
        assertEquals("When an automation finishes in Aether (Any automation)", AppEventCatalog.label("automation.finished", null))
        assertEquals("When the device starts charging", AppEventCatalog.label("device.charging", buildJsonObject { put("charging", true) }))
        assertEquals("When the device stops charging", AppEventCatalog.label("device.charging", buildJsonObject { put("charging", false) }))
        assertEquals("When the device starts or stops charging", AppEventCatalog.label("device.charging", null))
    }

    @Test fun `notes mention data and, for device events, the running requirement`() {
        assertEquals(listOf(AppEventCatalog.NOTE_DATA), AppEventCatalog.notes("run.finished"))
        assertEquals(listOf(AppEventCatalog.NOTE_DATA, AppEventCatalog.NOTE_DEVICE), AppEventCatalog.notes("device.network"))
    }

    @Test fun `depth and exclusion helpers read only the aether server`() {
        val data = buildJsonObject { put("depth", 2); put("automationId", "a1") }
        fun input(server: String, event: String) =
            com.aether.app.automation.AutomationEventInput(server, event, "id", "t", data, false)
        assertEquals(2, AppEvents.depthOf(input("aether", "automation.finished")))
        assertEquals(0, AppEvents.depthOf(input("other", "automation.finished")))
        assertTrue(AppEvents.excludes("a1", input("aether", "automation.finished")))
        assertTrue(!AppEvents.excludes("a2", input("aether", "automation.finished")))
        assertTrue(!AppEvents.excludes("a1", input("aether", "run.finished")))
        assertTrue(!AppEvents.excludes("a1", input("other", "automation.finished")))
        assertEquals(JsonPrimitive(2), data["depth"])
    }
}
