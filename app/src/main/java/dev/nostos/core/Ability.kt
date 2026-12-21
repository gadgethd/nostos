package dev.nostos.core

import org.json.JSONArray

enum class SearchProvider { Parallel, Firecrawl }

enum class ToolGroup(val title: String) {
    Live("Live information"), Everyday("Everyday utilities"), Phone("Phone actions"), Organizer("Notebook")
}

/** Stable function names double as persisted IDs. New abilities never inherit an older grant. */
enum class Ability(val group: ToolGroup, val tool: String, val title: String, val detail: String) {
    Web(ToolGroup.Live, "web_search", "Search the web",
        "Search with the selected provider. Return results and source links to your model."),
    Weather(ToolGroup.Live, "get_weather", "Weather & forecasts",
        "Send a place name or rounded coordinates to Open-Meteo for current conditions and up to seven days."),
    Places(ToolGroup.Live, "find_places", "Find towns & cities",
        "Look up place names, coordinates and time zones with Open-Meteo and GeoNames."),
    Location(ToolGroup.Live, "get_location", "Approximate location",
        "Share a rounded position with your model on request, or with Open-Meteo for local weather. Foreground only."),
    WorldTime(ToolGroup.Everyday, "world_time", "World clock",
        "Check the time in another time zone or convert a meeting time."),
    Dates(ToolGroup.Everyday, "date_math", "Calendar maths",
        "Find weekdays, add days or count days between dates."),
    Units(ToolGroup.Everyday, "convert_units", "Unit converter",
        "Convert temperature, distance, speed, weight, duration or volume on this device."),
    Battery(ToolGroup.Everyday, "battery_status", "Battery status",
        "Share the phone’s battery percentage and charging status with your model."),
    Agenda(ToolGroup.Everyday, "read_agenda", "Read calendar",
        "Share times from visible calendars for up to seven days. Event titles only when requested."),
    Launch(ToolGroup.Phone, "open_app", "Open apps",
        "Open a launcher app by its exact display name. Your app list stays on the phone."),
    Settings(ToolGroup.Phone, "open_settings", "Open settings",
        "Show an Android settings screen. You control any changes."),
    Timer(ToolGroup.Phone, "set_timer", "Timers",
        "Hand a countdown and label to your clock. Your clock may ask for confirmation."),
    Alarm(ToolGroup.Phone, "set_alarm", "Alarms",
        "Hand a time and label to your clock. Your clock may ask for confirmation."),
    Event(ToolGroup.Phone, "draft_event", "Calendar drafts",
        "Open an event in your calendar. Review and save it there."),
    Map(ToolGroup.Phone, "open_map", "Maps & places",
        "Open an address or place search in a maps app. Choose directions there."),
    Dial(ToolGroup.Phone, "open_dialer", "Dialler",
        "Open a number in your phone app. You place the call."),
    Text(ToolGroup.Phone, "draft_text", "Text drafts",
        "Open a draft in your messaging app. You decide whether to send it."),
    Email(ToolGroup.Phone, "draft_email", "Email drafts",
        "Open a draft in your email app. You decide whether to send it."),
    SaveNote(ToolGroup.Organizer, "save_note", "Save notes",
        "Keep notes on this device for this profile, separately from chats."),
    AddTask(ToolGroup.Organizer, "add_task", "Add to-do items",
        "Keep tasks and shopping lists in this profile. No notifications."),
    FindItems(ToolGroup.Organizer, "find_items", "Find notes & tasks",
        "Share matching notebook entries from this profile with your model."),
    Reminder(ToolGroup.Organizer, "set_reminder", "Reminders",
        "Add timed tasks with local notifications. Android may delay them. Existing reminders stay active if you switch this tool off."),
    CompleteTask(ToolGroup.Organizer, "complete_task", "Complete tasks",
        "Mark a specific to-do item done. You can undo it in Notebook.");

    companion object {
        // Explicit so adding an enum entry does not silently enable it for new profiles.
        val starter = setOf(Web, Weather, Places, WorldTime, Dates, Units, Battery, Launch, Settings, Timer, Alarm,
            Event, Map, Dial, Text, Email, SaveNote, AddTask, FindItems, CompleteTask)
        val optional = listOf(Location, Agenda, Reminder)
        fun named(name: String) = entries.firstOrNull { it.tool == name }
        fun read(array: JSONArray?) = array.strings().mapNotNull(::named).toSet()
    }
}

fun Set<Ability>.ids() = JSONArray(map { it.tool })
