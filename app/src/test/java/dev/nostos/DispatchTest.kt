package dev.nostos

import dev.nostos.core.*
import dev.nostos.net.*
import org.junit.Assert.*
import org.junit.Test

class DispatchTest {
    @Test fun cancellationAndFirstWriteCannotBothClaimASelection() {
        val before = TurnDispatch()
        assertTrue(before.reclaimUnsent())
        assertThrows(Problem::class.java) { before.begin() }
        val sent = TurnDispatch()
        sent.begin()
        assertFalse(sent.reclaimUnsent())
        assertThrows(Problem::class.java) { sent.begin() }
    }

    @Test fun unsentUserContentNeverBecomesHistoryInLaterRequests() {
        val draft = Message(role = Role.User, text = "private unsent text", status = Status.Failed)
        val next = Message(role = Role.User, text = "next request")
        for (protocol in Protocol.entries) {
            val profile = Profile(protocol = protocol)
            val chat = Chat(profileId = profile.id, model = "M")
            val request = Requests.build(profile, chat, listOf(draft, next), emptyList()).toString()
            assertFalse("private unsent" in request)
            assertTrue("next request" in request)
        }
        assertEquals(1, dev.nostos.voice.Realtime.dialogue(listOf(draft, next)).size)
    }
}
