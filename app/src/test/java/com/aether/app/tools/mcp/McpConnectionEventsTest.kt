package com.aether.app.tools.mcp

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class McpConnectionEventsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /**
     * Stdio double: on tools/call it emits a notification, a ping request and
     * an unknown server request before the response, and logs every line that
     * carries a server-request reply id into the file given as $1.
     * "@D" becomes a shell dollar.
     */
    private fun server(exitAfterCall: Boolean) = """
        while IFS= read -r line; do
            id=@D(printf '%s' "@Dline" | sed -n 's/.*"id":\([0-9][0-9]*\).*/\1/p')
            case "@Dline" in
                *'"initialize"'*) printf '{"jsonrpc":"2.0","id":%s,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"fake","version":"1"}}}\n' "@Did" ;;
                *'"tools/list"'*) printf '{"jsonrpc":"2.0","id":%s,"result":{"tools":[]}}\n' "@Did" ;;
                *'"tools/call"'*)
                    printf '{"jsonrpc":"2.0","method":"notifications/events/heartbeat","params":{"cursor":"c1","_meta":{"io.modelcontextprotocol/subscriptionId":3}}}\n'
                    printf '{"jsonrpc":"2.0","id":"p1","method":"ping"}\n'
                    printf '{"jsonrpc":"2.0","id":"q1","method":"sampling/createMessage","params":{}}\n'
                    printf '{"jsonrpc":"2.0","id":%s,"result":{"content":[{"type":"text","text":"ok"}]}}\n' "@Did"
                    @TAIL ;;
                *'"id":"p1"'*|*'"id":"q1"'*) printf '%s\n' "@Dline" >> "@D1" ;;
            esac
        done
    """.trimIndent().replace("@D", "$")
        .replace("@TAIL", if (exitAfterCall) "sleep 1; exit 0" else ":")

    private fun connection(log: File, exitAfterCall: Boolean) = McpConnection(
        serverName = "fake",
        config = McpServerConfig("fake", "sh"),
        processFactory = { _ ->
            ProcessBuilder("/bin/sh", "-c", server(exitAfterCall), "sh", log.absolutePath).start()
        },
    )

    @Test
    fun `notifications are routed and server requests are answered`() = runBlocking {
        val log = tmp.newFile("replies.log")
        val conn = connection(log, exitAfterCall = false)
        val seen = CopyOnWriteArrayList<Pair<String, JsonObject?>>()
        conn.onNotification = { method, params -> seen += method to params }
        try {
            conn.connect(tmp.root)
            conn.callTool("anything", JsonObject(emptyMap()))
            repeat(50) {
                if (log.readLines().size >= 2) return@repeat
                delay(100)
            }
            assertEquals(listOf("notifications/events/heartbeat"), seen.map { it.first })
            assertEquals("3", subscriptionIdOf(seen.single().second))
            val replies = log.readLines()
            assertTrue(replies.any { it.contains("\"id\":\"p1\"") && it.contains("\"result\":{}") })
            assertTrue(replies.any { it.contains("\"id\":\"q1\"") && it.contains("-32601") })
        } finally {
            conn.close()
        }
    }

    @Test
    fun `reader end marks the connection dead`() = runBlocking {
        val log = tmp.newFile("replies2.log")
        val conn = connection(log, exitAfterCall = true)
        try {
            conn.connect(tmp.root)
            assertEquals(ConnectionState.READY, conn.state)
            conn.callTool("anything", JsonObject(emptyMap()))
            repeat(50) {
                if (conn.state == ConnectionState.DEAD) return@repeat
                delay(100)
            }
            assertEquals(ConnectionState.DEAD, conn.state)
            assertTrue(!conn.isAlive)
        } finally {
            conn.close()
        }
    }
}
