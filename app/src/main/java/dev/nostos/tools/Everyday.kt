package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.math.BigDecimal
import java.math.MathContext
import java.time.*
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONObject

internal object Everyday {
    private fun zone(value: String): ZoneId = try { ZoneId.of(value) }
        catch (_: DateTimeException) { throw Problem("Use a time zone such as Europe/Paris.") }

    fun localDateTime(value: String, zone: ZoneId): ZonedDateTime {
        val parsed = try { LocalDateTime.parse(value) }
            catch (_: DateTimeException) { throw Problem("Use a date and local time like 2027-03-15T09:30.") }
        requireSafe(value.length == 16 && parsed.year in 1..9999, "Use a full date with hours and minutes.")
        val offsets = zone.rules.getValidOffsets(parsed)
        requireSafe(offsets.size == 1, "That time is skipped or repeated by a clock change. Choose another time.")
        return ZonedDateTime.ofStrict(parsed, offsets.single(), zone)
    }

    fun time(args: JSONObject, clock: Clock): JSONObject {
        val zone = zone(args.str("zone"))
        requireSafe(args.has("at") == args.has("from_zone"), "Specify both a source time and its time zone, or neither.")
        val source = if (args.has("at")) localDateTime(args.str("at"), zone(args.str("from_zone"))) else null
        val local = (source?.toInstant() ?: clock.instant()).atZone(zone).withNano(0)
        return obj("zone" to zone.id, "time" to local.toOffsetDateTime().toString(), "weekday" to local.dayOfWeek.name,
            "original" to source?.toString())
    }

    fun dates(args: JSONObject): JSONObject {
        requireSafe(!args.has("days") || !args.has("until"), "Use days or an end date, separately.")
        try {
            val start = LocalDate.parse(args.str("date"))
            val end = if (args.has("until")) LocalDate.parse(args.str("until")) else start.plusDays(args.optLong("days", 0))
            requireSafe(start.year in 1..9999 && end.year in 1..9999, "Use dates in years 1 to 9999.")
            return obj("start" to start.toString(), "start_weekday" to start.dayOfWeek.name,
                "days" to ChronoUnit.DAYS.between(start, end), "date" to end.toString(), "weekday" to end.dayOfWeek.name)
        } catch (_: DateTimeException) { throw Problem("Use a valid date like 2027-03-15.") }
    }

    private data class Measure(val type: String, val ratio: Double, val offset: Double)
    private val measures = buildMap {
        fun add(kind: String, names: String, ratio: Double, offset: Double = 0.0) {
            names.split(' ').forEach { put(it, Measure(kind, ratio, offset)) }
        }
        add("temperature", "c celsius centigrade", 1.0)
        add("temperature", "f fahrenheit", 5.0 / 9.0, -32.0)
        add("temperature", "k kelvin", 1.0, -273.15)
        add("length", "m meter metre", 1.0)
        add("length", "km kilometer kilometre", 1000.0)
        add("length", "mm millimeter millimetre", 0.001)
        add("length", "cm centimeter centimetre", 0.01)
        add("length", "mi mile", 1609.344)
        add("length", "yd yard", 0.9144)
        add("length", "ft foot feet", 0.3048)
        add("length", "in inch inches", 0.0254)
        add("mass", "kg kilogram", 1.0)
        add("mass", "g gram", 0.001)
        add("mass", "mg milligram", 1e-6)
        add("mass", "lb pound", 0.45359237)
        add("mass", "oz ounce", 0.028349523125)
        add("mass", "st stone", 6.35029318)
        add("volume", "l liter litre", 1.0)
        add("volume", "ml milliliter millilitre", 0.001)
        add("volume", "usgal usgallon", 3.785411784)
        add("volume", "ukgal ukgallon imperialgallon", 4.54609)
        add("volume", "uscup", 0.2365882365)
        add("time", "s sec second", 1.0)
        add("time", "min minute", 60.0)
        add("time", "hr h hour", 3600.0)
        add("time", "d day", 86400.0)
        add("time", "wk week", 604800.0)
        add("speed", "km/h kmh kph", 1.0)
        add("speed", "m/s mps", 3.6)
        add("speed", "mph mi/h", 1.609344)
        add("speed", "kn kt knot", 1.852)
    }

    private fun measure(name: String): Measure {
        val unit = name.lowercase(Locale.ROOT).replace("°", "").replace(" ", "").replace("_", "")
        return measures[unit] ?: measures[unit.removeSuffix("s")]
            ?: throw Problem("Unknown unit. Use symbols and specify US or UK for gallons.")
    }

    fun convert(args: JSONObject): JSONObject {
        val from = measure(args.str("from"))
        val to = measure(args.str("to"))
        requireSafe(from.type == to.type, "Those units have different dimensions.")
        val base = (args.getDouble("value") + from.offset) * from.ratio
        requireSafe(from.type != "temperature" || base >= -273.15000001, "Temperature below absolute zero.")
        val result = BigDecimal.valueOf(base / to.ratio - to.offset).round(MathContext(12)).stripTrailingZeros()
        return obj("value" to result, "unit" to args.str("to"))
    }
}
