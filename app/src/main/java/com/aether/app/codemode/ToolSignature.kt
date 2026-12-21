package com.aether.app.codemode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object ToolSignature {
    private const val MAX_DEPTH = 8
    private const val MAX_COMMENT = 120
    private const val INDENT = "  "

    fun render(path: String, schema: JsonObject?, description: String? = null): String {
        val args = if (schema == null || schema.isEmpty()) "{}" else renderType(schema, 0, 0)
        val lead = description?.let { comment(it) }?.let { "/** $it */\n" } ?: ""
        return "$lead$path(args: $args): Promise<unknown>"
    }

    private fun renderType(schema: JsonElement, depth: Int, level: Int): String {
        if (schema !is JsonObject || depth > MAX_DEPTH) return "unknown"
        val enumValues = schema["enum"] as? JsonArray
        if (enumValues != null) {
            return union(enumValues.map { literal(it) })
        }
        if (schema.containsKey("const")) return literal(schema.getValue("const"))
        for (key in listOf("anyOf", "oneOf")) {
            val options = schema[key] as? JsonArray
            if (options != null && options.isNotEmpty()) {
                return union(options.map { renderType(it, depth + 1, level) })
            }
        }
        val all = schema["allOf"] as? JsonArray
        if (all != null && all.isNotEmpty()) {
            return all.map { renderType(it, depth + 1, level) }.distinct().joinToString(" & ")
        }
        val types = when (val type = schema["type"]) {
            is JsonPrimitive -> listOfNotNull(type.contentOrNull)
            is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            else -> emptyList()
        }
        if (types.isEmpty()) {
            return if (schema["properties"] is JsonObject) renderObject(schema, depth, level) else "unknown"
        }
        return union(types.map { renderTyped(it, schema, depth, level) })
    }

    private fun renderTyped(type: String, schema: JsonObject, depth: Int, level: Int): String = when (type) {
        "string" -> "string"
        "number", "integer" -> "number"
        "boolean" -> "boolean"
        "null" -> "null"
        "array" -> {
            val items = schema["items"]
            val element = if (items == null) "unknown" else renderType(items, depth + 1, level)
            if (element.contains(" | ") || element.contains(" & ")) "($element)[]" else "$element[]"
        }
        "object" -> renderObject(schema, depth, level)
        else -> "unknown"
    }

    private fun renderObject(schema: JsonObject, depth: Int, level: Int): String {
        val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.toSet()
            ?: emptySet()
        val additional = schema["additionalProperties"]
        val indexType = when {
            additional is JsonPrimitive && additional.contentOrNull == "true" -> "unknown"
            additional is JsonObject -> renderType(additional, depth + 1, level + 1)
            else -> null
        }
        if (properties.isEmpty()) {
            return if (indexType != null) "Record<string, $indexType>" else "{}"
        }
        val members = ArrayList<Pair<String?, String>>()
        for ((name, value) in properties) {
            val optional = if (name in required) "" else "?"
            val type = renderType(value, depth + 1, level + 1)
            val doc = ((value as? JsonObject)?.get("description") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.let { comment(it) }
            members.add(doc to "${propertyName(name)}$optional: $type")
        }
        if (indexType != null) members.add(null to "[key: string]: $indexType")
        val multiline = members.any { it.first != null }
        if (!multiline) return members.joinToString("; ", "{ ", " }") { it.second }
        val pad = INDENT.repeat(level + 1)
        val out = StringBuilder("{\n")
        for ((doc, member) in members) {
            if (doc != null) out.append(pad).append("/** ").append(doc).append(" */\n")
            out.append(pad).append(member).append(";\n")
        }
        return out.append(INDENT.repeat(level)).append('}').toString()
    }

    private fun union(parts: List<String>): String {
        val distinct = parts.distinct()
        return if (distinct.isEmpty()) "unknown" else distinct.joinToString(" | ")
    }

    private fun literal(value: JsonElement): String = when {
        value is JsonNull -> "null"
        value is JsonPrimitive && value.isString -> value.toString()
        value is JsonPrimitive -> value.content
        else -> "unknown"
    }

    private fun propertyName(name: String): String =
        if (CodeToolPath.isIdentifier(name)) name else JsonPrimitive(name).toString()

    private fun comment(text: String): String? {
        val flat = text.replace(Regex("\\s+"), " ").replace("*/", "* /").trim()
        if (flat.isEmpty()) return null
        return if (flat.length > MAX_COMMENT) flat.take(MAX_COMMENT - 3).trimEnd() + "..." else flat
    }
}
