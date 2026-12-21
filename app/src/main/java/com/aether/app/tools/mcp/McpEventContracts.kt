package com.aether.app.tools.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable data class McpEventType(
    val name: String, val title: String? = null, val description: String? = null,
    val delivery: List<String> = emptyList(),
    val inputSchema: JsonObject? = null, val payloadSchema: JsonObject? = null,
)
data class EventWatchSpec(val server: String, val event: String, val args: JsonObject)
@Serializable data class EventPosition(val cursor: String? = null, val seen: List<String> = emptyList())
data class McpPushedEvent(
    val eventId: String, val name: String, val timestamp: String,
    val data: JsonElement, val cursor: String?, val truncated: Boolean,
)
sealed interface EventUpdate {
    data class Event(val event: McpPushedEvent, val position: EventPosition) : EventUpdate
    data class Position(val position: EventPosition) : EventUpdate
    data class Ended(val reason: String) : EventUpdate
}
interface McpEventSource {
    suspend fun listEvents(server: String): List<McpEventType>
    fun follow(spec: EventWatchSpec, from: EventPosition): kotlinx.coroutines.flow.Flow<EventUpdate>
}
