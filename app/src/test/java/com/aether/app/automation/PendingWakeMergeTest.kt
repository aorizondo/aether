package com.aether.app.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingWakeMergeTest {
    private fun block(n: Int) = "${WakeText.EVENT_HEADER}\n```json\n{\"id\":\"e$n\"}\n```"

    @Test fun `first busy wake becomes the pending wake`() {
        val pending = WakeText.mergePending(null, "check mail", block(1), now = 100)
        assertEquals("check mail", pending.prompt)
        assertEquals("check mail\n\n" + block(1), WakeText.pendingText(pending))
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
        assertEquals(3, WakeText.countBlocks(WakeText.pendingText(pending)))
        assertEquals(1L, pending.firstAt)
        val full = WakeText.mergePending(pending, "p", block(4), 4)
        assertEquals(3, WakeText.countBlocks(WakeText.pendingText(full)))
        assertTrue(full.dropped)
        assertTrue(WakeText.pendingText(full).endsWith(WakeText.DROPPED_NOTE))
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
        assertTrue(WakeText.utf8Size(WakeText.pendingText(two)) <= WakeText.PENDING_MAX_BYTES)
        assertEquals(1, WakeText.countBlocks(WakeText.pendingText(two)))
        val three = WakeText.mergePending(two, "p", big.replace("x", "z"), 3)
        assertTrue(WakeText.utf8Size(WakeText.pendingText(three)) <= WakeText.PENDING_MAX_BYTES)
    }

    @Test fun `counting blocks ignores text without the header`() {
        assertEquals(0, WakeText.countBlocks("plain prompt"))
        assertEquals(2, WakeText.countBlocks(block(1) + "\n\n" + block(2)))
    }

    @Test fun `an event merged during delivery leaves only the undelivered part`() {
        val delivered = WakeText.mergePending(null, "p", block(1), 1)
        val current = WakeText.mergePending(delivered, "p", block(2), 2)
        val rest = WakeText.remainder(current, delivered)!!
        assertEquals(listOf(block(2)), rest.blocks)
        // Recomposed with the automation prompt, and without the delivered block.
        assertEquals("p\n\n" + block(2), WakeText.pendingText(rest))
        assertFalse(WakeText.pendingText(rest).contains(block(1)))
    }

    @Test fun `nothing is left when nothing was merged`() {
        val delivered = WakeText.mergePending(null, "p", block(1), 1)
        assertNull(WakeText.remainder(delivered, delivered))
        assertNull(WakeText.remainder(null, delivered))
    }

    @Test fun `a drop note merged during delivery stays queued once`() {
        var delivered = WakeText.mergePending(null, "p", block(1), 1)
        delivered = WakeText.mergePending(delivered, "p", block(2), 2)
        delivered = WakeText.mergePending(delivered, "p", block(3), 3)
        val current = WakeText.mergePending(delivered, "p", block(4), 4)
        // Only the drop flag is left: no wake goes out without event data.
        assertTrue(current.dropped)
        assertNull(WakeText.remainder(current, delivered))
    }

    @Test fun `blocks being delivered do not count toward the limit of a new merge`() {
        var queued = WakeText.mergePending(null, "p", block(1), 1)
        queued = WakeText.mergePending(queued, "p", block(2), 2)
        queued = WakeText.mergePending(queued, "p", block(3), 3)
        val flying = queued.copy(inFlight = 3)
        val current = WakeText.mergePending(flying, "p", block(4), 4)
        assertFalse(current.dropped)
        assertEquals(listOf(block(4)), WakeText.remainder(current, flying)!!.blocks)
        assertEquals(0, WakeText.remainder(current, flying)!!.inFlight)
    }

    @Test fun `in flight blocks inside an old composed prompt are counted from prompt plus blocks`() {
        val old = PendingWake(block(1) + "\n\n" + block(2), 1, blocks = listOf(block(3)), inFlight = 3)
        assertFalse(WakeText.mergePending(old, "p", block(4), 4).dropped)
        assertTrue(WakeText.mergePending(old.copy(inFlight = 0), "p", block(4), 4).dropped)
    }

    @Test fun `a manual wake keeps its mark`() {
        val manual = WakeText.mergePending(null, "p", null, 1, manual = true)
        assertTrue(manual.manual)
        assertTrue(WakeText.mergePending(manual, "p", block(1), 2).manual)
        assertTrue(WakeText.mergePending(WakeText.mergePending(null, "p", null, 1), "p", null, 2, manual = true).manual)
    }
}
