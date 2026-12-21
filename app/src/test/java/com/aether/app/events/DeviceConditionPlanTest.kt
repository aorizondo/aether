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

    @Test fun `the next work depends on what the run saw`() {
        assertEquals(DeviceConditionPlan.Next.RECHECK, DeviceConditionPlan.nextAfter(true))
        assertEquals(DeviceConditionPlan.Next.CONSTRAINT, DeviceConditionPlan.nextAfter(false))
        assertEquals(30 * 60_000L, DeviceConditionPlan.RECHECK_DELAY_MS)
    }
}
