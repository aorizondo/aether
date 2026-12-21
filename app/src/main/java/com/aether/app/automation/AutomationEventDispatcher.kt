package com.aether.app.automation

/** Routes MCP events to the automation that watches them. Returns once the action finished, so the cursor is saved after it. */
internal class AutomationEventDispatcher(private val manager: AutomationManager) : AutomationEventSink {
    override suspend fun onEvent(automationId: String, input: AutomationEventInput) {
        val task = manager.repository.task(automationId) ?: return
        if (task.effectiveLifecycle != AutomationLifecycle.ACTIVE) return
        if (task.approval?.fingerprint != AutomationFingerprint.of(task)) return
        // The watcher addresses the automation by id, so the server and event names are not compared again here.
        if (task.effectiveTrigger.type != TriggerType.EVENT) return
        // An automation never receives its own automation.finished (loop rule R2).
        if (com.aether.app.events.AppEvents.excludes(automationId, input)) return
        manager.runner.fire(automationId, FireSource.EVENT, event = input)
    }
}
