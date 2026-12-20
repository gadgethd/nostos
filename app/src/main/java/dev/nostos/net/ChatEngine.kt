package dev.nostos.net

import dev.nostos.core.*
import dev.nostos.tools.ToolKit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class Progress(val message: Message, val activity: String, val observed: Set<String> = emptySet())

/** Every additional inference request must be justified by a completed function-call round. */
class ChatEngine(private val transport: Transport, private val dispatch: TurnDispatch? = null) {
    suspend fun generate(
        profile: Profile,
        chat: Chat,
        history: List<Message>,
        response: Message,
        tools: ToolKit,
        onProgress: (Progress) -> Unit
    ): Progress {
        requireSafe(profile.id == chat.profileId && chat.model.isNotBlank() && !chat.realtime, "Check the conversation destination.")
        val (dest, target, credential) = profile.resolve(profile.protocol.service)
        val observed = mutableSetOf<String>()
        val context = currentCoroutineContext()
        val seen = HashSet<String>()
        var current = response
        val started = System.nanoTime()
        for (round in 0..4) {
            context.ensureActive()
            val previous = current
            val prompts = if (round == 0) history else history + previous
            val payload = Requests.build(profile, chat, prompts, tools.specs)
            requireSafe(payload.toString().toByteArray().size <= 20_000_000,
                "This conversation is too large to send. Start a new one or edit a branch.")
            fun merge(s: Snapshot): Message = previous.copy(
                text = previous.text + s.text, summary = previous.summary + s.summary,
                usage = previous.usage + s.usage, cards = previous.cards + s.server,
                firstTokenMs = previous.firstTokenMs ?: s.firstTokenMs?.let { (System.nanoTime() - started) / 1_000_000 }
            )
            var tokenMs = previous.firstTokenMs
            val decoder = Stream(profile.protocol) { s ->
                if (context.isActiveSafe()) {
                    val m = merge(s)
                    if (tokenMs == null) tokenMs = m.firstTokenMs
                    onProgress(Progress(m.copy(firstTokenMs = tokenMs),
                        if (s.reasoning && s.text.isBlank()) "Thinking" else if (s.text.isBlank()) "Waiting" else "Writing"))
                }
            }
            val reply = transport.exchange(dest, credential, target, payload.postBody(),
                headers = mapOf("Accept" to if (profile.stream) "text/event-stream, application/json" else "application/json"),
                dispatch = dispatch.takeIf { round == 0 }, read = decoder::read)
            context.ensureActive()
            current = merge(reply).copy(firstTokenMs = tokenMs)
            requireSafe(current.text.length <= 150_000 && current.summary.length <= 22_000, "Conversation safety limit reached.")
            observed.add(profile.protocol.label)
            if (reply.streamed && reply.deltas > 1) observed.add("Text stream")
            if (reply.usage.input != null) observed.add("Usage")
            if (reply.usage.cached != null) observed.add("Cached tokens")
            if (reply.summary.isNotBlank()) observed.add("Summary")
            if (chat.controls.maxOutput != null) observed.add("Token limit sent")
            if (chat.controls.temperature != null) observed.add("Temperature sent")
            if (profile.settings.templateOptions && chat.controls.thinking != null && profile.protocol == Protocol.Chat) observed.add("Thinking toggle sent")
            if (chat.controls.effort in profile.info(chat.model).efforts) observed.add("Reasoning effort sent")
            if (chat.controls.schema.isNotBlank() && reply.calls.isEmpty()) {
                if (runCatching { parseObject(reply.text) }.isSuccess) observed.add("JSON object received")
                else observed.add("Non-JSON reply to schema request")
            }
            if (reply.server.isNotEmpty()) observed.add("Server tools")
            if (reply.calls.isEmpty()) {
                if (round > 0 && current.cards.any { !it.server && it.stage == "Completed" }) observed.add("Tool round trip")
                return Progress(current.copy(status = Status.Complete), "", observed)
            }
            requireSafe(round < 4 && seen.size + reply.calls.size <= 8, "Tool loop stopped at the safety limit.")
            requireSafe(reply.calls.all { seen.add(it.id) }, "Repeated tool call blocked. No action was repeated.")
            for (call in reply.calls) {
                context.ensureActive()
                val card = ToolCard(call.id, call.name, call.arguments, round = round, offset = current.text.length)
                onProgress(Progress(current.copy(cards = current.cards + card), "Using a tool"))
                val result = tools.execute(response.turnId, card)
                current = current.copy(cards = current.cards + result)
                onProgress(Progress(current, "Waiting for reply"))
            }
        }
        throw Problem("Tool safety limit reached.")
    }
}

private fun kotlin.coroutines.CoroutineContext.isActiveSafe(): Boolean =
    this[kotlinx.coroutines.Job]?.isActive != false
