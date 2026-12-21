package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.Requests
import dev.nostos.voice.forVoiceRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpokenRepliesTest {
    private val chat = Chat(profileId = "studio", model = "Orion",
        controls = Controls(maxOutput = 96, temperature = .3, calculator = Permission.Off))

    @Test fun hintIsRequestOnlyAndNeverChangesControlsOrTheFollowingTypedTurn() {
        val call = chat.forVoiceRequest(VoiceSettings())
        val hint = call.controls.instructions
        assertTrue(hint.contains("one short sentence"))
        assertTrue(hint.contains("more detail"))
        assertEquals(chat, call.copy(controls = call.controls.copy(instructions = "")))
        for (protocol in Protocol.entries) {
            val endpoint = Profile(name = "Studio", base = "https://example.test/v1", protocol = protocol)
            val input = Message(role = Role.User, text = "A short question")
            val spoken = Requests.build(endpoint, call, listOf(input.copy(voice = true)), emptyList())
            val typed = Requests.build(endpoint, chat, listOf(input), emptyList())
            if (protocol == Protocol.Chat) {
                val system = spoken.getJSONArray("messages").getJSONObject(0)
                assertEquals("system", system.str("role"))
                assertEquals(hint, system.str("content"))
                assertEquals("user", typed.getJSONArray("messages").getJSONObject(0).str("role"))
            } else {
                assertEquals(hint, spoken.str("instructions"))
                assertFalse(typed.has("instructions"))
            }
            assertFalse(typed.toString().contains(hint))
        }
    }

    @Test fun customInstructionsSchemasAndDisabledProfilesKeepTheirOwnBehavior() {
        val defaults = VoiceSettings.read(JSONObject())
        assertTrue(defaults.briefReplies)
        val disabled = VoiceSettings.read(JSONObject(defaults.copy(briefReplies = false).json().toString()))
        assertSame(chat, chat.forVoiceRequest(disabled))
        for (controls in listOf(
            chat.controls.copy(instructions = "Use a poem for each answer."),
            chat.controls.copy(schema = """{"type":"object"}""")
        )) {
            val custom = chat.copy(controls = controls)
            assertSame(custom, custom.forVoiceRequest(defaults))
        }
        assertTrue(VoiceSettings.read(defaults.json()).briefReplies)
    }
}
