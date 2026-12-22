package dev.nostos.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.nostos.Workspace
import dev.nostos.core.*
import dev.nostos.net.*
import dev.nostos.tools.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private enum class Lookup(val ability: Ability?) {
    Web(Ability.Web), Page(null), Weather(Ability.Weather)
}

/** Manual lookups return directly to this sheet. Only a model-initiated lookup is added to a conversation. */
@Composable
internal fun WebOptions(w: Workspace, initialSite: String = "", previous: WebQuery? = null, close: () -> Unit) {
    val chat = w.chat ?: return
    val owner = w.profile ?: return
    val policy = owner.settings.tools
    val allowed = policy.restrict(chat.controls)
    var tab by remember { mutableStateOf(when {
        Ability.Web in allowed.assistant || previous != null || initialSite.isNotEmpty() -> Lookup.Web
        Ability.Weather in allowed.assistant -> Lookup.Weather
        allowed.device.pages -> Lookup.Page
        else -> Lookup.Web
    }) }
    val mode = tab.ability
    var input by remember { mutableStateOf(previous?.terms.orEmpty()) }
    var results by remember { mutableStateOf<JSONObject?>(null) }
    var site by remember { mutableStateOf(previous?.site ?: initialSite) }
    var recency by remember { mutableStateOf(previous?.recency ?: Recency.All) }
    var news by remember { mutableStateOf(previous?.news == true) }
    var provider by remember(policy.searchProvider) { mutableStateOf(policy.searchProvider) }
    var filters by remember { mutableStateOf(initialSite.isNotEmpty()) }
    var selected by remember { mutableStateOf<Source?>(null) }
    var error by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var enabling by remember { mutableStateOf<Ability?>(null) }
    val scope = rememberCoroutineScope()
    fun change(ability: Ability, on: Boolean) {
        if (on && ability !in policy.assistant) {
            enabling = ability
        } else w.setChatTools(if (on) allowed.assistant + ability else allowed.assistant - ability)
    }
    fun update(value: DeviceAccess) {
        w.change(chat.id) { it.copy(controls = it.controls.copy(device = value)) }
    }
    val available = !w.busy && !working
    val weather = mode == Ability.Weather
    val current = weather && LiveInformation.local(input)
    val location = Ability.Location in allowed.assistant
    val source = selected
    if (source != null) {
        SourceReader(w, source, if (tab == Lookup.Page) "Back to address" else "Back to results") { selected = null }
        return
    }
    Sheet("Web search", close) {
        Caption("Ask in chat or by voice, or look something up here without sending it to your model.")
        if (!working) Choices(Lookup.entries, tab, { it.name }) {
            if (tab != it) { tab = it; error = ""; input = ""; results = null }
        }
        if (w.busy) Hint("Finish the current request or call to change tools or search here.")
        if (mode == null) {
            if (!allowed.device.pages) Hint("Enable Read a web page below to open a public address.")
            Field("Page address", input, hint = "https://example.org/visit", enabled = available) {
                input = it
                error = ""
            }
            Caption("Review the address first. Only Read on phone contacts the site. No search provider is involved.")
            Primary("Review address", Icons.Rounded.Link, enabled = available && allowed.device.pages && input.isNotBlank()) {
                val raw = input.trim()
                try {
                    val address = PublicWeb.address(if ("://" in raw) raw else "https://$raw")
                    selected = Source(address, address.host)
                } catch (e: Problem) { error = failure(e) }
            }
            if (error.isNotEmpty()) Hint(error, error = true)
        } else if (mode in allowed.assistant) {
            Field(if (weather) "Town or postcode" else "Search terms", input,
                hint = if (weather) "Edinburgh" else "What would you like to find?", enabled = available) {
                // A pasted address may contain a private path or query. Preview it locally.
                val address = !weather && it.trimStart().startsWith("https://", true) && it.trim().none(Char::isWhitespace)
                if (address || it.length <= if (weather) 120 else 350) {
                    if (address) tab = Lookup.Page
                    input = it
                    results = null
                    error = ""
                }
            }
            if (!weather) {
                Choices(SearchProvider.entries, provider, { it.name }) {
                    if (available) { provider = it; results = null; error = "" }
                }
                val description = listOfNotNull(site.trim().takeIf(String::isNotEmpty), "News".takeIf { news },
                    recency.label.takeIf { recency != Recency.All }).joinToString(" · ")
                TextButton({ filters = !filters }, enabled = available) {
                    Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(description.ifBlank { "Search filters" }, Modifier.weight(1f))
                    Icon(if (filters) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }
                if (filters) {
                    Field("Only this site (optional)", site, hint = "example.org", enabled = available) {
                        site = it.take(253); results = null; error = ""
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Recency.entries.forEach { period ->
                            FilterChip(recency == period, { recency = period; results = null; error = "" },
                                { Text(period.label) }, enabled = available)
                        }
                    }
                    Toggle("News only", news, "Look for articles and headlines.", available) {
                        news = it; results = null; error = ""
                    }
                }
            }
            if (weather && location) TextButton({
                input = "here"
                results = null
                error = ""
            }, enabled = available) { Text("Use approximate location") }
            Caption(when {
                current && !location -> "Enter a town, or enable approximate location below."
                current -> "Open-Meteo will receive your rounded position and IP address."
                weather -> "Open-Meteo will receive the place and your IP address."
                else -> "$provider receives the search terms, filters and your IP address. " +
                    if (policy.credentialFor(provider).isEmpty()) "This choice is for this lookup."
                    else "Uses your saved $provider key. Account charges may apply."
            })
            Primary(if (weather) "Check with Open-Meteo" else "Search with $provider",
                enabled = available && input.isNotBlank() && (!current || location), working = working) {
                scope.launch {
                    working = true
                    error = ""
                    results = null
                    try { results = w.lookup(mode, input.trim(), site.trim(), recency, news, provider); filters = false }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = failure(e) }
                    finally { working = false }
                }
            }
            if (error.isNotEmpty()) Hint(error, error = true)
            results?.let { data ->
                Panel { Box(Modifier.padding(16.dp)) { LiveResults(mode, data) { selected = it } } }
            }
        } else {
            Hint("${mode.title} is off in this chat. Enable it below to look things up.")
        }
        Section("Allowed in this chat")
        Panel {
            for (ability in listOf(Ability.Web, Ability.Weather)) {
                Toggle(ability.title, ability in allowed.assistant, ability.detail, available) { change(ability, it) }
                Rule()
            }
            LocationToggle(location, available, policy.yolo, "For local questions.") { change(Ability.Location, it) }
        }
        Section("Web pages")
        val device = allowed.device
        Panel {
            Toggle("Search saved pages", device.search, "Search previous excerpts on this phone.", policy.device.search && available) {
                update(device.copy(search = it))
            }
            Rule()
            Toggle("Read a web page", device.pages, "The site sees your IP and the exact URL.", policy.device.pages && available) {
                update(device.copy(pages = it))
            }
            Rule()
            Toggle("Wikipedia", device.wikipedia, "Look up a named article.", policy.device.wikipedia && available) {
                update(device.copy(wikipedia = it))
            }
        }
        Caption("Unavailable page tools are controlled by ${owner.name}.")
        TextButton({ close(); w.navigate(dev.nostos.Page.Tools, owner) }, enabled = available) { Text("Tools & MCP") }
        Primary("Done", click = close)
    }
    enabling?.let { ability ->
        Confirm("Enable ${ability.title.lowercase()}?", "${ability.detail} This enables it for ${owner.name}, new chats and this chat.\n\n" +
            if (policy.yolo) "YOLO is on. Actions run automatically." else "Confirm each request from your model.",
            "Enable", { enabling = null }, policy.yolo) {
            w.assistantTools(owner, policy.assistant + ability, applyHere = true)
        }
    }
}

internal fun liveSummary(ability: Ability, data: JSONObject): String = when (ability) {
    Ability.Weather -> {
        val now = data.optJSONObject("current")
        "${data.str("place")} · ${now?.opt("temperature")}°${data.str("temperature_unit")} · ${now?.str("conditions")}"
    }
    Ability.Web -> {
        val n = data.optJSONArray("untrusted_search_results").objects().size
        val provider = data.str("source")
        if (n == 1) "1 source · $provider" else "$n sources · $provider"
    }
    Ability.Places -> data.optJSONArray("places").objects().joinToString(" · ") { it.str("place") }
    else -> ability.title
}

@Composable
internal fun LiveResults(mode: Ability, data: JSONObject, reader: ((Source) -> Unit)? = null) {
    val context = LocalContext.current
    var open by remember { mutableStateOf("") }
    var unavailable by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (mode) {
            Ability.Web -> data.optJSONArray("untrusted_search_results").objects().forEachIndexed { index, entry ->
                val url = remember(entry) { runCatching { PublicWeb.address(entry.str("url")) }.getOrNull() }
                if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                Text(entry.str("title"), style = fonts.titleSmall)
                if (entry.str("date").isNotBlank()) Caption(entry.str("date"))
                if (entry.str("snippet").isNotBlank()) Text(entry.str("snippet"), style = fonts.bodyMedium)
                if (url != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton({ open = url.toString() }, contentPadding = PaddingValues(0.dp)) {
                        Text(url.host, modifier = Modifier.weight(1f, false))
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, "Review source", Modifier.size(16.dp))
                    }
                    if (reader != null) TextButton({
                        reader(Source(url, entry.str("title"), entry.str("snippet"), dated = entry.str("date")))
                    }, contentPadding = PaddingValues(0.dp)) { Text("Explore source") }
                }
            }
            Ability.Weather -> {
                val now = data.optJSONObject("current")
                val unit = data.str("temperature_unit")
                Text(data.str("place"), style = fonts.titleMedium)
                Text("${now?.opt("temperature")}°$unit · ${now?.str("conditions")}", style = fonts.headlineSmall)
                val detail = listOfNotNull(now?.opt("feels_like")?.let { "Feels like $it°" },
                    now?.opt("wind")?.let { "Wind $it ${now.str("wind_unit")}" },
                    now?.opt("humidity_pct")?.let { "Humidity $it%" })
                if (detail.isNotEmpty()) Caption(detail.joinToString(" · "))
                Caption("${now?.str("local_time")?.replace('T', ' ')} · ${data.str("time_zone")}")
                val hours = data.optJSONArray("hourly").objects()
                if (hours.isNotEmpty()) {
                    Text("Hourly outlook", style = fonts.titleSmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        hours.forEach { hour ->
                            Surface(shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerHigh) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(hour.str("local_time").substringAfter('T'), style = fonts.labelMedium)
                                    Text("${hour.opt("temperature") ?: "–"}°", style = fonts.titleMedium)
                                    Text(hour.str("conditions"), style = fonts.bodySmall)
                                    hour.number("precipitation_chance_pct")?.let {
                                        Text("Precip. $it%", style = fonts.labelSmall, color = colors.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
                data.optJSONArray("forecast").objects().forEach { day ->
                    HorizontalDivider(color = colors.outlineVariant)
                    val date = runCatching { LocalDate.parse(day.str("date")).format(DateTimeFormatter.ofPattern("EEE d MMM")) }
                        .getOrDefault(day.str("date"))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(date, style = fonts.titleSmall)
                            Text(day.str("conditions"), style = fonts.bodySmall)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text("${day.opt("low") ?: "–"}° / ${day.opt("high") ?: "–"}°", style = fonts.titleSmall)
                            day.number("precipitation_chance_pct")?.let { Text("Precip. $it%", style = fonts.bodySmall) }
                        }
                    }
                }
            }
            Ability.Places -> data.optJSONArray("places").objects().forEach {
                Text(it.str("place"), style = fonts.titleSmall)
                Caption("${it.str("time_zone")} · ${it.opt("latitude")}, ${it.opt("longitude")}")
            }
            else -> Unit
        }
        if (mode == Ability.Web) Caption("Search by ${data.str("source")} · ${data.str("retrieved_utc").take(10)}")
        else {
            TextButton({ open = "https://open-meteo.com/" }, contentPadding = PaddingValues(0.dp)) {
                Text("${data.str("source")} · CC BY 4.0")
            }
        }
        if (unavailable) Hint("No browser available.", error = true)
    }
    if (open.isNotEmpty()) {
        val url = open
        Confirm("Open this source?", "The website and your browser will see this address.\n\n$url",
            "Open", { open = "" }) {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PublicWeb.address(url).toString()))) }
                .onFailure { unavailable = true }
        }
    }
}
