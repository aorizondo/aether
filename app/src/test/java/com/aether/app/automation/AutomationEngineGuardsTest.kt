package com.aether.app.automation

import com.aether.app.agent.PermissionMode
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationEngineGuardsTest {
    private fun task(
        source: SourceKind? = null,
        trigger: AutomationTrigger? = null,
        action: AutomationAction? = null,
        permissionMode: String? = null,
        approval: AutomationApproval? = null,
    ) = AutomationTask(
        id = "t1", title = "T", prompt = "do it", projectId = "p", projectName = "P",
        trigger = trigger, action = action, permissionMode = permissionMode, approval = approval,
        source = source?.let { AutomationSource(kind = it) },
    )

    @Test fun `unattended mode is capped for plugin and event automations`() {
        assertEquals(PermissionMode.CONFIRM_RISKY, unattendedPermissionMode("FULL_ACCESS", task(source = SourceKind.PLUGIN)))
        val event = AutomationTrigger(TriggerType.EVENT, server = "s", event = "e")
        assertEquals(PermissionMode.CONFIRM_RISKY, unattendedPermissionMode("FULL_AUTO", task(trigger = event)))
    }

    @Test fun `unattended mode never loosens the app setting`() {
        assertEquals(PermissionMode.CONFIRM_ALL, unattendedPermissionMode("CONFIRM_ALL", task(permissionMode = "FULL_ACCESS")))
        assertEquals(PermissionMode.CONFIRM_ALL, unattendedPermissionMode("CONFIRM_ALL", task(source = SourceKind.PLUGIN)))
    }

    @Test fun `a user automation follows its own mode or the app setting`() {
        assertEquals(PermissionMode.FULL_ACCESS, unattendedPermissionMode("FULL_ACCESS", task()))
        assertEquals(PermissionMode.FULL_AUTO, unattendedPermissionMode("FULL_ACCESS", task(permissionMode = "FULL_AUTO")))
    }

    @Test fun `unknown mode names count as the strictest`() {
        assertEquals(PermissionMode.CONFIRM_ALL, unattendedPermissionMode("nonsense", task()))
        assertEquals(PermissionMode.CONFIRM_ALL, unattendedPermissionMode(null, task(permissionMode = "nonsense")))
    }

    @Test fun `a finished occurrence is skipped on entry`() {
        assertTrue(occurrenceFinished("123", "123"))
        assertFalse(occurrenceFinished("122", "123"))
        assertFalse(occurrenceFinished(null, "123"))
    }

    @Test fun `legacy stamping happens once and never undoes a decline`() {
        val approval = AutomationApproval("fp", 1L)
        assertTrue(needsLegacyApprovalStamp(task(), alreadyStamped = false))
        assertFalse(needsLegacyApprovalStamp(task(), alreadyStamped = true))
        assertFalse(needsLegacyApprovalStamp(task(approval = approval), alreadyStamped = false))
        assertFalse(needsLegacyApprovalStamp(task(source = SourceKind.PLUGIN), alreadyStamped = false))
    }

    @Test fun `prompt actions need a model and code actions do not`() {
        assertTrue(task().needsModel())
        assertFalse(task(action = AutomationAction(ActionType.CODE, code = "1")).needsModel())
        assertFalse(task(action = AutomationAction(ActionType.SHELL, command = "ls")).needsModel())
        assertTrue(task(action = AutomationAction(ActionType.SHELL, command = "ls", prompt = "p")).needsModel())
    }

    @Test fun `headless tools block the settings change tool`() {
        assertTrue(HeadlessTools.alwaysBlocked(com.aether.app.tools.AppSettingsChangeTool.NAME))
    }

    private val zone = ZoneId.of("UTC")
    private val from = ZonedDateTime.of(2026, 1, 5, 10, 0, 0, 0, zone)

    @Test fun `cron faster than 15 minutes is rejected with the gap`() {
        val message = AutomationSpec.cronTooFrequent(CronExpression.parse("*/5 * * * *"), zone, from)
        assertNotNull(message)
        assertTrue(message!!.contains("5 minutes"))
        assertNotNull(AutomationSpec.cronTooFrequent(CronExpression.parse("0,10 * * * *"), zone, from))
        assertNotNull(AutomationSpec.cronTooFrequent(CronExpression.parse("* * * * *"), zone, from))
    }

    @Test fun `cron of 15 minutes or slower is accepted`() {
        assertNull(AutomationSpec.cronTooFrequent(CronExpression.parse("*/15 * * * *"), zone, from))
        assertNull(AutomationSpec.cronTooFrequent(CronExpression.parse("0 9 * * *"), zone, from))
        assertNull(AutomationSpec.cronTooFrequent(CronExpression.parse("0 9 * * 1-5"), zone, from))
    }

    @Test fun `wake backoff grows from one minute and caps at one hour`() {
        assertEquals(60_000L, WakeText.backoffMs(0))
        assertEquals(240_000L, WakeText.backoffMs(2))
        assertEquals(60 * 60_000L, WakeText.backoffMs(6))
        assertEquals(60 * 60_000L, WakeText.backoffMs(50))
    }
}
