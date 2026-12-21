package com.aether.app.codemode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSignatureTest {
    private fun schema(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    private fun render(text: String) = ToolSignature.render("tools.x.y", schema(text))

    @Test
    fun missingSchemaIsEmptyObject() {
        assertEquals("tools.x.y(args: {}): Promise<unknown>", ToolSignature.render("tools.x.y", null))
    }

    @Test
    fun requiredAndOptionalProperties() {
        val out = ToolSignature.render(
            "tools.github.create_issue",
            schema(
                """{"type":"object","properties":{"repo":{"type":"string"},"title":{"type":"string"},
                "body":{"type":"string"},"labels":{"type":"array","items":{"type":"string"}}},
                "required":["repo","title"]}""",
            ),
        )
        assertEquals(
            "tools.github.create_issue(args: { repo: string; title: string; body?: string; labels?: string[] }): Promise<unknown>",
            out,
        )
    }

    @Test
    fun numericAndPrimitiveTypes() {
        assertEquals(
            "tools.x.y(args: { a: number; b: number; c: boolean; d: null }): Promise<unknown>",
            render(
                """{"type":"object","properties":{"a":{"type":"number"},"b":{"type":"integer"},
                "c":{"type":"boolean"},"d":{"type":"null"}},"required":["a","b","c","d"]}""",
            ),
        )
    }

    @Test
    fun enumAndConstBecomeLiteralUnions() {
        assertEquals(
            """tools.x.y(args: { m: "a" | "b" | 3; k: "fixed" }): Promise<unknown>""",
            render(
                """{"type":"object","properties":{"m":{"enum":["a","b",3]},"k":{"const":"fixed"}},
                "required":["m","k"]}""",
            ),
        )
    }

    @Test
    fun unionsAndArraysOfUnions() {
        assertEquals(
            "tools.x.y(args: { a?: string | number; b?: (string | number)[] }): Promise<unknown>",
            render(
                """{"type":"object","properties":{"a":{"anyOf":[{"type":"string"},{"type":"number"}]},
                "b":{"type":"array","items":{"oneOf":[{"type":"string"},{"type":"integer"}]}}}}""",
            ),
        )
    }

    @Test
    fun typeArrayIsUnion() {
        assertEquals(
            "tools.x.y(args: { a?: string | null }): Promise<unknown>",
            render("""{"type":"object","properties":{"a":{"type":["string","null"]}}}"""),
        )
    }

    @Test
    fun additionalPropertiesBecomeRecordOrIndexSignature() {
        assertEquals(
            "tools.x.y(args: Record<string, number>): Promise<unknown>",
            render("""{"type":"object","additionalProperties":{"type":"integer"}}"""),
        )
        assertEquals(
            "tools.x.y(args: { a?: string; [key: string]: unknown }): Promise<unknown>",
            render("""{"type":"object","properties":{"a":{"type":"string"}},"additionalProperties":true}"""),
        )
    }

    @Test
    fun nestedObjects() {
        assertEquals(
            "tools.x.y(args: { o: { n?: number } }): Promise<unknown>",
            render(
                """{"type":"object","properties":{"o":{"type":"object","properties":{"n":{"type":"number"}}}},
                "required":["o"]}""",
            ),
        )
    }

    @Test
    fun depthIsCappedAtUnknown() {
        var inner = """{"type":"string"}"""
        repeat(12) { inner = """{"type":"object","properties":{"a":$inner}}""" }
        val out = render(inner)
        assertTrue(out, out.contains("a?: unknown"))
        assertTrue(out, !out.contains("string"))
    }

    @Test
    fun propertyDescriptionsBecomeComments() {
        val out = render(
            """{"type":"object","properties":{"a":{"type":"string","description":"The  A\nvalue"}},"required":["a"]}""",
        )
        assertEquals("tools.x.y(args: {\n  /** The A value */\n  a: string;\n}): Promise<unknown>", out)
    }

    @Test
    fun longDescriptionsAreTruncated() {
        val long = "w".repeat(300)
        val out = render("""{"type":"object","properties":{"a":{"type":"string","description":"$long"}}}""")
        val comment = out.lines().first { it.contains("/**") }.trim()
        assertTrue(comment, comment.length <= 120 + 8)
        assertTrue(comment, comment.contains("..."))
    }

    @Test
    fun oddPropertyNamesAreQuoted() {
        assertEquals(
            """tools.x.y(args: { "a-b"?: string }): Promise<unknown>""",
            render("""{"type":"object","properties":{"a-b":{"type":"string"}}}"""),
        )
    }

    @Test
    fun toolDescriptionIsLeadingComment() {
        val out = ToolSignature.render("tools.x.y", null, "Does a thing")
        assertEquals("/** Does a thing */\ntools.x.y(args: {}): Promise<unknown>", out)
    }
}
