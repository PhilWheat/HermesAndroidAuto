package com.wheat.hermesauto.notifications

import com.wheat.hermesauto.car.SessionRow
import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole
import com.wheat.hermesauto.hermes.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationContentTest {

    private fun summary() = SessionSummary(
        id = "local-abc",
        title = "Session",
        preview = null,
        lastActiveMs = 1_000L,
        unread = false,
        pinned = false,
        model = null,
        source = "local",
        archived = false,
        hidden = false,
        profile = "default",
    )

    private fun message(role: MessageRole, body: String) =
        ChatMessage(role, body, receivedAtMs = 1_000L)

    @Test
    fun `history excludes the just-appended reply which arrives as the latest text`() {
        // The reducer appended the new reply before maybeNotify ran.
        val row = SessionRow(
            summary = summary(),
            messages = listOf(
                message(MessageRole.USER, "What changed?"),
                message(MessageRole.ASSISTANT, "Here is the answer."), // just appended
            ),
        )

        val split = NotificationContent.split(row, latestText = "Here is the answer.")

        assertEquals(listOf("What changed?"), split.history.map { it.body })
        assertEquals("Here is the answer.", split.latestText)
    }

    @Test
    fun `history keeps at most three messages before the reply`() {
        val row = SessionRow(
            summary = summary(),
            messages = listOf(
                message(MessageRole.USER, "m1"),
                message(MessageRole.ASSISTANT, "m2"),
                message(MessageRole.USER, "m3"),
                message(MessageRole.ASSISTANT, "m4"),
                message(MessageRole.ASSISTANT, "the reply"), // just appended
            ),
        )

        val split = NotificationContent.split(row, latestText = "the reply")

        assertEquals(listOf("m2", "m3", "m4"), split.history.map { it.body })
    }

    @Test
    fun `a row with only the reply has no history`() {
        val row = SessionRow(
            summary = summary(),
            messages = listOf(message(MessageRole.ASSISTANT, "the reply")),
        )

        val split = NotificationContent.split(row, latestText = "the reply")

        assertEquals(emptyList<String>(), split.history.map { it.body })
        assertEquals("the reply", split.latestText)
    }
}
