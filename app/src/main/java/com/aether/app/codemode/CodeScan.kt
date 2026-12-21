package com.aether.app.codemode

data class CodeScanResult(val paths: List<String>, val errors: List<String>)

/**
 * Advisory scan of a Code Mode program: it lists the tool paths the code names literally and rejects
 * obvious ways around them (imports, eval, the Function constructor, computed `tools` access,
 * `globalThis`, `this.tools`, the internal `__call`, and unicode escapes in identifiers). It is
 * not a security boundary: JavaScript can always hide access in ways a token scan misses.
 * The enforcement point is `HeadlessToolHost.call`, which checks the canonical tool path of
 * every call the program makes.
 */
object CodeScan {
    fun scan(code: String): CodeScanResult {
        val lexer = Lexer(code)
        lexer.run(inTemplate = false)
        val tokens = lexer.tokens
        val paths = LinkedHashSet<String>()
        val errors = LinkedHashSet<String>()
        if (lexer.escapedIdentifier) errors.add("unicode escapes in identifiers are not allowed")
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (tok.kind != Kind.IDENT) continue
            val prev = tokens.getOrNull(i - 1)
            val next = tokens.getOrNull(i + 1)
            val afterMember = prev != null && prev.kind == Kind.PUNCT && (prev.text == "." || prev.text == "?.")
            when (tok.text) {
                "import" -> if (!afterMember) errors.add("import is not allowed")
                "require" -> if (next.isPunct("(")) errors.add("require() is not allowed")
                "eval" -> if (next.isPunct("(")) errors.add("eval() is not allowed")
                "Function" -> if (next.isPunct("(") || prev.isIdent("new")) {
                    errors.add("Function constructor is not allowed")
                }
                "globalThis" -> errors.add("globalThis is not allowed")
                "this" -> if (next.isPunct(".") || next.isPunct("?.") || next.isPunct("[")) {
                    if (tokens.getOrNull(i + 2).let { it.isIdent("tools") || it?.kind == Kind.STRING }) errors.add("this.tools is not allowed")
                }
                "__call", "__tree", "__pump", "__resume", "__S" -> errors.add("${tok.text} is internal and not allowed")
                "tools" -> if (!afterMember) scanTools(tokens, i, paths, errors)
            }
        }
        return CodeScanResult(paths.toList(), errors.toList())
    }

    private fun scanTools(tokens: List<Tok>, start: Int, paths: MutableSet<String>, errors: MutableSet<String>) {
        val segments = ArrayList<String>()
        var j = start + 1
        while (j < tokens.size) {
            val t = tokens[j]
            if (t.kind == Kind.PUNCT && (t.text == "." || t.text == "?.") && tokens.getOrNull(j + 1)?.kind == Kind.IDENT) {
                segments.add(tokens[j + 1].text)
                j += 2
            } else if (t.kind == Kind.PUNCT && t.text == "[") {
                val key = tokens.getOrNull(j + 1)
                if (key?.kind == Kind.STRING && tokens.getOrNull(j + 2).isPunct("]")) {
                    segments.add(key.text)
                    j += 3
                } else {
                    errors.add("computed access on tools is not allowed; use a literal tool name")
                    return
                }
            } else {
                break
            }
        }
        if (segments.isEmpty()) {
            errors.add("tools can only be used as tools.<namespace>.<tool>(...)")
            return
        }
        val path = CodeToolPath.render(segments)
        if (tokens.getOrNull(j).isPunct("(")) {
            paths.add(path)
        } else {
            errors.add("$path must be called directly, not passed or assigned")
        }
    }

    private fun Tok?.isPunct(text: String) = this != null && kind == Kind.PUNCT && this.text == text

    private fun Tok?.isIdent(text: String) = this != null && kind == Kind.IDENT && this.text == text

    private enum class Kind { IDENT, STRING, PUNCT, REGEX }

    private class Tok(val kind: Kind, val text: String)

    private val ESCAPE = Regex("""\\u(?:[0-9a-fA-F]{4}|\{[0-9a-fA-F]+\})""")

    private val regexKeywords = setOf(
        "return", "typeof", "case", "in", "of", "delete", "void", "throw", "new", "instanceof",
        "do", "else", "yield", "await",
    )

    /** Tokenizer that drops comments and keeps string contents out of the identifier stream. */
    private class Lexer(private val s: String) {
        val tokens = ArrayList<Tok>()
        /** A unicode escape sits next to identifier characters outside strings, regexes and comments. */
        var escapedIdentifier = false
        private var pos = 0

        fun run(inTemplate: Boolean) {
            var depth = 0
            while (pos < s.length) {
                val c = s[pos]
                when {
                    c.isWhitespace() -> pos++
                    s.startsWith("//", pos) -> while (pos < s.length && s[pos] != '\n') pos++
                    s.startsWith("/*", pos) -> {
                        val end = s.indexOf("*/", pos + 2)
                        pos = if (end < 0) s.length else end + 2
                    }
                    c == '"' || c == '\'' -> string(c)
                    c == '`' -> template()
                    c == '/' && regexAllowed() -> regex()
                    isIdentChar(c) -> {
                        val begin = pos
                        while (pos < s.length && isIdentChar(s[pos])) pos++
                        tokens.add(Tok(Kind.IDENT, s.substring(begin, pos)))
                    }
                    else -> {
                        if (c == '\\') checkEscape()
                        if (inTemplate) {
                            if (c == '{') depth++
                            if (c == '}') {
                                if (depth == 0) {
                                    pos++
                                    return
                                }
                                depth--
                            }
                        }
                        punct()
                    }
                }
            }
        }

        private fun checkEscape() {
            val m = ESCAPE.matchAt(s, pos) ?: return
            val before = s.getOrNull(pos - 1)
            val after = s.getOrNull(pos + m.value.length)
            if ((before != null && isIdentChar(before)) || (after != null && isIdentChar(after))) escapedIdentifier = true
        }

        private fun isIdentChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'

        private fun punct() {
            when {
                s.startsWith("...", pos) -> {
                    tokens.add(Tok(Kind.PUNCT, "..."))
                    pos += 3
                }
                s.startsWith("?.", pos) && !s.getOrElse(pos + 2) { ' ' }.isDigit() -> {
                    tokens.add(Tok(Kind.PUNCT, "?."))
                    pos += 2
                }
                else -> {
                    tokens.add(Tok(Kind.PUNCT, s[pos].toString()))
                    pos++
                }
            }
        }

        private fun string(quote: Char) {
            pos++
            val begin = pos
            while (pos < s.length && s[pos] != quote && s[pos] != '\n') {
                pos += if (s[pos] == '\\') 2 else 1
            }
            val end = minOf(pos, s.length)
            if (pos < s.length && s[pos] == quote) pos++
            tokens.add(Tok(Kind.STRING, CodeToolPath.decodeEscapes(s.substring(begin, end))))
        }

        private fun template() {
            pos++
            val begin = pos
            var plain = true
            while (pos < s.length && s[pos] != '`') {
                if (s[pos] == '\\') {
                    pos += 2
                } else if (s.startsWith("\${", pos)) {
                    plain = false
                    pos += 2
                    run(inTemplate = true)
                } else {
                    pos++
                }
            }
            val end = minOf(pos, s.length)
            if (pos < s.length) pos++
            tokens.add(Tok(Kind.STRING, if (plain) CodeToolPath.decodeEscapes(s.substring(begin, end)) else ""))
        }

        private fun regexAllowed(): Boolean {
            val prev = tokens.lastOrNull() ?: return true
            return when (prev.kind) {
                Kind.STRING, Kind.REGEX -> false
                Kind.IDENT -> prev.text in regexKeywords
                Kind.PUNCT -> prev.text != ")" && prev.text != "]" && prev.text != "}"
            }
        }

        private fun regex() {
            pos++
            var inClass = false
            while (pos < s.length && s[pos] != '\n') {
                val c = s[pos]
                if (c == '\\') {
                    pos += 2
                    continue
                }
                if (c == '[') inClass = true
                if (c == ']') inClass = false
                pos++
                if (c == '/' && !inClass) break
            }
            while (pos < s.length && isIdentChar(s[pos])) pos++
            tokens.add(Tok(Kind.REGEX, ""))
        }
    }
}
