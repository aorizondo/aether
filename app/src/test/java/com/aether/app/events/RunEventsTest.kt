package com.aether.app.events

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunEventsTest {
    private fun run(
        completed: Boolean = true, cancelled: Boolean = false, goalPending: Boolean = false,
        automationRunId: String? = null, reason: String? = null, turnId: String? = null, automationTurnId: String? = null, title: String? = "Chat", promptId: String = "t1-user",
        isChat: Boolean = true, projectId: String? = "p1",
    ) = RunEvents.of(
        sessionId = "s1", projectId = projectId, chatTitle = title, isChat = isChat, mode = "ACT", initialPromptId = promptId,
        durationMs = 1500, tokens = 42, completed = completed, cancelled = cancelled, goalPending = goalPending,
        automationRunId = automationRunId, reason = reason, turnId = turnId, automationTurnId = automationTurnId,
    )

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    @Test fun `completed run is run finished at depth 0`() {
        val event = run()!!
        assertEquals(AppEvents.RUN_FINISHED, event.name)
        assertEquals(0, event.depth)
        assertEquals(0, event.data.getValue("depth").jsonPrimitive.int)
        assertEquals("s1", event.data.str("sessionId"))
        assertEquals("p1", event.data.str("projectId"))
        assertEquals("chat", event.data.str("kind"))
        assertEquals("ACT", event.data.str("mode"))
        assertEquals("user", event.data.str("origin"))
        assertEquals("1500", event.data.str("durationMs"))
        assertEquals("42", event.data.str("tokens"))
        assertFalse(event.data.containsKey("reason"))
    }

    @Test fun `failed run carries a capped redacted reason`() {
        val event = run(completed = false, reason = "boom " + "x".repeat(900))!!
        assertEquals(AppEvents.RUN_FAILED, event.name)
        assertTrue(event.data.str("reason").length <= RunEvents.MAX_REASON)
        assertTrue(event.data.str("reason").startsWith("boom"))
    }

    @Test fun `failed run without a reason says interrupted`() {
        assertEquals("Task interrupted", run(completed = false, reason = null)!!.data.str("reason"))
    }

    @Test fun `cancelled run emits nothing`() {
        assertNull(run(completed = false, cancelled = true))
    }

    @Test fun `R1 automation runs emit nothing`() {
        assertNull(run(automationRunId = "a1"))
        assertNull(run(completed = false, automationRunId = "a1", reason = "x"))
    }

    @Test fun `R1 holds for a subagent continuation of an automation turn`() {
        // The automation released the chat (automationRunId null) but the continuation keeps the turn.
        assertNull(run(turnId = "t1", automationTurnId = "t1"))
        assertNull(run(completed = false, turnId = "t1", automationTurnId = "t1", reason = "x"))
    }

    @Test fun `a later turn of the same chat emits again`() {
        assertEquals(AppEvents.RUN_FINISHED, run(turnId = "t2", automationTurnId = "t1")!!.name)
        assertEquals(AppEvents.RUN_FINISHED, run(turnId = "t2", automationTurnId = null)!!.name)
    }

    @Test fun `a goal that ended builds a finished or failed event`() {
        // The goal path calls of with goalPending false once the goal is met, blocked or at its limit.
        assertEquals(AppEvents.RUN_FINISHED, run(goalPending = false, completed = true)!!.name)
        val failed = run(completed = false, reason = "Goal needs you: x")!!
        assertEquals(AppEvents.RUN_FAILED, failed.name)
        assertTrue(failed.data.str("reason").startsWith("Goal needs you"))
        assertNull(run(completed = true, turnId = "t1", automationTurnId = "t1"))
    }

    @Test fun `a pending goal check emits nothing`() {
        assertNull(run(goalPending = true))
    }

    @Test fun `telegram origin and code kind`() {
        val event = run(promptId = "telegram-77", isChat = false)!!
        assertEquals("telegram", event.data.str("origin"))
        assertEquals("code", event.data.str("kind"))
    }

    @Test fun `title is cut and redacted`() {
        val event = run(title = "t".repeat(300))!!
        assertEquals(RunEvents.MAX_TITLE, event.data.str("chatTitle").length)
        val secret = run(title = "key sk-proj-" + "a1B2".repeat(20))!!
        assertFalse(secret.data.str("chatTitle").contains("a1B2a1B2"))
    }

    @Test fun `data never holds message or tool text`() {
        val keys = run(completed = false, reason = "r")!!.data.keys
        assertEquals(
            setOf("sessionId", "projectId", "chatTitle", "kind", "mode", "origin", "durationMs", "tokens", "reason", "depth"), keys)
    }

    @Test fun `missing project id is null not absent`() {
        assertTrue(run(projectId = null)!!.data.containsKey("projectId"))
        assertNotNull(run(projectId = null))
    }

    @Test fun `automation finished payload`() {
        val event = RunEvents.automationFinished("a1", "Title", "EVERY", "fired", "COMPLETED", "ok", "s9", null)
        assertEquals(AppEvents.AUTOMATION_FINISHED, event.name)
        assertEquals(1, event.depth)
        assertEquals("every", event.data.str("trigger"))
        assertEquals("FIRED", event.data.str("outcome"))
        assertEquals("s9", event.data.str("sessionId"))
        assertEquals(1, event.data.getValue("depth").jsonPrimitive.int)
    }

    @Test fun `automation finished without session omits it and caps text`() {
        val event = RunEvents.automationFinished("a1", "T".repeat(300), "manual", "FAILED", "FAILED", "m".repeat(900), null, null)
        assertFalse(event.data.containsKey("sessionId"))
        assertEquals(RunEvents.MAX_TITLE, event.data.str("title").length)
        assertEquals(RunEvents.MAX_REASON, event.data.str("message").length)
    }
}
