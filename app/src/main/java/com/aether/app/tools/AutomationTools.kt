package com.aether.app.tools

import com.aether.app.agent.PermissionMode
import com.aether.app.automation.ActionType
import com.aether.app.automation.AutomationAction
import com.aether.app.automation.AutomationLifecycle
import com.aether.app.automation.AutomationManager
import com.aether.app.automation.AutomationSchedule
import com.aether.app.automation.AutomationSource
import com.aether.app.automation.AutomationSpec
import com.aether.app.automation.AutomationTask
import com.aether.app.automation.AutomationTrigger
import com.aether.app.automation.SourceKind
import com.aether.app.automation.TriggerType
import com.aether.app.automation.effectiveAction
import com.aether.app.automation.effectiveLifecycle
import com.aether.app.automation.effectiveTrigger
import com.aether.app.codemode.CodeScan
import com.aether.app.tools.mcp.McpEventType
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Where a scheduled message from a Code chat goes: the same chat, project and model. */
data class AutomationTarget(
    val projectId: String,
    val projectName: String,
    val providerId: String?,
    val model: String?,
)

/** Wiring the automation tools need from the app, resolved lazily on each call. */
open class AutomationToolHost(
    val target: suspend (sessionId: String) -> AutomationTarget?,
    val manager: () -> AutomationManager,
) {
    /** The event types an MCP server offers. The app wiring overrides this; the default reports that events are unavailable. */
    open suspend fun mcpEventTypes(server: String): List<McpEventType> =
        throw UnsupportedOperationException("MCP events are not available")

    /** Whether an MCP server with this name is configured; used to note that it is shadowed for events by "aether". */
    open fun mcpServerConfigured(server: String): Boolean = false
}

private fun JsonObject.str(key: String) = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

private val whenFormat = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm")

private fun describeTime(millis: Long?): String =
    millis?.let { whenFormat.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) } ?: "not scheduled"

internal fun describeSchedule(task: AutomationTask): String = when (task.schedule) {
    AutomationSchedule.ONCE -> "Once on ${describeTime(task.scheduledAt ?: task.nextRunAt)}"
    AutomationSchedule.HOURLY -> "Every hour"
    AutomationSchedule.DAILY -> "Daily at %02d:%02d".format(task.hour, task.minute)
    AutomationSchedule.MANUAL -> "Manual"
}

private fun describeTrigger(trigger: AutomationTrigger): String = AutomationSpec.describe(trigger, ZoneId.systemDefault())

private fun actionLabel(type: ActionType) = type.name.lowercase()

private fun freeObject(description: String): JsonObject = buildJsonObject {
    put("type", "object")
    put("description", description)
}

internal const val MAX_COMMAND_CHARS = 4 * 1024
internal const val MAX_CODE_CHARS = 16 * 1024
internal const val MAX_ARGS_CHARS = 4 * 1024
internal const val MAX_PROMPT_CHARS = 8 * 1024

private fun limit(what: String, text: String?, max: Int) {
    if (text != null && text.length > max) throw ToolFailure("$what is too long (${text.length} characters, at most $max). Shorten it or move the work into a plugin.")
}

/**
 * Lets the Code agent schedule a message into the current chat. Every call is
 * shown to the user for approval in all permission modes, because the message
 * later runs on its own with nobody watching.
 */
class AutomationCreateTool(private val host: AutomationToolHost) : Tool {
    override val name = NAME
    override val description = "Schedule work to run later in this Code chat. Simple form: schedule once, hourly or daily with a prompt. " +
        "Full form: a trigger object (manual, at, every, cron or event) and an action object (prompt, code or shell). " +
        "A prompt action wakes the agent with the prompt in this chat with this chat's model and workspace. A code action runs " +
        "JavaScript without a model and may call tools; it returns nothing, or {state, done, send: {prompt}} to wake the agent. " +
        "A shell action runs a fixed command and, with a prompt, wakes the agent when it exits 0. Event triggers need an MCP " +
        "server and event type from list_mcp_events; server \"aether\" is Aether's built-in app events (run.finished, run.failed, " +
        "automation.finished, device.charging, device.network) and needs no MCP server. The user always approves what runs before it is saved. " +
        "Times are the device's local time."
    override val isReadOnly = false
    override val parametersSchema = Schema.obj(
        mapOf(
            "prompt" to Schema.string("The full instruction to send when it fires. Write it so it stands on its own. Not needed when action is given."),
            "title" to Schema.string("Short name shown in the Automations list. Defaults to the first line of the prompt."),
            "schedule" to Schema.string("Simple form. One of: once, hourly, daily."),
            "run_at" to Schema.string("For once: local date and time as YYYY-MM-DDTHH:MM, for example 2026-11-19T09:00."),
            "in_minutes" to Schema.integer("For once: run this many minutes from now, instead of run_at."),
            "time" to Schema.string("For daily: local time as HH:MM in 24-hour form, for example 08:30."),
            "unmetered_only" to Schema.boolean("Only run on Wi-Fi or another unmetered network. Default false."),
            "trigger" to freeObject(
                "Takes precedence over schedule. One of {type:\"manual\"}, {type:\"at\", at:\"in 20 minutes\" or an ISO time, tz?}, " +
                    "{type:\"every\", every:\"2 hours\"} (at least 15 minutes), {type:\"cron\", cron:\"0 9 * * 1-5\", tz?}, " +
                    "{type:\"event\", server, event, args?}.",
            ),
            "action" to freeObject(
                "Takes precedence over prompt. One of {type:\"prompt\", prompt}, {type:\"code\", code, args?} or " +
                    "{type:\"shell\", command, prompt?}. Code sees input = {state, now, runs, args, event?}.",
            ),
            "expires" to Schema.string("Optional end: an ISO instant such as 2027-01-01T00:00:00Z or a duration such as \"in 7 days\"."),
            "timeout_seconds" to Schema.integer("Optional limit for a code or shell run, 1 to 600 seconds."),
            "permission_mode" to Schema.string("Optional approval strictness for the unattended run: CONFIRM_ALL, CONFIRM_RISKY, FULL_AUTO or FULL_ACCESS. The stricter of this and the app setting applies."),
        ),
    )

    /** What the user sees on the approval card, or a reason the request is malformed. */
    fun approvalPreview(args: JsonObject): String {
        val draft = runCatching { draft(args, now = System.currentTimeMillis()) }
        return draft.fold(
            onSuccess = { preview(it) },
            onFailure = { "Invalid automation: ${it.message}\n\n${args.str("prompt").orEmpty().take(600)}" },
        )
    }

    internal fun preview(task: AutomationTask): String {
        val action = task.effectiveAction
        return buildString {
            val trigger = task.effectiveTrigger
            append("Trigger: ").append(describeTrigger(trigger)).append('\n')
            if (trigger.type == TriggerType.EVENT && trigger.server == com.aether.app.events.AppEvents.SERVER) {
                com.aether.app.events.AppEventCatalog.notes(trigger.event.orEmpty()).forEach { append(it).append('\n') }
            }
            append("Action: ").append(actionLabel(action.type)).append('\n')
            append("Permission mode: ").append(task.permissionMode ?: "the app setting").append('\n')
            task.expiresAt?.let { append("Expires: ").append(describeTime(it)).append('\n') }
            task.timeoutMs?.let { append("Timeout: ").append(it / 1000).append(" s\n") }
            append('\n')
            // Everything that will run is shown in full; draft() rejects input too long to review.
            when (action.type) {
                ActionType.PROMPT -> append(action.prompt.orEmpty())
                ActionType.SHELL -> {
                    append("Command: ").append(action.command.orEmpty())
                    action.prompt?.let { append("\nThen wakes the agent with: ").append(it) }
                }
                ActionType.CODE -> {
                    append("Code:\n").append(action.code.orEmpty())
                    append("\n\nArguments (input.args): ").append(action.args?.toString() ?: "none")
                    append("\n\nTools it may call: ")
                    append(if (action.tools.isEmpty()) "none" else action.tools.joinToString(", "))
                }
            }
        }
    }

    private fun parseExpires(raw: String, now: Long): Long {
        val at = try {
            if (raw.lowercase().startsWith("in ")) now + AutomationSpec.parseDuration(raw.substring(3)).toMillis()
            else try { Instant.parse(raw).toEpochMilli() } catch (_: Exception) { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }
        } catch (e: IllegalArgumentException) {
            throw ToolFailure(e.message ?: "Invalid expires")
        } catch (_: Exception) {
            throw ToolFailure("expires must be an ISO instant such as 2027-01-01T00:00:00Z or a duration such as \"in 7 days\"")
        }
        if (at <= now) throw ToolFailure("expires is in the past")
        return at
    }

    internal fun draft(args: JsonObject, now: Long, target: AutomationTarget? = null, sessionId: String? = null): AutomationTask {
        val zone = ZoneId.systemDefault()
        val triggerArg = args["trigger"]?.takeIf { it !is JsonNull }
        val actionArg = args["action"]?.takeIf { it !is JsonNull }
        if (triggerArg != null && triggerArg !is JsonObject) throw ToolFailure("trigger must be an object")
        if (actionArg != null && actionArg !is JsonObject) throw ToolFailure("action must be an object")

        var action: AutomationAction? = null
        if (actionArg is JsonObject) {
            action = try { AutomationSpec.parseAction(actionArg) } catch (e: IllegalArgumentException) { throw ToolFailure(e.message ?: "Invalid action") }
            if (action.type == ActionType.CODE) {
                val scan = CodeScan.scan(action.code.orEmpty())
                if (scan.errors.isNotEmpty()) throw ToolFailure("The code is not allowed: ${scan.errors.joinToString("; ")}")
                action = action.copy(tools = scan.paths)
            }
        }
        val prompt = action?.prompt ?: args.str("prompt")
        if (action == null && prompt == null) throw ToolFailure("prompt is required")
        limit("The prompt", prompt, MAX_PROMPT_CHARS)
        limit("The prompt", args.str("prompt"), MAX_PROMPT_CHARS)
        action?.let {
            limit("The shell command", it.command, MAX_COMMAND_CHARS)
            limit("The code", it.code, MAX_CODE_CHARS)
            limit("The code arguments", it.args?.toString(), MAX_ARGS_CHARS)
        }

        var trigger: AutomationTrigger? = null
        var schedule = AutomationSchedule.MANUAL
        var at: Long? = null
        var hour = 8
        var minute = 0
        if (triggerArg is JsonObject) {
            trigger = try { AutomationSpec.parseTrigger(triggerArg, now, zone) } catch (e: IllegalArgumentException) { throw ToolFailure(e.message ?: "Invalid trigger") }
        } else when (args.str("schedule")?.lowercase()) {
            "once" -> {
                schedule = AutomationSchedule.ONCE
                val minutes = args["in_minutes"]?.jsonPrimitive?.intOrNull
                at = when {
                    minutes != null -> {
                        if (minutes < 1) throw ToolFailure("in_minutes must be at least 1")
                        now + minutes * 60_000L
                    }
                    args.str("run_at") != null -> try {
                        LocalDateTime.parse(args.str("run_at")).atZone(zone).toInstant().toEpochMilli()
                    } catch (_: Exception) { throw ToolFailure("run_at must look like 2026-11-19T09:00") }
                    else -> throw ToolFailure("once needs run_at or in_minutes")
                }
                if (at <= now) throw ToolFailure("run_at is in the past. It is now ${describeTime(now)}.")
                val local = Instant.ofEpochMilli(at).atZone(zone)
                hour = local.hour; minute = local.minute
            }
            "hourly" -> schedule = AutomationSchedule.HOURLY
            "daily" -> {
                schedule = AutomationSchedule.DAILY
                val time = try { LocalTime.parse(args.str("time") ?: throw ToolFailure("daily needs time")) }
                    catch (e: ToolFailure) { throw e }
                    catch (_: Exception) { throw ToolFailure("time must look like 08:30") }
                hour = time.hour; minute = time.minute
            }
            null -> throw ToolFailure("schedule or trigger is required")
            else -> throw ToolFailure("schedule must be once, hourly or daily")
        }

        val title = (args.str("title") ?: prompt?.lineSequence()?.first() ?: action?.let { "${actionLabel(it.type)} automation" } ?: "Automation").take(64)
        val expiresAt = args.str("expires")?.let { parseExpires(it, now) }
        val timeoutMs = args["timeout_seconds"]?.takeIf { it !is JsonNull }?.let {
            val seconds = it.jsonPrimitive.intOrNull ?: throw ToolFailure("timeout_seconds must be a whole number")
            if (seconds !in 1..600) throw ToolFailure("timeout_seconds must be between 1 and 600")
            seconds * 1000L
        }
        val mode = args.str("permission_mode")?.let { raw ->
            PermissionMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }?.name
                ?: throw ToolFailure("permission_mode must be CONFIRM_ALL, CONFIRM_RISKY, FULL_AUTO or FULL_ACCESS")
        } ?: if (trigger?.type == TriggerType.EVENT) PermissionMode.CONFIRM_RISKY.name else null

        return AutomationTask(
            title = title,
            prompt = prompt ?: title,
            projectId = target?.projectId.orEmpty(),
            projectName = target?.projectName.orEmpty(),
            providerId = target?.providerId,
            model = target?.model,
            schedule = schedule,
            scheduledAt = at,
            hour = hour,
            minute = minute,
            targetSessionId = sessionId,
            unmeteredOnly = args["unmetered_only"]?.jsonPrimitive?.booleanOrNull ?: false,
            trigger = trigger,
            action = action,
            source = AutomationSource(SourceKind.AGENT),
            expiresAt = expiresAt,
            timeoutMs = timeoutMs,
            permissionMode = mode,
        )
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val sessionId = ctx.sessionId ?: return ToolResult(false, "Schedules can only be created from a saved Code chat.")
        val target = host.target(sessionId)
            ?: return ToolResult(false, "This chat has no workspace, so it cannot be scheduled. Open it in a project first.")
        if (target.providerId.isNullOrBlank() || target.model.isNullOrBlank())
            return ToolResult(false, "This chat has no model selected, so the schedule would have nothing to run with.")
        val task = try { draft(args, System.currentTimeMillis(), target, sessionId) }
            catch (e: ToolFailure) { return ToolResult(false, e.message ?: "Invalid schedule") }
        return try {
            host.manager().save(task)
            val saved = host.manager().repository.task(task.id) ?: task
            ToolResult(true, "Scheduled \"${saved.title}\" (id ${saved.id}). ${describeTrigger(saved.effectiveTrigger)}. " +
                "Next run: ${describeTime(saved.nextRunAt)}. The user can see, pause or delete it from the Automations screen.")
        } catch (e: IllegalArgumentException) {
            ToolResult(false, e.message ?: "Could not save the schedule")
        }
    }

    companion object { const val NAME = "automation_create" }
}

/** Lists scheduled messages, this chat's first. */
class AutomationListTool(private val host: AutomationToolHost) : Tool {
    override val name = "automation_list"
    override val description = "List automations: id, title, trigger, action type, lifecycle, next run, last outcome and a " +
        "head of the last output, and whether each targets this chat. Use before changing or deleting one."
    override val isReadOnly = true
    override val parametersSchema = Schema.obj(emptyMap())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val tasks = host.manager().repository.tasks.value
        if (tasks.isEmpty()) return ToolResult(true, "No automations are scheduled. It is now ${describeTime(System.currentTimeMillis())}.")
        val sorted = tasks.sortedByDescending { it.targetSessionId == ctx.sessionId && ctx.sessionId != null }
        val lines = sorted.joinToString("\n") { task ->
            val here = if (ctx.sessionId != null && task.targetSessionId == ctx.sessionId) " [this chat]" else ""
            val lifecycle = task.effectiveLifecycle
            val next = if (lifecycle == AutomationLifecycle.ACTIVE) "next ${describeTime(task.nextRunAt)}" else lifecycle.name.lowercase().replace('_', ' ')
            val outcome = task.lastOutcome?.name?.lowercase() ?: task.lastStatus.name.lowercase()
            val head = task.lastOutput?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(120)?.let { " · output: $it" }.orEmpty()
            "- ${task.id}$here: \"${task.title}\" · ${describeTrigger(task.effectiveTrigger)} · ${actionLabel(task.effectiveAction.type)} · " +
                "$next · last $outcome$head"
        }
        return ToolResult(true, "It is now ${describeTime(System.currentTimeMillis())}.\n$lines")
    }
}

/** Pauses, resumes, runs or deletes one automation. Approving is only ever done by the user. */
class AutomationManageTool(private val host: AutomationToolHost) : Tool {
    override val name = "automation_manage"
    override val description = "Pause, resume, run now or delete an automation by id (from automation_list). " +
        "Automations waiting for approval can only be approved or declined by the user."
    override val isReadOnly = false
    override val parametersSchema = Schema.obj(
        mapOf(
            "id" to Schema.string("The automation id."),
            "action" to Schema.string("One of: pause, resume, run_now, delete."),
        ),
        required = listOf("id", "action"),
    )

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val id = args.str("id") ?: return ToolResult(false, "id is required")
        val action = args.str("action")?.lowercase()
        // A manual run would restart the event depth at 1 and let two automations trigger each other without end (R3).
        if (action == "run_now" && kotlin.coroutines.coroutineContext[com.aether.app.automation.UnattendedRun] != null)
            return ToolResult(false, "An automation run cannot start another automation with run_now. Ask the user to run it from the Automations screen.")
        val manager = host.manager()
        val task = manager.repository.task(id) ?: return ToolResult(false, "No automation has id $id. Call automation_list.")
        if (task.effectiveLifecycle == AutomationLifecycle.PENDING_APPROVAL && action != "delete" && action in setOf("pause", "resume", "run_now"))
            return ToolResult(false, "\"${task.title}\" is waiting for the user's approval in the Automations screen. The agent cannot approve, run or change it.")
        return try {
            when (action) {
                "pause" -> { manager.pause(id); ToolResult(true, "Paused \"${task.title}\".") }
                "resume" -> { manager.resumeSchedule(id); ToolResult(true, "Resumed \"${task.title}\".") }
                "run_now" -> { manager.runNow(id); ToolResult(true, "Started \"${task.title}\". Check automation_list for the outcome.") }
                "delete" -> { manager.delete(id); ToolResult(true, "Deleted \"${task.title}\".") }
                else -> ToolResult(false, "action must be pause, resume, run_now or delete")
            }
        } catch (e: IllegalArgumentException) {
            ToolResult(false, e.message ?: "Could not change the automation")
        } catch (e: IllegalStateException) {
            ToolResult(false, e.message ?: "Could not change the automation")
        }
    }
}
