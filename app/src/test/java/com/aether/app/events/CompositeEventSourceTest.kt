package com.aether.app.events

import com.aether.app.tools.mcp.EventPosition
import com.aether.app.tools.mcp.EventUpdate
import com.aether.app.tools.mcp.EventWatchSpec
import com.aether.app.tools.mcp.McpEventSource
import com.aether.app.tools.mcp.McpEventType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CompositeEventSourceTest {
    private class Tagged(val tag: String) : McpEventSource {
        override suspend fun listEvents(server: String) = listOf(McpEventType("$tag:$server"))
        override fun follow(spec: EventWatchSpec, from: EventPosition): Flow<EventUpdate> = flowOf(EventUpdate.Ended("$tag:${spec.server}"))
    }

    private val composite = CompositeEventSource(app = Tagged("app"), mcp = Tagged("mcp"))

    @Test fun `the aether server goes to the app source and every other name to mcp`() = runBlocking {
        assertEquals("app:aether", composite.listEvents("aether").single().name)
        assertEquals("mcp:beeper", composite.listEvents("beeper").single().name)
        assertEquals("mcp:Aether", composite.listEvents("Aether").single().name)
    }

    @Test fun `follow is routed the same way`() = runBlocking {
        fun reason(server: String) = runBlocking {
            (composite.follow(EventWatchSpec(server, "e", JsonObject(emptyMap())), EventPosition()).toList().single() as EventUpdate.Ended).reason
        }
        assertEquals("app:aether", reason("aether"))
        assertEquals("mcp:beeper", reason("beeper"))
    }
}
