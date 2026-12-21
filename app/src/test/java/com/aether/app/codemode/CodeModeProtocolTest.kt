package com.aether.app.codemode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeProtocolTest {
    private val input = JsonObject(mapOf("state" to JsonObject(mapOf("n" to JsonPrimitive(1))), "now" to JsonPrimitive("t")))

    @Test
    fun inputGlobalsAreDeclaredOutsideTheUserFunction() {
        val text = CodeModeProtocol.program("const state = input.state ?? {};\nreturn state;", input)
        val outer = text.indexOf("const state = input[")
        val inner = text.indexOf("(async () => {")
        val user = text.indexOf("const state = input.state")
        assertTrue(outer in 0 until inner)
        assertTrue(inner < user)
        // The convenience declarations are not in the same scope as the user code.
        assertEquals(1, Regex("const state = input\\[").findAll(text).count())
    }

    @Test
    fun inputIsInsertedThroughJsonParse() {
        val hostile = JsonObject(mapOf("__proto__" to JsonObject(mapOf("x" to JsonPrimitive(1)))))
        val text = CodeModeProtocol.program("return 1;", hostile)
        assertTrue(text.contains("const input = JSON.parse(\""))
        assertFalse(text.contains("const input = {"))
    }

    @Test
    fun objectResultsAreInsertedThroughJsonParse() {
        val literal = CodeModeProtocol.resultLiteral("{\"__proto__\":{\"x\":1}}", 1000)
        assertTrue(literal.startsWith("__j(\""))
        assertEquals(CodeModeProtocol.stringLiteral("plain"), CodeModeProtocol.resultLiteral("plain", 1000))
    }

    @Test
    fun capsStayWellUnderBinderLimit() {
        assertTrue(CodeModeProtocol.ARGS_MAX_CHARS <= 100_000)
        assertTrue(CodeModeProtocol.VALUE_MAX_CHARS <= 100_000)
        assertTrue(CodeModeProtocol.BATCH_MAX_CHARS <= 100_000)
        assertEquals(128 * 1024, CodeModeProtocol.INPUT_MAX_CHARS)
    }

    @Test
    fun decodesDoneAndCalls() {
        val done = CodeModeProtocol.decodePump("{\"done\":{\"value\":3},\"logs\":\"hi\"}")
        assertTrue(done is PumpMessage.Done)
        val calls = CodeModeProtocol.decodePump("{\"calls\":[{\"id\":1,\"path\":\"tools.a.b\",\"args\":{}}]}") as PumpMessage.Calls
        assertEquals(1, calls.calls.size)
        assertTrue(JsonArray(emptyList()).isEmpty())
    }

    @Test
    fun oversizedEventDataBecomesAMarker() {
        val big = JsonObject(mapOf(
            "state" to JsonPrimitive("s"),
            "event" to JsonObject(mapOf("type" to JsonPrimitive("x"), "data" to JsonPrimitive("d".repeat(200_000)))),
        ))
        val fitted = CodeModeProtocol.fitInput(big)!!
        val data = (fitted["event"] as JsonObject)["data"] as JsonObject
        assertEquals(JsonPrimitive(true), data["truncated"])
        assertEquals(CodeModeProtocol.EVENT_PREVIEW_CHARS.toLong() + 2, ((data["preview"] as JsonPrimitive).content.length + 2).toLong())
        assertEquals(input, CodeModeProtocol.fitInput(input))
    }

    @Test
    fun inputStillTooBigWithoutEventDataFails() {
        val big = JsonObject(mapOf("state" to JsonPrimitive("s".repeat(200_000))))
        assertEquals(null, CodeModeProtocol.fitInput(big))
    }

    @Test
    fun lenientToolOutputFallsBackToTheStringInJs() {
        // kotlinx accepts NaN; the generated code goes through __j, which falls back to the text.
        val literal = CodeModeProtocol.resultLiteral("{\"a\":NaN}", 1000)
        assertTrue(literal.startsWith("__j("))
        assertTrue(CodeModeProtocol.prelude(CodeLimits()).contains("function __j(t)"))
    }
}
