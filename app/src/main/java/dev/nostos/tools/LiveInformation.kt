package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.time.Clock
import java.time.Instant
import java.util.Locale
import kotlin.math.round
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Only these rounded coordinates can leave the Android location adapter. */
internal class ApproximatePosition private constructor(val lat: Double, val lon: Double) {
    fun json() = obj("latitude" to lat, "longitude" to lon, "precision" to "approximate")
    companion object {
        fun of(lat: Double, lon: Double): ApproximatePosition {
            requireSafe(lat in -90.0..90.0 && lon in -180.0..180.0, "Invalid coordinates.")
            return ApproximatePosition(round(lat * 100) / 100, round(lon * 100) / 100)
        }
    }
}

internal fun String.clean(max: Int): String = take(max * 2)
    .filterNot { it.isISOControl() && !it.isWhitespace() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
    .replace(Regex("""\s+"""), " ").trim().take(max).dropLastWhile { it.isHighSurrogate() }

/** The model can supply data to these endpoints. It cannot supply the endpoint, headers or request format. */
internal class LiveInformation(
    private val request: suspend (HttpUrl, JSONObject?) -> JSONObject,
    private val location: suspend () -> ApproximatePosition,
    private val clock: Clock = Clock.systemUTC(),
    val provider: SearchProvider = SearchProvider.Firecrawl
) {
    private suspend fun fetch(url: HttpUrl, body: JSONObject? = null): JSONObject = try {
        request(url, body)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        val provider = if (body != null) this.provider.name else "Open-Meteo"
        val reason = when {
            body != null && e is Problem && e.status == null && e.reason.startsWith("Parallel") -> e.reason
            e is java.io.InterruptedIOException -> "$provider timed out. Nothing was resent."
            else -> when ((e as? Problem)?.status) {
                429 -> "$provider has reached its rate limit. " +
                    if (body == null) "Try again later." else "Choose another provider in Web search or try later."
                401, 402, 403 -> "$provider refused this lookup. Check provider availability."
                else -> "$provider is unavailable. Check your connection and try again."
            }
        }
        throw Problem(reason, status = (e as? Problem)?.status, stage = if (body == null) "" else "Search provider")
    }

    suspend fun search(query: String) = search(WebQuery.parse(obj("query" to query)))

    suspend fun search(query: WebQuery): JSONObject {
        return when (provider) {
            SearchProvider.Parallel -> {
                val time = Instant.now(clock)
                val reply = fetch(PARALLEL_ENDPOINT.toHttpUrl(), query.parallelArgs(time))
                query.parallelResults(reply, time)
            }
            SearchProvider.Firecrawl -> {
                val reply = fetch(SEARCH_ENDPOINT.toHttpUrl(), query.body())
                query.results(reply, Instant.now(clock))
            }
        }
    }

    private data class Place(
        val label: String, val position: ApproximatePosition, val zone: String,
        val region: String, val country: String, val code: String
    ) {
        fun json() = position.json().put("place", label).put("time_zone", zone)
        fun matches(part: String) = part.equals(region, true) || part.equals(country, true) ||
            part.equals(code, true) || code == "GB" && part.equals("UK", true) || code == "US" && part.equals("USA", true)
    }

    private suspend fun places(place: String, country: String): List<Place> {
        val parts = place.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val name = parts.firstOrNull().orEmpty()
        requireSafe(name.length in 2..120, "Give a city, town or postcode.")
        val url = GEOCODE_ENDPOINT.toHttpUrl().newBuilder().addQueryParameter("name", name)
            .addQueryParameter("count", "10").addQueryParameter("language", "en").addQueryParameter("format", "json")
        if (country.isNotBlank()) {
            val code = country.uppercase(Locale.ROOT).let { if (it == "UK") "GB" else it }
            requireSafe(Regex("[A-Z]{2}").matches(code), "Use a two-letter country code.")
            url.addQueryParameter("countryCode", code)
        }
        val results = fetch(url.build()).optJSONArray("results").objects().mapNotNull { item ->
            val position = runCatching { ApproximatePosition.of(item.getDouble("latitude"), item.getDouble("longitude")) }
                .getOrNull() ?: return@mapNotNull null
            val town = item.str("name").clean(90).ifBlank { return@mapNotNull null }
            val region = item.str("admin1").clean(80)
            val nation = item.str("country").clean(80)
            Place(listOf(town, region, nation).filter { it.isNotEmpty() }.distinct().joinToString(", "),
                position, item.str("timezone").clean(80), region, nation, item.str("country_code").clean(2))
        }.filter { candidate -> parts.drop(1).all(candidate::matches) }
        requireSafe(results.isNotEmpty(), "No matching place. Ask for the town and country or a postcode.")
        return results.take(5)
    }

    suspend fun find(args: JSONObject) = obj("source" to "Open-Meteo / GeoNames",
        "places" to JSONArray(places(args.str("place"), args.str("country")).map { it.json() }))

    suspend fun weather(args: JSONObject, canLocate: Boolean): JSONObject {
        val here = local(args.str("place"))
        val (label, position) = if (here) {
            requireSafe(canLocate, "Location is off. Ask for a town or city.")
            "Your approximate area" to location()
        } else {
            val place = places(args.str("place"), args.str("country")).first()
            place.label to place.position
        }
        val days = args.optInt("days", 3)
        requireSafe(days in 1..7, "Choose one to seven days.")
        val imperial = args.str("units") == "imperial"
        val units = if (imperial) "F" else "C"
        val speed = if (imperial) "mph" else "km/h"
        val url = FORECAST_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("latitude", position.lat.toString())
            .addQueryParameter("longitude", position.lon.toString())
            .addQueryParameter("current", "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m")
            .addQueryParameter("hourly", "temperature_2m,precipitation_probability,weather_code")
            .addQueryParameter("forecast_hours", "7")
            .addQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,sunrise,sunset")
            .addQueryParameter("timezone", "auto").addQueryParameter("forecast_days", days.toString())
            .addQueryParameter("temperature_unit", if (imperial) "fahrenheit" else "celsius")
            .addQueryParameter("wind_speed_unit", if (imperial) "mph" else "kmh").build()
        val data = fetch(url)
        val current = data.optJSONObject("current") ?: throw Problem("No current conditions were reported.")
        val daily = data.optJSONObject("daily")
        val forecast = JSONArray()
        val hours = JSONArray()
        data.optJSONObject("hourly")?.let { hourly ->
            fun number(key: String, i: Int) = hourly.optJSONArray(key)?.opt(i) as? Number
            for (i in 0..6) {
                val local = hourly.optJSONArray("time")?.opt(i) as? String ?: continue
                hours.put(obj("local_time" to local.clean(18), "temperature" to number("temperature_2m", i),
                    "conditions" to conditions(number("weather_code", i)?.toInt()),
                    "precipitation_chance_pct" to number("precipitation_probability", i)))
            }
        }
        fun value(key: String, i: Int) = daily?.optJSONArray(key)?.opt(i) as? Number
        fun time(key: String, i: Int) = (daily?.optJSONArray(key)?.opt(i) as? String)?.clean(18)
        for (i in 0 until days) {
            val date = time("time", i) ?: continue
            forecast.put(obj("date" to date, "conditions" to conditions(value("weather_code", i)?.toInt()),
                "high" to value("temperature_2m_max", i), "low" to value("temperature_2m_min", i),
                "precipitation_chance_pct" to value("precipitation_probability_max", i),
                "sunrise" to time("sunrise", i), "sunset" to time("sunset", i)))
        }
        val temp = current.opt("temperature_2m") as? Number ?: throw Problem("No temperature was reported.")
        // Do not echo coordinates, including the grid coordinates returned by the provider.
        return obj("source" to (if (here) "Open-Meteo" else "Open-Meteo / GeoNames"), "url" to "https://open-meteo.com/",
            "place" to label, "time_zone" to data.str("timezone").clean(64), "temperature_unit" to units,
            "current" to obj("local_time" to current.str("time").clean(20), "temperature" to temp,
                "conditions" to conditions(current.number("weather_code")),
                "feels_like" to (current.opt("apparent_temperature") as? Number),
                "humidity_pct" to current.number("relative_humidity_2m"),
                "wind" to (current.opt("wind_speed_10m") as? Number), "wind_unit" to speed),
            "hourly" to hours.takeIf { it.length() > 0 }, "forecast" to forecast)
    }

    companion object {
        fun local(place: String) = place.trim().lowercase(Locale.ROOT) in setOf(
            "here", "near me", "local", "my location", "current location", "my current location", "me")
        private fun conditions(code: Int?) = when (code) {
            0 -> "Clear sky"
            1 -> "Mainly clear"
            2 -> "Partly cloudy"
            3 -> "Overcast"
            45, 48 -> "Fog"
            51, 53, 55 -> "Drizzle"
            56, 57 -> "Freezing drizzle"
            61 -> "Light rain"
            63 -> "Rain"
            65 -> "Heavy rain"
            66, 67 -> "Freezing rain"
            71, 73, 75 -> "Snow"
            77 -> "Snow grains"
            80, 81, 82 -> "Rain showers"
            85, 86 -> "Snow showers"
            95 -> "Thunderstorm"
            96, 99 -> "Thunderstorm with hail"
            else -> "Unknown"
        }
    }
}
