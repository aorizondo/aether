package com.aether.app.automation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeResultDecodeTest {
    @Test fun `nothing or null means no action`() {
        for (value in listOf(null, JsonNull)) {
            val decoded = CodeResultDecoder.decode(value)
            assertNull(decoded.error)
            assertFalse(decoded.hasState)
            assertFalse(decoded.done)
            assertNull(decoded.sendPrompt)
        }
    }

    @Test fun `state done and send are decoded`() {
        val decoded = CodeResultDecoder.decode(buildJsonObject {
            put("state", buildJsonObject { put("seen", 3) })
            put("done", true)
            put("send", buildJsonObject { put("prompt", "look at this") })
        })
        assertNull(decoded.error)
        assertTrue(decoded.hasState)
        assertEquals(buildJsonObject { put("seen", 3) }, decoded.state)
        assertTrue(decoded.done)
        assertEquals("look at this", decoded.sendPrompt)
    }

    @Test fun `an empty object is valid and changes nothing`() {
        val decoded = CodeResultDecoder.decode(buildJsonObject { })
        assertNull(decoded.error)
        assertFalse(decoded.hasState)
    }

    @Test fun `state null clears the stored state`() {
        val decoded = CodeResultDecoder.decode(buildJsonObject { put("state", JsonNull) })
        assertTrue(decoded.hasState)
        assertEquals(JsonNull, decoded.state)
    }

    @Test fun `extra keys are an error`() {
        val decoded = CodeResultDecoder.decode(buildJsonObject { put("state", 1); put("extra", 2) })
        assertNotNull(decoded.error)
        assertTrue(decoded.error!!.contains("extra"))
    }

    @Test fun `wrong types are an error`() {
        assertNotNull(CodeResultDecoder.decode(JsonPrimitive("text")).error)
        assertNotNull(CodeResultDecoder.decode(JsonPrimitive(5)).error)
        assertNotNull(CodeResultDecoder.decode(JsonArray(emptyList())).error)
        assertNotNull(CodeResultDecoder.decode(buildJsonObject { put("done", "yes") }).error)
        assertNotNull(CodeResultDecoder.decode(buildJsonObject { put("send", "hello") }).error)
        assertNotNull(CodeResultDecoder.decode(buildJsonObject { put("send", buildJsonObject { put("prompt", 5) }) }).error)
        assertNotNull(CodeResultDecoder.decode(buildJsonObject { put("send", buildJsonObject { put("prompt", " ") }) }).error)
        assertNotNull(CodeResultDecoder.decode(buildJsonObject { put("send", buildJsonObject { put("prompt", "x"); put("model", "y") }) }).error)
    }

    @Test fun `state larger than 64 KiB is an error`() {
        val big = CodeResultDecoder.decode(buildJsonObject { put("state", "x".repeat(CodeResultDecoder.MAX_STATE_BYTES + 1)) })
        assertNotNull(big.error)
        val fine = CodeResultDecoder.decode(buildJsonObject { put("state", "x".repeat(1000)) })
        assertNull(fine.error)
    }

    @Test fun `output is logs plus a short value and capped at 32 KiB`() {
        assertEquals("a\nb\nResult: 5", CodeResultDecoder.output("a\nb\n", JsonPrimitive(5)))
        assertEquals("Result: \"x\"", CodeResultDecoder.output("", JsonPrimitive("x")))
        assertEquals("only logs", CodeResultDecoder.output("only logs", null))
        val huge = CodeResultDecoder.output("l".repeat(100_000), JsonPrimitive("v"))
        assertEquals(CodeResultDecoder.MAX_OUTPUT_CHARS, huge.length)
    }
}
