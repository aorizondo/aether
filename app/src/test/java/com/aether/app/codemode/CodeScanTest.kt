package com.aether.app.codemode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeScanTest {
    @Test
    fun collectsDotCalls() {
        val r = CodeScan.scan("const a = await tools.github.create_issue({ title: 'x' });")
        assertEquals(listOf("tools.github.create_issue"), r.paths)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun collectsBracketCallsAndTolerantWhitespace() {
        val r = CodeScan.scan("await tools [ \"my-server\" ] . x (1);\nawait tools\n  .a\n  .b ()")
        assertEquals(listOf("""tools["my-server"].x""", "tools.a.b"), r.paths)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun deduplicatesInFirstSeenOrder() {
        val r = CodeScan.scan("tools.b.x(); tools.a.y(); tools.b.x(); tools['a'].y()")
        assertEquals(listOf("tools.b.x", "tools.a.y"), r.paths)
    }

    @Test
    fun ignoresStringsAndComments() {
        val code = """
            const s = "tools.x.a(";
            const t = 'tools.x.b(';
            // tools.x.c()
            /* tools.x.d() */
            tools.real.call();
        """.trimIndent()
        val r = CodeScan.scan(code)
        assertEquals(listOf("tools.real.call"), r.paths)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun ignoresRejectedWordsInsideStringsAndComments() {
        val r = CodeScan.scan("const s = 'import eval( require(';\n// import x\n/* new Function */")
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun templateLiteralsHideTextButExposeSubstitutions() {
        val r = CodeScan.scan("const s = `tools.x.a() \${await tools.y.b(`nested \${tools.z.c()}`)} tools.x.d()`;")
        assertEquals(listOf("tools.y.b", "tools.z.c"), r.paths)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun templateSubstitutionWithBracesDoesNotEndEarly() {
        val r = CodeScan.scan("const s = `\${ {a: 1}.a } \${tools.q.r()}`; tools.after.x();")
        assertEquals(listOf("tools.q.r", "tools.after.x"), r.paths)
    }

    @Test
    fun regexLiteralsAreSkipped() {
        val r = CodeScan.scan("const re = /tools\\.x\\.a(/g; const n = a / b; tools.ok.run();")
        assertEquals(listOf("tools.ok.run"), r.paths)
        assertTrue(r.errors.isEmpty())
    }

    @Test
    fun templateLiteralBracketNameWithoutSubstitutionIsLiteral() {
        val r = CodeScan.scan("tools[`a`].b()")
        assertEquals(listOf("tools.a.b"), r.paths)
    }

    @Test
    fun rejectsImportRequireEvalFunction() {
        assertTrue(CodeScan.scan("import fs from 'fs'").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const m = await import('x')").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const m = require('x')").errors.isNotEmpty())
        assertTrue(CodeScan.scan("eval('1')").errors.isNotEmpty())
        assertTrue(CodeScan.scan("Function('return 1')()").errors.isNotEmpty())
        assertTrue(CodeScan.scan("new Function('return 1')").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const F = new Function").errors.isNotEmpty())
    }

    @Test
    fun rejectsComputedAccessOnTools() {
        val r = CodeScan.scan("const n = 'a'; tools[n].x()")
        assertTrue(r.errors.isNotEmpty())
        assertTrue(r.paths.isEmpty())
        assertTrue(CodeScan.scan("tools[`a\${n}`].x()").errors.isNotEmpty())
    }

    @Test
    fun rejectsToolsUsedAsValue() {
        assertTrue(CodeScan.scan("const t = tools;").errors.isNotEmpty())
        assertTrue(CodeScan.scan("run(tools)").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const c = {...tools};").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const f = tools.a.b;").errors.isNotEmpty())
        assertTrue(CodeScan.scan("list.map(tools.a.b)").errors.isNotEmpty())
    }

    @Test
    fun memberNamedToolsOnOtherObjectsIsNotAToolsReference() {
        val r = CodeScan.scan("const n = input.tools.length; other.import(1)")
        assertTrue(r.errors.isEmpty())
        assertTrue(r.paths.isEmpty())
    }

    @Test
    fun rejectsGlobalThisThisToolsInternalCallAndIdentifierEscapes() {
        assertTrue(CodeScan.scan("globalThis.tools.a.b()").errors.isNotEmpty())
        assertTrue(CodeScan.scan("this.tools.a.b()").errors.isNotEmpty())
        assertTrue(CodeScan.scan("__call('tools.a.b', {})").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const t\\u006fols = 1;").errors.isNotEmpty())
        assertTrue(CodeScan.scan("this.count = 1; const x = this.other;").errors.isEmpty())
    }

    @Test
    fun backslashInARegexMisreadAsDivisionIsAllowed() {
        assertTrue(CodeScan.scan("if (x) /\\d/.test(y) { go(); }").errors.isEmpty())
        assertTrue(CodeScan.scan("const ok = /\\u0041/.test(s);").errors.isEmpty())
        assertTrue(CodeScan.scan("const t\\u006fols = 1;").errors.isNotEmpty())
        assertTrue(CodeScan.scan("const \\u0074ools = 1;").errors.isNotEmpty())
    }
}
