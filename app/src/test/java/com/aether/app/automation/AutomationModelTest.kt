package com.aether.app.automation

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationModelTest {
    private fun task(
        schedule: AutomationSchedule = AutomationSchedule.MANUAL,
        enabled: Boolean = true,
        action: AutomationAction? = null,
        permissionMode: String? = null,
    ) = AutomationTask(
        id = "t1", title = "T", prompt = "do it", projectId = "p", projectName = "P",
        schedule = schedule, scheduledAt = 1234L, hour = 7, minute = 5, enabled = enabled,
        action = action, permissionMode = permissionMode,
    )

    @Test fun `effective trigger derives from each legacy schedule`() {
        assertEquals(AutomationTrigger(TriggerType.MANUAL), task().effectiveTrigger)
        assertEquals(AutomationTrigger(TriggerType.AT, at = 1234L), task(AutomationSchedule.ONCE).effectiveTrigger)
        assertEquals(AutomationTrigger(TriggerType.EVERY, everyMinutes = 60), task(AutomationSchedule.HOURLY).effectiveTrigger)
        assertEquals(AutomationTrigger(TriggerType.CRON, cron = "5 7 * * *"), task(AutomationSchedule.DAILY).effectiveTrigger)
    }

    @Test fun `explicit trigger and action win over legacy fields`() {
        val trigger = AutomationTrigger(TriggerType.EVENT, server = "s", event = "e")
        val action = AutomationAction(ActionType.SHELL, command = "true")
        val t = task(AutomationSchedule.DAILY).copy(trigger = trigger, action = action)
        assertEquals(trigger, t.effectiveTrigger)
        assertEquals(action, t.effectiveAction)
    }

    @Test fun `effective action and lifecycle fall back to legacy fields`() {
        assertEquals(AutomationAction(ActionType.PROMPT, prompt = "do it"), task().effectiveAction)
        assertEquals(AutomationLifecycle.ACTIVE, task().effectiveLifecycle)
        assertEquals(AutomationLifecycle.PAUSED, task(enabled = false).effectiveLifecycle)
        assertEquals(AutomationLifecycle.PENDING_APPROVAL, task().copy(lifecycle = AutomationLifecycle.PENDING_APPROVAL).effectiveLifecycle)
    }

    private val code = AutomationAction(ActionType.CODE, code = "return;", tools = listOf("tools.a.b"))

    @Test fun `fingerprint is stable hex sha-256`() {
        val a = AutomationFingerprint.of(task(action = code))
        assertEquals(a, AutomationFingerprint.of(task(action = code)))
        assertTrue(Regex("[0-9a-f]{64}").matches(a))
        // Bookkeeping fields do not change what runs.
        assertEquals(a, AutomationFingerprint.of(task(action = code).copy(runCount = 4, lastMessage = "x", title = "Other")))
    }

    @Test fun `fingerprint ignores json key order of args`() {
        val one = code.copy(args = buildJsonObject { put("a", 1); put("b", 2) })
        val two = code.copy(args = buildJsonObject { put("b", 2); put("a", 1) })
        assertEquals(AutomationFingerprint.of(task(action = one)), AutomationFingerprint.of(task(action = two)))
    }

    @Test fun `fingerprint reacts to what runs`() {
        val base = AutomationFingerprint.of(task(action = code))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code.copy(code = "return 1;"))))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code.copy(tools = listOf("tools.a.c")))))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code, permissionMode = "FULL_ACCESS")))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code).copy(projectId = "q")))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code).copy(targetSessionId = "s")))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code).copy(model = "m")))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code).copy(providerId = "p")))
        assertNotEquals(base, AutomationFingerprint.of(task(action = code).copy(trigger = AutomationTrigger(TriggerType.EVERY, everyMinutes = 30))))
    }

    @Test fun `stricter permission mode follows the documented order`() {
        assertEquals("CONFIRM_ALL", stricterPermissionMode("CONFIRM_ALL", "FULL_ACCESS"))
        assertEquals("CONFIRM_ALL", stricterPermissionMode("FULL_AUTO", "CONFIRM_ALL"))
        assertEquals("CONFIRM_RISKY", stricterPermissionMode("CONFIRM_RISKY", "FULL_AUTO"))
        assertEquals("FULL_AUTO", stricterPermissionMode("FULL_ACCESS", "FULL_AUTO"))
        assertEquals("FULL_ACCESS", stricterPermissionMode("FULL_ACCESS", "FULL_ACCESS"))
        assertEquals("FULL_AUTO", stricterPermissionMode(null, "FULL_AUTO"))
        assertEquals("FULL_AUTO", stricterPermissionMode("FULL_AUTO", null))
        assertNull(stricterPermissionMode(null, null))
    }
}
