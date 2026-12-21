package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONObject

/** Resolve dates against the phone clock, including short and long days at daylight-saving changes. */
internal data class AgendaRange(val first: LocalDate, val days: Int, val zone: ZoneId, val titles: Boolean) {
    val until: LocalDate = first.plusDays(days.toLong())
    val start: Long = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val end: Long = until.atStartOfDay(zone).toInstant().toEpochMilli()
    val description: String get() {
        val format = DateTimeFormatter.ofPattern("EEE d MMM y", Locale.getDefault())
        return first.format(format) + if (days == 1) "" else " – ${until.minusDays(1).format(format)}"
    }

    companion object {
        fun resolve(args: JSONObject, clock: Clock): AgendaRange {
            val first = try {
                when (val day = args.str("date", "today")) {
                    "today" -> LocalDate.now(clock)
                    "tomorrow" -> LocalDate.now(clock).plusDays(1)
                    else -> LocalDate.parse(day)
                }
            } catch (_: DateTimeException) { throw Problem("Use today, tomorrow or a date like 2027-03-15.") }
            val days = args.optInt("days", 1)
            requireSafe(first.year in 1..9998 && days in 1..7, "Choose a calendar range of one to seven days.")
            return AgendaRange(first, days, clock.zone, args.flag("include_titles") == true)
        }
    }
}

internal object ReminderTime {
    fun at(args: JSONObject, clock: Clock): ZonedDateTime {
        val minutes = args.optInt("in_minutes", 0)
        requireSafe(args.has("at") != args.has("in_minutes"), "Specify a time or a delay, separately.")
        val start = ZonedDateTime.now(clock)
        val due = if (args.has("at")) Everyday.localDateTime(args.str("at"), clock.zone)
            else start.plusMinutes(minutes.toLong())
        requireSafe(due > start && due <= start.plusYears(1), "Choose a future reminder within a year.")
        return due
    }

    fun describe(args: JSONObject, clock: Clock): String {
        val time = at(args, clock)
        val delay = args.optInt("in_minutes", 0)
        return if (delay > 0) "In $delay " + if (delay == 1) "minute" else "minutes"
        else time.format(DateTimeFormatter.ofPattern("EEE d MMM y · HH:mm z"))
    }
}
