package com.aether.app.tools.mcp

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseReaderTest {

    private fun read(text: String): List<SseEvent> {
        val out = mutableListOf<SseEvent>()
        SseReader.read(Buffer().writeUtf8(text)) { out += it }
        return out
    }

    @Test
    fun `parser dispatches on a blank line with event data and id`() {
        val p = SseParser()
        assertNull(p.feed("event: message"))
        assertNull(p.feed("id: 7"))
        assertNull(p.feed("data: {\"a\":1}"))
        assertEquals(SseEvent("message", "{\"a\":1}", "7"), p.feed(""))
        // State is reset after dispatch.
        assertNull(p.feed(""))
    }

    @Test
    fun `comments and keep-alives are ignored`() {
        val events = read(": keep-alive\n\n:another\ndata: x\n\n")
        assertEquals(listOf(SseEvent(null, "x", null)), events)
    }

    @Test
    fun `multi-line data is joined with newlines`() {
        val events = read("data: one\ndata: two\ndata:three\n\n")
        assertEquals(listOf(SseEvent(null, "one\ntwo\nthree", null)), events)
    }

    @Test
    fun `only one leading space is stripped`() {
        assertEquals("  x", read("data:   x\n\n").single().data)
    }

    @Test
    fun `crlf line endings work`() {
        val events = read("event: endpoint\r\ndata: /messages\r\n\r\ndata: b\r\n\r\n")
        assertEquals(
            listOf(SseEvent("endpoint", "/messages", null), SseEvent(null, "b", null)),
            events,
        )
    }

    @Test
    fun `a final event without a trailing blank line is delivered`() {
        val events = read("data: a\n\ndata: tail")
        assertEquals(listOf("a", "tail"), events.map { it.data })
    }

    @Test
    fun `blocks without data are not dispatched and retry is recorded`() {
        val p = SseParser()
        assertNull(p.feed("event: ping"))
        assertNull(p.feed("retry: 2500"))
        assertNull(p.feed(""))
        assertEquals(2500L, p.retryMs)
    }

    @Test
    fun `events are emitted incrementally`() {
        val parser = SseParser()
        val first = listOf("data: 1", "").mapNotNull { parser.feed(it) }
        assertEquals(listOf("1"), first.map { it.data })
    }

    @Test
    fun `a line over the cap fails the stream`() {
        val text = "data: " + "x".repeat(50) + "\n\n"
        try {
            SseReader.read(Buffer().writeUtf8(text), 20) { }
            org.junit.Assert.fail("expected McpMessageTooLargeException")
        } catch (e: McpMessageTooLargeException) {
            // expected
        }
    }

    @Test
    fun `an event over the cap fails even when its lines are short`() {
        val text = (1..10).joinToString("") { "data: 0123456789\n" } + "\n"
        try {
            SseReader.read(Buffer().writeUtf8(text), 64) { }
            org.junit.Assert.fail("expected McpMessageTooLargeException")
        } catch (e: McpMessageTooLargeException) {
            // expected
        }
    }

    @Test
    fun `lines and events within the cap still parse`() {
        val out = mutableListOf<SseEvent>()
        SseReader.read(Buffer().writeUtf8("data: 12345678\n\ndata: tail"), 14) { out += it }
        assertEquals(listOf("12345678", "tail"), out.map { it.data })
    }
}
