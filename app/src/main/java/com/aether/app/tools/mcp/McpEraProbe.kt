package com.aether.app.tools.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

/** What a server's `server/discover` answer says about its protocol era. */
sealed interface EraVerdict {
    /** Speaks 2026-07-28; [eventsSupported] is true when its capabilities list the events extension. */
    data class Modern(val eventsSupported: Boolean) : EraVerdict

    /** Only the legacy initialize handshake: no events. */
    object Legacy : EraVerdict

    /**
     * No evidence either way (auth, 5xx, network, a stdio timeout); report and retry later. Never cached.
     * [timedOut] marks a stdio probe that got no answer in time; [auth] carries the 401 of an HTTP probe.
     */
    data class Unknown(
        val reason: String,
        val timedOut: Boolean = false,
        val auth: McpAuthRequiredException? = null,
    ) : EraVerdict
}

/** Where verdicts are remembered; values are opaque strings. */
interface EraCacheStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class MemoryEraCache : EraCacheStore {
    private val map = ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
}

/**
 * The single seam for protocol negotiation of listener connections: classifies
 * `server/discover` outcomes and caches the verdict per server config hash for
 * 24 hours. Tool-call connections never use it.
 */
class McpEraProbe(
    private val cache: EraCacheStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /** The cached verdict if it is still fresh. */
    fun cached(config: McpServerConfig): EraVerdict? =
        cache.get(cacheKey(config))?.let { decode(it, clock()) }

    private val timeouts = ConcurrentHashMap<String, Int>()

    /**
     * Cached verdict, else the result of [discover]; every verdict except [EraVerdict.Unknown] is cached.
     * After [MAX_TIMEOUTS] consecutive timed-out probes the server is taken for legacy for [SHORT_TTL_MS] only.
     */
    suspend fun verdict(config: McpServerConfig, discover: suspend () -> EraVerdict): EraVerdict {
        cached(config)?.let { return it }
        val key = cacheKey(config)
        val fresh = discover()
        if (fresh is EraVerdict.Unknown) {
            if (!fresh.timedOut) {
                timeouts.remove(key)
                return fresh
            }
            val count = (timeouts[key] ?: 0) + 1
            if (count < MAX_TIMEOUTS) {
                timeouts[key] = count
                return fresh
            }
            timeouts.remove(key)
            cache.put(key, encode(EraVerdict.Legacy, clock(), short = true))
            return EraVerdict.Legacy
        }
        timeouts.remove(key)
        cache.put(key, encode(fresh, clock()))
        return fresh
    }

    fun forget(config: McpServerConfig) = cache.put(cacheKey(config), "")

    companion object {
        const val TTL_MS = 24L * 60 * 60 * 1000
        const val SHORT_TTL_MS = 60L * 60 * 1000
        const val MAX_TIMEOUTS = 3
        const val HTTP_TIMEOUT_MS = 15_000L
        const val STDIO_TIMEOUT_MS = 45_000L
        const val METHOD_DISCOVER = "server/discover"

        private val modernErrors = setOf(
            McpEvents.ERROR_UNSUPPORTED_PROTOCOL_VERSION,
            McpEvents.ERROR_MISSING_REQUIRED_CLIENT_CAPABILITY,
            McpEvents.ERROR_HEADER_MISMATCH,
        )

        fun cacheKey(config: McpServerConfig): String = "era." + configHash(config)

        /** Identity of everything that decides which server this is; secrets enter only as part of the hash. */
        fun configHash(config: McpServerConfig): String = WorkspaceTrust.sha256(
            listOf(
                config.name, config.type, config.url.orEmpty(), config.command,
                config.args.joinToString("\u0001"),
                config.env.entries.sortedBy { it.key }.joinToString("\u0001") { it.key + "=" + it.value },
                config.headers.entries.sortedBy { it.key }.joinToString("\u0001") { it.key + "=" + it.value },
            ).joinToString("\u0000"),
        )

        fun isModernErrorCode(code: Int): Boolean = code in modernErrors

        /** True when `capabilities.extensions` of a discover result lists the events extension. */
        fun eventsSupported(result: JsonObject): Boolean =
            ((result["capabilities"] as? JsonObject)?.get("extensions") as? JsonObject)
                ?.containsKey(McpEvents.EXTENSION_KEY) == true

        /** A successful `server/discover` result. Anything that does not look like one is legacy. */
        fun classifyDiscover(result: JsonObject): EraVerdict =
            if (result["capabilities"] is JsonObject || result["supportedVersions"] is JsonArray) {
                EraVerdict.Modern(eventsSupported(result))
            } else {
                EraVerdict.Legacy
            }

        /**
         * A failed `server/discover`. stdio: a recognised modern error is modern; any other JSON-RPC
         * error, or the process exiting after it wrote JSON-RPC output, is legacy; a timeout or I/O error is no evidence (a slow
         * npx or proot start must not look legacy). HTTP: only 400/404/405 without a modern JSON-RPC
         * error, or a 2xx with a non-modern JSON-RPC error, is legacy; 401/403/5xx/network are not evidence.
         */
        fun classifyFailure(error: Throwable, remote: Boolean): EraVerdict {
            if (error is McpRpcException && isModernErrorCode(error.code)) return EraVerdict.Modern(false)
            if (!remote) {
                return when (error) {
                    is McpRpcException, is McpProcessExitedException -> EraVerdict.Legacy
                    // Both count toward the three-strike rule: a slow or failing startup is not a legacy server.
                    is McpTimeoutException, is McpProcessStartupException ->
                        EraVerdict.Unknown(error.message ?: "Timed out", timedOut = true)
                    else -> EraVerdict.Unknown(error.message ?: error.javaClass.simpleName)
                }
            }
            return when (error) {
                is McpRpcException -> {
                    val status = error.status
                    if (status == null || status in 200..299 || status in legacyStatuses) EraVerdict.Legacy
                    else EraVerdict.Unknown("MCP server answered HTTP $status")
                }
                is McpHttpException ->
                    if (error.status in legacyStatuses) EraVerdict.Legacy
                    else EraVerdict.Unknown(error.message ?: "HTTP ${error.status}")
                is McpAuthRequiredException -> EraVerdict.Unknown("Authorization required", auth = error)
                else -> EraVerdict.Unknown(error.message ?: error.javaClass.simpleName)
            }
        }

        private val legacyStatuses = setOf(400, 404, 405)

        /** Sends `server/discover` over [client] and classifies the outcome. */
        internal suspend fun run(
            client: McpModernClient,
            remote: Boolean,
            timeoutMs: Long = if (remote) HTTP_TIMEOUT_MS else STDIO_TIMEOUT_MS,
        ): EraVerdict =
            try {
                classifyDiscover(client.request(METHOD_DISCOVER, JsonObject(emptyMap()), timeoutMs))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                classifyFailure(e, remote)
            }

        /** [short] is a legacy guess from repeated timeouts, kept for [SHORT_TTL_MS] only. */
        fun encode(verdict: EraVerdict, at: Long, short: Boolean = false): String = when (verdict) {
            is EraVerdict.Modern -> (if (verdict.eventsSupported) "modern-events" else "modern") + "|" + at
            EraVerdict.Legacy -> (if (short) "legacy-short" else "legacy") + "|$at"
            is EraVerdict.Unknown -> ""
        }

        /** Null when malformed or older than [TTL_MS] ([SHORT_TTL_MS] for a short legacy guess). */
        fun decode(raw: String, now: Long): EraVerdict? {
            val parts = raw.split("|")
            if (parts.size != 2) return null
            val at = parts[1].toLongOrNull() ?: return null
            val ttl = if (parts[0] == "legacy-short") SHORT_TTL_MS else TTL_MS
            if (now - at >= ttl || at > now + TTL_MS) return null
            return when (parts[0]) {
                "modern-events" -> EraVerdict.Modern(true)
                "modern" -> EraVerdict.Modern(false)
                "legacy", "legacy-short" -> EraVerdict.Legacy
                else -> null
            }
        }
    }
}
