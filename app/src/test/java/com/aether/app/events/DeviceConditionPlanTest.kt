package com.aether.app.events

import com.aether.app.automation.ActionType
import com.aether.app.automation.AutomationAction
import com.aether.app.automation.AutomationApproval
import com.aether.app.automation.AutomationFingerprint
import com.aether.app.automation.AutomationLifecycle
import com.aether.app.automation.AutomationTask
import com.aether.app.automation.AutomationTrigger
import com.aether.app.automation.TriggerType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceConditionPlanTest {
    private fun task(
        id: String,
        event: String,
        args: JsonObject? = null,
        server: String = AppEvents.SERVER,
        lifecycle: AutomationLifecycle? = AutomationLifecycle.ACTIVE,
        approved: Boolean = true,
    ): AutomationTask {
        val base = AutomationTask(
            id = id, title = id, prompt = "p", projectId = "proj", projectName = "Proj",
            trigger = AutomationTrigger(TriggerType.EVENT, server = server, event = event, args = args),
            action = AutomationAction(ActionType.PROMPT, prompt = "go"),
            lifecycle = lifecycle,
        )
        return if (approved) base.copy(approval = AutomationApproval(AutomationFingerprint.of(base), 1)) else base
    }

    private fun charging(value: Boolean) = buildJsonObject { put("charging", value) }

    @Test fun `no automations want nothing`() {
        assertTrue(DeviceConditionPlan.wanted(emptyList()).isEmpty())
    }

    @Test fun `unfiltered and true filtered device triggers are wanted`() {
        assertEquals(setOf(DeviceCondition.CHARGING), DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING))))
        assertEquals(setOf(DeviceCondition.CHARGING), DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING, charging(true)))))
        assertEquals(
            setOf(DeviceCondition.UNMETERED),
            DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_NETWORK, buildJsonObject { put("unmetered", true) }))),
        )
        assertEquals(
            setOf(DeviceCondition.CHARGING, DeviceCondition.UNMETERED),
            DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING), task("b", AppEvents.DEVICE_NETWORK))),
        )
    }

    @Test fun `filters for the opposite change are not wanted`() {
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING, charging(false)))).isEmpty())
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_NETWORK, buildJsonObject { put("unmetered", false) }))).isEmpty())
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_NETWORK, buildJsonObject { put("connected", false) }))).isEmpty())
    }

    @Test fun `inactive, unapproved and foreign automations are not wanted`() {
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING, lifecycle = AutomationLifecycle.PAUSED))).isEmpty())
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING, approved = false))).isEmpty())
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.DEVICE_CHARGING, server = "beeper"))).isEmpty())
        assertTrue(DeviceConditionPlan.wanted(listOf(task("a", AppEvents.RUN_FINISHED))).isEmpty())
    }

    @Test fun `a true condition re-checks rarely and the wait doubles up to the cap`() {
        assertEquals(3 * 60 * 60_000L, DeviceConditionPlan.RECHECK_START_MS)
        assertEquals(DeviceConditionPlan.FollowUp(DeviceConditionPlan.Next.RECHECK, DeviceConditionPlan.RECHECK_START_MS),
            DeviceConditionPlan.followUp(true, null, false))
        assertEquals(6 * 60 * 60_000L, DeviceConditionPlan.followUp(true, DeviceConditionPlan.RECHECK_START_MS, false).delayMs)
        assertEquals(12 * 60 * 60_000L, DeviceConditionPlan.followUp(true, 6 * 60 * 60_000L, false).delayMs)
        assertEquals(DeviceConditionPlan.RECHECK_MAX_MS, DeviceConditionPlan.followUp(true, DeviceConditionPlan.RECHECK_MAX_MS, false).delayMs)
    }

    @Test fun `a live monitor still leaves a re-check at the longest wait`() {
        val expected = DeviceConditionPlan.FollowUp(DeviceConditionPlan.Next.RECHECK, DeviceConditionPlan.RECHECK_MAX_MS)
        assertEquals(expected, DeviceConditionPlan.followUp(true, null, true))
        assertEquals(expected, DeviceConditionPlan.followUp(true, DeviceConditionPlan.RECHECK_START_MS, true))
    }

    @Test fun `a constraint run that saw false waits before the constraint applies again`() {
        assertEquals(DeviceConditionPlan.FollowUp(DeviceConditionPlan.Next.CONSTRAINT, DeviceConditionPlan.CONSTRAINT_RETRY_DELAY_MS),
            DeviceConditionPlan.followUp(false, null, false))
        assertEquals(15 * 60_000L, DeviceConditionPlan.CONSTRAINT_RETRY_DELAY_MS)
        // A re-check that saw the condition end arms the constraint at once.
        assertEquals(DeviceConditionPlan.FollowUp(DeviceConditionPlan.Next.CONSTRAINT, 0L),
            DeviceConditionPlan.followUp(false, DeviceConditionPlan.RECHECK_START_MS, false))
    }

    @Test fun `the monitor re-arm replaces pending work but not running work`() {
        assertTrue(DeviceConditionPlan.rearmReplaces(running = false))
        assertEquals(false, DeviceConditionPlan.rearmReplaces(running = true))
    }

    @Test fun `only a condition that was not wanted before is newly wanted`() {
        val charging = setOf(DeviceCondition.CHARGING)
        assertTrue(DeviceConditionPlan.newlyWanted(null, charging).isEmpty())
        assertEquals(charging, DeviceConditionPlan.newlyWanted(emptySet(), charging))
        assertTrue(DeviceConditionPlan.newlyWanted(charging, charging).isEmpty())
        assertEquals(setOf(DeviceCondition.UNMETERED), DeviceConditionPlan.newlyWanted(charging, charging + DeviceCondition.UNMETERED))
    }

    @Test fun `the worker waits for every watch the event reaches`() {
        val event = DeviceTransitions.chargingEvent(true, "ac", 50)
        val tasks = listOf(
            task("a", AppEvents.DEVICE_CHARGING),
            task("b", AppEvents.DEVICE_CHARGING, charging(true)),
            task("c", AppEvents.DEVICE_CHARGING, charging(false)),
            task("d", AppEvents.DEVICE_NETWORK),
            task("e", AppEvents.DEVICE_CHARGING, server = "beeper"),
        )
        assertEquals(2, DeviceConditionPlan.expectedDeliveries(tasks, event))
        assertEquals(0, DeviceConditionPlan.expectedDeliveries(emptyList(), event))
    }

    @Test fun `the monitor is live only while the foreground service runs`() {
        assertTrue(DeviceConditionPlan.monitorLive(monitorActive = true, serviceRunning = true))
        assertEquals(false, DeviceConditionPlan.monitorLive(monitorActive = true, serviceRunning = false))
        assertEquals(false, DeviceConditionPlan.monitorLive(monitorActive = false, serviceRunning = true))
    }
}
