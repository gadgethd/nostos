package dev.nostos

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.nostos.core.*
import dev.nostos.voice.Pcm
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AudioLimitTest {
    private val owner = Profile(name = "Studio", base = "https://studio.example/v1", model = "Orion")
    private val first = Chat(profileId = owner.id, model = owner.model, title = "Coast")
    private val second = first.copy(id = uid(), title = "Harbour")
    private val file = Attachment(Kind.Text, "plan.txt", "text/plain", "Meet at noon")
    private val question = Message(role = Role.User, text = "Read this", file = file)
    private val replies = List(4) { Message(role = Role.Assistant, text = "Reply $it", voice = true) }
    private val w get() = fixture.w

    @get:Rule(order = 0) val fixture = FixtureState { db ->
        db.save(owner)
        db.preferences(Preferences(welcomeDone = true, selected = owner.id, lastChat = first.id, audioLimitMiB = 2))
        db.create(first, listOf(question, replies[0], replies[2]))
        db.create(second, listOf(replies[1], replies[3]))
        // Four half-MiB clips, alternating chats. The newest two fit exactly after lowering the limit.
        replies.forEachIndexed { i, message ->
            check(db.audio.save(message.id, Pcm(), listOf(ByteArray(524_288) { i.toByte() }), false, 2_097_152))
        }
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    @Test fun confirmationMatchesEvictionAcrossChatsAndPreservesTheAttachment() {
        ui.waitUntil(10_000) { w.ready && w.recordings.size == 4 }
        ui.onNodeWithContentDescription("Conversations").performClick()
        ui.onNodeWithContentDescription("Settings").performClick()
        ui.onNodeWithText("Privacy & data").performScrollTo().performClick()
        ui.onNode(hasText("Audio limit (MiB)") and hasSetTextAction()).performScrollTo().performTextReplacement("1")
        ui.onNodeWithText("Apply limit").performScrollTo().performClick()
        ui.onNodeWithText("This removes the 2 oldest recordings (", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        assertEquals(4, fixture.db.audio.entries().size)
        assertEquals(2, fixture.db.preferences().audioLimitMiB)
        ui.onNodeWithText("Apply limit").performScrollTo().performClick()
        ui.onNodeWithText("Apply and remove").performClick()
        ui.waitUntil(10_000) { w.recordings.size == 2 && w.audioLimit == 1_048_576L }
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("2 saved · 1 MiB limit").performScrollTo().assertIsDisplayed()
        val db = fixture.db
        assertEquals(1, db.preferences().audioLimitMiB)
        assertEquals(replies.drop(2).map { it.id }, db.audio.entries().map { it.message })
        assertEquals(w.audioLimit, w.audioBytes)
        assertEquals(listOf(question, replies[0], replies[2]), db.messages(first.id))
        assertEquals(listOf(replies[1], replies[3]), db.messages(second.id))
        ui.onNodeWithText("Delete saved audio").performScrollTo().performClick()
        ui.onNodeWithText("This removes 2 assistant recordings (", substring = true).assertExists()
        ui.onNodeWithText("Delete").performClick()
        ui.waitUntil(10_000) { w.recordings.isEmpty() }
        assertEquals(1, db.preferences().audioLimitMiB)
        assertTrue(db.audio.entries().isEmpty())
        assertEquals(file, db.messages(first.id).first().file)
        assertEquals(replies[3], db.messages(second.id).last())
    }
}
