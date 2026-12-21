package com.aether.app.codemode

import com.aether.app.llm.ToolSchema
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeCatalogTest {
    private fun schema(name: String) = ToolSchema(name, "Does $name", JsonObject(emptyMap()))

    private val builtins = listOf("read_file", "write_file", "shell").map(::schema)

    private fun mcp(count: Int, server: String = "github") = (1..count).map { schema("mcp__${server}__tool_$it") }

    @Test
    fun hiddenNamesAreMcpLanguageServerAndReference() {
        assertTrue(CodeModeCatalog.isHidden("mcp__a__b"))
        assertTrue(CodeModeCatalog.isHidden("lsp"))
        assertTrue(CodeModeCatalog.isHidden("reference_read"))
        assertFalse(CodeModeCatalog.isHidden("read_file"))
        assertFalse(CodeModeCatalog.isHidden("task"))
    }

    @Test
    fun splitSeparatesDirectFromHidden() {
        val split = CodeModeCatalog.split(builtins + mcp(6) + schema("lsp")) { it.startsWith("mcp__") }
        assertNotNull(split)
        assertEquals(listOf("read_file", "write_file", "shell"), split!!.direct.map { it.name })
        assertEquals(7, split.hidden.size)
        assertEquals(7, split.entries.size)
        assertTrue(split.entries.any { it.path == "tools.github.tool_1" && it.namespace == "github" && it.readOnly })
        assertTrue(split.entries.any { it.path == "tools.lsp" && !it.readOnly })
    }

    @Test
    fun fiveOrFewerHiddenToolsStayDirect() {
        assertNull(CodeModeCatalog.split(builtins + mcp(5)) { true })
        assertNotNull(CodeModeCatalog.split(builtins + mcp(6)) { true })
    }

    @Test
    fun entriesSkipDuplicatePaths() {
        val entries = CodeModeCatalog.entries(listOf(schema("mcp__a__x"), schema("mcp__a__x")), { true })
        assertEquals(1, entries.size)
    }

    @Test
    fun promptTextListsNamespacesAndStaysSmall() {
        val many = mcp(30, "github") + mcp(3, "my-server") + (1..40).flatMap { mcp(2, "server$it") }
        val entries = CodeModeCatalog.entries(many, { true })
        val text = CodeModeCatalog.promptText(entries)
        assertTrue(text.contains("execute"))
        assertTrue(text.contains("await tools.<namespace>.<tool>"))
        assertTrue(text.contains("search("))
        assertTrue(text.contains("- github (30): "))
        assertTrue(text.contains("(+22 more)"))
        assertTrue("prompt is ${text.length} chars", text.length <= 2_600)
    }

    @Test
    fun promptTextShowsAtMostEightNamesPerNamespace() {
        val text = CodeModeCatalog.promptText(CodeModeCatalog.entries(mcp(12), { true }))
        val line = text.lines().first { it.startsWith("- github") }
        assertEquals(8, line.substringAfter(": ").substringBefore(", ...").split(", ").size)
    }
}
