package com.aether.app.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingWakeMergeTest {
    private fun block(n: Int) = "${WakeText.EVENT_HEADER}\n```json\n{\"id\":\"e$n\"}\n```"

    @Test fun `first busy wake becomes the pending wake`() {
        val pending = WakeText.mergePending(null, "check mail", block(1), now = 100)
        assertEquals("check mail\n\n" + block(1), pending.prompt)
        assertEquals(100L, pending.firstAt)
        assertEquals(0, pending.attempts)
    }

    @Test fun `a timer wake while one is pending changes nothing`() {
        val first = WakeText.mergePending(null, "tick", null, now = 100)
        assertEquals(first, WakeText.mergePending(first, "tick", null, now = 200))
    }

    @Test fun `new events are appended up to three blocks`() {
        var pending = WakeText.mergePending(null, "p", block(1), 1)
        pending = WakeText.mergePending(pending, "p", block(2), 2)
        pending = WakeText.mergePending(pending, "p", block(3), 3)
        assertEquals(3, WakeText.countBlocks(pending.prompt))
        assertEquals(1L, pending.firstAt)
        val full = WakeText.mergePending(pending, "p", block(4), 4)
        assertEquals(3, WakeText.countBlocks(full.prompt))
        assertTrue(full.prompt.endsWith(WakeText.DROPPED_NOTE))
        // The drop note is added once.
        assertEquals(full, WakeText.mergePending(full, "p", block(5), 5))
    }

    @Test fun `the same event delivered twice is kept once`() {
        val pending = WakeText.mergePending(null, "p", block(1), 1)
        assertEquals(pending, WakeText.mergePending(pending, "p", block(1), 2))
    }

    @Test fun `merged text never exceeds 16 KiB`() {
        val big = "${WakeText.EVENT_HEADER}\n```json\n" + "x".repeat(9_000) + "\n```"
        val one = WakeText.mergePending(null, "p", big, 1)
        val two = WakeText.mergePending(one, "p", big.replace("x", "y"), 2)
        assertTrue(WakeText.utf8Size(two.prompt) <= WakeText.PENDING_MAX_BYTES)
        assertEquals(1, WakeText.countBlocks(two.prompt))
        val three = WakeText.mergePending(two, "p", big.replace("x", "z"), 3)
        assertTrue(WakeText.utf8Size(three.prompt) <= WakeText.PENDING_MAX_BYTES)
    }

    @Test fun `counting blocks ignores text without the header`() {
        assertEquals(0, WakeText.countBlocks("plain prompt"))
        assertEquals(2, WakeText.countBlocks(block(1) + "\n\n" + block(2)))
    }
}
