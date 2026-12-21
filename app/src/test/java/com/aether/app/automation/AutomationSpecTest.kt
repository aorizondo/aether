package com.aether.app.automation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZoneId

class AutomationSpecTest {
    private val madrid = ZoneId.of("Europe/Madrid")
    private val now = 1_800_000_000_000L // 2027-01-15

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun trigger(text: String) = AutomationSpec.parseTrigger(obj(text), now, madrid)

    private fun failure(text: String): String =
        assertThrows(IllegalArgumentException::class.java) { trigger(text) }.message.orEmpty()

    @Test fun `durations in spaced and compact form`() {
        assertEquals(Duration.ofSeconds(90), AutomationSpec.parseDuration("90 seconds"))
        assertEquals(Duration.ofMinutes(20), AutomationSpec.parseDuration("20min"))
        assertEquals(Duration.ofHours(2), AutomationSpec.parseDuration("2h"))
        assertEquals(Duration.ofHours(2), AutomationSpec.parseDuration(" 2 Hours "))
        assertEquals(Duration.ofDays(1), AutomationSpec.parseDuration("1 day"))
        assertEquals(Duration.ofSeconds(5), AutomationSpec.parseDuration("5s"))
        for (bad in listOf("", "soon", "5", "5 weeks", "0 minutes", "-5m", "1.5h")) {
            assertThrows(bad, IllegalArgumentException::class.java) { AutomationSpec.parseDuration(bad) }
        }
    }

    @Test fun `manual trigger`() {
        assertEquals(AutomationTrigger(TriggerType.MANUAL), trigger("""{"type":"manual"}"""))
    }

    @Test fun `at accepts relative, wall clock and offset times`() {
        assertEquals(now + 20 * 60_000L, trigger("""{"type":"at","at":"in 20 minutes"}""").at)
        val wall = trigger("""{"type":"at","at":"2027-10-27T09:00","tz":"Europe/Madrid"}""")
        assertEquals(java.time.ZonedDateTime.of(2027, 10, 27, 9, 0, 0, 0, madrid).toInstant().toEpochMilli(), wall.at)
        assertEquals("Europe/Madrid", wall.tz)
        val device = trigger("""{"type":"at","at":"2027-10-27T09:00"}""")
        assertEquals(wall.at, device.at)
        assertNull(device.tz)
        val offset = trigger("""{"type":"at","at":"2027-10-27T09:00:00+01:00"}""")
        assertEquals(java.time.OffsetDateTime.parse("2027-10-27T09:00:00+01:00").toInstant().toEpochMilli(), offset.at)
        assertNull(offset.tz)
        assertEquals(offset.at, trigger("""{"type":"at","at":"2027-10-27T08:00:00Z"}""").at)
    }

    @Test fun `at must be valid and in the future`() {
        assertTrue(failure("""{"type":"at","at":"2020-01-01T00:00:00Z"}""").contains("future"))
        assertTrue(failure("""{"type":"at","at":"tomorrow"}""").contains("Invalid"))
        assertTrue(failure("""{"type":"at"}""").contains("\"at\""))
        assertTrue(failure("""{"type":"at","at":"2027-10-27T09:00","tz":"Mars/Base"}""").contains("time zone"))
    }

    @Test fun `every has a fifteen minute minimum`() {
        assertEquals(120, trigger("""{"type":"every","every":"2 hours"}""").everyMinutes)
        assertEquals(15, trigger("""{"type":"every","every":"15m"}""").everyMinutes)
        assertTrue(failure("""{"type":"every","every":"14 minutes"}""").contains("15"))
        assertTrue(failure("""{"type":"every","every":"30 seconds"}""").contains("minutes"))
        assertTrue(failure("""{"type":"every","every":"90 seconds"}""").contains("whole"))
        assertTrue(failure("""{"type":"every"}""").contains("every"))
    }

    @Test fun `cron is validated and keeps its zone`() {
        val t = trigger("""{"type":"cron","cron":"0  9 * * 1-5","tz":"Europe/Madrid"}""")
        assertEquals("0 9 * * 1-5", t.cron)
        assertEquals("Europe/Madrid", t.tz)
        assertTrue(failure("""{"type":"cron","cron":"61 * * * *"}""").contains("minute"))
        assertTrue(failure("""{"type":"cron","cron":"* * * *"}""").contains("5 fields"))
        assertTrue(failure("""{"type":"cron","cron":"* * * * *","tz":"Nope"}""").contains("time zone"))
        assertTrue(failure("""{"type":"cron"}""").contains("cron"))
    }

    @Test fun `event needs server and event and object args`() {
        val t = trigger("""{"type":"event","server":"beeper","event":"message.received","args":{"chatID":"x"}}""")
        assertEquals(TriggerType.EVENT, t.type)
        assertEquals("x", t.args?.get("chatID")?.toString()?.trim('"'))
        assertNull(trigger("""{"type":"event","server":"s","event":"e"}""").args)
        assertTrue(failure("""{"type":"event","event":"e"}""").contains("server"))
        assertTrue(failure("""{"type":"event","server":"s"}""").contains("event"))
        assertTrue(failure("""{"type":"event","server":"s","event":"e","args":[1]}""").contains("object"))
        assertTrue(failure("""{"type":"event","server":"s","event":"e","args":"x"}""").contains("object"))
    }

    @Test fun `unknown or missing trigger type is rejected`() {
        assertTrue(failure("""{"type":"weekly"}""").contains("Unknown trigger type"))
        assertTrue(failure("""{}""").contains("type"))
        assertTrue(failure("""{"type":5}""").contains("string"))
    }

    @Test fun `trigger round trips through json`() {
        val inputs = listOf(
            """{"type":"manual"}""",
            """{"type":"at","at":"in 3 hours"}""",
            """{"type":"at","at":"2027-10-27T09:00","tz":"Europe/Madrid"}""",
            """{"type":"at","at":"2027-10-27T09:00:00+01:00"}""",
            """{"type":"every","every":"2 hours"}""",
            """{"type":"cron","cron":"0 9 * * 1-5","tz":"Europe/Madrid"}""",
            """{"type":"cron","cron":"*/20 * * * *"}""",
            """{"type":"event","server":"beeper","event":"message.received","args":{"chatID":"1"}}""",
        )
        for (input in inputs) {
            val parsed = trigger(input)
            assertEquals(input, parsed, trigger(AutomationSpec.triggerToJson(parsed).toString()))
        }
    }

    @Test fun `actions parse and round trip`() {
        val prompt = AutomationSpec.parseAction(obj("""{"type":"prompt","prompt":"hi"}"""))
        assertEquals(AutomationAction(ActionType.PROMPT, prompt = "hi"), prompt)
        val code = AutomationSpec.parseAction(obj("""{"type":"code","code":"return;","args":{"a":1},"tools":["tools.a.b"]}"""))
        assertEquals("return;", code.code)
        assertEquals(listOf("tools.a.b"), code.tools)
        val shell = AutomationSpec.parseAction(obj("""{"type":"shell","command":"test -f /x","prompt":"go"}"""))
        assertEquals("test -f /x", shell.command)
        assertEquals("go", shell.prompt)
        for (action in listOf(prompt, code, shell)) {
            assertEquals(action, AutomationSpec.parseAction(AutomationSpec.actionToJson(action)))
        }
    }

    @Test fun `invalid actions are rejected`() {
        for (bad in listOf("""{}""", """{"type":"prompt"}""", """{"type":"code","code":" "}""", """{"type":"shell"}""", """{"type":"fax"}""",
            """{"type":"code","code":"x","tools":[1]}""")) {
            assertThrows(bad, IllegalArgumentException::class.java) { AutomationSpec.parseAction(obj(bad)) }
        }
    }

    @Test fun `describe gives short human text`() {
        assertEquals("manual", AutomationSpec.describe(AutomationTrigger(TriggerType.MANUAL), madrid))
        assertEquals("every 2 h", AutomationSpec.describe(AutomationTrigger(TriggerType.EVERY, everyMinutes = 120), madrid))
        assertEquals("every 45 min", AutomationSpec.describe(AutomationTrigger(TriggerType.EVERY, everyMinutes = 45), madrid))
        assertEquals("every 1 d", AutomationSpec.describe(AutomationTrigger(TriggerType.EVERY, everyMinutes = 1440), madrid))
        assertEquals("cron 0 9 * * 1-5 (Europe/Madrid)",
            AutomationSpec.describe(AutomationTrigger(TriggerType.CRON, cron = "0 9 * * 1-5", tz = "Europe/Madrid"), ZoneId.of("UTC")))
        assertEquals("cron 0 9 * * * (Europe/Madrid)", AutomationSpec.describe(AutomationTrigger(TriggerType.CRON, cron = "0 9 * * *"), madrid))
        assertEquals("on beeper/message.received",
            AutomationSpec.describe(AutomationTrigger(TriggerType.EVENT, server = "beeper", event = "message.received"), madrid))
        assertEquals("once at 2027-10-27 09:00 (Europe/Madrid)",
            AutomationSpec.describe(trigger("""{"type":"at","at":"2027-10-27T09:00","tz":"Europe/Madrid"}"""), ZoneId.of("UTC")))
    }
}
