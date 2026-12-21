package com.aether.app.tools.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class McpModernClientTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `meta carries version capabilities and client info and keeps params`() {
        val out = ModernProtocol.withMeta(buildJsonObject { put("name", "x") })
        assertEquals("x", out["name"]!!.jsonPrimitive.content)
        val meta = out["_meta"]!!.jsonObject
        assertEquals("2026-07-28", meta["io.modelcontextprotocol/protocolVersion"]!!.jsonPrimitive.content)
        assertTrue(
            meta["io.modelcontextprotocol/clientCapabilities"]!!.jsonObject["extensions"]!!.jsonObject
                .containsKey("io.modelcontextprotocol/events"),
        )
        assertEquals("Aether", meta["io.modelcontextprotocol/clientInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `meta keeps caller keys but protocol keys win`() {
        val params = buildJsonObject {
            putJsonObject("_meta") {
                put("custom", "1")
                put("io.modelcontextprotocol/protocolVersion", "old")
            }
        }
        val meta = ModernProtocol.withMeta(params, "2026-07-28")["_meta"]!!.jsonObject
        assertEquals("1", meta["custom"]!!.jsonPrimitive.content)
        assertEquals("2026-07-28", meta["io.modelcontextprotocol/protocolVersion"]!!.jsonPrimitive.content)
    }

    @Test
    fun `request line is a json rpc request`() {
        val line = obj(ModernProtocol.requestLine(7, "events/list", ModernProtocol.withMeta(null)))
        assertEquals("2.0", line["jsonrpc"]!!.jsonPrimitive.content)
        assertEquals("7", line["id"]!!.jsonPrimitive.content)
        assertEquals("events/list", line["method"]!!.jsonPrimitive.content)
        assertTrue(line["params"]!!.jsonObject.containsKey("_meta"))
    }

    @Test
    fun `headers name the method and the event for streams only`() {
        val stream = ModernProtocol.headersFor("events/stream", buildJsonObject { put("name", "message.received") })
        assertEquals("2026-07-28", stream["MCP-Protocol-Version"])
        assertEquals("events/stream", stream["Mcp-Method"])
        assertEquals("message.received", stream["Mcp-Name"])
        val list = ModernProtocol.headersFor("events/list", buildJsonObject { put("name", "ignored") })
        assertEquals("events/list", list["Mcp-Method"])
        assertNull(list["Mcp-Name"])
    }

    @Test
    fun `retry version needs a listed modern version other than the current one`() {
        // Only versions this client implements are retried, never a newer one it cannot speak.
        assertNull(ModernProtocol.retryVersion("2026-07-28", listOf("2025-06-18", "2026-09-01", "2026-07-28")))
        assertEquals("2026-07-28", ModernProtocol.retryVersion("2026-09-01", listOf("2025-06-18", "2026-09-01", "2026-07-28")))
        assertNull(ModernProtocol.retryVersion("2026-07-28", listOf("2025-06-18", "2026-07-28")))
        assertEquals(
            listOf("a", "b"),
            ModernProtocol.supportedVersionsOf(obj("""{"supported":["a","b"]}""")),
        )
        assertTrue(ModernProtocol.supportedVersionsOf(null).isEmpty())
    }

    @Test
    fun `result handling accepts complete and missing result types`() {
        val result = ModernProtocol.resultOf(obj("""{"result":{"resultType":"complete","a":1}}"""), "m")
        assertEquals("1", result["a"]!!.jsonPrimitive.content)
        assertTrue(ModernProtocol.resultOf(obj("""{"result":{}}"""), "m").isEmpty())
    }

    @Test
    fun `result handling throws for errors and input required`() {
        try {
            ModernProtocol.resultOf(obj("""{"error":{"code":-32023,"message":"nope","data":{"k":1}}}"""), "m")
            fail("expected error")
        } catch (e: McpRpcException) {
            assertEquals(-32023, e.code)
            assertEquals("nope", e.message)
            assertFalse(e.data == null)
        }
        try {
            ModernProtocol.resultOf(obj("""{"result":{"resultType":"input_required"}}"""), "m")
            fail("expected input_required failure")
        } catch (e: McpRpcException) {
            assertTrue(e.message!!.contains("input_required"))
        }
    }

    @Test
    fun `bounded line reader splits lines and rejects oversized ones`() {
        val reader = java.io.StringReader("one\r\ntwo\nlast")
        assertEquals("one", readBoundedLine(reader, 10))
        assertEquals("two", readBoundedLine(reader, 10))
        assertEquals("last", readBoundedLine(reader, 10))
        assertNull(readBoundedLine(reader, 10))
        assertEquals("12345", readBoundedLine(java.io.StringReader("12345\n"), 5))
        try {
            readBoundedLine(java.io.StringReader("123456\n"), 5)
            fail("expected McpMessageTooLargeException")
        } catch (e: McpMessageTooLargeException) {
            // expected
        }
    }
}
