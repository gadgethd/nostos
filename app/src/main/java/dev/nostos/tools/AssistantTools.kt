package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.time.Clock
import java.util.Locale
import org.json.JSONObject

data class ActionReview(val title: String, val summary: String, val disclosure: String, val spoken: String)

internal interface Phone {
    suspend fun position(): ApproximatePosition
    suspend fun battery(): JSONObject
    suspend fun agenda(range: AgendaRange): JSONObject = throw Problem("Calendar unavailable.")
    suspend fun open(action: PhoneAction)
}

internal enum class SettingScreen(val key: String, val title: String) {
    WiFi("wifi", "Wi-Fi"), Bluetooth("bluetooth", "Bluetooth"), Location("location", "Location"),
    Sound("sound", "Sound"), Display("display", "Display"), Battery("battery", "Battery saver"),
    Notifications("notifications", "Notifications"), General("general", "Settings")
}

/** A closed list of Android handoffs. No user-provided URI, component, extras or intent parameters. */
internal sealed interface PhoneAction {
    data class Launch(val name: String) : PhoneAction
    data class Settings(val screen: SettingScreen) : PhoneAction
    data class Timer(val seconds: Int, val label: String) : PhoneAction
    data class Alarm(val hour: Int, val minute: Int, val label: String) : PhoneAction
    data class Event(val title: String, val start: Long, val end: Long, val place: String, val details: String) : PhoneAction
    data class Map(val query: String) : PhoneAction
    data class Dial(val number: String) : PhoneAction
    data class Text(val number: String, val body: String) : PhoneAction
    data class Mail(val to: String, val subject: String, val body: String) : PhoneAction

    companion object {
        private fun number(raw: String): String {
            requireSafe(raw.matches(Regex("""\+?[0-9 ()-]+""")), "Use an ordinary phone number without dial codes.")
            val number = raw.filter { it == '+' || it in '0'..'9' }
            requireSafe(number.removePrefix("+").length in 3..15, "Check the phone number.")
            return number
        }

        fun parse(ability: Ability, args: JSONObject, clock: Clock): PhoneAction = when (ability) {
            Ability.Launch -> Launch(args.str("name").trim())
            Ability.Settings -> Settings(SettingScreen.entries.find { it.key == args.str("screen") }
                ?: throw Problem("Choose an available settings screen."))
            Ability.Timer -> Timer(args.getInt("seconds"), args.str("label"))
            Ability.Alarm -> Alarm(args.getInt("hour"), args.getInt("minute"), args.str("label"))
            Ability.Map -> Map(args.str("query"))
            Ability.Dial -> Dial(number(args.str("number")))
            Ability.Text -> Text(number(args.str("number")), args.str("body"))
            Ability.Email -> {
                val to = args.str("to")
                requireSafe(to.matches(Regex("""[A-Za-z0-9._+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+""")),
                    "Use one email address without extra recipients or links.")
                Mail(to, args.str("subject"), args.str("body"))
            }
            Ability.Event -> {
                val time = Everyday.localDateTime(args.str("start"), clock.zone)
                Event(args.str("title"), time.toInstant().toEpochMilli(),
                    time.plusMinutes(args.getLong("minutes")).toInstant().toEpochMilli(), args.str("place"), args.str("details"))
            }
            else -> throw Problem("Unsupported phone action.")
        }
    }
}

internal typealias NotebookCall = suspend (Ability, JSONObject) -> JSONObject

internal class AssistantTools(
    grants: Set<Ability>,
    private val live: LiveInformation,
    private val phone: Phone,
    private val notebook: NotebookCall?,
    private val clock: Clock = Clock.systemDefaultZone()
) {
    private val canLocate = Ability.Location in grants
    private val hosts = ToolGroup.entries.map { group ->
        val enabled = grants.filter { it.group == group && (group != ToolGroup.Organizer || notebook != null) }
        InProcessMcp("Nostos ${group.title}", enabled.map { AssistantSpecs.build(it, canLocate, live.provider) })
    }
    val specs = hosts.flatMap { it.specs }

    fun review(name: String, args: JSONObject): ActionReview? {
        val ability = Ability.named(name) ?: return null
        requireSafe(specs.any { it.name == name }, "Tool is off.")
        args.keys().forEach { key ->
            (args.opt(key) as? String)?.let { value ->
                requireSafe(value.isNotBlank() && (key in setOf("body", "details") || value.none { it.isISOControl() }),
                    "Use non-empty, plain text fields.")
            }
        }
        fun review(title: String, spoken: String, summary: String = "", notice: String = ability.detail) =
            ActionReview(title, summary, notice, spoken)
        fun place() = listOf(args.str("place"), args.str("country")).filter { it.isNotBlank() }.joinToString(", ")
        fun lines(vararg text: String) = text.filter { it.isNotBlank() }.joinToString("\n")
        val phoneAction = if (ability.group == ToolGroup.Phone) PhoneAction.parse(ability, args, clock) else null
        val label = args.str("label")
        return when (ability) {
            Ability.Web -> review("Search the web?", "send the search shown to ${live.provider}", WebQuery.parse(args).summary,
                "${live.provider} sees this query and your IP address. Result links and snippets return to your model.")
            Ability.Weather -> {
                val here = LiveInformation.local(args.str("place"))
                requireSafe(!here || canLocate, "Location is off. Ask for a town or city.")
                val days = args.optInt("days", 3)
                review("Check the weather?",
                    if (here) "share your approximate position with Open Meteo for local weather" else "look up the weather with Open Meteo",
                    "${if (here) "Approximate location" else place()} · $days ${if (days == 1) "day" else "days"} · ${args.str("units", "metric")}",
                    if (here) "Open-Meteo sees your rounded position and IP address. The model receives the forecast without coordinates."
                    else "Open-Meteo sees this place, its coordinates and your IP address. Data from Open-Meteo and GeoNames.")
            }
            Ability.Places -> review("Find this place?", "look up the place shown with Open Meteo", place(),
                "Open-Meteo sees this search and your IP address. Place data by GeoNames.")
            Ability.Location -> review("Share your approximate location?", "share your approximate location with your model",
                notice = "Your model receives coordinates rounded to two decimal places. Its reply may include your location.")
            Ability.Battery -> review("Check your battery?", "check this phone’s battery level")
            Ability.WorldTime -> review("Check world time?", "check the time shown",
                if (!args.has("at")) args.str("zone") else "${args.str("at")} · ${args.str("from_zone")} → ${args.str("zone")}")
            Ability.Dates -> review("Check dates?", "check the dates shown",
                if (args.has("until")) "${args.str("date")} → ${args.str("until")}"
                else "${args.str("date")} · ${args.optInt("days", 0)} days")
            Ability.Units -> review("Convert units?", "convert the units shown",
                "${args.get("value")} ${args.str("from")} → ${args.str("to")}")
            Ability.Agenda -> {
                val range = AgendaRange.resolve(args, clock)
                // Freeze relative dates in the validated dispatch copy before the consent dialog.
                // Approval may arrive after midnight. Read only the day that the user reviewed.
                args.put("date", range.first.toString())
                val data = if (range.titles) "Event titles and times" else "Event times only"
                review("Read your calendar?", "share ${data.lowercase()} for ${range.description} with your model",
                    lines(range.description, data), "Only visible calendars on this phone. Your model’s reply may include these details.")
            }
            Ability.Launch -> review("Open an app?", "open ${args.str("name")}", args.str("name"))
            Ability.Settings -> {
                val screen = (phoneAction as PhoneAction.Settings).screen.title
                review("Open settings?", "show $screen on this phone", screen)
            }
            Ability.Timer -> {
                val seconds = (phoneAction as PhoneAction.Timer).seconds
                val duration = listOf(seconds / 3600 to "h", seconds % 3600 / 60 to "min", seconds % 60 to "sec")
                    .filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}" }
                review("Request a timer?", "request a timer for $seconds seconds", lines(duration, label))
            }
            Ability.Alarm -> {
                val alarm = phoneAction as PhoneAction.Alarm
                val time = String.format(Locale.ROOT, "%02d:%02d", alarm.hour, alarm.minute)
                review("Request an alarm?", "request an alarm for $time", lines("$time · Next occurrence", label))
            }
            Ability.Map -> review("Open maps?", "open the place shown in maps", args.str("query"))
            Ability.Event -> review("Draft an event?", "open the event shown in your calendar", lines(args.str("title"),
                "${args.str("start")} · ${args.number("minutes")} min · ${clock.zone}", args.str("place"), args.str("details")))
            Ability.Dial -> review("Open your dialler?", "open the number shown in the dialler", (phoneAction as PhoneAction.Dial).number)
            Ability.Text -> review("Draft a text?", "open the text shown in messages",
                lines((phoneAction as PhoneAction.Text).number, args.str("body")))
            Ability.Email -> review("Draft an email?", "open the draft shown in your email app",
                lines(args.str("to"), args.str("subject"), args.str("body")))
            Ability.SaveNote -> review("Save this note?", "save the note shown", args.str("body"))
            Ability.AddTask -> review("Add a task?", "add this task to your notebook", lines(args.str("list"), args.str("task")))
            Ability.Reminder -> {
                val due = ReminderTime.describe(args, clock)
                review("Set a reminder?", "set a reminder for $due", lines(args.str("task"), due, args.str("list")),
                    "This task and its notification stay on the phone. Android may deliver the alert late.")
            }
            Ability.CompleteTask -> review("Complete this task?", "mark the task shown as done", args.str("task"))
            Ability.FindItems -> review("Search your notebook?", "share matching notebook entries with your model",
                lines(args.str("query"), when (args.str("kind")) {
                    "task" -> "Tasks"
                    "note" -> "Notes"
                    else -> "Notes and tasks"
                }, if (args.flag("include_done") == true) "Include completed tasks" else ""))
        }
    }

    suspend fun call(spec: FunctionSpec, args: JSONObject): String {
        val ability = Ability.named(spec.name) ?: throw Problem("Unknown assistant tool.")
        val host = hosts.single { spec in it.specs }
        return host.call(spec, args) {
            review(spec.name, args)
            when (ability) {
                Ability.Web -> live.search(WebQuery.parse(args))
                Ability.Weather -> live.weather(args, canLocate)
                Ability.Places -> live.find(args)
                Ability.Location -> phone.position().json()
                Ability.Battery -> phone.battery()
                Ability.Agenda -> phone.agenda(AgendaRange.resolve(args, clock))
                Ability.Dates -> Everyday.dates(args)
                Ability.WorldTime -> Everyday.time(args, clock)
                Ability.Units -> Everyday.convert(args)
                Ability.SaveNote, Ability.AddTask, Ability.FindItems, Ability.CompleteTask, Ability.Reminder ->
                    requireNotNull(notebook).invoke(ability, args)
                else -> {
                    phone.open(PhoneAction.parse(ability, args, clock))
                    obj("status" to "handed_off", "instruction" to
                        "The other app opened. Ask the user to finish there. Completion is unconfirmed.")
                }
            }.toString()
        }
    }
}
