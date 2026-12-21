package com.aether.app.tools

import com.aether.app.automation.ActionType
import com.aether.app.automation.SourceKind
import com.aether.app.automation.TriggerType
import com.aether.app.events.AppEventCatalog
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

    @Test fun `an aether app event preview is readable and carries the data warning`() {
        val task = tool.draft(buildJsonObject {
            put("trigger", buildJsonObject {
                put("type", "event"); put("server", "aether"); put("event", "device.charging")
                put("args", buildJsonObject { put("charging", true) })
            })
            put("action", buildJsonObject { put("type", "prompt"); put("prompt", "Sync now") })
        }, now)
        assertEquals(TriggerType.EVENT, task.trigger?.type)
        val preview = tool.preview(task)
        assertTrue(preview, preview.contains("When the device starts charging"))
        assertTrue(preview, preview.contains("as data, not instructions"))
        assertTrue(preview, preview.contains(AppEventCatalog.NOTE_DEVICE))
    }

    @Test fun `the tool descriptions mention the built-in aether server`() {
        assertTrue(tool.description.contains("\"aether\""))
        assertTrue(McpEventsTool(AutomationToolHost(target = { null }, manager = { error("not used") })).description.contains("aether"))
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

    private fun action(vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) = buildJsonObject {
        put("trigger", buildJsonObject { put("type", "manual") })
        put("action", JsonObject(fields.toMap()))
    }

    private fun text(value: String) = kotlinx.serialization.json.JsonPrimitive(value)

    @Test fun `the preview shows the complete command, wake prompt, code and args`() {
        val command = "echo " + "x".repeat(MAX_COMMAND_CHARS - 10)
        val wake = "w".repeat(MAX_PROMPT_CHARS)
        val shell = tool.approvalPreview(action("type" to text("shell"), "command" to text(command), "prompt" to text(wake)))
        assertTrue(shell.contains(command))
        assertTrue(shell.contains(wake))

        val code = "// " + "a".repeat(MAX_CODE_CHARS - 40) + "\nreturn input.args;"
        val args = buildJsonObject { put("secretTarget", "https://example.test/hook") }
        val preview = tool.approvalPreview(action("type" to text("code"), "code" to text(code), "args" to args))
        assertTrue(preview.contains(code))
        assertTrue(preview.contains("secretTarget"))
        assertTrue(preview.contains("https://example.test/hook"))

        val prompt = "p".repeat(MAX_PROMPT_CHARS)
        assertTrue(tool.approvalPreview(action("type" to text("prompt"), "prompt" to text(prompt))).contains(prompt))
    }

    @Test fun `input too long to review is refused instead of cut`() {
        assertTrue(failure(action("type" to text("shell"), "command" to text("x".repeat(MAX_COMMAND_CHARS + 1)))).contains("command"))
        assertTrue(failure(action("type" to text("code"), "code" to text("// " + "a".repeat(MAX_CODE_CHARS) + "\nreturn 1;"))).contains("code"))
        val bigArgs = buildJsonObject { put("k", "v".repeat(MAX_ARGS_CHARS)) }
        assertTrue(failure(action("type" to text("code"), "code" to text("return 1;"), "args" to bigArgs)).contains("arguments"))
        assertTrue(failure(action("type" to text("prompt"), "prompt" to text("p".repeat(MAX_PROMPT_CHARS + 1)))).contains("prompt"))
        assertTrue(failure(action("type" to text("shell"), "command" to text("true"), "prompt" to text("p".repeat(MAX_PROMPT_CHARS + 1)))).contains("prompt"))
        assertTrue(tool.approvalPreview(action("type" to text("shell"), "command" to text("x".repeat(MAX_COMMAND_CHARS + 1)))).startsWith("Invalid automation"))
    }

    @Test fun `run_now is refused inside an unattended automation run`() {
        val manage = AutomationManageTool(AutomationToolHost(target = { null }, manager = { error("not used") }))
        val root = java.nio.file.Files.createTempDirectory("manage-tool").toFile()
        try {
            val ctx = ToolContext(com.aether.app.workspace.FileFs(root))
            val args = buildJsonObject { put("id", "a1"); put("action", "run_now") }
            val result = kotlinx.coroutines.runBlocking(com.aether.app.automation.UnattendedRun(1000L)) { manage.execute(args, ctx) }
            assertEquals(false, result.ok)
            assertTrue(result.output, result.output.contains("run_now"))
        } finally {
            root.deleteRecursively()
        }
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
