package com.aether.app.codemode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeSearchTest {
    private fun entry(namespace: String, tool: String, description: String, signature: String = "") =
        CodeToolEntry(
            path = CodeToolPath.render(listOf(namespace, tool)),
            name = "mcp__${namespace}__$tool",
            namespace = namespace,
            description = description,
            signature = signature,
            readOnly = false,
        )

    private val catalog = listOf(
        entry("github", "create_issue", "Create an issue in a repository", "tools.github.create_issue(args: { repo: string; title: string })"),
        entry("github", "list_issues", "List issues of a repository"),
        entry("github", "merge_pull_request", "Merge a pull request"),
        entry("slack", "post_message", "Post a message to a channel", "tools.slack.post_message(args: { channel: string; text: string })"),
        entry("my-server", "ping", "Health check"),
    )

    @Test
    fun exactPathReturnsOnlyThatItem() {
        val r = CodeModeSearch.search(catalog, "tools.github.create_issue", null)
        assertEquals(listOf("tools.github.create_issue"), r.items.map { it.path })
        assertEquals(0, r.remaining)
        assertNull(r.nextOffset)
    }

    @Test
    fun exactRegistryNameAndBracketPathMatch() {
        assertEquals("tools.slack.post_message", CodeModeSearch.search(catalog, "mcp__slack__post_message", null).items.single().path)
        assertEquals("""tools["my-server"].ping""", CodeModeSearch.search(catalog, """tools["my-server"].ping""", null).items.single().path)
    }

    @Test
    fun nameOutranksDescription() {
        val r = CodeModeSearch.search(catalog, "issue", null)
        assertEquals("tools.github.create_issue", r.items.first().path)
        assertTrue(r.items.map { it.path }.contains("tools.github.list_issues"))
    }

    @Test
    fun parameterNamesAreSearchable() {
        val r = CodeModeSearch.search(catalog, "channel", null)
        assertEquals("tools.slack.post_message", r.items.first().path)
    }

    @Test
    fun namespaceFilterExactAndPrefix() {
        assertEquals(3, CodeModeSearch.search(catalog, "", "github").items.size)
        assertEquals(3, CodeModeSearch.search(catalog, "", "git").items.size)
        assertEquals(0, CodeModeSearch.search(catalog, "", "gitlab").items.size)
        assertEquals(listOf("tools.github.create_issue", "tools.github.list_issues"),
            CodeModeSearch.search(catalog, "issue", "github").items.map { it.path }.sorted())
    }

    @Test
    fun emptyQueryListsByPath() {
        val r = CodeModeSearch.search(catalog, "", null)
        assertEquals(catalog.map { it.path }.sorted(), r.items.map { it.path })
    }

    @Test
    fun unmatchedQueryIsEmpty() {
        val r = CodeModeSearch.search(catalog, "zzzzqq", null)
        assertTrue(r.items.isEmpty())
        assertEquals(0, r.remaining)
        assertNull(r.nextOffset)
    }

    @Test
    fun paginationReportsRemainingAndNextOffset() {
        val first = CodeModeSearch.search(catalog, "", null, limit = 2, offset = 0)
        assertEquals(2, first.items.size)
        assertEquals(3, first.remaining)
        assertEquals(2, first.nextOffset)
        val last = CodeModeSearch.search(catalog, "", null, limit = 2, offset = 4)
        assertEquals(1, last.items.size)
        assertEquals(0, last.remaining)
        assertNull(last.nextOffset)
    }

    @Test
    fun tieBreakIsStableByPath() {
        val twins = listOf(entry("b", "same", "x"), entry("a", "same", "x"))
        val r = CodeModeSearch.search(twins, "same", null)
        assertEquals(listOf("tools.a.same", "tools.b.same"), r.items.map { it.path })
    }
}
