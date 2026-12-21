package com.aether.app.codemode

import com.aether.app.tools.Schema
import com.aether.app.tools.Tool
import com.aether.app.tools.ToolContext
import com.aether.app.tools.ToolResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The model-facing `execute` tool. The agent loop intercepts it and runs the code through
 * [CodeModeRuntime]; [execute] itself only runs where nothing intercepts it (side questions).
 */
class ExecuteTool(val session: CodeModeSession? = null) : Tool {
    override val name = NAME
    override val description =
        "Run JavaScript that calls the tools listed under Code Mode tools in the system prompt. " +
            "Plain JavaScript only: no imports, no require, no timers, no fetch. " +
            "Call tools as `await tools.<namespace>.<tool>({...})`; the result is the parsed JSON, or a string when the output is not JSON, and a failed call throws. " +
            "Use `search(\"query\")` or `search({query, namespace, limit, offset})` to find tools and their exact signatures. " +
            "Use `return` to give back a value (it must be JSON serializable); console.log output is included in the result. " +
            "Combine several calls and filter large results inside the code so only what you need comes back. " +
            "Limits: ${CodeLimits().maxCalls} tool calls, ${CodeLimits().maxOutputChars / 1024} KiB of output, ${CodeLimits().timeoutMs / 1000} s of JavaScript time (waiting for approvals does not count; ${CodeModeSession.INTERACTIVE_WALL_MS / 60_000} minutes overall, ${CodeLimits().wallClockMs / 1000} s overall in automations). " +
            "Calls started but not awaited before the program returns still run, but their results are discarded. " +
            "Every tool call inside still asks for approval like a normal call."
    override val parametersSchema: JsonObject = Schema.obj(
        mapOf("code" to Schema.string("JavaScript body. It runs inside an async function: use await and return.")),
        required = listOf("code"),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        ToolResult(false, "execute is not available here. Call the tools directly instead.")

    companion object {
        const val NAME = "execute"
        const val MAX_RESULT_CHARS = 32 * 1024

        /** What the model reads back: the returned value or the error, then the console output. */
        fun format(result: CodeRunResult, maxChars: Int = MAX_RESULT_CHARS): String {
            val out = StringBuilder()
            if (result.ok) {
                val value: JsonElement = result.value ?: JsonNull
                out.append("Result: ").append(value.toString())
            } else {
                out.append("Error: ").append(result.error ?: "The program failed.")
            }
            if (result.logs.isNotBlank()) out.append("\n\nConsole output:\n").append(result.logs.trimEnd())
            out.append("\n\n(").append(result.calls).append(" tool call").append(if (result.calls == 1) "" else "s").append(")")
            return CodeModeProtocol.clip(out.toString(), maxChars)
        }

        /** The `code` argument, or null when it is missing or blank. */
        fun codeOf(args: JsonObject): String? =
            (args["code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}
