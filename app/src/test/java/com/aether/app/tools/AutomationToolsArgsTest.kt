package com.aether.app.tools

import com.aether.app.automation.ActionType
import com.aether.app.automation.SourceKind
import com.aether.app.automation.TriggerType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AutomationToolsArgsTest {
    private val tool = AutomationCreateTool(AutomationToolHost(target = { null }, manager = { error("not used") }))
    private val now = 1_700_000_000_000L

    private fun failure(args: JsonObject): String =
        try { tool.draft(args, now); fail("Expected a failure"); "" } catch (e: ToolFailure) { e.message.orEmpty() }

    @Test fun `legacy parameters still produce a legacy task`() {
        val task = tool.draft(buildJsonObject { put("prompt", "Check mail"); put("schedule", "hourly") }, now)
        assertNull(task.trigger)
        assertNull(task.action)
        assertEquals(SourceKind.AGENT, task.source?.kind)
    }

    @Test fun `trigger and action take precedence over the legacy parameters`() {
        val task = tool.draft(buildJsonObject {
            put("prompt", "ignored"); put("schedule", "daily"); put("time", "08:30")
            put("trigger", buildJsonObject { put("type", "every"); put("every", "2 hours") })
            put("action", buildJsonObject { put("type", "prompt"); put("prompt", "Use this") })
        }, now)
        assertEquals(TriggerType.EVERY, task.trigger?.type)
        assertEquals(120, task.trigger?.everyMinutes)
        assertEquals("Use this", task.action?.prompt)
        assertEquals("Use this", task.prompt)
    }

    @Test fun `code actions capture their tool paths and reject scan errors`() {
        val task = tool.draft(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "manual") })
            put("action", buildJsonObject { put("type", "code"); put("code", "const r = await tools.github.list_issues({}); return null;") })
        }, now)
        assertEquals(ActionType.CODE, task.action?.type)
        assertEquals(listOf("tools.github.list_issues"), task.action?.tools)

        val message = failure(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "manual") })
            put("action", buildJsonObject { put("type", "code"); put("code", "eval('1')") })
        })
        assertTrue(message.contains("eval"))
    }

    @Test fun `event triggers default to confirm risky and an explicit mode wins`() {
        val event = buildJsonObject { put("type", "event"); put("server", "beeper"); put("event", "message.received") }
        val action = buildJsonObject { put("type", "prompt"); put("prompt", "Handle it") }
        assertEquals("CONFIRM_RISKY", tool.draft(buildJsonObject { put("trigger", event); put("action", action) }, now).permissionMode)
        val strict = tool.draft(buildJsonObject { put("trigger", event); put("action", action); put("permission_mode", "confirm_all") }, now)
        assertEquals("CONFIRM_ALL", strict.permissionMode)
        assertTrue(failure(buildJsonObject { put("trigger", event); put("action", action); put("permission_mode", "yolo") }).contains("permission_mode"))
    }

    @Test fun `expires and timeout are parsed and checked`() {
        val base = buildJsonObject {
            put("trigger", buildJsonObject { put("type", "manual") })
            put("action", buildJsonObject { put("type", "shell"); put("command", "true") })
        }
        val task = tool.draft(JsonObject(base + mapOf("expires" to kotlinx.serialization.json.JsonPrimitive("in 2 days"),
            "timeout_seconds" to kotlinx.serialization.json.JsonPrimitive(30))), now)
        assertEquals(now + 2 * 86_400_000L, task.expiresAt)
        assertEquals(30_000L, task.timeoutMs)
        assertTrue(failure(JsonObject(base + mapOf("timeout_seconds" to kotlinx.serialization.json.JsonPrimitive(9999)))).contains("timeout_seconds"))
    }

    @Test fun `bad triggers and missing pieces are refused`() {
        assertTrue(failure(buildJsonObject { put("prompt", "x") }).contains("schedule or trigger"))
        assertTrue(failure(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "every"); put("every", "5 minutes") })
            put("prompt", "x")
        }).contains("15"))
        assertTrue(failure(buildJsonObject { put("schedule", "hourly") }).contains("prompt"))
    }

    @Test fun `the approval preview names trigger action code tools mode and command`() {
        val code = tool.approvalPreview(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "cron"); put("cron", "0 9 * * 1-5"); put("tz", "UTC") })
            put("action", buildJsonObject { put("type", "code"); put("code", "await tools.github.list_issues({}); return null;") })
            put("permission_mode", "CONFIRM_ALL")
        })
        assertTrue(code, code.contains("cron 0 9 * * 1-5"))
        assertTrue(code.contains("Action: code"))
        assertTrue(code.contains("tools.github.list_issues"))
        assertTrue(code.contains("Permission mode: CONFIRM_ALL"))

        val shell = tool.approvalPreview(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "manual") })
            put("action", buildJsonObject { put("type", "shell"); put("command", "test -f /sdcard/flag") })
        })
        assertTrue(shell.contains("Action: shell"))
        assertTrue(shell.contains("Command: test -f /sdcard/flag"))
        assertTrue(shell.contains("the app setting"))

        assertTrue(tool.approvalPreview(buildJsonObject { put("prompt", "x") }).startsWith("Invalid automation"))
    }

    @Test fun `long code is cut in the preview at two kilobytes`() {
        val long = "// " + "a".repeat(5000) + "\nreturn null;"
        val preview = tool.approvalPreview(buildJsonObject {
            put("trigger", buildJsonObject { put("type", "manual") })
            put("action", buildJsonObject { put("type", "code"); put("code", long) })
        })
        assertTrue(preview.contains("first 2048 characters"))
        assertTrue(preview.length < 2600)
    }

    @Test fun `mcp event listing reports that events are unavailable by default`() {
        val host = AutomationToolHost(target = { null }, manager = { error("not used") })
        try {
            kotlinx.coroutines.runBlocking { host.mcpEventTypes("beeper") }
            fail("Expected UnsupportedOperationException")
        } catch (e: UnsupportedOperationException) {
            assertEquals("MCP events are not available", e.message)
        }
    }
}
