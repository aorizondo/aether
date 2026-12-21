package com.aether.app.automation

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationCodecTest {
    private val legacy = """{"id":"a","title":"T","prompt":"p","projectId":"x","projectName":"X","schedule":"DAILY","hour":9,"minute":30,"unknownFromFuture":1}"""

    @Test fun `legacy json without new fields decodes with defaults`() {
        val decoded = AutomationCodec.decodeTasks("[$legacy]")
        assertTrue(decoded.corrupt.isEmpty())
        val task = decoded.tasks.single()
        assertEquals(AutomationSchedule.DAILY, task.schedule)
        assertNull(task.trigger)
        assertNull(task.action)
        assertNull(task.permissionMode)
        assertEquals(0, task.runCount)
        assertEquals("30 9 * * *", task.effectiveTrigger.cron)
    }

    @Test fun `new fields survive an encode and decode round trip`() {
        val task = AutomationTask(
            id = "n", title = "T", prompt = "p", projectId = "x", projectName = "X",
            trigger = AutomationTrigger(TriggerType.EVENT, server = "beeper", event = "message.received", args = buildJsonObject { put("chatID", "1") }),
            action = AutomationAction(ActionType.CODE, code = "return;", tools = listOf("tools.a.b")),
            lifecycle = AutomationLifecycle.PENDING_APPROVAL,
            source = AutomationSource(SourceKind.PLUGIN, plugin = "p", key = "plugin:global:p:1"),
            approval = AutomationApproval("abc", 5L),
            state = JsonPrimitive("kept"),
            runCount = 3, failures = 1, expiresAt = 99L, lastOutcome = FireOutcome.LATE, lastOutput = "out",
            timeoutMs = 1000L, permissionMode = "CONFIRM_RISKY", pendingWake = PendingWake("w", 1L, 2),
        )
        val decoded = AutomationCodec.decodeTasks(AutomationCodec.encodeTasks(listOf(task)))
        assertEquals(listOf(task), decoded.tasks)
        assertTrue(decoded.corrupt.isEmpty())
    }

    @Test fun `a corrupt element is kept aside and the rest load`() {
        val raw = """[$legacy,{"id":"bad","title":"no prompt"},"junk",{"id":"b","title":"T2","prompt":"q","projectId":"x","projectName":"X"}]"""
        val decoded = AutomationCodec.decodeTasks(raw)
        assertEquals(listOf("a", "b"), decoded.tasks.map { it.id })
        assertEquals(2, decoded.corrupt.size)
        assertTrue(decoded.corrupt[0].toString().contains("\"bad\""))
        assertEquals(decoded.corrupt, AutomationCodec.decodeCorrupt(AutomationCodec.encodeCorrupt(decoded.corrupt)))
    }

    @Test fun `unknown enum values are coerced to defaults instead of failing`() {
        val decoded = AutomationCodec.decodeTasks("""[{"id":"a","title":"T","prompt":"p","projectId":"x","projectName":"X","schedule":"WEEKLY","lastStatus":"???"}]""")
        assertTrue(decoded.corrupt.isEmpty())
        assertEquals(AutomationSchedule.MANUAL, decoded.tasks.single().schedule)
        assertEquals(AutomationStatus.IDLE, decoded.tasks.single().lastStatus)
    }

    @Test fun `unreadable text is preserved as one corrupt entry`() {
        val decoded = AutomationCodec.decodeTasks("{not json")
        assertTrue(decoded.tasks.isEmpty())
        assertEquals(listOf(JsonPrimitive("{not json")), decoded.corrupt)
        assertTrue(AutomationCodec.decodeTasks("""{"a":1}""").tasks.isEmpty())
        assertEquals(1, AutomationCodec.decodeTasks("""{"a":1}""").corrupt.size)
    }

    @Test fun `decoding a missing or broken corrupt list yields nothing`() {
        assertTrue(AutomationCodec.decodeCorrupt(null).isEmpty())
        assertTrue(AutomationCodec.decodeCorrupt("nope").isEmpty())
    }
}
