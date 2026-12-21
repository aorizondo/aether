package com.aether.app.tools.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpEraProbeTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private val config = McpServerConfig(name = "s", type = "http", url = "https://x.test/mcp")

    @Test
    fun `discover result with events extension is modern with events`() {
        val verdict = McpEraProbe.classifyDiscover(
            obj("""{"resultType":"complete","supportedVersions":["2026-07-28"],"capabilities":{"extensions":{"io.modelcontextprotocol/events":{}}}}"""),
        )
        assertEquals(EraVerdict.Modern(true), verdict)
    }

    @Test
    fun `discover result without the extension is modern without events`() {
        val verdict = McpEraProbe.classifyDiscover(obj("""{"supportedVersions":["2026-07-28"],"capabilities":{"tools":{}}}"""))
        assertEquals(EraVerdict.Modern(false), verdict)
    }

    @Test
    fun `a result that is not a discover result is legacy`() {
        assertEquals(EraVerdict.Legacy, McpEraProbe.classifyDiscover(obj("""{"foo":1}""")))
    }

    @Test
    fun `modern errors are modern over both transports`() {
        for (code in listOf(-32022, -32021, -32020)) {
            val e = McpRpcException(code, "x")
            assertEquals(EraVerdict.Modern(false), McpEraProbe.classifyFailure(e, remote = true))
            assertEquals(EraVerdict.Modern(false), McpEraProbe.classifyFailure(e, remote = false))
        }
    }

    @Test
    fun `stdio json rpc errors and a process exit are legacy`() {
        assertEquals(EraVerdict.Legacy, McpEraProbe.classifyFailure(McpRpcException(-32601, "nope"), false))
        assertEquals(EraVerdict.Legacy, McpEraProbe.classifyFailure(McpProcessExitedException("eof"), false))
    }

    @Test
    fun `stdio timeouts and io errors are no evidence`() {
        val timeout = McpEraProbe.classifyFailure(McpTimeoutException("t"), false)
        assertTrue(timeout is EraVerdict.Unknown && timeout.timedOut)
        val io = McpEraProbe.classifyFailure(java.io.IOException("broken pipe"), false)
        assertTrue(io is EraVerdict.Unknown && !io.timedOut)
    }

    @Test
    fun `a stdio exit before any output counts like a timeout`() {
        val verdict = McpEraProbe.classifyFailure(McpProcessStartupException("exit 127"), false)
        assertTrue(verdict is EraVerdict.Unknown && verdict.timedOut)
    }

    @Test
    fun `a 401 is unknown and carries the auth exception`() {
        val auth = McpAuthRequiredException("https://x.test/meta", "auth")
        val verdict = McpEraProbe.classifyFailure(auth, remote = true) as EraVerdict.Unknown
        assertTrue(verdict.auth === auth)
    }

    @Test
    fun `three consecutive stdio timeouts cache a legacy verdict for one hour only`() = runBlocking {
        var now = 1_000L
        val probe = McpEraProbe(MemoryEraCache()) { now }
        var calls = 0
        val timeout = EraVerdict.Unknown("slow", timedOut = true)
        assertEquals(timeout, probe.verdict(config) { calls++; timeout })
        assertEquals(timeout, probe.verdict(config) { calls++; timeout })
        assertNull(probe.cached(config))
        assertEquals(EraVerdict.Legacy, probe.verdict(config) { calls++; timeout })
        assertEquals(3, calls)
        // Cached now: no further probe.
        assertEquals(EraVerdict.Legacy, probe.verdict(config) { calls++; EraVerdict.Modern(true) })
        assertEquals(3, calls)
        now += McpEraProbe.SHORT_TTL_MS - 1
        assertEquals(EraVerdict.Legacy, probe.cached(config))
        now += 1
        assertNull(probe.cached(config))
    }

    @Test
    fun `a successful probe resets the timeout count`() = runBlocking {
        val probe = McpEraProbe(MemoryEraCache()) { 1_000L }
        val timeout = EraVerdict.Unknown("slow", timedOut = true)
        probe.verdict(config) { timeout }
        probe.verdict(config) { timeout }
        probe.verdict(config) { EraVerdict.Unknown("other") }
        probe.verdict(config) { timeout }
        probe.verdict(config) { timeout }
        assertNull(probe.cached(config))
    }

    @Test
    fun `the stdio probe waits longer than the http probe`() {
        assertTrue(McpEraProbe.STDIO_TIMEOUT_MS >= 45_000L)
        assertTrue(McpEraProbe.STDIO_TIMEOUT_MS > McpEraProbe.HTTP_TIMEOUT_MS)
    }

    @Test
    fun `http 400 404 405 without a modern error are legacy`() {
        for (status in listOf(400, 404, 405)) {
            assertEquals(EraVerdict.Legacy, McpEraProbe.classifyFailure(McpHttpException(status, "x"), true))
            assertEquals(EraVerdict.Legacy, McpEraProbe.classifyFailure(McpRpcException(-32600, "x", null, status), true))
        }
        assertEquals(EraVerdict.Legacy, McpEraProbe.classifyFailure(McpRpcException(-32601, "x", null, 200), true))
    }

    @Test
    fun `auth server errors and network problems are not era evidence`() {
        listOf<Throwable>(
            McpHttpException(401, "x"), McpHttpException(403, "x"), McpHttpException(500, "x"), McpHttpException(503, "x"),
            McpRpcException(-32603, "x", null, 500),
            McpAuthRequiredException(null, "auth"),
            McpTimeoutException("t"),
            java.io.IOException("unreachable"),
        ).forEach {
            assertTrue(it.toString(), McpEraProbe.classifyFailure(it, remote = true) is EraVerdict.Unknown)
        }
    }

    @Test
    fun `verdicts are cached for 24 hours but unknown is not`() = runBlocking {
        var now = 1_000L
        val probe = McpEraProbe(MemoryEraCache()) { now }
        var calls = 0
        val first = probe.verdict(config) { calls++; EraVerdict.Modern(true) }
        val second = probe.verdict(config) { calls++; EraVerdict.Legacy }
        assertEquals(EraVerdict.Modern(true), first)
        assertEquals(EraVerdict.Modern(true), second)
        assertEquals(1, calls)
        now += McpEraProbe.TTL_MS - 1
        assertEquals(EraVerdict.Modern(true), probe.cached(config))
        now += 1
        assertNull(probe.cached(config))
        assertEquals(EraVerdict.Legacy, probe.verdict(config) { calls++; EraVerdict.Legacy })
        assertEquals(2, calls)

        val other = config.copy(name = "other")
        probe.verdict(other) { calls++; EraVerdict.Unknown("boom") }
        probe.verdict(other) { calls++; EraVerdict.Unknown("boom") }
        assertEquals(4, calls)
    }

    @Test
    fun `config hash changes with the server definition`() {
        assertNotEquals(McpEraProbe.configHash(config), McpEraProbe.configHash(config.copy(url = "https://y.test/mcp")))
        assertNotEquals(McpEraProbe.configHash(config), McpEraProbe.configHash(config.copy(headers = mapOf("A" to "b"))))
        assertEquals(McpEraProbe.configHash(config), McpEraProbe.configHash(config.copy()))
    }

    @Test
    fun `encoded verdicts round trip and expire`() {
        val raw = McpEraProbe.encode(EraVerdict.Modern(false), 10)
        assertEquals(EraVerdict.Modern(false), McpEraProbe.decode(raw, 10))
        assertNull(McpEraProbe.decode(raw, 10 + McpEraProbe.TTL_MS))
        assertNull(McpEraProbe.decode("garbage", 10))
    }
}
