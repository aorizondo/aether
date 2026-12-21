package com.aether.app.tools.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Wire constants of the MCP Events extension (protocol 2026-07-28). */
object McpEvents {
    const val EXTENSION_KEY = "io.modelcontextprotocol/events"
    const val SUBSCRIPTION_ID_META = "io.modelcontextprotocol/subscriptionId"

    const val METHOD_LIST = "events/list"
    const val METHOD_STREAM = "events/stream"

    const val NOTIFICATION_ACTIVE = "notifications/events/active"
    const val NOTIFICATION_EVENT = "notifications/events/event"
    const val NOTIFICATION_HEARTBEAT = "notifications/events/heartbeat"
    const val NOTIFICATION_ERROR = "notifications/events/error"
    const val NOTIFICATION_TERMINATED = "notifications/events/terminated"

    const val ERROR_INVALID_PARAMS = -32602
    const val ERROR_NOT_FOUND = -32023
    const val ERROR_FORBIDDEN = -32024
    const val ERROR_RESOURCE_EXHAUSTED = -32025
    const val ERROR_UNSUPPORTED = -32026
    const val ERROR_UNSUPPORTED_PROTOCOL_VERSION = -32022
    const val ERROR_MISSING_REQUIRED_CLIENT_CAPABILITY = -32021
    const val ERROR_HEADER_MISMATCH = -32020
}

/** A decoded `notifications/events/*` message. [subscriptionId] is the events/stream request id. */
sealed interface EventNotification {
    val subscriptionId: String?

    data class Active(
        override val subscriptionId: String?,
        val cursor: String?,
        val truncated: Boolean,
        val heartbeatMs: Long?,
    ) : EventNotification

    data class Event(
        override val subscriptionId: String?,
        val eventId: String,
        val name: String,
        val timestamp: String,
        val data: JsonElement,
        val cursor: String?,
    ) : EventNotification

    data class Heartbeat(override val subscriptionId: String?, val cursor: String?) : EventNotification

    data class Error(
        override val subscriptionId: String?,
        val code: Int,
        val message: String,
        val data: JsonElement?,
    ) : EventNotification

    data class Terminated(
        override val subscriptionId: String?,
        val code: Int,
        val message: String,
        val data: JsonElement?,
    ) : EventNotification
}

private val eventJson = Json { ignoreUnknownKeys = true }

/** Decodes an `events/list` result; malformed entries are skipped. */
fun decodeEventTypes(result: JsonObject): Pair<List<McpEventType>, String?> {
    val events = (result["events"] as? JsonArray).orEmpty().mapNotNull { el ->
        runCatching { eventJson.decodeFromJsonElement(McpEventType.serializer(), el) }
            .getOrNull()
            ?.takeIf { it.name.isNotBlank() }
    }
    return events to stringOf(result["nextCursor"])
}

/** Subscription id from `params._meta`, numbers and strings normalized to a string. */
fun subscriptionIdOf(params: JsonObject?): String? {
    val meta = params?.get("_meta") as? JsonObject ?: return null
    return stringOf(meta[McpEvents.SUBSCRIPTION_ID_META])
}

/** Decodes a notification; null for unknown methods or messages missing required fields. */
fun decodeEventNotification(method: String, params: JsonObject?): EventNotification? {
    val p = params ?: JsonObject(emptyMap())
    val sub = subscriptionIdOf(params)
    return when (method) {
        McpEvents.NOTIFICATION_ACTIVE -> EventNotification.Active(
            subscriptionId = sub,
            cursor = stringOf(p["cursor"]),
            truncated = (p["truncated"] as? JsonPrimitive)?.booleanOrNull ?: false,
            heartbeatMs = (p["heartbeatMs"] as? JsonPrimitive)?.longOrNull,
        )
        McpEvents.NOTIFICATION_EVENT -> {
            val eventId = stringOf(p["eventId"]) ?: return null
            val name = stringOf(p["name"]) ?: return null
            EventNotification.Event(
                subscriptionId = sub,
                eventId = eventId,
                name = name,
                timestamp = stringOf(p["timestamp"]).orEmpty(),
                data = p["data"] ?: JsonNull,
                cursor = stringOf(p["cursor"]),
            )
        }
        McpEvents.NOTIFICATION_HEARTBEAT ->
            EventNotification.Heartbeat(sub, stringOf(p["cursor"]))
        McpEvents.NOTIFICATION_ERROR -> {
            val err = p["error"] as? JsonObject ?: return null
            EventNotification.Error(
                sub,
                (err["code"] as? JsonPrimitive)?.intOrNull ?: 0,
                stringOf(err["message"]).orEmpty(),
                err["data"],
            )
        }
        McpEvents.NOTIFICATION_TERMINATED -> {
            val err = p["error"] as? JsonObject ?: return null
            EventNotification.Terminated(
                sub,
                (err["code"] as? JsonPrimitive)?.intOrNull ?: 0,
                stringOf(err["message"]).orEmpty(),
                err["data"],
            )
        }
        else -> null
    }
}

/** Params of an `events/stream` request. Empty arguments are omitted. */
fun streamParams(spec: EventWatchSpec, position: EventPosition, maxAgeMs: Long?): JsonObject =
    buildJsonObject {
        put("name", spec.event)
        if (spec.args.isNotEmpty()) put("arguments", spec.args)
        position.cursor?.let { put("cursor", it) }
        maxAgeMs?.let { put("maxAgeMs", it) }
    }

private fun stringOf(el: JsonElement?): String? =
    (el as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
