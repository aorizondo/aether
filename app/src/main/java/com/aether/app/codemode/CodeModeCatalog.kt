package com.aether.app.codemode

import com.aether.app.llm.ToolSchema

/** One round's tool schemas split into those the model sees directly and those reached through `execute`. */
class CodeModeSplit(val direct: List<ToolSchema>, val hidden: List<ToolSchema>, val entries: List<CodeToolEntry>)

object CodeModeCatalog {
    /** Code Mode only pays off when more tools than this would be hidden. */
    const val MAX_DIRECT_FALLBACK = 5
    private const val MCP_PREFIX = "mcp__"
    private const val LANGUAGE_SERVER_TOOL = "lsp"
    private const val CONFIG_REFERENCE_TOOL = "reference_read"
    private const val NAMES_PER_NAMESPACE = 8
    private const val PROMPT_BUDGET = 2_048

    fun isHidden(name: String): Boolean =
        name.startsWith(MCP_PREFIX) || name == LANGUAGE_SERVER_TOOL || name == CONFIG_REFERENCE_TOOL

    /**
     * Splits [schemas], which the caller already limited to what this round allows (read-only tools
     * only in Plan mode). Returns null, so every tool stays direct, when at most
     * [MAX_DIRECT_FALLBACK] tools would be hidden.
     */
    fun split(schemas: List<ToolSchema>, readOnly: (String) -> Boolean): CodeModeSplit? {
        val hidden = schemas.filter { isHidden(it.name) }
        if (hidden.size <= MAX_DIRECT_FALLBACK) return null
        return CodeModeSplit(schemas.filterNot { isHidden(it.name) }, hidden, entries(hidden, readOnly))
    }

    fun entries(hidden: List<ToolSchema>, readOnly: (String) -> Boolean): List<CodeToolEntry> {
        val seen = HashSet<String>()
        return hidden.mapNotNull { schema ->
            val segments = CodeToolPath.forRegistryName(schema.name)
            val path = CodeToolPath.render(segments)
            if (!seen.add(path)) return@mapNotNull null
            CodeToolEntry(
                path = path,
                name = schema.name,
                namespace = if (segments.size > 1) segments.first() else schema.name,
                description = schema.description,
                signature = ToolSignature.render(path, schema.parametersJson, schema.description),
                readOnly = readOnly(schema.name),
            )
        }
    }

    /** The system prompt section: how to call the hidden tools, and which namespaces exist. About 2 KB at most. */
    fun promptText(entries: List<CodeToolEntry>): String {
        val out = StringBuilder()
        out.append("\n\n## Code Mode tools\n")
        out.append("The tools listed below are not in your tool list. Call them only inside the `execute` tool, which runs JavaScript: ")
        out.append("`await tools.<namespace>.<tool>({...})` resolves to the parsed JSON result, or to a string when the output is not JSON, ")
        out.append("and a failed call throws. Use `search(\"query\")` inside `execute` to get exact signatures before calling a tool you have not used. ")
        out.append("All other tools are normal tool calls.\n")
        val groups = entries.groupBy { it.namespace }.toSortedMap()
        for ((namespace, items) in groups) {
            val names = items.map { CodeToolPath.forRegistryName(it.name).last() }.sorted()
            val shown = names.take(NAMES_PER_NAMESPACE).joinToString(", ")
            val more = if (names.size > NAMES_PER_NAMESPACE) ", ... (+${names.size - NAMES_PER_NAMESPACE} more)" else ""
            val line = "- $namespace (${items.size}): $shown$more\n"
            if (out.length + line.length > PROMPT_BUDGET) {
                out.append("- ... more namespaces: use search()\n")
                break
            }
            out.append(line)
        }
        return out.toString()
    }
}
