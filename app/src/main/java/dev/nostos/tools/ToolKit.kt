package dev.nostos.tools

import dev.nostos.core.*
import dev.nostos.net.*
import java.math.BigDecimal
import java.math.MathContext
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class Approval(
    val card: ToolCard, val destination: String? = null, val webHost: String? = null,
    val review: ActionReview? = null, val remoteName: String? = null
)
typealias Approve = suspend (Approval) -> Boolean

object Calculator {
    val spec get() = FunctionSpec("calculator", "Compute a single arithmetic operation on numbers a and b.",
        obj("type" to "object", "properties" to obj(
            "a" to obj("type" to "number"), "b" to obj("type" to "number"),
            "operation" to obj("type" to "string", "enum" to JSONArray(listOf("add", "subtract", "multiply", "divide")))),
            "required" to JSONArray(listOf("a", "b", "operation")), "additionalProperties" to false))

    fun run(args: JSONObject): String {
        val a = BigDecimal.valueOf(args.getDouble("a"))
        val b = BigDecimal.valueOf(args.getDouble("b"))
        val result = when (args.getString("operation")) {
            "add" -> a + b
            "subtract" -> a - b
            "multiply" -> a * b
            "divide" -> {
                require(b.compareTo(BigDecimal.ZERO) != 0)
                a.divide(b, MathContext.DECIMAL64)
            }
            else -> error("Invalid operation")
        }
        return result.stripTrailingZeros().toPlainString()
    }
}

class ToolKit internal constructor(
    private val controls: Controls,
    connection: McpConnection?,
    private val mcp: McpClient,
    private val approve: Approve,
    private val claim: (String, String) -> Boolean,
    private val device: DeviceMcp,
    private val yolo: Boolean = false,
    private val stillAllowed: (String) -> Boolean = { true },
    private val display: suspend (ToolCard) -> Unit = {},
    additional: List<McpConnection> = emptyList(),
) {
    constructor(controls: Controls, connection: McpConnection?, mcp: McpClient, approve: Approve,
        claim: (String, String) -> Boolean) : this(controls, connection, mcp, approve, claim,
        DeviceMcp(controls, emptyList(), mcp.transport::page))

    private data class Binding(val server: McpConnection, val tool: ExternalTool) {
        val base = "mcp_" + tool.name.replace(Regex("[^A-Za-z0-9_-]"), "_").take(48)
    }

    // Bind by the reviewed identity, never by a name shared between two servers.
    private val external: Map<String, Binding> = buildMap {
        val all = (listOfNotNull(connection) + additional).flatMap { server -> server.tools.map { Binding(server, it) } }
        val counts = all.groupingBy { it.base }.eachCount()
        all.filter { it.tool.identity in controls.remoteTools }.forEach { item ->
            val base = item.base
            val alias = if (counts[base] == 1 && base == "mcp_" + item.tool.name) base
                else base + "_" + fingerprint(item.tool.identity).take(10)
            requireSafe(put(alias, item) == null, "Ambiguous external tool. Review the connections.")
        }
    }
    val specs: List<FunctionSpec> = buildList {
        addAll(device.specs)
        if (controls.panel != Permission.Off) add(ShowPanel.spec)
        external.forEach { (name, binding) ->
            val tool = binding.tool
            val label = binding.server.label
            val about = if (label.isBlank()) tool.description else "[$label] ${tool.description}"
            add(FunctionSpec(name, about, JSONObject(tool.schema)))
        }
    }

    // A model can restate the same lookup with omitted defaults or a new call ID. Block
    // that before a second prompt. Persistent dispatch claims still protect retries.
    private var lookupTurn = ""
    private var unavailableTurn: String? = null
    private val requested = mutableSetOf<String>()

    @Synchronized private fun firstLookup(turn: String, name: String, args: JSONObject, localCopy: Boolean): Boolean {
        if (lookupTurn != turn) { lookupTurn = turn; requested.clear() }
        val key = when (name) {
            Ability.Web.tool -> WebQuery.parse(args).summary.lowercase()
            Ability.Weather.tool -> {
                val place = if (LiveInformation.local(args.str("place"))) "here"
                    else args.str("place").trim().lowercase() + "," + args.str("country").lowercase()
                "$place/${args.str("units", "metric")}"
            }
            Ability.Location.tool -> "current"
            DeviceMcp.READ, DeviceMcp.WIKI -> device.destination(name, args).toString() +
                if (localCopy) "\n" + args.str("focus").trim().lowercase() else ""
            else -> return true
        }
        return requested.add(fingerprint("$name\n$key"))
    }

    suspend fun execute(turn: String, card: ToolCard): ToolCard {
        fun denied(message: String, stage: String = "Blocked") = card.copy(result = obj("error" to message).toString(), stage = stage)
        val spec = specs.firstOrNull { it.name == card.name } ?: return denied("Tool not enabled")
        val panel = card.name == ShowPanel.NAME
        val args = try {
            if (panel) { ShowPanel.parse(card.arguments); JSONObject(card.arguments) }
            else Validation.parse(card.arguments, spec.schema)
        } catch (_: Exception) {
            return denied("Invalid arguments")
        }
        val remote = external[card.name]
        val page = try { device.destination(card.name, args) }
            catch (e: Problem) { return denied(e.reason) }
        val localCopy = page != null && device.canRefocus(page, args)
        val review = if (localCopy) ActionReview("Find another passage?", "$page\n${args.str("focus")}",
            "Search the copy already on this phone. No new request goes to the website.",
            "find another passage in the copy already on this phone")
        else try { device.review(card.name, args) } catch (e: Problem) { return denied(e.reason) }
        fun permitted() = panel || stillAllowed(card.name) && (!localCopy || stillAllowed(DeviceMcp.SEARCH))
        if (!permitted()) return denied("Permission changed")
        if (card.name == Ability.Web.tool && unavailableTurn == turn)
            return denied("Search unavailable. Stop searching and use only the available evidence.")
        if (!firstLookup(turn, card.name, args, localCopy))
            return denied("Already requested this turn. Use the previous result and respect any denial.")
        if (!panel && !yolo) {
            val allowed = withTimeoutOrNull(90_000) {
                val destination = page?.toString() ?: remote?.server?.url
                approve(Approval(card.copy(arguments = args.toString(2)), destination, page?.host, review, remote?.tool?.name))
            }
            if (allowed != true) return denied(if (allowed == null) "Approval expired" else "User denied", "Denied")
        }
        currentCoroutineContext().ensureActive()
        if (!permitted()) return denied("Permission changed")
        return try {
            if (panel) {
                card.copy(result = obj("displayed" to true, "selection" to "local_only").toString(),
                    stage = "Completed").also { display(it) }
            } else if (remote == null) {
                if (page != null && !localCopy && !claim(turn, fingerprint("web\n$page"))) {
                    return denied("This page was already requested for this turn.")
                }
                if (review != null && !claim(turn, fingerprint("assistant\n${card.name}\n$args"))) {
                    return denied("Already attempted this turn. Do not repeat the action.")
                }
                val result = withTimeoutOrNull(if (review == null) 18_000 else 30_000) { device.call(spec, args, page, localCopy) }
                    ?: throw Problem("Device tool timed out. Nothing was retried.",
                        stage = if (card.name == Ability.Web.tool) "Search provider" else "")
                card.copy(result = result, stage = "Completed")
            } else {
                val target = remote.server
                val digest = fingerprint(target.url + "\n" + remote.tool.name + "\n" + args)
                if (!claim(turn, digest)) return denied("Previously attempted. Check the external service before retrying.")
                val result = withTimeoutOrNull(20_000) { mcp.call(target, remote.tool, args) }
                    ?: return denied("Timed out. External action may have run.", "Unconfirmed")
                card.copy(result = result, stage = "Completed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            when {
                remote != null && e is Problem && e.stage == "MCP review" -> denied(e.reason)
                remote != null && e is Problem && e.stage == "MCP reply" -> denied(e.reason, "Unconfirmed")
                remote != null -> denied("External tool failed. The action may have run.", "Unconfirmed")
                card.name == "calculator" -> denied("Could not calculate. Check numbers and divisor.")
                card.name == Ability.Web.tool && e is Problem && e.stage == "Search provider" -> {
                    unavailableTurn = turn
                    denied(e.reason, if (e.status == 429) SearchOutage.LIMITED else SearchOutage.UNAVAILABLE)
                }
                e is Problem -> denied(e.reason)
                else -> denied("Device tool unavailable. Nothing was retried.")
            }
        }
    }

    private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
