package com.aether.app.tools.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A JSON-RPC error answer. [status] is the HTTP status when the error came over HTTP. */
class McpRpcException(
    val code: Int,
    message: String,
    val data: JsonElement? = null,
    val status: Int? = null,
) : Exception(message)

/** A non-success HTTP status without a usable JSON-RPC error body. */
class McpHttpException(val status: Int, message: String) : Exception(message)

/** A request exceeded its own timeout. */
class McpTimeoutException(message: String) : IOException(message)

/** The stdio server process ended (EOF on its output) while a request was waiting. */
class McpProcessExitedException(message: String) : IOException(message)

/** The stdio process ended before it wrote any valid JSON-RPC line: a startup failure, not evidence of a protocol era. */
class McpProcessStartupException(message: String) : IOException(message)

/** A stdio line or SSE event exceeded [MAX_MESSAGE_BYTES]. */
class McpMessageTooLargeException(message: String) : IOException(message)

/** Cap for one SSE event and one stdio line, so a hostile or broken server cannot exhaust memory. */
const val MAX_MESSAGE_BYTES = 4 * 1024 * 1024

/**
 * Reads one line (terminated by `\n`, a trailing `\r` is dropped); null at end of stream.
 * Throws [McpMessageTooLargeException] when the line is longer than [max] characters.
 */
internal fun readBoundedLine(reader: java.io.Reader, max: Int = MAX_MESSAGE_BYTES): String? {
    val sb = StringBuilder()
    while (true) {
        val c = reader.read()
        if (c < 0) return if (sb.isEmpty()) null else sb.toString().removeSuffix("\r")
        if (c == '\n'.code) return sb.toString().removeSuffix("\r")
        if (sb.length >= max) throw McpMessageTooLargeException("MCP server sent a line longer than $max characters")
        sb.append(c.toChar())
    }
}

/** Wire details of protocol 2026-07-28 that need no I/O. */
internal object ModernProtocol {
    const val VERSION = "2026-07-28"
    const val META_VERSION = "io.modelcontextprotocol/protocolVersion"
    const val META_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
    const val META_CLIENT_INFO = "io.modelcontextprotocol/clientInfo"
    const val HEADER_VERSION = "MCP-Protocol-Version"
    const val HEADER_METHOD = "Mcp-Method"
    const val HEADER_NAME = "Mcp-Name"
    const val CLIENT_NAME = "Aether"
    const val CLIENT_VERSION = "0.4-alpha"
    const val DEFAULT_TIMEOUT_MS = 30_000L

    /** [params] with `_meta` carrying version, capabilities and client info; protocol keys always win. */
    fun withMeta(params: JsonObject?, version: String = VERSION): JsonObject {
        val existing = params?.get("_meta") as? JsonObject
        val meta = buildJsonObject {
            existing?.forEach { (k, v) -> put(k, v) }
            put(META_VERSION, version)
            putJsonObject(META_CAPABILITIES) {
                putJsonObject("extensions") { putJsonObject(McpEvents.EXTENSION_KEY) {} }
            }
            putJsonObject(META_CLIENT_INFO) {
                put("name", CLIENT_NAME)
                put("version", CLIENT_VERSION)
            }
        }
        return buildJsonObject {
            params?.forEach { (k, v) -> if (k != "_meta") put(k, v) }
            put("_meta", meta)
        }
    }

    fun requestLine(id: Long, method: String, params: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }.toString()

    fun notificationLine(method: String, params: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
    }.toString()

    /** Per-request HTTP headers; [params] are the caller's params before `_meta` injection. */
    fun headersFor(method: String, params: JsonObject?, version: String = VERSION): Map<String, String> {
        val out = linkedMapOf(HEADER_VERSION to version, HEADER_METHOD to method)
        if (method == McpEvents.METHOD_STREAM) {
            (params?.get("name") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
                ?.let { out[HEADER_NAME] = it }
        }
        return out
    }

    /** `data.supported` of a -32022 error. */
    fun supportedVersionsOf(data: JsonElement?): List<String> =
        ((data as? JsonObject)?.get("supported") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    /** Versions whose wire format this client implements. With one entry the -32022 retry never fires; it is kept for the next version. */
    val IMPLEMENTED_VERSIONS = setOf(VERSION)

    /** A listed version other than [current] that this client implements. */
    fun retryVersion(current: String, supported: List<String>): String? =
        supported.filter { it != current && it in IMPLEMENTED_VERSIONS }.maxOrNull()

    /** The result object, or an exception for an error answer or an `input_required` result. */
    fun resultOf(response: JsonObject, method: String): JsonObject {
        (response["error"] as? JsonObject)?.let { err ->
            throw McpRpcException(
                (err["code"] as? JsonPrimitive)?.intOrNull ?: 0,
                (err["message"] as? JsonPrimitive)?.contentOrNull ?: err.toString(),
                err["data"],
            )
        }
        val result = response["result"] as? JsonObject ?: JsonObject(emptyMap())
        val type = (result["resultType"] as? JsonPrimitive)?.contentOrNull
        if (type != null && type != "complete") {
            throw McpRpcException(-32603, "MCP $method returned resultType '$type', which Aether cannot answer")
        }
        return result
    }
}

/** Minimal 2026-07-28 JSON-RPC client: no initialize, `_meta` on every request. */
internal interface McpModernClient {
    val isAlive: Boolean

    /** One request; returns the `result` object. Throws [McpRpcException] for error answers. */
    suspend fun request(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = ModernProtocol.DEFAULT_TIMEOUT_MS,
    ): JsonObject

    /**
     * A long-lived request (no timeout) whose notifications go to [onNotification] while it runs.
     * Returns when the server answers; cancelling the caller cancels the request on the wire.
     */
    suspend fun stream(
        method: String,
        params: JsonObject,
        onNotification: (method: String, params: JsonObject?) -> Unit,
    ): JsonObject

    fun close()
}

/** Meta injection, resultType handling and the single -32022 retry shared by both transports. */
internal abstract class ModernClientBase : McpModernClient {

    @Volatile protected var version: String = ModernProtocol.VERSION

    /** Sends one request and returns the JSON-RPC response object (result or error). */
    protected abstract suspend fun exchange(
        method: String,
        original: JsonObject,
        params: JsonObject,
        version: String,
        onNotification: ((String, JsonObject?) -> Unit)?,
    ): JsonObject

    override suspend fun request(method: String, params: JsonObject, timeoutMs: Long): JsonObject =
        call(method, params, timeoutMs, null)

    override suspend fun stream(
        method: String,
        params: JsonObject,
        onNotification: (String, JsonObject?) -> Unit,
    ): JsonObject = call(method, params, 0, onNotification)

    private suspend fun call(
        method: String,
        params: JsonObject,
        timeoutMs: Long,
        onNotification: ((String, JsonObject?) -> Unit)?,
    ): JsonObject {
        var retried = false
        while (true) {
            val used = version
            try {
                val response = try {
                    if (timeoutMs > 0) {
                        withTimeout(timeoutMs) {
                            exchange(method, params, ModernProtocol.withMeta(params, used), used, onNotification)
                        }
                    } else {
                        exchange(method, params, ModernProtocol.withMeta(params, used), used, onNotification)
                    }
                } catch (e: TimeoutCancellationException) {
                    throw McpTimeoutException("MCP $method timed out after ${timeoutMs}ms")
                }
                return ModernProtocol.resultOf(response, method)
            } catch (e: McpRpcException) {
                // Raised by resultOf for a 200 answer, or by exchange itself for a non-2xx HTTP answer.
                if (e.code == McpEvents.ERROR_UNSUPPORTED_PROTOCOL_VERSION && !retried) {
                    val next = ModernProtocol.retryVersion(used, ModernProtocol.supportedVersionsOf(e.data))
                    if (next != null) {
                        retried = true
                        version = next
                        continue
                    }
                }
                throw e
            }
        }
    }
}

/** Runs [block] (blocking I/O) off the caller's thread and cancels [call] when the caller is cancelled. */
private suspend fun <T> runCancellable(call: Call, block: () -> T): T = coroutineScope {
    val job = async(Dispatchers.IO) { block() }
    try {
        job.await()
    } catch (e: CancellationException) {
        call.cancel()
        throw e
    }
}

private val modernJson = Json { ignoreUnknownKeys = true }

private fun parseObject(text: String): JsonObject? =
    runCatching { modernJson.parseToJsonElement(text) as? JsonObject }.getOrNull()

// ---------------------------------------------------------------------------
// HTTP: one POST per request, answered by JSON or a per-request SSE stream
// ---------------------------------------------------------------------------

internal class HttpModernClient(
    private val url: String,
    private val staticHeaders: Map<String, String>,
    private val authHeader: suspend () -> String?,
    baseClient: OkHttpClient,
) : ModernClientBase() {

    // Timeouts are enforced by the coroutine (withTimeout), so streams may stay quiet.
    private val client = baseClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val mediaJson = "application/json".toMediaTypeOrNull()
    private val nextId = AtomicLong(1)
    private val active: MutableSet<Call> = ConcurrentHashMap.newKeySet()
    @Volatile private var closed = false

    override val isAlive: Boolean get() = !closed

    private class ResponseComplete : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    override suspend fun exchange(
        method: String,
        original: JsonObject,
        params: JsonObject,
        version: String,
        onNotification: ((String, JsonObject?) -> Unit)?,
    ): JsonObject {
        if (closed) throw IOException("MCP listener is closed")
        val id = nextId.getAndIncrement()
        val token = authHeader()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/event-stream")
            .apply {
                token?.let { header("Authorization", it) }
                staticHeaders.forEach { (k, v) -> header(k, v) }
                ModernProtocol.headersFor(method, original, version).forEach { (k, v) -> header(k, v) }
            }
            .post(ModernProtocol.requestLine(id, method, params).toRequestBody(mediaJson))
            .build()
        val call = client.newCall(request)
        return runCancellable(call) { read(call, id, onNotification) }
    }

    /** Blocking; runs on Dispatchers.IO. */
    private fun read(call: Call, id: Long, onNotification: ((String, JsonObject?) -> Unit)?): JsonObject {
        active += call
        try {
            val resp = try {
                call.execute()
            } catch (e: IOException) {
                throw IOException("MCP endpoint unreachable: ${e.message ?: e.javaClass.simpleName}", e)
            }
            resp.use { r ->
                if (r.code == 401) {
                    throw McpAuthRequiredException(
                        McpProtocol.resourceMetadataFromChallenge(r.header("WWW-Authenticate")),
                        "The MCP server requires authorization (HTTP 401).",
                    )
                }
                val source = r.body?.source()
                val isSse = r.header("Content-Type").orEmpty().contains("text/event-stream")
                if (isSse && r.isSuccessful && source != null) {
                    var answer: JsonObject? = null
                    try {
                        SseReader.read(source) { ev ->
                            val obj = parseObject(ev.data) ?: return@read
                            val m = (obj["method"] as? JsonPrimitive)?.contentOrNull
                            if (m != null) {
                                if (obj["id"] == null || obj["id"] is JsonNull) {
                                    runCatching { onNotification?.invoke(m, obj["params"] as? JsonObject) }
                                }
                            } else if ((obj["id"] as? JsonPrimitive)?.contentOrNull == id.toString() &&
                                (obj.containsKey("result") || obj.containsKey("error"))
                            ) {
                                answer = obj
                                throw ResponseComplete()
                            }
                        }
                    } catch (_: ResponseComplete) {
                        // Response received; the rest of the stream is not needed.
                    }
                    return answer ?: throw IOException("MCP stream ended without a response")
                }
                val text = source?.readUtf8().orEmpty()
                val obj = parseObject(text)
                if (obj != null && (obj.containsKey("result") || obj.containsKey("error"))) {
                    (obj["error"] as? JsonObject)?.let { err ->
                        if (!r.isSuccessful) {
                            throw McpRpcException(
                                (err["code"] as? JsonPrimitive)?.intOrNull ?: 0,
                                (err["message"] as? JsonPrimitive)?.contentOrNull ?: err.toString(),
                                err["data"],
                                r.code,
                            )
                        }
                    }
                    return obj
                }
                if (!r.isSuccessful) {
                    throw McpHttpException(r.code, "MCP endpoint returned HTTP ${r.code} ${r.message}".trim())
                }
                throw McpHttpException(r.code, "MCP endpoint returned an unusable response (HTTP ${r.code})")
            }
        } finally {
            active -= call
        }
    }

    override fun close() {
        closed = true
        active.forEach { runCatching { it.cancel() } }
    }
}

// ---------------------------------------------------------------------------
// stdio: a dedicated listener process, newline-delimited JSON-RPC
// ---------------------------------------------------------------------------

internal class StdioModernClient(
    private val serverName: String,
    private val processFactory: (File) -> Process,
) : ModernClientBase() {

    private val nextId = AtomicLong(1)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val streams = ConcurrentHashMap<String, (String, JsonObject?) -> Unit>()
    private val writeMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var dead = false
    @Volatile private var sawOutput = false

    override val isAlive: Boolean get() = !dead && process?.isAlive == true

    /** Spawns the process and starts reading its stdout. Spawn failures propagate unchanged. */
    suspend fun start(cwd: File) {
        withContext(Dispatchers.IO) {
            val proc = processFactory(cwd)
            process = proc
            writer = proc.outputStream.bufferedWriter()
            scope.launch {
                var failure: IOException? = null
                try {
                    proc.inputStream.bufferedReader().use { reader ->
                        while (true) {
                            val line = readBoundedLine(reader) ?: break
                            if (line.isNotBlank()) handle(line)
                        }
                    }
                } catch (e: McpMessageTooLargeException) {
                    // Kept as is so the watcher can tell it apart and end instead of replaying the same event.
                    failure = e
                    runCatching { proc.destroy() }
                } catch (_: Exception) {
                    // Destroyed or IO error: treated as the end of the stream.
                }
                markDead(failure)
            }
        }
    }

    /** Fails every waiting request with [error], by default as a process exit. */
    private fun markDead(error: IOException? = null) {
        dead = true
        val closedError = error ?: exitError()
        pending.values.forEach { it.completeExceptionally(closedError) }
    }

    /** An exit after valid JSON-RPC output is a real exit; before any output it is a failed startup. */
    private fun exitError(): IOException {
        val message = "MCP server '$serverName' closed the connection"
        return if (sawOutput) McpProcessExitedException(message) else McpProcessStartupException(message)
    }

    private fun handle(line: String) {
        val obj = parseObject(line) ?: return
        if (obj.containsKey("jsonrpc")) sawOutput = true
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull
        val rawId = obj["id"]?.takeIf { it !is JsonNull }
        if (method != null) {
            if (rawId == null) {
                val params = obj["params"] as? JsonObject
                val sub = subscriptionIdOf(params)
                val target = if (sub != null) streams[sub] else streams.values.singleOrNull()
                runCatching { target?.invoke(method, params) }
            } else {
                reply(rawId, method)
            }
            return
        }
        val key = (rawId as? JsonPrimitive)?.contentOrNull ?: return
        pending.remove(key)?.complete(obj)
    }

    /** `{}` for ping, method-not-found for any other server request. */
    private fun reply(id: JsonElement, method: String) {
        val line = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            if (method == "ping") {
                put("result", buildJsonObject {})
            } else {
                putJsonObject("error") {
                    put("code", -32601)
                    put("message", "Method not found: $method")
                }
            }
        }.toString()
        scope.launch { runCatching { writeLine(line) } }
    }

    private suspend fun writeLine(line: String) {
        val w = writer ?: throw IOException("MCP server '$serverName' is not running")
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                w.write(line)
                w.newLine()
                w.flush()
            }
        }
    }

    override suspend fun exchange(
        method: String,
        original: JsonObject,
        params: JsonObject,
        version: String,
        onNotification: ((String, JsonObject?) -> Unit)?,
    ): JsonObject {
        if (dead) throw exitError()
        val id = nextId.getAndIncrement()
        val key = id.toString()
        val deferred = CompletableDeferred<JsonObject>()
        pending[key] = deferred
        if (onNotification != null) streams[key] = onNotification
        try {
            if (dead) throw exitError()
            writeLine(ModernProtocol.requestLine(id, method, params))
            return deferred.await()
        } catch (e: CancellationException) {
            if (!dead) {
                withContext(NonCancellable) {
                    runCatching {
                        writeLine(
                            ModernProtocol.notificationLine(
                                "notifications/cancelled",
                                buildJsonObject { put("requestId", id) },
                            ),
                        )
                    }
                }
            }
            throw e
        } finally {
            pending.remove(key)
            streams.remove(key)
        }
    }

    override fun close() {
        markDead()
        runCatching { process?.destroy() }
        process = null
        scope.cancel()
    }
}
