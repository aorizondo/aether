package com.aether.app.automation

import com.aether.app.agent.PermissionMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

@Serializable
enum class TriggerType { MANUAL, AT, EVERY, CRON, EVENT }

@Serializable
data class AutomationTrigger(
    val type: TriggerType,
    val at: Long? = null,           // AT: epoch ms
    val everyMinutes: Int? = null,  // EVERY: >= 15
    val cron: String? = null,       // CRON: 5 fields
    val tz: String? = null,         // AT wall clock / CRON zone; null = device zone
    val server: String? = null,     // EVENT: MCP server name as configured
    val event: String? = null,      // EVENT: event type name
    val args: JsonObject? = null,   // EVENT: events/stream arguments
)

@Serializable
enum class ActionType { PROMPT, CODE, SHELL }

@Serializable
data class AutomationAction(
    val type: ActionType,
    val prompt: String? = null,     // PROMPT; SHELL: optional wake prompt on exit 0
    val code: String? = null,       // CODE
    val args: JsonElement? = null,  // CODE: input.args
    val command: String? = null,    // SHELL
    val tools: List<String> = emptyList(), // CODE: tool paths authorized unattended
)

@Serializable
enum class AutomationLifecycle { ACTIVE, PAUSED, DONE, PENDING_APPROVAL }

@Serializable
enum class FireOutcome { FIRED, LATE, SKIPPED, DISABLED, FAILED, EXPIRED }

@Serializable
enum class SourceKind { USER, AGENT, PLUGIN }

@Serializable
data class AutomationSource(
    val kind: SourceKind = SourceKind.USER,
    val plugin: String? = null,
    val scope: String? = null,      // null = global, else project id
    val key: String? = null,        // plugin:<scope|global>:<plugin>:<id>
)

@Serializable
data class AutomationApproval(val fingerprint: String, val approvedAt: Long, val summary: String = "")

@Serializable
data class PendingWake(
    val prompt: String,                          // the automation's own prompt (older builds stored the composed text here)
    val firstAt: Long,
    val attempts: Int = 0,
    val blocks: List<String> = emptyList(),      // fenced event blocks merged while the agent was busy
    val dropped: Boolean = false,                // more events arrived than fit and were dropped
    val manual: Boolean = false,                 // queued by a manual run, so it is delivered even when paused
    val inFlight: Int = 0,                       // event blocks (prompt plus blocks) being delivered now; they no longer count toward the limit
)

val AutomationTask.effectiveTrigger: AutomationTrigger
    get() = trigger ?: when (schedule) {
        AutomationSchedule.MANUAL -> AutomationTrigger(TriggerType.MANUAL)
        AutomationSchedule.ONCE -> AutomationTrigger(TriggerType.AT, at = scheduledAt)
        AutomationSchedule.HOURLY -> AutomationTrigger(TriggerType.EVERY, everyMinutes = 60)
        AutomationSchedule.DAILY -> AutomationTrigger(TriggerType.CRON, cron = "$minute $hour * * *")
    }

val AutomationTask.effectiveAction: AutomationAction
    get() = action ?: AutomationAction(ActionType.PROMPT, prompt = prompt)

val AutomationTask.effectiveLifecycle: AutomationLifecycle
    get() = lifecycle ?: if (enabled) AutomationLifecycle.ACTIVE else AutomationLifecycle.PAUSED

/** Strictness order: CONFIRM_ALL > CONFIRM_RISKY > FULL_AUTO > FULL_ACCESS. A null side defers to the other. */
fun stricterPermissionMode(a: String?, b: String?): String? {
    if (a == null) return b
    if (b == null) return a
    return if (strictness(a) >= strictness(b)) a else b
}

private fun strictness(mode: String): Int = when (mode) {
    "CONFIRM_ALL" -> 3
    "CONFIRM_RISKY" -> 2
    "FULL_AUTO" -> 1
    "FULL_ACCESS" -> 0
    else -> 3 // unknown names are treated as the strictest
}

/**
 * The permission mode of an unattended run: the stricter of the app setting and the automation's own mode. Plugin-declared
 * and event-triggered automations without a mode of their own default to at most "confirm risky actions".
 * Unparsable names count as the strictest. Shared by the wake path, the headless tool host and the legacy run loop.
 */
internal fun unattendedPermissionMode(appMode: String?, task: AutomationTask): PermissionMode {
    val cap = task.permissionMode
        ?: if (task.source?.kind == SourceKind.PLUGIN || task.effectiveTrigger.type == TriggerType.EVENT) PermissionMode.CONFIRM_RISKY.name else null
    val name = stricterPermissionMode(appMode, cap) ?: return PermissionMode.CONFIRM_ALL
    return runCatching { PermissionMode.valueOf(name) }.getOrDefault(PermissionMode.CONFIRM_ALL)
}

/** How many finished occurrences are remembered, so a manual run in between cannot make a due run repeat. */
internal const val FINISHED_OCCURRENCES_KEPT = 8

/** True when this occurrence already finished, so a retry or a duplicate fire must not run it again. */
internal fun occurrenceFinished(lastFinished: String?, recent: List<String>, occurrence: String): Boolean =
    lastFinished == occurrence || occurrence in recent

/** The bounded list of finished occurrences with [occurrence] added last. */
internal fun rememberOccurrence(recent: List<String>, occurrence: String): List<String> =
    (recent.filterNot { it == occurrence } + occurrence).takeLast(FINISHED_OCCURRENCES_KEPT)

/** Legacy automations were approved when created; they are stamped once, and a later decline must stick. */
internal fun needsLegacyApprovalStamp(task: AutomationTask, alreadyStamped: Boolean): Boolean =
    !alreadyStamped && task.approval == null && task.source?.kind != SourceKind.PLUGIN

/** Whether the action needs a provider and model of its own. */
internal fun AutomationTask.needsModel(): Boolean = githubPush == null && when (effectiveAction.type) {
    ActionType.PROMPT -> true
    ActionType.CODE -> false
    ActionType.SHELL -> effectiveAction.prompt != null
}

object AutomationFingerprint {
    fun of(task: AutomationTask): String {
        val canonical = buildJsonObject {
            put("trigger", canonical(AutomationCodec.json.encodeToJsonElement(AutomationTrigger.serializer(), task.effectiveTrigger)))
            put("action", canonical(AutomationCodec.json.encodeToJsonElement(AutomationAction.serializer(), task.effectiveAction)))
            put("projectId", task.projectId)
            put("targetSessionId", task.targetSessionId)
            put("permissionMode", task.permissionMode)
            put("providerId", task.providerId)
            put("model", task.model)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Object keys sorted recursively so equal content always serializes identically. */
    private fun canonical(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associate { it.key to canonical(it.value) })
        is JsonArray -> JsonArray(element.map { canonical(it) })
        is JsonPrimitive -> element
    }
}
