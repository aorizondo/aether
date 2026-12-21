package com.aether.app.automation

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Five-field cron (minute hour day-of-month month day-of-week), minute precision.
 * When both day fields are restricted a day matches if either does (Vixie cron).
 */
class CronExpression private constructor(
    val source: String,
    private val minutes: BooleanArray,
    private val hours: BooleanArray,
    private val daysOfMonth: BooleanArray,
    private val months: BooleanArray,
    private val daysOfWeek: BooleanArray,
    private val domRestricted: Boolean,
    private val dowRestricted: Boolean,
) {
    /** The first matching minute strictly after [after], in the zone of [after]; null if none within 366 days. */
    fun next(after: ZonedDateTime): ZonedDateTime? {
        val zone = after.zone
        val start = after.toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)
        val lastDate = after.plusDays(366).toLocalDate()
        var date = start.toLocalDate()
        while (!date.isAfter(lastDate)) {
            if (dayMatches(date)) {
                val firstHour = if (date == start.toLocalDate()) start.hour else 0
                for (h in firstHour..23) {
                    if (!hours[h]) continue
                    val firstMinute = if (date == start.toLocalDate() && h == start.hour) start.minute else 0
                    for (m in firstMinute..59) {
                        if (!minutes[m]) continue
                        // ofLocal shifts a gap time forward and picks the earlier offset in an overlap.
                        val candidate = ZonedDateTime.ofLocal(LocalDateTime.of(date, java.time.LocalTime.of(h, m)), zone, null)
                        if (candidate.isAfter(after)) return candidate
                    }
                }
            }
            date = date.plusDays(1)
        }
        return null
    }

    private fun dayMatches(date: LocalDate): Boolean {
        if (!months[date.monthValue]) return false
        val domOk = daysOfMonth[date.dayOfMonth]
        val dowOk = daysOfWeek[date.dayOfWeek.value % 7]
        return if (domRestricted && dowRestricted) domOk || dowOk else domOk && dowOk
    }

    override fun toString(): String = source

    companion object {
        private val MONTH_NAMES = listOf("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC")
        private val DAY_NAMES = listOf("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT")

        fun parse(expr: String): CronExpression {
            val fields = expr.trim().split(Regex("\\s+"))
            require(expr.isNotBlank() && fields.size == 5) {
                "Cron needs 5 fields (minute hour day-of-month month day-of-week), got ${if (expr.isBlank()) 0 else fields.size}: \"${expr.trim()}\""
            }
            val minutes = field(fields[0], "minute", 0, 59, 60)
            val hours = field(fields[1], "hour", 0, 23, 24)
            val dom = field(fields[2], "day-of-month", 1, 31, 32)
            val months = field(fields[3], "month", 1, 12, 13, MONTH_NAMES, 1)
            val dow = field(fields[4], "day-of-week", 0, 7, 8, DAY_NAMES, 0)
            // 7 is Sunday too.
            val week = BooleanArray(7) { dow[it] }
            if (dow[7]) week[0] = true
            return CronExpression(
                source = fields.joinToString(" "),
                minutes = minutes,
                hours = hours,
                daysOfMonth = dom,
                months = months,
                daysOfWeek = week,
                domRestricted = !fields[2].startsWith("*"),
                dowRestricted = !fields[4].startsWith("*"),
            )
        }

        private fun field(
            text: String,
            label: String,
            min: Int,
            max: Int,
            size: Int,
            names: List<String> = emptyList(),
            nameBase: Int = 0,
        ): BooleanArray {
            val set = BooleanArray(size)
            fun value(token: String): Int {
                val named = names.indexOf(token.uppercase())
                if (named >= 0) return named + nameBase
                val number = token.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid cron $label value \"$token\" in \"$text\"")
                require(number in min..max) { "Cron $label value $number is out of range $min-$max" }
                return number
            }
            for (part in text.split(",")) {
                require(part.isNotEmpty()) { "Empty item in cron $label field \"$text\"" }
                val slash = part.split("/")
                require(slash.size <= 2) { "Invalid cron $label item \"$part\"" }
                val step = if (slash.size == 2) {
                    (slash[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid cron $label step \"${slash[1]}\""))
                        .also { require(it >= 1) { "Cron $label step must be at least 1" } }
                } else {
                    1
                }
                val range = slash[0]
                val lo: Int
                val hi: Int
                if (range == "*") {
                    lo = min
                    hi = if (max == 7) 6 else max
                } else if ('-' in range) {
                    val ends = range.split("-")
                    require(ends.size == 2) { "Invalid cron $label range \"$range\"" }
                    lo = value(ends[0])
                    hi = value(ends[1])
                    require(lo <= hi) { "Cron $label range \"$range\" is backwards" }
                } else {
                    lo = value(range)
                    hi = if (slash.size == 2) max else lo
                }
                var v = lo
                while (v <= hi) {
                    set[v] = true
                    v += step
                }
            }
            return set
        }
    }
}
