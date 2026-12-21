package com.aether.app.events

import com.aether.app.automation.AutomationEventInput
import com.aether.app.tools.SecretRedactor
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure payload builders for the `run.*` and `automation.finished` app events (repowiki/81-app-events.md §1.1, §1.2).
 * They never include message text or tool output.
 */
object RunEvents {
    const val MAX_TITLE = 120
    const val MAX_REASON = 500

    /** Redacts secret shapes, then cuts to [max] characters. */
    internal fun clean(text: String?, max: Int): String =
        SecretRedactor.redact(text.orEmpty()).take(max)

    /**
     * The event for a finished chat run, or null when none is due: user-cancelled runs, runs an automation started
     * (loop rule R1) and turns whose goal is still being checked publish nothing.
     */
    fun of(
        sessionId: String,
        projectId: String?,
        chatTitle: String?,
        isChat: Boolean,
        mode: String,
        initialPromptId: String,
        durationMs: Long,
        tokens: Long,
        completed: Boolean,
        cancelled: Boolean,
        goalPending: Boolean,
        automationRunId: String?,
        reason: String?,
        turnId: String? = null,
        automationTurnId: String? = null,
    ): AppEvent? {
        if (automationRunId != null || goalPending || cancelled) return null
        // Subagent continuations keep the turn of the automation run after it released the chat (R1).
        if (turnId != null && turnId == automationTurnId) return null
        val name = if (completed) AppEvents.RUN_FINISHED else AppEvents.RUN_FAILED
        val data = buildJsonObject {
            put("sessionId", sessionId)
            if (projectId != null) put("projectId", projectId) else put("projectId", JsonNull)
            put("chatTitle", clean(chatTitle, MAX_TITLE))
            put("kind", if (isChat) "chat" else "code")
            put("mode", mode)
            put("origin", if (initialPromptId.startsWith("telegram-")) "telegram" else "user")
            put("durationMs", durationMs)
            put("tokens", tokens)
            if (!completed) put("reason", clean(reason ?: "Task interrupted", MAX_REASON))
            put("depth", 0)
        }
        return AppEvent(name, data, 0)
    }

    /** Depth of an `automation.finished` caused by [input] (R3): one more than an app event's, else 1. */
    fun automationDepth(input: AutomationEventInput?): Int =
        if (input == null) 1 else AppEvents.depthOf(input) + 1

    /** The `automation.finished` event. [trigger] and [outcome] are lower/upper-cased to the catalog's enums. */
    fun automationFinished(
        automationId: String,
        title: String?,
        trigger: String,
        outcome: String,
        status: String,
        message: String?,
        sessionId: String?,
        input: AutomationEventInput?,
    ): AppEvent {
        val depth = automationDepth(input)
        val data = buildJsonObject {
            put("automationId", automationId)
            put("title", clean(title, MAX_TITLE))
            put("trigger", trigger.lowercase())
            put("outcome", outcome.uppercase())
            put("status", status)
            put("message", clean(message, MAX_REASON))
            if (sessionId != null) put("sessionId", sessionId)
            put("depth", depth)
        }
        return AppEvent(AppEvents.AUTOMATION_FINISHED, data, depth)
    }
}
