package com.aether.app.automation

import com.aether.app.tools.mcp.EventWatchSpec
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
    fun `app event watches have their own cap`() {
        val mcp = (1..8).map { task("m$it", event = "e$it", createdAt = it.toLong()) }
        val app = (1..9).map { task("a$it", server = "aether", event = "run.finished", args = buildJsonObject { put("sessionId", "s$it") }, createdAt = 100L + it) }
        val plan = EventWatchController.plan(mcp + app)
        assertEquals(16, plan.groups.size)
        assertEquals(listOf("a9"), plan.overflow.flatMap { it.automationIds })
        assertEquals(8, plan.groups.count { it.spec.server == "aether" })
        // A ninth MCP watch is still refused, and app watches do not make room for it.
        val more = EventWatchController.plan(mcp + task("m9", event = "e9", createdAt = 50) + app.take(1))
        assertEquals(listOf("m9"), more.overflow.flatMap { it.automationIds })
        assertEquals(9, more.groups.size)
    }

    @Test
    fun `an app watch counts as a running watch and wants the listener service`() = kotlinx.coroutines.runBlocking {
        val tasks = kotlinx.coroutines.flow.MutableStateFlow(listOf(task("a", server = "aether", event = "device.charging")))
        val source = object : com.aether.app.tools.mcp.McpEventSource {
            override suspend fun listEvents(server: String) = emptyList<com.aether.app.tools.mcp.McpEventType>()
            override fun follow(spec: EventWatchSpec, from: com.aether.app.tools.mcp.EventPosition) =
                kotlinx.coroutines.flow.flow<com.aether.app.tools.mcp.EventUpdate> { kotlinx.coroutines.awaitCancellation() }
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val sink = object : AutomationEventSink {
            override suspend fun onEvent(automationId: String, input: AutomationEventInput) = Unit
        }
        val controller = EventWatchController(
            tasks = tasks, source = source, sink = sink,
            // Nothing is stored in this test: every preferences call answers null.
            store = com.aether.app.tools.mcp.EventWatchStore(
                java.lang.reflect.Proxy.newProxyInstance(
                    javaClass.classLoader, arrayOf(android.content.SharedPreferences::class.java),
                ) { _, _, _ -> null } as android.content.SharedPreferences,
            ),
            listenerServiceEnabled = kotlinx.coroutines.flow.flowOf(true),
            service = object : EventServiceControl { override fun start() = Unit },
            scope = scope,
        )
        try {
            controller.start()
            val wanted = kotlinx.coroutines.withTimeout(5_000) { controller.serviceWanted.first { it == true } }
            assertEquals(true, wanted)
            assertEquals(1, controller.watchCount.value)
        } finally {
            controller.stop()
            scope.cancel()
        }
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
