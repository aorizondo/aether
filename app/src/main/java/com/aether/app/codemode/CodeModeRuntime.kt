package com.aether.app.codemode

import android.content.Context
import androidx.javascriptengine.EvaluationFailedException
import androidx.javascriptengine.EvaluationResultSizeLimitExceededException
import androidx.javascriptengine.IsolateTerminatedException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.MemoryLimitExceededException
import androidx.javascriptengine.SandboxDeadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Runs Code Mode programs in a JavaScript isolate. The isolate never calls out: the program queues
 * tool calls, `__pump` hands them to this loop, the host runs them in order, and `__resume` settles
 * the program's promises. [CodeLimits.timeoutMs] budgets JavaScript time only; [CodeLimits.wallClockMs]
 * caps the whole run, including nested calls that wait (for example for the user's approval). On any JavaScript error,
 * timeout or cancellation only this run's isolate is closed; the shared sandbox is reset only when
 * it died or ran out of memory.
 */
class CodeModeRuntime(context: Context) : CodeRunner {
    private val provider = JsSandboxProvider.get(context)
    private val selfTestLock = Mutex()
    private var selfTestDone = false
    private var selfTestVerdict: String? = null
    private var transientFailure: String? = null
    private var transientAtNs = 0L
    private var transientAttempts = 0

    override suspend fun run(code: String, input: JsonObject, host: CodeToolHost, limits: CodeLimits): CodeRunResult {
        if (code.isBlank()) return failure("No code was given.", 0)
        if (code.length > CodeModeProtocol.CODE_MAX_CHARS) return failure("The code is too long (limit ${CodeModeProtocol.CODE_MAX_CHARS} characters).", 0)
        val fitted = CodeModeProtocol.fitInput(input)
            ?: return failure("The input is too large (limit ${CodeModeProtocol.INPUT_MAX_CHARS} characters even without the event data).", 0)
        val scan = CodeScan.scan(code)
        if (scan.errors.isNotEmpty()) return failure("The code was not run: ${scan.errors.joinToString("; ")}.", 0)
        val isolate = try { provider.newIsolate(HEAP_BYTES) }
            catch (e: JsSandboxUnavailableException) { return failure(e.message ?: "The JavaScript sandbox is unavailable.", 0) }
        val counter = IntArray(1)
        var failed: Throwable? = null
        try {
            return withTimeoutOrNull(limits.wallClockMs) { drive(isolate, code, fitted, host, limits, counter) }
                ?: failure("The program ran longer than ${limits.wallClockMs / 1000} seconds overall and was stopped.", counter[0])
        } catch (e: JsTimeBudgetExceeded) {
            return failure("The program used more than ${limits.timeoutMs / 1000} seconds of JavaScript time and was stopped.", counter[0])
        } catch (e: CancellationException) {
            throw e
        } catch (e: MemoryLimitExceededException) {
            // Only this isolate is closed; the sandbox is reset only when it is dead.
            return failure("The program used too much memory (limit ${HEAP_BYTES / (1024 * 1024)} MiB) and was stopped.", counter[0])
        } catch (e: SandboxDeadException) {
            failed = e
            return failure("The JavaScript sandbox stopped unexpectedly. Try again.", counter[0])
        } catch (e: IsolateTerminatedException) {
            return failure("The program was terminated.", counter[0])
        } catch (e: EvaluationResultSizeLimitExceededException) {
            return failure("The program produced too much data at once.", counter[0])
        } catch (e: EvaluationFailedException) {
            return failure("The code could not run: ${e.message.orEmpty().take(500)}", counter[0])
        } catch (e: IllegalArgumentException) {
            return failure("The JavaScript runtime sent an unreadable message: ${e.message}", counter[0])
        } catch (e: Exception) {
            return failure("The JavaScript runtime failed: ${e.message ?: e.javaClass.simpleName}", counter[0])
        } finally {
            provider.release(isolate, failed)
        }
    }

    private class JsTimeBudgetExceeded : RuntimeException() {
        override fun fillInStackTrace(): Throwable = this
    }

    private suspend fun drive(
        isolate: JavaScriptIsolate,
        code: String,
        input: JsonObject,
        host: CodeToolHost,
        limits: CodeLimits,
        counter: IntArray,
    ): CodeRunResult {
        var budgetNs = limits.timeoutMs * 1_000_000L
        // Only time inside the isolate counts; nested tool calls run between evaluations.
        suspend fun eval(script: String): PumpMessage {
            val started = System.nanoTime()
            val text = if (budgetNs <= 0) null else withTimeoutOrNull((budgetNs / 1_000_000L).coerceAtLeast(1)) {
                isolate.evaluateJavaScriptAsync(script).awaitFuture()
            }
            budgetNs -= System.nanoTime() - started
            if (text == null) throw JsTimeBudgetExceeded()
            return CodeModeProtocol.decodePump(text)
        }
        var searches = 0
        val queue = ArrayDeque<PumpCall>()
        suspend fun execute(next: PumpCall): Pair<Boolean, String> = when {
            next.path == CodeModeProtocol.SEARCH_PATH ->
                if (++searches > MAX_SEARCHES) false to "Too many search() calls in one program."
                else searchResult(host, next.args)
            counter[0] >= limits.maxCalls -> false to "Tool call limit reached (${limits.maxCalls} per execution)."
            else -> { counter[0]++; hostCall(host, next) }
        }
        var message = eval(CodeModeProtocol.startScript(code, input, host.catalog, limits))
        while (true) {
            when (val current = message) {
                is PumpMessage.Done -> {
                    // Calls the program issued before it returned (`a(); b(); return`) still run; their results are dropped.
                    while (true) { execute(queue.removeFirstOrNull() ?: break) }
                    val logs = CodeModeProtocol.clip(current.logs, limits.maxOutputChars)
                    return if (current.error != null) CodeRunResult(false, null, logs, current.error, counter[0])
                    else CodeRunResult(true, current.value ?: JsonNull, logs, null, counter[0])
                }
                is PumpMessage.Calls -> queue.addAll(current.calls)
            }
            val next = queue.removeFirstOrNull()
            if (next == null) {
                message = eval("__pump(true);")
                continue
            }
            val outcome = execute(next)
            val literal = if (outcome.first) CodeModeProtocol.resultLiteral(outcome.second, limits.maxResultChars)
                else CodeModeProtocol.stringLiteral(CodeModeProtocol.clip(outcome.second, limits.maxResultChars))
            message = eval(CodeModeProtocol.resumeScript(next.id, outcome.first, literal, block = queue.isEmpty()))
        }
    }

    private suspend fun hostCall(host: CodeToolHost, call: PumpCall): Pair<Boolean, String> =
        try { host.call(call.path, call.args).let { it.ok to it.output } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { false to "Tool call failed: ${e.message ?: e.javaClass.simpleName}" }

    private suspend fun searchResult(host: CodeToolHost, args: JsonObject): Pair<Boolean, String> = try {
        val query = (args["query"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val namespace = (args["namespace"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val limit = ((args["limit"] as? JsonPrimitive)?.intOrNull ?: 10).coerceIn(1, 50)
        val offset = ((args["offset"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
        true to CodeModeProtocol.searchResultJson(host.search(query, namespace, limit, offset))
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { false to "search failed: ${e.message ?: e.javaClass.simpleName}" }

    private fun failure(message: String, calls: Int) = CodeRunResult(false, null, "", message, calls)

    /**
     * Runs a tiny program that calls a fake tool and `search`, and checks the round trip.
     * Returns null when Code Mode works on this device, else a short reason. Definite verdicts
     * (missing WebView feature, wrong round-trip result) are kept for the process; a transient
     * failure (for example a slow WebView start) is not, and is retried with exponential backoff (5 s doubling to 10 min) at most 5 times, then Code Mode stays off until restart.
     */
    suspend fun selfTest(): String? = selfTestLock.withLock {
        if (selfTestDone) return@withLock selfTestVerdict
        transientFailure?.let {
            val backoff = minOf(RETRY_BACKOFF_NS shl (transientAttempts - 1).coerceIn(0, 20), MAX_BACKOFF_NS)
            if (transientAttempts >= MAX_TRANSIENT_ATTEMPTS || System.nanoTime() - transientAtNs < backoff) return@withLock it
        }
        val outcome = try { checkRoundTrip() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { SelfTestOutcome("Code Mode self-test failed: ${e.message ?: e.javaClass.simpleName}", definite = false) }
        if (outcome.reason == null || outcome.definite || provider.isPermanentlyUnavailable) {
            selfTestVerdict = outcome.reason
            selfTestDone = true
            transientFailure = null
        } else {
            transientFailure = outcome.reason
            transientAttempts++
            transientAtNs = System.nanoTime()
        }
        outcome.reason
    }

    private class SelfTestOutcome(val reason: String?, val definite: Boolean)

    private suspend fun checkRoundTrip(): SelfTestOutcome {
        val entry = CodeToolEntry(
            path = "tools.selftest.echo", name = "mcp__selftest__echo", namespace = "selftest",
            description = "Echo", signature = "tools.selftest.echo(args: { n: number }): Promise<unknown>", readOnly = true,
        )
        var seen: JsonObject? = null
        val host = object : CodeToolHost {
            override val catalog = listOf(entry)
            override suspend fun call(path: String, args: JsonObject): CodeCallResult {
                seen = args
                return CodeCallResult(true, "{\"n\":2}")
            }
            override suspend fun search(query: String, namespace: String?, limit: Int, offset: Int) =
                CodeModeSearch.search(catalog, query, namespace, limit, offset)
        }
        val result = run(
            "const r = await tools.selftest.echo({ n: 1 }); const s = await search('echo'); console.log('ok'); return { sum: r.n + 1, found: s.items.length };",
            JsonObject(emptyMap()), host, CodeLimits(maxCalls = 5, timeoutMs = 10_000),
        )
        if (!result.ok) return SelfTestOutcome("Code Mode self-test failed: ${result.error}", definite = false)
        val value = result.value as? JsonObject
        val sum = (value?.get("sum") as? JsonPrimitive)?.intOrNull
        val found = (value?.get("found") as? JsonPrimitive)?.intOrNull
        val sent = (seen?.get("n") as? JsonPrimitive)?.intOrNull
        if (sum != 3 || found != 1 || sent != 1 || !result.logs.contains("ok")) return SelfTestOutcome("Code Mode self-test returned unexpected results.", definite = true)
        return SelfTestOutcome(null, definite = true)
    }

    companion object {
        const val HEAP_BYTES = 32L * 1024 * 1024
        private const val MAX_SEARCHES = 200
        private const val RETRY_BACKOFF_NS = 5_000_000_000L
        private const val MAX_BACKOFF_NS = 600_000_000_000L
        /** After this many transient failures Code Mode stays off until the app restarts. */
        private const val MAX_TRANSIENT_ATTEMPTS = 5

        @Volatile private var instance: CodeModeRuntime? = null

        /** The runtime over the app's shared sandbox, or null before any component has created the provider. */
        fun shared(): CodeModeRuntime? {
            val provider = JsSandboxProvider.existing() ?: return null
            return instance ?: synchronized(this) { instance ?: CodeModeRuntime(provider.context).also { instance = it } }
        }
    }
}
