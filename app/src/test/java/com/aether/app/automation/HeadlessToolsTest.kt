package com.aether.app.automation

import com.aether.app.agent.PermissionMode
import com.aether.app.codemode.CodeToolEntry
import com.aether.app.config.AetherConfig
import com.aether.app.config.ConfigCommandHook
import com.aether.app.config.ConfigPlugin
import com.aether.app.tools.Tool
import com.aether.app.tools.ToolContext
import com.aether.app.tools.ToolResult
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadlessToolsTest {
    private fun tool(toolName: String, readOnly: Boolean = true) = object : Tool {
        override val name = toolName
        override val description = "Does $toolName"
        override val parametersSchema = JsonObject(emptyMap())
        override val isReadOnly = readOnly
        override suspend fun execute(args: JsonObject, ctx: ToolContext) = ToolResult(true, "ok")
    }

    private fun entry(path: String, name: String) = CodeToolEntry(path, name, "github", "d", "sig", true)

    @Test
    fun authorizedPathsAreCanonical() {
        val set = HeadlessTools.authorizedPaths(listOf("tools.github.create_issue", "tools[\"my-server\"].x", "nope", "tools"))
        assertEquals(setOf("tools.github.create_issue", "tools[\"my-server\"].x"), set)
    }

    @Test
    fun catalogHoldsOnlyAuthorizedAvailableTools() {
        val tools = listOf(tool("mcp__github__create_issue", false), tool("mcp__github__list_issues"), tool("read_file"), tool("mcp__gone__x"))
        val authorized = HeadlessTools.authorizedPaths(listOf("tools.github.create_issue", "tools.read_file", "tools.gone.x"))
        val catalog = HeadlessTools.buildCatalog(authorized, tools) { it.name != "mcp__gone__x" }
        assertEquals(listOf("tools.github.create_issue", "tools.read_file"), catalog.map { it.path })
        assertEquals("github", catalog[0].namespace)
        assertFalse(catalog[0].readOnly)
        assertEquals("", catalog[1].namespace)
        assertEquals("mcp__github__create_issue", catalog[0].name)
    }

    @Test
    fun interactiveToolsNeverEnterTheCatalog() {
        val tools = listOf(tool("execute"), tool("task"), tool("ask_user"), tool("subagent_wait"), tool("reminder_set"), tool("read_file"))
        val authorized = HeadlessTools.authorizedPaths(tools.map { "tools.${it.name}" })
        assertEquals(listOf("tools.read_file"), HeadlessTools.buildCatalog(authorized, tools) { true }.map { it.path })
    }

    @Test
    fun rejectionMessages() {
        val authorized = setOf("tools.github.create_issue")
        val known = entry("tools.github.create_issue", "mcp__github__create_issue")
        assertNull(HeadlessTools.rejection("tools.github.create_issue", authorized, known))
        assertEquals("Tool tools.github.other was not approved for this automation",
            HeadlessTools.rejection("tools.github.other", authorized, null))
        assertEquals("Tool tools.github.create_issue is not available for this automation",
            HeadlessTools.rejection("tools.github.create_issue", authorized, null))
        assertEquals("Invalid tool path: foo", HeadlessTools.rejection("foo", authorized, known))
        val blocked = entry("tools.ask_user", "ask_user")
        assertTrue(HeadlessTools.rejection("tools.ask_user", setOf("tools.ask_user"), blocked)!!.contains("interactive"))
    }

    @Test
    fun bracketPathResolvesToSameTool() {
        assertEquals("tools.github.create_issue", HeadlessTools.canonical("tools[\"github\"].create_issue"))
    }

    @Test
    fun policyAskCountsAsDeny() {
        assertNull(HeadlessTools.policyDenial("shell", "allow"))
        assertTrue(HeadlessTools.policyDenial("shell", "deny")!!.contains("denied"))
        assertTrue(HeadlessTools.policyDenial("shell", "ask")!!.contains("unattended"))
    }

    @Test
    fun toolBeforeHooksFailClosed() {
        assertNull(HeadlessTools.hookBlock(AetherConfig()))
        val quiet = ConfigPlugin("quiet", "", setOf("session.start"))
        assertNull(HeadlessTools.hookBlock(AetherConfig(plugins = listOf(quiet))))
        val js = ConfigPlugin("guard", "", setOf("tool.before"))
        assertTrue(HeadlessTools.hookBlock(AetherConfig(plugins = listOf(js)))!!.contains("guard"))
        val command = ConfigPlugin("cmd", "", emptySet(), listOf(ConfigCommandHook("tool.before", "check.sh")))
        assertNotNull(HeadlessTools.hookBlock(AetherConfig(plugins = listOf(command))))
    }

    @Test
    fun outputIsCapped() {
        assertEquals("short", HeadlessTools.capOutput("short"))
        val capped = HeadlessTools.capOutput("x".repeat(HeadlessTools.MAX_OUTPUT_CHARS + 10))
        assertTrue(capped.startsWith("x".repeat(HeadlessTools.MAX_OUTPUT_CHARS)))
        assertTrue(capped.endsWith("characters]"))
    }

    @Test
    fun effectiveModeIsTheStricter() {
        assertEquals(PermissionMode.CONFIRM_RISKY, HeadlessTools.effectiveMode("FULL_AUTO", "CONFIRM_RISKY"))
        assertEquals(PermissionMode.FULL_AUTO, HeadlessTools.effectiveMode("FULL_AUTO", null))
        assertEquals(PermissionMode.CONFIRM_ALL, HeadlessTools.effectiveMode("FULL_AUTO", "bogus"))
    }
}
