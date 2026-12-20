package com.wheat.hermesauto.notifications

import com.wheat.hermesauto.car.SessionRow
import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole
import com.wheat.hermesauto.hermes.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PinSelectionTest {

    private fun row(
        id: String,
        lastActiveMs: Long,
        messages: List<ChatMessage> = emptyList(),
    ) = SessionRow(
        summary = SessionSummary(
            id = id,
            title = "Session $id",
            preview = null,
            lastActiveMs = lastActiveMs,
            unread = false,
            pinned = false,
            model = null,
            source = "local",
            archived = false,
            hidden = false,
            profile = "default",
        ),
        messages = messages,
    )

    @Test
    fun `picks the newest conversation (rows are newest-first)`() {
        val pinned = PinSelection.from(
            listOf(
                row("newest", 3_000),
                row("older", 2_000),
            ),
        )

        assertEquals("newest", pinned!!.row.summary.id)
    }

    @Test
    fun `latest text is the last assistant message of that conversation`() {
        val pinned = PinSelection.from(
            listOf(
                row(
                    "newest",
                    3_000,
                    messages = listOf(
                        ChatMessage(MessageRole.USER, "What changed?", 1_000),
                        ChatMessage(MessageRole.ASSISTANT, "Here is the answer.", 2_000),
                        ChatMessage(MessageRole.USER, "Thanks.", 2_500),
                    ),
                ),
            ),
        )

        assertEquals("Here is the answer.", pinned!!.latestText)
    }

    @Test
    fun `a conversation with no messages pins the starter text so reply is offered`() {
        val pinned = PinSelection.from(listOf(row("newest", 3_000)))

        assertEquals(PinSelection.STARTER_TEXT, pinned!!.latestText)
    }

    @Test
    fun `an empty list pins nothing`() {
        assertNull(PinSelection.from(emptyList()))
    }

    @Test
    fun `pinned history never duplicates the conversation's last message`() {
        val row = row(
            "newest",
            3_000,
            messages = listOf(
                ChatMessage(MessageRole.USER, "What changed?", 1_000),
                ChatMessage(MessageRole.ASSISTANT, "Here is the answer.", 2_000),
            ),
        )
        val pin = PinSelection.from(listOf(row))!!

        val history = PinSelection.history(pin.row, pin.latestText)

        assertEquals(2, history.size)
        assertEquals(listOf("What changed?", "Here is the answer."), history.map { it.body })
    }

    @Test
    fun `pinned history for an empty conversation is the unread starter`() {
        val pin = PinSelection.from(listOf(row("newest", 3_000)))!!

        val history = PinSelection.history(pin.row, pin.latestText)

        assertEquals(listOf(MessageRole.ASSISTANT), history.map { it.role })
        assertEquals(PinSelection.STARTER_TEXT, history.single().body)
        assertEquals(false, history.single().isRead)
    }

    @Test
    fun `pinned history is capped at four messages`() {
        val row = row(
            "newest",
            9_000,
            messages = (1..6).map { ChatMessage(MessageRole.USER, "m$it", it * 1_000L) },
        )
        val pin = PinSelection.from(listOf(row))!!

        val history = PinSelection.history(pin.row, pin.latestText)

        assertEquals(listOf("m3", "m4", "m5", "m6"), history.map { it.body })
    }
}
