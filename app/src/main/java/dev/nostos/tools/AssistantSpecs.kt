package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.FunctionSpec
import org.json.JSONArray
import org.json.JSONObject

internal object AssistantSpecs {
    private fun field(type: String, about: String = "") =
        obj("type" to type, "description" to about.ifEmpty { null })
    private fun text(max: Int, about: String = "") =
        field("string", about).put("minLength", 1).put("maxLength", max)
    private fun number(min: Int, max: Int, about: String = "") =
        field("integer", about).put("minimum", min).put("maximum", max)
    private fun options(vararg choices: String) = field("string").put("enum", JSONArray(choices.toList()))
    private fun schema(vararg fields: Pair<String, JSONObject>): JSONObject {
        val properties = obj()
        val required = JSONArray()
        for ((name, type) in fields) {
            properties.put(name.removeSuffix("?"), type)
            if (!name.endsWith("?")) required.put(name)
        }
        return obj("type" to "object", "properties" to properties, "required" to required, "additionalProperties" to false)
    }

    fun build(ability: Ability, canLocate: Boolean, provider: SearchProvider): FunctionSpec {
        fun spec(what: String, vararg fields: Pair<String, JSONObject>) =
            FunctionSpec(ability.tool, what, schema(*fields))
        val country = "country?" to text(2, "Two-letter country code, e.g. GB.")
        val body = "body" to text(1800)
        val label = "label?" to text(100)
        val phone = "number" to text(32, "User-provided phone number, including country code when known.")
        val date = text(10, "YYYY-MM-DD")
        return when (ability) {
            Ability.Web -> spec("Search the live web. Returns snippets and links. Refine vague searches or search a single website.",
                "query" to text(350, "Concise public keywords. Omit private context."),
                "site?" to text(253, "Restrict to a domain like nasa.gov, including subdomains."),
                "kind?" to options("web", "news"),
                "period?" to options("any", "day", "week", "month", "year")).also { web ->
                if (provider == SearchProvider.Parallel) {
                    web.schema.getJSONObject("properties").put("keywords", obj("type" to "array",
                        "description" to "For vague or complex questions, give 2 or 3 distinct keyword phrases for the same search. " +
                            "Use 3–6 words per phrase. Leave out private details, quotes, URLs and site operators.",
                        "minItems" to 1, "maxItems" to 3, "items" to text(120)))
                }
            }
            Ability.Weather -> spec("Get current weather, the next six hours, rain chances, sunrise, sunset and a daily forecast. " +
                if (canLocate) "Use place 'here' for local weather." else "Ask for a town if unknown.",
                "place" to text(120, if (canLocate) "Town, postcode or 'here'." else "Town or postcode."),
                country, "days?" to number(1, 7, "Days including today, default 3."),
                "units?" to options("metric", "imperial"))
            Ability.Places -> spec("Find a town or postcode, country, coordinates and IANA time zone.",
                "place" to text(120), country)
            Ability.Location -> spec("Get the phone's approximate position only for a request about the user's location. " +
                "Do not repeat coordinates unless asked for them.")
            Ability.WorldTime -> spec("Check the current time in a time zone, or convert a date and time between zones.",
                "zone" to text(64, "Target IANA zone, e.g. Asia/Tokyo."),
                "at?" to text(24, "YYYY-MM-DDTHH:mm in source zone. Omit for now."),
                "from_zone?" to text(64, "Source IANA zone. Required when at is supplied."))
            Ability.Dates -> spec("Find a weekday, add or subtract days, or count days between two dates.",
                "date" to date, "days?" to number(-365000, 365000), "until?" to date)
            Ability.Units -> spec("Convert compatible units of temperature, length, mass, volume, time or speed.",
                "value" to field("number"), "from" to text(30, "Unit or symbol, e.g. mi, kg, °C, mph."),
                "to" to text(30))
            Ability.Battery -> spec("Check this phone's battery level and charging status.")
            Ability.Agenda -> spec("Read visible calendar appointments or check availability on this phone. " +
                "For availability, omit titles. For questions about what is scheduled, request titles.",
                "date?" to text(10, "today, tomorrow or YYYY-MM-DD in the phone time zone."),
                "days?" to number(1, 7), "include_titles?" to field("boolean", "Default false."))
            Ability.Launch -> spec("Open an installed app by its exact launcher name on explicit request.",
                "name" to text(80, "The app label, e.g. Calculator."))
            Ability.Settings -> spec("Show a phone settings screen. Only the user can change a setting.",
                "screen" to options(*SettingScreen.entries.map { it.key }.toTypedArray()))
            Ability.Timer -> spec("Request a countdown timer in the phone's clock app.",
                "seconds" to number(1, 86400), label)
            Ability.Alarm -> spec("Request an alarm for the next occurrence of a local time, in the phone's clock.",
                "hour" to number(0, 23, "24-hour format."), "minute" to number(0, 59), label)
            Ability.Event -> spec("Draft a calendar event. User reviews and saves in the calendar app.",
                "title" to text(160), "start" to text(16, "Phone local time, YYYY-MM-DDTHH:mm."),
                "minutes" to number(1, 10080), "place?" to text(180), "details?" to text(1000))
            Ability.Map -> spec("Open a place or destination in the user's maps app for directions.",
                "query" to text(250, "Place name, street address or business."))
            Ability.Dial -> spec("Open the dialler. The user places the call.", phone)
            Ability.Text -> spec("Draft an SMS. Only the user can send it.", phone, body)
            Ability.Email -> spec("Draft an email. Only the user can send it.", "to" to text(254, "One recipient address."),
                "subject" to text(180), body)
            Ability.SaveNote -> spec("Save a personal note on this device for future chats in this profile.", body)
            Ability.AddTask -> spec("Add a to-do or shopping item. No alert or reminder will fire.",
                "task" to text(300), "list?" to text(64))
            Ability.Reminder -> spec("Schedule a task notification on this phone within a year. " +
                "Use exactly one of in_minutes for a delay, or at for an absolute date. Android may delay delivery.",
                "task" to text(300), "at?" to text(16, "YYYY-MM-DDTHH:mm, phone local time."),
                "in_minutes?" to number(1, 527040), "list?" to text(64))
            Ability.FindItems -> spec("Look up notes or tasks from this profile's notebook. Omit filters to list recent entries.",
                "query?" to text(100), "kind?" to options("note", "task"), "include_done?" to field("boolean"))
            Ability.CompleteTask -> spec("Mark one matching task as done. Supply its exact ID from find_items.",
                "id" to number(1, Int.MAX_VALUE), "task" to text(300, "Exact text from find_items."))
        }
    }
}
