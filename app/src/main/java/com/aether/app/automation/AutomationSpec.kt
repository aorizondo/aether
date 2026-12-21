package com.aether.app.automation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Parses the opencode-style trigger and action JSON into the internal model. */
object AutomationSpec {
    const val MIN_EVERY_MINUTES = 15

    private val DURATION = Regex("^(\\d+)\\s*([a-z]+)$")
    private const val CRON_GAP_SAMPLES = 12

    /** The smallest gap in minutes between the next few fire times of [cron] after [from]; null with fewer than two. */
    fun minCronGapMinutes(cron: CronExpression, zone: ZoneId, from: ZonedDateTime = ZonedDateTime.now(zone)): Long? {
        var previous = cron.next(from.withZoneSameInstant(zone)) ?: return null
        var smallest: Long? = null
        repeat(CRON_GAP_SAMPLES) {
            val next = cron.next(previous) ?: return smallest
            val gap = Duration.between(previous, next).toMinutes()
            if (smallest == null || gap < smallest!!) smallest = gap
            previous = next
        }
        return smallest
    }

    /** A message when [cron] fires more often than every [MIN_EVERY_MINUTES] minutes, otherwise null. */
    fun cronTooFrequent(cron: CronExpression, zone: ZoneId, from: ZonedDateTime = ZonedDateTime.now(zone)): String? {
        val gap = minCronGapMinutes(cron, zone, from) ?: return null
        return if (gap < MIN_EVERY_MINUTES) "This cron schedule fires every $gap minute${if (gap == 1L) "" else "s"}. Use at least $MIN_EVERY_MINUTES minutes between runs." else null
    }

    fun parseDuration(text: String): Duration {
        val match = DURATION.matchEntire(text.trim().lowercase())
            ?: throw IllegalArgumentException("Invalid duration \"${text.trim()}\". Use e.g. \"90 seconds\", \"20 minutes\", \"2h\" or \"1 day\".")
        val amount = match.groupValues[1].toLongOrNull()
            ?: throw IllegalArgumentException("Duration \"${text.trim()}\" is too large")
        val unit = when (match.groupValues[2]) {
            "s", "sec", "second", "seconds" -> 1L
            "m", "min", "minute", "minutes" -> 60L
            "h", "hour", "hours" -> 3600L
            "d", "day", "days" -> 86400L
            else -> throw IllegalArgumentException("Unknown duration unit \"${match.groupValues[2]}\". Use seconds, minutes, hours or days.")
        }
        require(amount > 0) { "Duration must be greater than zero" }
        require(amount <= Long.MAX_VALUE / unit / 1000) { "Duration \"${text.trim()}\" is too large" }
        return Duration.ofSeconds(amount * unit)
    }

    fun parseTrigger(json: JsonObject, now: Long, zone: ZoneId): AutomationTrigger {
        val type = text(json, "type") ?: throw IllegalArgumentException("Trigger needs a \"type\": manual, at, every, cron or event")
        return when (type.lowercase()) {
            "manual" -> AutomationTrigger(TriggerType.MANUAL)
            "at" -> parseAt(json, now, zone)
            "every" -> {
                val raw = text(json, "every") ?: throw IllegalArgumentException("Trigger \"every\" needs an \"every\" duration, e.g. \"2 hours\"")
                val duration = parseDuration(raw)
                require(duration.seconds % 60 == 0L) { "\"every\" must be a whole number of minutes, got \"$raw\"" }
                val minutes = duration.toMinutes()
                require(minutes >= MIN_EVERY_MINUTES) { "\"every\" must be at least $MIN_EVERY_MINUTES minutes, got \"$raw\"" }
                require(minutes <= Int.MAX_VALUE) { "\"every\" is too long: \"$raw\"" }
                AutomationTrigger(TriggerType.EVERY, everyMinutes = minutes.toInt())
            }
            "cron" -> {
                val raw = text(json, "cron") ?: throw IllegalArgumentException("Trigger \"cron\" needs a \"cron\" expression with 5 fields")
                val expression = CronExpression.parse(raw)
                val tz = text(json, "tz")?.also { zoneOf(it) }
                AutomationTrigger(TriggerType.CRON, cron = expression.source, tz = tz)
            }
            "event" -> {
                val server = text(json, "server")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Trigger \"event\" needs a \"server\"")
                val event = text(json, "event")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Trigger \"event\" needs an \"event\" name")
                val args = when (val value = json["args"]) {
                    null, JsonNull -> null
                    is JsonObject -> value
                    else -> throw IllegalArgumentException("Trigger \"args\" must be an object")
                }
                AutomationTrigger(TriggerType.EVENT, server = server, event = event, args = args)
            }
            else -> throw IllegalArgumentException("Unknown trigger type \"$type\". Use manual, at, every, cron or event.")
        }
    }

    private fun parseAt(json: JsonObject, now: Long, zone: ZoneId): AutomationTrigger {
        val raw = text(json, "at")?.trim()
            ?: throw IllegalArgumentException("Trigger \"at\" needs an \"at\" time, e.g. \"in 20 minutes\" or \"2026-10-27T09:00\"")
        val tzName = text(json, "tz")
        if (raw.lowercase().startsWith("in ")) {
            val duration = parseDuration(raw.substring(3))
            return AutomationTrigger(TriggerType.AT, at = now + duration.toMillis())
        }
        val offset = try {
            OffsetDateTime.parse(raw)
        } catch (_: DateTimeParseException) {
            null
        }
        val instant: Long
        var storedTz: String? = null
        if (offset != null) {
            instant = offset.toInstant().toEpochMilli()
        } else {
            val local = try {
                LocalDateTime.parse(raw)
            } catch (_: DateTimeParseException) {
                throw IllegalArgumentException("Invalid \"at\" time \"$raw\". Use \"in 20 minutes\", \"2026-10-27T09:00\" with a tz, or an ISO time with offset.")
            }
            instant = ZonedDateTime.ofLocal(local, tzName?.let { zoneOf(it) } ?: zone, null).toInstant().toEpochMilli()
            storedTz = tzName
        }
        require(instant > now) { "\"at\" must be in the future, got \"$raw\"" }
        return AutomationTrigger(TriggerType.AT, at = instant, tz = storedTz)
    }

    fun parseAction(json: JsonObject): AutomationAction {
        val type = text(json, "type") ?: throw IllegalArgumentException("Action needs a \"type\": prompt, code or shell")
        return when (type.lowercase()) {
            "prompt" -> AutomationAction(
                ActionType.PROMPT,
                prompt = text(json, "prompt")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Action \"prompt\" needs a non-empty \"prompt\""),
            )
            "code" -> AutomationAction(
                ActionType.CODE,
                code = text(json, "code")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Action \"code\" needs a non-empty \"code\""),
                args = json["args"]?.takeIf { it !is JsonNull },
                tools = tools(json),
            )
            "shell" -> AutomationAction(
                ActionType.SHELL,
                command = text(json, "command")?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Action \"shell\" needs a non-empty \"command\""),
                prompt = text(json, "prompt")?.takeIf { it.isNotBlank() },
            )
            else -> throw IllegalArgumentException("Unknown action type \"$type\". Use prompt, code or shell.")
        }
    }

    fun triggerToJson(t: AutomationTrigger): JsonObject = buildJsonObject {
        when (t.type) {
            TriggerType.MANUAL -> put("type", "manual")
            TriggerType.AT -> {
                put("type", "at")
                val at = t.at
                if (at != null) {
                    val tz = t.tz
                    if (tz != null) {
                        put("at", LocalDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneId.of(tz)).toString())
                        put("tz", tz)
                    } else {
                        put("at", Instant.ofEpochMilli(at).toString())
                    }
                }
            }
            TriggerType.EVERY -> {
                put("type", "every")
                t.everyMinutes?.let { put("every", "$it minutes") }
            }
            TriggerType.CRON -> {
                put("type", "cron")
                t.cron?.let { put("cron", it) }
                t.tz?.let { put("tz", it) }
            }
            TriggerType.EVENT -> {
                put("type", "event")
                t.server?.let { put("server", it) }
                t.event?.let { put("event", it) }
                t.args?.let { put("args", it) }
            }
        }
    }

    fun actionToJson(a: AutomationAction): JsonObject = buildJsonObject {
        when (a.type) {
            ActionType.PROMPT -> put("type", "prompt")
            ActionType.CODE -> put("type", "code")
            ActionType.SHELL -> put("type", "shell")
        }
        a.prompt?.let { put("prompt", it) }
        a.code?.let { put("code", it) }
        a.command?.let { put("command", it) }
        a.args?.let { put("args", it) }
        if (a.tools.isNotEmpty()) put("tools", JsonArray(a.tools.map { JsonPrimitive(it) }))
    }

    fun describe(trigger: AutomationTrigger, zone: ZoneId): String = when (trigger.type) {
        TriggerType.MANUAL -> "manual"
        TriggerType.AT -> {
            val at = trigger.at
            if (at == null) {
                "once"
            } else {
                val where = trigger.tz?.let { zoneOf(it) } ?: zone
                "once at " + DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(ZonedDateTime.ofInstant(Instant.ofEpochMilli(at), where)) + " ($where)"
            }
        }
        TriggerType.EVERY -> {
            val minutes = trigger.everyMinutes ?: 0
            when {
                minutes > 0 && minutes % 1440 == 0 -> "every ${minutes / 1440} d"
                minutes > 0 && minutes % 60 == 0 -> "every ${minutes / 60} h"
                else -> "every $minutes min"
            }
        }
        TriggerType.CRON -> "cron ${trigger.cron} (${trigger.tz ?: zone})"
        TriggerType.EVENT ->
            if (trigger.server == com.aether.app.events.AppEvents.SERVER) {
                com.aether.app.events.AppEventCatalog.label(trigger.event.orEmpty(), trigger.args)
            } else "on ${trigger.server}/${trigger.event}"
    }

    private fun tools(json: JsonObject): List<String> {
        val value = json["tools"] ?: return emptyList()
        if (value is JsonNull) return emptyList()
        require(value is JsonArray) { "Action \"tools\" must be an array of strings" }
        return value.map {
            require(it is JsonPrimitive && it.isString) { "Action \"tools\" must be an array of strings" }
            it.content
        }
    }

    private fun zoneOf(name: String): ZoneId = try {
        ZoneId.of(name.trim())
    } catch (_: DateTimeException) {
        throw IllegalArgumentException("Unknown time zone \"$name\". Use an IANA name such as Europe/Madrid.")
    }

    /** A string field; null when absent or JSON null, error when present with another type. */
    private fun text(json: JsonObject, key: String): String? {
        val value: JsonElement = json[key] ?: return null
        if (value is JsonNull) return null
        require(value is JsonPrimitive && value.isString) { "\"$key\" must be a string" }
        return value.contentOrNull
    }
}
