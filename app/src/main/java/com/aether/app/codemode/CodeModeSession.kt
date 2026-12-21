package com.aether.app.codemode

import com.aether.app.core.ToolCallData
import com.aether.app.llm.ToolSchema
import com.aether.app.tools.ToolResult
import kotlinx.serialization.json.JsonObject

/**
 * Per-run Code Mode state for the agent loop: whether it is active, which tools the current
 * round hides, and how an `execute` call turns nested tool calls into ordinary tool calls.
 * Keeps the logic out of the already very large run loop.
 */
class CodeModeSession(private val runtime: CodeModeRuntime? = CodeModeRuntime.shared()) {
    private var ready: Boolean? = null
    @Volatile private var catalog: List<CodeToolEntry> = emptyList()

    /**
     * The split for this round, or null when every tool stays direct: Code Mode off in Settings,
     * no usable sandbox, a failed self-test, or too few hidden tools.
     */
    suspend fun plan(enabled: Boolean, schemas: List<ToolSchema>, readOnly: (String) -> Boolean): CodeModeSplit? {
        if (!enabled || runtime == null) return null
        val split = CodeModeCatalog.split(schemas, readOnly) ?: return null
        // Only a pass is remembered here; the runtime caches definite failures and backs off after transient ones.
        val usable = ready == true || (runtime.selfTest() == null).also { if (it) ready = true }
        if (!usable) return null
        catalog = split.entries
        return split
    }

    /**
     * Runs one `execute` call. [runNested] runs a nested tool call through the normal approval,
     * hook and redaction pipeline and returns its result.
     */
    suspend fun execute(
        args: JsonObject,
        callId: String,
        runNested: suspend (ToolCallData) -> ToolResult,
    ): ToolResult {
        val engine = runtime ?: return ToolResult(false, "Code Mode is not available on this device.")
        val code = ExecuteTool.codeOf(args) ?: return ToolResult(false, "execute requires code.")
        val entries = catalog
        val byPath = entries.associateBy { it.path }
        var nested = 0
        val host = object : CodeToolHost {
            override val catalog = entries
            override suspend fun call(path: String, args: JsonObject): CodeCallResult {
                val entry = byPath[path] ?: return CodeCallResult(false, "Unknown tool $path. Use search() to find the right path.")
                if (entry.name in FORBIDDEN_NESTED) return CodeCallResult(false, "${entry.name} cannot be called from execute.")
                val result = runNested(ToolCallData(id = "$callId~${++nested}", name = entry.name, argumentsJson = args.toString()))
                return CodeCallResult(result.ok, result.output)
            }
            override suspend fun search(query: String, namespace: String?, limit: Int, offset: Int) =
                CodeModeSearch.search(entries, query, namespace, limit, offset)
        }
        // Interactive runs may wait on approval cards, so only their wall clock is longer; unattended ones stay strict.
        val limits = if (kotlin.coroutines.coroutineContext[com.aether.app.automation.UnattendedRun] == null)
            CodeLimits(wallClockMs = INTERACTIVE_WALL_MS) else CodeLimits()
        val result = engine.run(code, JsonObject(emptyMap()), host, limits)
        return ToolResult(result.ok, ExecuteTool.format(result))
    }

    companion object {
        /** Wall-clock cap for an interactive execute: long enough for the user to read approval cards. */
        const val INTERACTIVE_WALL_MS = 15L * 60_000
        private val FORBIDDEN_NESTED = setOf(ExecuteTool.NAME, "task", "ask_user")
    }
}
