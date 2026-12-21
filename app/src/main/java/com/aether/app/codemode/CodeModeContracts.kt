package com.aether.app.codemode

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

data class CodeToolEntry(
    val path: String,        // e.g. tools.github.create_issue or tools["my-server"].x
    val name: String,        // registry tool name, e.g. mcp__github__create_issue
    val namespace: String,   // e.g. github
    val description: String,
    val signature: String,   // TS-like, from ToolSignature
    val readOnly: Boolean,
)
data class CodeSearchResult(val items: List<CodeToolEntry>, val remaining: Int, val nextOffset: Int?)
data class CodeCallResult(val ok: Boolean, val output: String)
data class CodeLimits(
    val maxCalls: Int = 50, val maxResultChars: Int = 65_536,
    val maxOutputChars: Int = 32_768,
    /** Budget for JavaScript compute time; time a nested tool call spends running or waiting is not counted. */
    val timeoutMs: Long = 120_000,
    /** Wall-clock cap for the whole run including nested calls. Headless runs keep the default: the same as [timeoutMs]. */
    val wallClockMs: Long = timeoutMs,
)
data class CodeRunResult(
    val ok: Boolean, val value: JsonElement?, val logs: String,
    val error: String?, val calls: Int,
)
interface CodeToolHost {
    val catalog: List<CodeToolEntry>
    suspend fun call(path: String, args: JsonObject): CodeCallResult
    suspend fun search(query: String, namespace: String?, limit: Int, offset: Int): CodeSearchResult
}
interface CodeRunner {
    suspend fun run(code: String, input: JsonObject, host: CodeToolHost, limits: CodeLimits): CodeRunResult
}
