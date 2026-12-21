package com.aether.app.tools.mcp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

class McpStdioStartupTest {

    private class FakeProcess(stdout: String) : Process() {
        private val input = ByteArrayInputStream(stdout.toByteArray())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {}
    }

    private suspend fun failureFor(stdout: String): Throwable {
        val client = StdioModernClient("s") { FakeProcess(stdout) }
        client.start(File("."))
        return try {
            client.request("server/discover")
            fail("expected a failure")
            error("unreachable")
        } catch (e: Exception) {
            e
        } finally {
            client.close()
        }
    }

    @Test
    fun `exit without any output is a startup failure`() = runBlocking {
        assertTrue(failureFor("") is McpProcessStartupException)
        assertTrue(failureFor("npm ERR! not json\n") is McpProcessStartupException)
    }

    @Test
    fun `exit after a json rpc line is a real exit`() = runBlocking {
        val line = """{"jsonrpc":"2.0","method":"notifications/message","params":{}}""" + "\n"
        assertTrue(failureFor(line) is McpProcessExitedException)
    }
}
