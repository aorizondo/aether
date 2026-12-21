package com.aether.app.automation

import com.aether.app.tools.mcp.EventWatchSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventWatchControllerTest {

    private fun task(
        id: String,
        server: String = "beeper",
        event: String = "message.received",
        args: JsonObject? = null,
        lifecycle: AutomationLifecycle? = AutomationLifecycle.ACTIVE,
        approved: Boolean = true,
        createdAt: Long = 0,
        type: TriggerType = TriggerType.EVENT,
    ): AutomationTask {
        val base = AutomationTask(
            id = id, title = id, prompt = "p", projectId = "proj", projectName = "Proj",
            trigger = AutomationTrigger(type, server = server, event = event, args = args),
            action = AutomationAction(ActionType.PROMPT, prompt = "go"),
            lifecycle = lifecycle,
            createdAt = createdAt,
        )
        return if (approved) base.copy(approval = AutomationApproval(AutomationFingerprint.of(base), 1)) else base
    }

    @Test
    fun `spec key ignores argument key order`() {
        val a = EventWatchSpec("s", "e", buildJsonObject { put("x", 1); put("y", "2") })
        val b = EventWatchSpec("s", "e", buildJsonObject { put("y", "2"); put("x", 1) })
        assertEquals(EventWatchController.specKey(a), EventWatchController.specKey(b))
        assertNotEquals(EventWatchController.specKey(a), EventWatchController.specKey(a.copy(event = "f")))
        assertNotEquals(EventWatchController.specKey(a), EventWatchController.specKey(a.copy(server = "t")))
    }

    @Test
    fun `automations with the same spec share one watch in creation order`() {
        val plan = EventWatchController.plan(
            listOf(task("b", createdAt = 2), task("a", createdAt = 1), task("c", event = "other", createdAt = 3)),
        )
        assertEquals(2, plan.groups.size)
        assertEquals(listOf("a", "b"), plan.groups[0].automationIds)
        assertEquals(listOf("c"), plan.groups[1].automationIds)
        assertTrue(plan.overflow.isEmpty())
    }

    @Test
    fun `only active approved event automations get a watch`() {
        val plan = EventWatchController.plan(
            listOf(
                task("ok"),
                task("paused", lifecycle = AutomationLifecycle.PAUSED),
                task("pending", lifecycle = AutomationLifecycle.PENDING_APPROVAL),
                task("unapproved", approved = false),
                task("manual", type = TriggerType.MANUAL),
            ),
        )
        assertEquals(listOf("ok"), plan.groups.single().automationIds)
    }

    @Test
    fun `an edited automation loses its approval and its watch`() {
        val original = task("a")
        val edited = original.copy(trigger = original.trigger!!.copy(event = "changed"))
        assertNull(EventWatchController.specOf(edited))
    }

    @Test
    fun `at most eight watches are planned`() {
        val tasks = (1..10).map { task("t$it", event = "e$it", createdAt = it.toLong()) }
        val plan = EventWatchController.plan(tasks)
        assertEquals(8, plan.groups.size)
        assertEquals(listOf("t9", "t10"), plan.overflow.flatMap { it.automationIds })
        assertEquals(listOf("t1"), plan.groups.first().automationIds)
    }
}
