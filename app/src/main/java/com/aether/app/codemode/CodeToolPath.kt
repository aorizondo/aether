package com.aether.app.codemode

import kotlinx.serialization.json.JsonPrimitive

object CodeToolPath {
    private const val ROOT = "tools"
    private const val MCP_PREFIX = "mcp__"
    private val identifier = Regex("[A-Za-z_$][A-Za-z0-9_$]*")
    private val reserved = setOf(
        "break", "case", "catch", "class", "const", "continue", "debugger", "default", "delete", "do",
        "else", "enum", "export", "extends", "false", "finally", "for", "function", "if", "import", "in",
        "instanceof", "new", "null", "return", "super", "switch", "this", "throw", "true", "try",
        "typeof", "var", "void", "while", "with", "yield", "let", "static", "implements", "interface",
        "package", "private", "protected", "public", "await", "async",
    )

    fun isIdentifier(segment: String): Boolean = identifier.matches(segment) && segment !in reserved

    fun render(segments: List<String>): String {
        val out = StringBuilder(ROOT)
        for (segment in segments) {
            if (isIdentifier(segment)) out.append('.').append(segment)
            else out.append('[').append(JsonPrimitive(segment).toString()).append(']')
        }
        return out.toString()
    }

    fun parse(path: String): List<String>? {
        val s = path.trim()
        if (!s.startsWith(ROOT)) return null
        var i = ROOT.length
        val segments = ArrayList<String>()
        while (i < s.length) {
            when (s[i]) {
                '.' -> {
                    val match = identifier.matchAt(s, i + 1) ?: return null
                    segments.add(match.value)
                    i += 1 + match.value.length
                }
                '[' -> {
                    val quote = s.getOrNull(i + 1)
                    if (quote != '"' && quote != '\'') return null
                    var j = i + 2
                    while (j < s.length && s[j] != quote) j += if (s[j] == '\\') 2 else 1
                    if (j >= s.length || s.getOrNull(j + 1) != ']') return null
                    segments.add(decodeEscapes(s.substring(i + 2, j)))
                    i = j + 2
                }
                else -> return null
            }
        }
        return segments
    }

    fun forRegistryName(name: String): List<String> {
        if (name.startsWith(MCP_PREFIX)) {
            val rest = name.removePrefix(MCP_PREFIX)
            val split = rest.indexOf("__")
            if (split > 0 && split + 2 < rest.length) {
                return listOf(rest.substring(0, split), rest.substring(split + 2))
            }
        }
        return listOf(name)
    }

    /** Decodes the body of a JS string literal (without quotes). */
    internal fun decodeEscapes(body: String): String {
        if (!body.contains('\\')) return body
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c != '\\' || i + 1 >= body.length) {
                out.append(c)
                i++
                continue
            }
            val e = body[i + 1]
            i += 2
            when (e) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                '0' -> out.append('\u0000')
                'u', 'x' -> {
                    val len = if (e == 'u') 4 else 2
                    val code = body.substring(i, minOf(body.length, i + len)).toIntOrNull(16)
                    if (code != null && i + len <= body.length) {
                        out.append(code.toChar())
                        i += len
                    } else {
                        out.append(e)
                    }
                }
                else -> out.append(e)
            }
        }
        return out.toString()
    }
}
