package com.aether.app.events

import com.aether.app.tools.mcp.McpEventType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The built-in app events and their argument rules (repowiki/81-app-events.md §1). */
object AppEventCatalog {
    private enum class ArgKind { STRING, BOOLEAN, ENUM }

    private class Arg(val kind: ArgKind, val values: List<String> = emptyList(), val description: String)

    private class Spec(
        val name: String,
        val description: String,
        val args: Map<String, Arg>,
        val payload: JsonObject,
    )

    private fun string(description: String) = Arg(ArgKind.STRING, description = description)
    private fun bool(description: String) = Arg(ArgKind.BOOLEAN, description = description)
    private fun enum(description: String, vararg values: String) = Arg(ArgKind.ENUM, values.toList(), description)

    private val KINDS = arrayOf("chat", "code")
    private val ORIGINS = arrayOf("user", "telegram")
    private val OUTCOMES = arrayOf("FIRED", "LATE", "FAILED", "SKIPPED")

    private fun payload(vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            fields.forEach { (name, type) -> put(name, buildJsonObject { put("type", type) }) }
        })
    }

    private val runArgs = mapOf(
        "sessionId" to string("Only runs of this chat."),
        "projectId" to string("Only runs in this project."),
        "kind" to enum("chat or code.", *KINDS),
        "origin" to enum("Who started the run: user or telegram.", *ORIGINS),
    )
    private val runPayload = arrayOf(
        "sessionId" to "string", "projectId" to "string", "chatTitle" to "string", "kind" to "string",
        "mode" to "string", "origin" to "string", "durationMs" to "integer", "tokens" to "integer", "depth" to "integer",
    )

    private val specs: List<Spec> = listOf(
        Spec(AppEvents.RUN_FINISHED, "A chat or code run in Aether finished. Runs started by automations do not emit it.", runArgs,
            payload(*runPayload)),
        Spec(AppEvents.RUN_FAILED, "A chat or code run in Aether failed. Runs started by automations do not emit it.", runArgs,
            payload(*runPayload, "reason" to "string")),
        Spec(AppEvents.AUTOMATION_FINISHED,
            "An automation fired and finished. For a prompt action this means the agent was started or queued, not that its work is done. " +
                "An automation never receives its own.",
            mapOf(
                "automationId" to string("Only this automation."),
                "outcome" to enum("FIRED, LATE, FAILED or SKIPPED.", *OUTCOMES),
            ),
            payload("automationId" to "string", "title" to "string", "trigger" to "string", "outcome" to "string",
                "status" to "string", "message" to "string", "sessionId" to "string", "depth" to "integer")),
        Spec(AppEvents.DEVICE_CHARGING, "The device started or stopped charging. Starting to charge can also wake Aether when it is closed, possibly late; stopping is only noticed while it runs.",
            mapOf("charging" to bool("true for plugged in, false for unplugged.")),
            payload("charging" to "boolean", "plugged" to "string", "batteryPercent" to "integer", "depth" to "integer")),
        Spec(AppEvents.DEVICE_NETWORK, "The default network connected, disconnected or changed between metered and unmetered. An unmetered network can also wake Aether when it is closed, possibly late; other changes are only noticed while it runs.",
            mapOf("connected" to bool("Internet is reachable."), "unmetered" to bool("The network is not metered.")),
            payload("connected" to "boolean", "unmetered" to "boolean", "depth" to "integer")),
    )

    val names: List<String> get() = specs.map { it.name }

    /** The catalog as MCP event types, delivered by push. */
    fun types(): List<McpEventType> = specs.map { spec ->
        McpEventType(
            name = spec.name,
            description = spec.description,
            delivery = listOf("push"),
            inputSchema = buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("properties", buildJsonObject {
                    spec.args.forEach { (name, arg) ->
                        put(name, buildJsonObject {
                            put("type", if (arg.kind == ArgKind.BOOLEAN) "boolean" else "string")
                            put("description", arg.description)
                            if (arg.kind == ArgKind.ENUM) put("enum", JsonArray(arg.values.map { JsonPrimitive(it) }))
                        })
                    }
                })
            },
            payloadSchema = spec.payload,
        )
    }

    /**
     * Throws [IllegalArgumentException] with a readable message for an unknown event, an unknown argument key,
     * a wrong argument type or a value outside an enum.
     */
    fun validate(event: String, args: JsonObject?) {
        val spec = specs.firstOrNull { it.name == event }
            ?: throw IllegalArgumentException("Unknown Aether event \"$event\". Use one of: ${names.joinToString(", ")}.")
        if (args == null) return
        for ((key, value) in args) {
            val arg = spec.args[key] ?: throw IllegalArgumentException(
                "Event $event has no argument \"$key\"." + if (spec.args.isEmpty()) " It takes no arguments." else " Allowed: ${spec.args.keys.joinToString(", ")}.")
            require(value is JsonPrimitive && value !is JsonNull) { "Argument \"$key\" of $event must not be null or a structure." }
            when (arg.kind) {
                ArgKind.STRING -> require(value.isString && value.content.isNotBlank()) { "Argument \"$key\" of $event must be a non-empty string." }
                ArgKind.BOOLEAN -> require(!value.isString && (value.content == "true" || value.content == "false")) {
                    "Argument \"$key\" of $event must be true or false."
                }
                ArgKind.ENUM -> require(value.isString && value.content in arg.values) {
                    "Argument \"$key\" of $event must be one of: ${arg.values.joinToString(", ")}."
                }
            }
        }
    }

    /** A readable label for the approval card and previews, e.g. "When a chat run finishes in Aether (project p1)". */
    fun label(event: String, args: JsonObject?): String {
        fun arg(key: String) = (args?.get(key) as? JsonPrimitive)?.content
        val scope = listOfNotNull(
            arg("projectId")?.let { "project $it" }, arg("sessionId")?.let { "chat $it" },
            arg("kind")?.let { "kind $it" }, arg("origin")?.let { "from $it" },
        ).joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }
        return when (event) {
            AppEvents.RUN_FINISHED -> "When a chat run finishes in Aether$scope"
            AppEvents.RUN_FAILED -> "When a chat run fails in Aether$scope"
            AppEvents.AUTOMATION_FINISHED -> {
                val who = arg("automationId")?.let { "automation $it" } ?: "Any automation"
                val outcome = arg("outcome")?.let { ", outcome $it" }.orEmpty()
                "When an automation finishes in Aether ($who$outcome)"
            }
            AppEvents.DEVICE_CHARGING -> when (arg("charging")) {
                "true" -> "When the device starts charging"
                "false" -> "When the device stops charging"
                else -> "When the device starts or stops charging"
            }
            AppEvents.DEVICE_NETWORK -> {
                val parts = listOfNotNull(arg("connected")?.let { "connected $it" }, arg("unmetered")?.let { "unmetered $it" })
                "When the device network changes" + if (parts.isEmpty()) "" else " (${parts.joinToString(", ")})"
            }
            else -> "on ${AppEvents.SERVER}/$event"
        }
    }

    /** Safety wording for approval cards and previews; the sheet shows the same text from string resources. */
    const val NOTE_DATA = "Built-in Aether event. Its details (chat title, project, failure reason) reach the action as data, not instructions."
    const val NOTE_DEVICE = "Starting to charge and an unmetered network can also wake Aether when it is closed, possibly late. The opposite changes are only noticed while Aether is running."

    fun notes(event: String): List<String> =
        listOfNotNull(NOTE_DATA, NOTE_DEVICE.takeIf { event.startsWith("device.") })
}
