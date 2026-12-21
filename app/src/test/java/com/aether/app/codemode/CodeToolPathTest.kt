package com.aether.app.codemode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CodeToolPathTest {
    @Test
    fun identifiersUseDotNotation() {
        assertEquals("tools.github.create_issue", CodeToolPath.render(listOf("github", "create_issue")))
        assertEquals("tools", CodeToolPath.render(emptyList()))
    }

    @Test
    fun nonIdentifiersUseBrackets() {
        assertEquals("""tools["my-server"].x""", CodeToolPath.render(listOf("my-server", "x")))
        assertEquals("""tools["1a"]""", CodeToolPath.render(listOf("1a")))
    }

    @Test
    fun reservedWordsUseBrackets() {
        assertEquals("""tools.a["delete"]""", CodeToolPath.render(listOf("a", "delete")))
    }

    @Test
    fun bracketSegmentsAreJsonEscaped() {
        assertEquals("""tools["a\"b"]""", CodeToolPath.render(listOf("a\"b")))
    }

    @Test
    fun parseInvertsRender() {
        val samples = listOf(
            listOf("github", "create_issue"),
            listOf("my-server", "x"),
            listOf("a\"b", "c"),
            listOf("a", "delete"),
            emptyList(),
        )
        for (segments in samples) {
            assertEquals(segments, CodeToolPath.parse(CodeToolPath.render(segments)))
        }
    }

    @Test
    fun parseRejectsMalformedPaths() {
        assertNull(CodeToolPath.parse("github.x"))
        assertNull(CodeToolPath.parse("tools."))
        assertNull(CodeToolPath.parse("tools.a b"))
        assertNull(CodeToolPath.parse("""tools["a""""))
        assertNull(CodeToolPath.parse("tools[a]"))
        assertNull(CodeToolPath.parse("toolsx"))
    }

    @Test
    fun registryNamesSplitOnFirstSeparator() {
        assertEquals(listOf("a", "b"), CodeToolPath.forRegistryName("mcp__a__b"))
        assertEquals(listOf("a", "b__c"), CodeToolPath.forRegistryName("mcp__a__b__c"))
        assertEquals(listOf("lsp"), CodeToolPath.forRegistryName("lsp"))
        assertEquals(listOf("mcp__a"), CodeToolPath.forRegistryName("mcp__a"))
    }
}
