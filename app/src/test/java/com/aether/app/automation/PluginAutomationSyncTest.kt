package com.aether.app.automation

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginAutomationSyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private val cron = JsonObject(mapOf("type" to JsonPrimitive("cron"), "cron" to JsonPrimitive("0 9 * * *")))

    private fun def(id: String = "a", name: String = "A", prompt: String = "check") =
        PluginAutomationDef(id, name, cron, PluginAutomationAction(ActionType.PROMPT, prompt = prompt))

    private fun build(def: PluginAutomationDef, scope: String? = null) =
        PluginAutomationSync.buildTask(scope, "lint", tmp.root, def, "p1", "Project", now = 1_000L)

    /** What the user's approval turns a pending task into. */
    private fun approved(task: AutomationTask) = task.copy(
        lifecycle = AutomationLifecycle.ACTIVE, enabled = true, permissionMode = "CONFIRM_RISKY", model = "m", providerId = "prov",
        approval = AutomationApproval(AutomationFingerprint.of(task), 5L),
    )

    @Test fun `a built plugin task is pending with no approval and a stable key`() {
        val task = build(def())
        assertEquals(AutomationLifecycle.PENDING_APPROVAL, task.lifecycle)
        assertNull(task.approval)
        assertEquals(false, task.enabled)
        assertEquals(SourceKind.PLUGIN, task.source?.kind)
        assertEquals("plugin:global:lint:a", task.source?.key)
        assertEquals("plugin:p1:lint:a", build(def(), scope = "p1").source?.key)
        assertEquals(TriggerType.CRON, task.trigger?.type)
        assertNull(task.permissionMode)
    }

    @Test fun `code actions read their file and capture tool paths`() {
        tmp.newFile("run.js").writeText("const x = await tools.beeper.list_chats({}); return null;")
        val task = build(PluginAutomationDef("c", "C", cron, PluginAutomationAction(ActionType.CODE, codeFile = "run.js")))
        assertEquals(listOf("tools.beeper.list_chats"), task.action?.tools)
        assertTrue(task.action?.code.orEmpty().contains("list_chats"))
    }

    @Test fun `scan errors and escaping files make a definition invalid`() {
        tmp.newFile("bad.js").writeText("eval('1')")
        val bad = runCatching { build(PluginAutomationDef("c", "C", cron, PluginAutomationAction(ActionType.CODE, codeFile = "bad.js"))) }
        assertTrue(bad.isFailure)
        val escape = runCatching { build(PluginAutomationDef("c", "C", cron, PluginAutomationAction(ActionType.CODE, codeFile = "../x.js"))) }
        assertTrue(escape.isFailure)
    }

    private fun eventDef(server: String, event: String) = PluginAutomationDef(
        "e", "E",
        JsonObject(mapOf("type" to JsonPrimitive("event"), "server" to JsonPrimitive(server), "event" to JsonPrimitive(event))),
        PluginAutomationAction(ActionType.PROMPT, prompt = "go"),
    )

    @Test fun `plugins may use only device events of the aether server`() {
        assertEquals("device.charging", build(eventDef("aether", "device.charging")).trigger?.event)
        assertTrue(runCatching { build(eventDef("aether", "run.finished")) }.isFailure)
        assertTrue(runCatching { build(eventDef("Aether", "automation.finished")) }.isFailure)
        assertEquals("run.finished", build(eventDef("other", "run.finished")).trigger?.event)
    }

    @Test fun `a new definition is saved as pending`() {
        val plan = PluginAutomationSync.planSync(emptyList(), listOf(build(def())))
        assertEquals(1, plan.size)
        assertEquals(AutomationLifecycle.PENDING_APPROVAL, plan.single().lifecycle)
    }

    @Test fun `an unchanged definition keeps the stored task, including the user's choices and a decline`() {
        val stored = approved(build(def()))
        assertTrue(PluginAutomationSync.planSync(listOf(stored), listOf(build(def()))).isEmpty())
        val declined = stored.copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null)
        assertTrue(PluginAutomationSync.planSync(listOf(declined), listOf(build(def()))).isEmpty())
    }

    @Test fun `a changed definition goes back to pending and keeps the same id and the user's model`() {
        val stored = approved(build(def()))
        val plan = PluginAutomationSync.planSync(listOf(stored), listOf(build(def(prompt = "check something else"))))
        val next = plan.single()
        assertEquals(stored.id, next.id)
        assertEquals(AutomationLifecycle.PENDING_APPROVAL, next.lifecycle)
        assertNull(next.approval)
        assertEquals(false, next.enabled)
        assertEquals("m", next.model)
        assertEquals("CONFIRM_RISKY", next.permissionMode)
    }

    @Test fun `a renamed definition only updates the title`() {
        val stored = approved(build(def()))
        val next = PluginAutomationSync.planSync(listOf(stored), listOf(build(def(name = "Renamed")))).single()
        assertEquals("Renamed", next.title)
        assertEquals(AutomationLifecycle.ACTIVE, next.lifecycle)
        assertEquals(stored.approval, next.approval)
    }

    @Test fun `a stored task whose updated definition fails to build is stopped, not left running`() {
        val stored = approved(build(def("a")))
        val other = approved(build(def("b")))
        val broken = PluginAutomationSync.planBroken(listOf(stored, other), setOf("plugin:global:lint:a"))
        assertEquals(listOf(stored.id), broken.map { it.id })
        val alreadyStopped = stored.copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null)
        assertTrue(PluginAutomationSync.planBroken(listOf(alreadyStopped), setOf("plugin:global:lint:a")).isEmpty())
    }

    @Test fun `keys of a plugin that could not be read are kept so they are not pruned`() {
        val a = approved(build(def("a")))
        val b = approved(build(def("b"), scope = "p1"))
        val kept = PluginAutomationSync.keysKept(listOf(a, b), "lint", null)
        assertEquals(setOf("plugin:global:lint:a"), kept)
        assertTrue(PluginAutomationSync.planPrune(listOf(a, b), kept + "plugin:p1:lint:b").isEmpty())
        assertEquals(setOf("plugin:p1:lint:b"), PluginAutomationSync.keysKept(listOf(a, b), "lint", "p1"))
        assertEquals(listOf(a.id), PluginAutomationSync.planPrune(listOf(a, b), setOf("plugin:p1:lint:b")))
    }

    @Test fun `an automation paused by a failed rebuild returns to pending when it builds again, a declined one stays paused`() {
        val paused = approved(build(def())).copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null,
            lastMessage = PluginAutomationSync.BROKEN_MESSAGE, syncPausedReason = PluginAutomationSync.BROKEN_REASON)
        val plan = PluginAutomationSync.planSync(listOf(paused), listOf(build(def()))).single()
        assertEquals(AutomationLifecycle.PENDING_APPROVAL, plan.lifecycle)
        assertTrue(PluginAutomationSync.planSync(listOf(paused), listOf(build(def())), setOf(paused.projectId)).isEmpty())
        val declined = paused.copy(syncPausedReason = null)
        assertTrue(PluginAutomationSync.planSync(listOf(declined), listOf(build(def()))).isEmpty())
    }

    @Test fun `a broken automation with a queued wake is stopped even when already paused`() {
        val stored = approved(build(def())).copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null,
            pendingWake = PendingWake("p", 1))
        assertEquals(listOf(stored), PluginAutomationSync.planBroken(listOf(stored), setOf("plugin:global:lint:a")))
    }

    @Test fun `only keys bound to unreadable projects are kept`() {
        val a = approved(build(def("a"))).copy(projectId = "bad")
        val b = approved(build(def("b"))).copy(projectId = "ok")
        assertEquals(setOf("plugin:global:lint:a"), PluginAutomationSync.keysKeptForProjects(listOf(a, b), "lint", setOf("bad")))
    }

    @Test fun `a declined task is not a sync pause even if it keeps the old message`() {
        val declined = approved(build(def())).copy(lifecycle = AutomationLifecycle.PAUSED, enabled = false, approval = null,
            lastMessage = PluginAutomationSync.BROKEN_MESSAGE)
        assertTrue(!PluginAutomationSync.isSyncPaused(declined))
    }

    @Test fun `a key is split into plugin and automation id`() {
        assertEquals("lint" to "a", PluginAutomationSync.describeKey("plugin:global:lint:a"))
        assertEquals("lint" to "*", PluginAutomationSync.describeKey(PluginAutomationSync.keyOf("p1", "lint", "*")))
    }

    @Test fun `removed definitions are pruned and other automations are left alone`() {
        val keep = approved(build(def("keep")))
        val gone = approved(build(def("gone")))
        val user = AutomationTask(title = "Mine", prompt = "x", projectId = "p", projectName = "P")
        val prune = PluginAutomationSync.planPrune(listOf(keep, gone, user), setOf("plugin:global:lint:keep"))
        assertEquals(listOf(gone.id), prune)
    }
}
