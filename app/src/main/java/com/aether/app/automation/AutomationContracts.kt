package com.aether.app.automation

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

data class WakeRequest(
    val automationId: String,
    val prompt: String,
    val occurrence: String,
    val eventBlock: String? = null,
)

enum class WakeStatus { STARTED, BUSY, BLOCKED, FAILED }

data class WakeResult(val status: WakeStatus, val sessionId: String? = null, val message: String = "")

interface AgentWaker { suspend fun deliver(request: WakeRequest): WakeResult }

data class AutomationEventInput(
    val server: String, val event: String, val id: String,
    val timestamp: String, val data: JsonElement, val truncated: Boolean,
)

interface AutomationEventSink { suspend fun onEvent(automationId: String, input: AutomationEventInput) }

@Serializable
data class PluginAutomationAction(
    val type: ActionType, val prompt: String? = null, val codeFile: String? = null,
    val command: String? = null, val args: JsonElement? = null,
)

@Serializable
data class PluginAutomationDef(
    val id: String, val name: String, val trigger: JsonObject,
    val action: PluginAutomationAction, val expires: String? = null,
)

interface PluginAutomationTarget {
    /** Upserts the plugin's automations; new or changed ones become PENDING_APPROVAL. */
    suspend fun sync(scope: String?, plugin: String, pluginRoot: java.io.File, defs: List<PluginAutomationDef>)

    /** Deletes plugin automations whose key is not in [activeKeys]. */
    suspend fun prune(activeKeys: Set<String>)
}

/** Marks a coroutine as an unattended automation run: unanswered approvals time out as denials. */
class UnattendedRun(val approvalTimeoutMs: Long) : AbstractCoroutineContextElement(UnattendedRun) {
    companion object Key : CoroutineContext.Key<UnattendedRun>
}
