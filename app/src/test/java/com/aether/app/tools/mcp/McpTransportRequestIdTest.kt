package com.aether.app.tools.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpTransportRequestIdTest {

    @Test
    fun `a request yields its id`() {
        assertEquals("7", requestIdOf("""{"jsonrpc":"2.0","id":7,"method":"tools/call"}""").toString())
        assertEquals("\"a\"", requestIdOf("""{"jsonrpc":"2.0","id":"a","method":"ping"}""").toString())
    }

    @Test
    fun `a response we send never yields an id`() {
        assertNull(requestIdOf("""{"jsonrpc":"2.0","id":7,"result":{}}"""))
        assertNull(requestIdOf("""{"jsonrpc":"2.0","id":7,"error":{"code":-32601,"message":"x"}}"""))
    }

    @Test
    fun `notifications and garbage yield no id`() {
        assertNull(requestIdOf("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""))
        assertNull(requestIdOf("""{"jsonrpc":"2.0","id":null,"method":"x"}"""))
        assertNull(requestIdOf("not json"))
    }
}
