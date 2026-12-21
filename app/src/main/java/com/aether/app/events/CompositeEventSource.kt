package com.aether.app.events

import com.aether.app.tools.mcp.EventPosition
import com.aether.app.tools.mcp.EventUpdate
import com.aether.app.tools.mcp.EventWatchSpec
import com.aether.app.tools.mcp.McpEventSource
import com.aether.app.tools.mcp.McpEventType
import kotlinx.coroutines.flow.Flow

/** Routes the reserved server [AppEvents.SERVER] to the in-process [app] source and every other name to [mcp]. */
class CompositeEventSource(
    private val app: McpEventSource,
    private val mcp: McpEventSource,
) : McpEventSource {
    override suspend fun listEvents(server: String): List<McpEventType> =
        if (server == AppEvents.SERVER) app.listEvents(server) else mcp.listEvents(server)

    override fun follow(spec: EventWatchSpec, from: EventPosition): Flow<EventUpdate> =
        if (spec.server == AppEvents.SERVER) app.follow(spec, from) else mcp.follow(spec, from)
}
