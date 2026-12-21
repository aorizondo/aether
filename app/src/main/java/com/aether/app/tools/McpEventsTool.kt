package com.aether.app.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Lists the event types an MCP server can push, so an event automation can name a real server and event. */
class McpEventsTool(private val host: AutomationToolHost) : Tool {
    override val name = NAME
    override val description = "List the event types an MCP server offers (name, description, input arguments, payload shape). " +
        "Use it before creating an automation with an event trigger. Servers without events return an empty list."
    override val isReadOnly = true
    override val parametersSchema = Schema.obj(
        mapOf("server" to Schema.string("The MCP server name as configured.")),
        required = listOf("server"),
    )

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val server = args["server"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolResult(false, "server is required")
        val events = try {
            host.mcpEventTypes(server)
        } catch (e: UnsupportedOperationException) {
            return ToolResult(false, e.message ?: "MCP events are not available")
        } catch (e: IllegalArgumentException) {
            return ToolResult(false, e.message ?: "Could not list events for $server")
        } catch (e: IllegalStateException) {
            return ToolResult(false, e.message ?: "Could not list events for $server")
        } catch (e: java.io.IOException) {
            return ToolResult(false, e.message ?: "Could not reach $server")
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            return ToolResult(false, "Listing events for $server timed out")
        }
        if (events.isEmpty()) return ToolResult(true, "Server $server offers no events.")
        val text = events.joinToString("\n\n") { event ->
            buildString {
                append("- ").append(event.name)
                (event.title ?: event.description)?.let { append(": ").append(it.take(300)) }
                if (event.delivery.isNotEmpty()) append("\n  delivery: ").append(event.delivery.joinToString(", "))
                event.inputSchema?.let { append("\n  args: ").append(it.toString().take(1500)) }
                event.payloadSchema?.let { append("\n  payload: ").append(it.toString().take(1500)) }
            }
        }
        return ToolResult(true, "Events for $server:\n$text")
    }

    companion object { const val NAME = "list_mcp_events" }
}
