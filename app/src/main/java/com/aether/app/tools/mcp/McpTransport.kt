package com.aether.app.tools.mcp

import com.aether.app.tools.ToolFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The MCP server demands OAuth (HTTP 401 + challenge) and no valid token was available. */
class McpAuthRequiredException(
    /** `resource_metadata` URL from the WWW-Authenticate challenge, when present. */
    val resourceMetadataUrl: String?,
    message: String,
) : Exception(message)

internal object McpProtocol {
    /** Version negotiated for NEW connections; stdio keeps the proven 2024-11-05. */
    const val REMOTE_VERSION = "2025-06-18"
    const val HEADER = "MCP-Protocol-Version"

    /** Extracts `resource_metadata="…"` from a WWW-Authenticate challenge value. */
    fun resourceMetadataFromChallenge(wwwAuthenticate: String?): String? =
        wwwAuthenticate?.let { Regex("resource_metadata=\"([^\"]+)\"").find(it)?.groupValues?.get(1) }
}

/**
 * Carries JSON-RPC messages in both directions for one MCP server.
 * Implementations push every raw server message (responses and
 * server-initiated requests/notifications) into [incoming]; [send] writes
 * one message. [start] establishes the connection and may throw
 * [McpAuthRequiredException] for HTTP transports.
 */
internal interface McpTransport {
    val incoming: Channel<String>
    suspend fun start(cwd: File)
    suspend fun send(message: String)
    fun close()
}

// ---------------------------------------------------------------------------
// stdio
// ---------------------------------------------------------------------------

/** Newline-delimited JSON-RPC over the child process's stdin/stdout. */
internal class StdioTransport(
    private val serverName: String,
    private val processFactory: (File) -> Process,
) : McpTransport {

    override val incoming = Channel<String>(Channel.UNLIMITED)
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun start(cwd: File) {
        val proc = try {
            processFactory(cwd)
        } catch (e: Exception) {
            throw ToolFailure(
                "Could not start MCP server '$serverName': ${e.message}. " +
                    "Check the command and that the Linux environment is installed.",
            )
        }
        process = proc
        writer = proc.outputStream.bufferedWriter()
        scope.launch {
            try {
                proc.inputStream.bufferedReader().use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) incoming.send(line)
                    }
                }
            } catch (_: Exception) {
                // Destroyed or IO error, channel close signals the dead path.
            }
            incoming.close()
        }
    }

    override suspend fun send(message: String) {
        val w = writer ?: throw ToolFailure("MCP server '$serverName' is not running")
        withContext(Dispatchers.IO) {
            w.write(message)
            w.newLine()
            w.flush()
        }
    }

    override fun close() {
        val proc = process
        process = null
        runCatching { proc?.destroy() }
        incoming.close()
    }

    fun processAlive(): Boolean = process?.isAlive == true
}

// ---------------------------------------------------------------------------
// Streamable HTTP (spec 2025-03-26+)
// ---------------------------------------------------------------------------

/**
 * One HTTP POST per JSON-RPC message to the MCP endpoint; responses come
 * back either as a single application/json body or as an SSE stream, both
 * parsed here. The Mcp-Session-Id issued at initialize is replayed on every
 * later request. Server-initiated messages outside a POST response would
 * need the optional GET SSE stream, which Aether does not use.
 */
internal class StreamableHttpTransport(
    private val url: String,
    private val staticHeaders: Map<String, String>,
    private val authHeader: suspend () -> String?,
    private val client: OkHttpClient,
) : McpTransport {

    override val incoming = Channel<String>(Channel.UNLIMITED)
    private val mediaJson = "application/json".toMediaTypeOrNull()
    @Volatile private var sessionId: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeCalls: MutableSet<okhttp3.Call> = ConcurrentHashMap.newKeySet()

    override suspend fun start(cwd: File) {}

    /**
     * Returns once the HTTP exchange has started (status and headers checked,
     * session id captured). The response body is read on the transport's own
     * scope so a long-lived SSE response never blocks later sends; failures
     * while reading it are reported as a JSON-RPC error for the request id.
     */
    override suspend fun send(message: String) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/event-stream")
            .header(McpProtocol.HEADER, McpProtocol.REMOTE_VERSION)
            .post(message.toRequestBody(mediaJson))
            .apply {
                sessionId?.let { header("Mcp-Session-Id", it) }
                authHeader()?.let { header("Authorization", it) }
                staticHeaders.forEach { (k, v) -> header(k, v) }
            }
            .build()
        val call = client.newCall(request)
        val resp = try {
            call.execute()
        } catch (e: java.io.IOException) {
            throw ToolFailure("MCP endpoint unreachable: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            if (resp.code == 401) {
                throw McpAuthRequiredException(
                    McpProtocol.resourceMetadataFromChallenge(resp.header("WWW-Authenticate")),
                    "The MCP server requires authorization (HTTP 401).",
                )
            }
            if (!resp.isSuccessful) {
                throw ToolFailure("MCP endpoint returned HTTP ${resp.code} ${resp.message}".trim())
            }
            resp.header("Mcp-Session-Id")?.let { sessionId = it }
        } catch (e: Exception) {
            resp.close()
            throw e
        }
        val requestId = requestIdOf(message)
        val isSse = resp.header("Content-Type").orEmpty().contains("text/event-stream")
        activeCalls += call
        try {
            // A launch on a cancelled scope never runs its body, so nothing else would close resp.
            val job = scope.launch { readBody(resp, call, isSse, requestId) }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    activeCalls -= call
                    resp.close()
                }
            }
        } catch (e: Exception) {
            activeCalls -= call
            resp.close()
            throw e
        }
        Unit
    }

    private fun readBody(resp: okhttp3.Response, call: okhttp3.Call, isSse: Boolean, requestId: JsonElement?) {
        try {
            resp.use { r ->
                val source = r.body?.source() ?: return
                if (isSse) {
                    SseReader.read(source) { ev -> if (ev.data.isNotBlank()) incoming.trySend(ev.data) }
                } else {
                    val body = source.readUtf8()
                    if (body.isNotBlank()) incoming.trySend(body.trim()) // 202 has no body
                }
            }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Any failure (I/O, oversized event, parser bug) fails the request instead of crashing the process.
            if (requestId != null && !call.isCanceled()) {
                incoming.trySend(
                    buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", requestId)
                        putJsonObject("error") {
                            put("code", -32000)
                            put(
                                "message",
                                "MCP endpoint unreachable: ${e.message ?: e.javaClass.simpleName}",
                            )
                        }
                    }.toString(),
                )
            }
        } finally {
            activeCalls -= call
        }
    }

    override fun close() {
        activeCalls.forEach { runCatching { it.cancel() } }
        scope.cancel()
        incoming.close()
    }
}

private val requestIdJson = Json { ignoreUnknownKeys = true }

/**
 * The id of a message we send that expects an answer: only messages with a `method` count, so
 * a response we send (for example a ping reply carrying the server's id) never yields an id.
 */
internal fun requestIdOf(message: String): JsonElement? = runCatching {
    val obj = requestIdJson.parseToJsonElement(message).jsonObject
    if (obj["method"] == null) null else obj["id"]?.takeIf { it !is JsonNull }
}.getOrNull()

// ---------------------------------------------------------------------------
// HTTP+SSE (the deprecated 2024-11-05 transport, still widely served)
// ---------------------------------------------------------------------------

/**
 * A persistent GET SSE stream delivers server messages; the first `endpoint`
 * event names the URL that client messages are POSTed to.
 */
internal class SseLegacyTransport(
    private val url: String,
    private val staticHeaders: Map<String, String>,
    private val authHeader: suspend () -> String?,
    private val client: OkHttpClient,
) : McpTransport {

    override val incoming = Channel<String>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val endpointReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    @Volatile private var call: okhttp3.Call? = null
    @Volatile private var postUrl: String? = null

    override suspend fun start(cwd: File) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .apply {
                authHeader()?.let { header("Authorization", it) }
                staticHeaders.forEach { (k, v) -> header(k, v) }
            }
            .build()
        val getCall = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
            .newCall(request)
        call = getCall
        val resp = try {
            getCall.execute()
        } catch (e: java.io.IOException) {
            throw ToolFailure("MCP endpoint unreachable: ${e.message ?: e.javaClass.simpleName}")
        }
        if (resp.code == 401) {
            resp.close()
            throw McpAuthRequiredException(
                McpProtocol.resourceMetadataFromChallenge(resp.header("WWW-Authenticate")),
                "The MCP server requires authorization (HTTP 401).",
            )
        }
        if (!resp.isSuccessful) {
            resp.close()
            throw ToolFailure("MCP SSE endpoint returned HTTP ${resp.code} ${resp.message}".trim())
        }
        val response = resp
        scope.launch {
            try {
                response.body?.source()?.use { source ->
                    SseReader.read(source) { ev ->
                        if (ev.data.isNotEmpty()) {
                            if (ev.event?.trim() == "endpoint") {
                                postUrl = resolveUrl(ev.data.trim())
                                endpointReady.complete(Unit)
                            } else {
                                incoming.trySend(ev.data)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Cancelled or connection dropped, channel close signals it.
            }
            incoming.close()
        }
        // initialize must not race the endpoint announcement.
        withTimeout(15_000) { endpointReady.await() }
    }

    override suspend fun send(message: String) = withContext(Dispatchers.IO) {
        val target = postUrl
            ?: throw ToolFailure("MCP server has not announced its message endpoint yet")
        val request = Request.Builder()
            .url(target)
            .header(McpProtocol.HEADER, McpProtocol.REMOTE_VERSION)
            .post(message.toRequestBody("application/json".toMediaTypeOrNull()))
            .apply {
                authHeader()?.let { header("Authorization", it) }
                staticHeaders.forEach { (k, v) -> header(k, v) }
            }
            .build()
        try {
            client.newCall(request).execute().use { resp ->
                if (resp.code == 401) {
                    throw McpAuthRequiredException(
                        McpProtocol.resourceMetadataFromChallenge(resp.header("WWW-Authenticate")),
                        "The MCP server requires authorization (HTTP 401).",
                    )
                }
                if (!resp.isSuccessful) {
                    throw ToolFailure("MCP endpoint returned HTTP ${resp.code} ${resp.message}".trim())
                }
                // The response, if any, arrives on the SSE stream.
            }
        } catch (e: java.io.IOException) {
            throw ToolFailure("MCP endpoint unreachable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    override fun close() {
        runCatching { call?.cancel() }
        incoming.close()
    }

    private fun resolveUrl(ref: String): String = try {
        java.net.URI(url).resolve(ref).toString()
    } catch (_: Exception) {
        ref
    }
}

/** Shared OkHttp client for remote MCP transports (tools can be slow: 5 min read). */
internal fun mcpHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.MINUTES)
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .build()
