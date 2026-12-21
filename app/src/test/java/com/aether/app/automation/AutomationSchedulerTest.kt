package com.aether.app.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AutomationSchedulerTest {
    private val utc = ZoneId.of("UTC")
    private val minute = 60_000L

    private fun at(text: String) = ZonedDateTime.parse(text).toInstant().toEpochMilli()

    @Test fun `manual and event triggers have no due`() {
        assertNull(AutomationTiming.nextDue(AutomationTrigger(TriggerType.MANUAL), 0, null, 1000, utc))
        assertNull(AutomationTiming.nextDue(AutomationTrigger(TriggerType.EVENT, server = "s", event = "e"), 0, null, 1000, utc))
    }

    @Test fun `at fires once and is never due again after it ran`() {
        val trigger = AutomationTrigger(TriggerType.AT, at = 5_000)
        assertEquals(5_000L, AutomationTiming.nextDue(trigger, 0, null, 1_000, utc))
        // Overdue but not yet fired: still due so it runs once as late.
        assertEquals(5_000L, AutomationTiming.nextDue(trigger, 0, null, 9_000, utc))
        assertNull(AutomationTiming.nextDue(trigger, 0, 5_100, 9_000, utc))
    }

    @Test fun `every keeps its phase from the origin`() {
        val trigger = AutomationTrigger(TriggerType.EVERY, everyMinutes = 30)
        val origin = 1_000_000L
        assertEquals(origin + 30 * minute, AutomationTiming.nextDue(trigger, origin, null, origin, utc))
        assertEquals(origin + 30 * minute, AutomationTiming.nextDue(trigger, origin, null, origin + 29 * minute, utc))
        assertEquals(origin + 60 * minute, AutomationTiming.nextDue(trigger, origin, null, origin + 30 * minute, utc))
        // An origin in the future is itself the next slot.
        assertEquals(origin, AutomationTiming.nextDue(trigger, origin, null, origin - 1, utc))
    }

    @Test fun `every uses next run time as origin for a task`() {
        val task = AutomationTask(id = "t", title = "T", prompt = "p", projectId = "p", projectName = "P",
            schedule = AutomationSchedule.HOURLY, createdAt = 0L, nextRunAt = 3_600_000L)
        assertEquals(7_200_000L, AutomationTiming.nextDue(task, 3_700_000L, utc))
    }

    @Test fun `cron uses the trigger zone`() {
        val trigger = AutomationTrigger(TriggerType.CRON, cron = "0 9 * * *", tz = "Europe/Madrid")
        val after = at("2026-01-15T05:00:00Z")
        // 09:00 in Madrid in January is 08:00 UTC.
        assertEquals(at("2026-01-15T08:00:00Z"), AutomationTiming.nextDue(trigger, 0, null, after, utc))
        val device = AutomationTrigger(TriggerType.CRON, cron = "0 9 * * *")
        assertEquals(at("2026-01-15T09:00:00Z"), AutomationTiming.nextDue(device, 0, null, after, utc))
    }

    @Test fun `cron in a summer zone shifts with daylight saving`() {
        val trigger = AutomationTrigger(TriggerType.CRON, cron = "0 9 * * *", tz = "Europe/Madrid")
        assertEquals(at("2026-07-15T07:00:00Z"), AutomationTiming.nextDue(trigger, 0, null, at("2026-07-15T05:00:00Z"), utc))
    }

    @Test fun `late rule uses the larger of five minutes and ten percent of the interval`() {
        val hour = 60 * minute
        assertEquals(5 * minute, AutomationTiming.lateThresholdMs(null))
        assertEquals(6 * minute, AutomationTiming.lateThresholdMs(hour))
        assertEquals(FireOutcome.FIRED, AutomationTiming.classify(0, 5 * minute, null))
        assertEquals(FireOutcome.LATE, AutomationTiming.classify(0, 5 * minute + 1, null))
        assertEquals(FireOutcome.FIRED, AutomationTiming.classify(0, 6 * minute, hour))
        assertEquals(FireOutcome.LATE, AutomationTiming.classify(0, 6 * minute + 1, hour))
        assertEquals(FireOutcome.FIRED, AutomationTiming.classify(null, 10 * hour, hour))
    }

    @Test fun `catch up counts missed every slots and finds the next one after now`() {
        val trigger = AutomationTrigger(TriggerType.EVERY, everyMinutes = 15)
        val due = 0L
        val result = AutomationTiming.catchUp(trigger, due, 50 * minute, utc)
        assertEquals(3, result.skipped)
        assertEquals(60 * minute, result.nextDue)
        val onTime = AutomationTiming.catchUp(trigger, due, 1_000, utc)
        assertEquals(0, onTime.skipped)
        assertEquals(15 * minute, onTime.nextDue)
    }

    @Test fun `catch up counts missed cron slots`() {
        val trigger = AutomationTrigger(TriggerType.CRON, cron = "0 * * * *")
        val due = at("2026-03-01T10:00:00Z")
        val result = AutomationTiming.catchUp(trigger, due, at("2026-03-01T13:30:00Z"), utc)
        assertEquals(3, result.skipped)
        assertEquals(at("2026-03-01T14:00:00Z"), result.nextDue)
    }

    @Test fun `catch up has nothing to do for one shot triggers`() {
        val result = AutomationTiming.catchUp(AutomationTrigger(TriggerType.AT, at = 1), 1, 100, utc)
        assertNull(result.nextDue)
        assertEquals(0, result.skipped)
    }

    @Test fun `expiry is inclusive of the expiry instant`() {
        assertFalse(AutomationTiming.isExpired(null, 10))
        assertFalse(AutomationTiming.isExpired(11, 10))
        assertTrue(AutomationTiming.isExpired(10, 10))
        assertTrue(AutomationTiming.isExpired(5, 10))
    }
}
