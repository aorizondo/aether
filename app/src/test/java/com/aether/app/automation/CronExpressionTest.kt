package com.aether.app.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CronExpressionTest {
    private val madrid = ZoneId.of("Europe/Madrid")

    private fun at(text: String, zone: ZoneId = madrid): ZonedDateTime = ZonedDateTime.of(java.time.LocalDateTime.parse(text), zone)

    private fun next(expr: String, after: String, zone: ZoneId = madrid): String? =
        CronExpression.parse(expr).next(at(after, zone))?.toLocalDateTime()?.toString()

    @Test fun `steps and lists`() {
        assertEquals("2026-03-10T10:15", next("*/15 * * * *", "2026-03-10T10:07"))
        assertEquals("2026-03-10T10:30", next("*/15 * * * *", "2026-03-10T10:15"))
        assertEquals("2026-03-10T12:00", next("0 8,12,18 * * *", "2026-03-10T09:00"))
        assertEquals("2026-03-10T10:20", next("10-30/10 10 * * *", "2026-03-10T10:10"))
    }

    @Test fun `strictly after and minute precision`() {
        assertEquals("2026-03-11T09:00", next("0 9 * * *", "2026-03-10T09:00"))
        assertEquals("2026-03-10T09:00", next("0 9 * * *", "2026-03-10T08:59:59"))
    }

    @Test fun `names and day of week seven`() {
        assertEquals("2026-03-16T09:00", next("0 9 * * MON", "2026-03-10T10:00"))
        assertEquals("2026-03-15T00:00", next("0 0 * * 7", "2026-03-10T10:00"))
        assertEquals("2026-03-15T00:00", next("0 0 * * sun", "2026-03-10T10:00"))
        assertEquals("2026-06-01T00:00", next("0 0 1 JUN *", "2026-03-10T10:00"))
        assertEquals("2026-03-13T09:00", next("0 9 * * mon-fri", "2026-03-12T10:00"))
    }

    @Test fun `vixie OR when both day fields are restricted`() {
        // 2026-03-10 is a Tuesday: the 13th (Friday) or any Monday, whichever comes first.
        assertEquals("2026-03-13T00:00", next("0 0 13 * 1", "2026-03-10T10:00"))
        assertEquals("2026-03-16T00:00", next("0 0 13 * 1", "2026-03-13T10:00"))
        // Only one restricted: AND with the wildcard.
        assertEquals("2026-04-13T00:00", next("0 0 13 * *", "2026-03-13T10:00"))
    }

    @Test fun `dst gap shifts forward`() {
        // 2026-03-29 02:00 -> 03:00 in Europe/Madrid.
        val result = CronExpression.parse("30 2 * * *").next(at("2026-03-29T01:00"))!!
        assertEquals("2026-03-29T03:30+02:00[Europe/Madrid]", result.toString())
    }

    @Test fun `dst overlap takes the earlier offset`() {
        // 2026-10-25 03:00 +02:00 -> 02:00 +01:00 in Europe/Madrid.
        val first = CronExpression.parse("30 2 * * *").next(at("2026-10-25T01:00"))!!
        assertEquals("2026-10-25T02:30+02:00[Europe/Madrid]", first.toString())
        val after = CronExpression.parse("30 2 * * *").next(first)!!
        assertEquals("2026-10-26T02:30+01:00[Europe/Madrid]", after.toString())
    }

    @Test fun `leap day and the 366 day cap`() {
        assertEquals("2028-02-29T00:00", next("0 0 29 2 *", "2027-03-01T00:00"))
        assertNull(next("0 0 29 2 *", "2026-12-21T00:00"))
        assertNull(next("0 0 31 2 *", "2026-01-01T00:00"))
    }

    @Test fun `invalid expressions explain what is wrong`() {
        for (bad in listOf("", "* * * *", "* * * * * *", "60 * * * *", "* 24 * * *", "* * 0 * *", "* * * 13 *", "* * * * 8",
            "*/0 * * * *", "a * * * *", "5-1 * * * *", "1,,2 * * * *", "* * * FOO *")) {
            assertThrows(bad, IllegalArgumentException::class.java) { CronExpression.parse(bad) }
        }
        assertEquals("Cron needs 5 fields (minute hour day-of-month month day-of-week), got 4: \"* * * *\"",
            assertThrows(IllegalArgumentException::class.java) { CronExpression.parse("* * * *") }.message)
    }
}
