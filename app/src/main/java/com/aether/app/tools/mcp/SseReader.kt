package com.aether.app.tools.mcp

import okio.BufferedSource

/** One dispatched Server-Sent Event. [data] is the `data:` lines joined with "\n". */
data class SseEvent(val event: String?, val data: String, val id: String?)

/**
 * Incremental Server-Sent Events parser. Feed it one line at a time (without
 * the line terminator); a blank line dispatches the event collected so far.
 * Comment lines (starting with `:`) and unknown fields are ignored, and blocks
 * without any `data:` line are not dispatched.
 */
class SseParser(private val maxEventChars: Int = MAX_MESSAGE_BYTES) {

    private var event: String? = null
    private var id: String? = null
    private val data = StringBuilder()
    private var hasData = false

    /** Last valid `retry:` value in milliseconds, if the server sent one. */
    var retryMs: Long? = null
        private set

    /** Returns the completed event when [line] is the blank line that ends one, else null. */
    fun feed(line: String): SseEvent? {
        val l = line.removeSuffix("\r")
        if (l.isEmpty()) return flush()
        if (l.startsWith(":")) return null
        val colon = l.indexOf(':')
        val field = if (colon < 0) l else l.substring(0, colon)
        var value = if (colon < 0) "" else l.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> event = value
            "data" -> {
                if (data.length + value.length + 1 > maxEventChars) {
                    throw McpMessageTooLargeException("SSE event longer than $maxEventChars characters")
                }
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
            "id" -> if (!value.contains('\u0000')) id = value
            "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) {
                retryMs = value.toLongOrNull() ?: retryMs
            }
        }
        return null
    }

    /** Dispatches whatever is buffered (end of stream without a trailing blank line). */
    fun flush(): SseEvent? {
        val out = if (hasData) SseEvent(event, data.toString(), id) else null
        event = null
        id = null
        data.setLength(0)
        hasData = false
        return out
    }
}

object SseReader {

    /**
     * Blocking: reads [source] line by line until exhaustion and calls
     * [onEvent] as soon as each event completes. A final event without a
     * trailing blank line is still delivered. Does not close [source]. A line or
     * event over [maxBytes] fails with [McpMessageTooLargeException].
     */
    fun read(source: BufferedSource, maxBytes: Int = MAX_MESSAGE_BYTES, onEvent: (SseEvent) -> Unit) {
        val parser = SseParser(maxBytes)
        while (true) {
            val line = readLine(source, maxBytes) ?: break
            parser.feed(line)?.let(onEvent)
        }
        parser.flush()?.let(onEvent)
    }

    /** Like readUtf8Line, but a line longer than [max] bytes throws instead of growing without limit. */
    private fun readLine(source: BufferedSource, max: Int): String? {
        val end = source.indexOf('\n'.code.toByte(), 0, max.toLong() + 1)
        if (end >= 0) {
            val line = source.readUtf8(end)
            source.skip(1)
            return line
        }
        if (source.request(max.toLong() + 1)) {
            throw McpMessageTooLargeException("SSE line longer than $max bytes")
        }
        // End of stream without a final newline: whatever is left is the last line.
        return if (source.exhausted()) null else source.readUtf8()
    }
}
