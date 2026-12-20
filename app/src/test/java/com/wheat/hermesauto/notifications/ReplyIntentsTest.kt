package com.wheat.hermesauto.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyIntentsTest {

    @Test
    fun `reply intent with session and transcription parses into a payload`() {
        val payload = ReplyIntents.parseReply(
            mapOf(
                ReplyIntents.EXTRA_SESSION_ID to "local-abc",
                ReplyIntents.KEY_REPLY_TEXT to "  What changed today? ",
            ),
        )

        assertEquals("local-abc", payload!!.sessionId)
        assertEquals("What changed today?", payload.replyText)
    }

    @Test
    fun `reply without a session id or without text is rejected`() {
        assertNull(ReplyIntents.parseReply(mapOf(ReplyIntents.KEY_REPLY_TEXT to "hello")))
        assertNull(ReplyIntents.parseReply(mapOf(ReplyIntents.EXTRA_SESSION_ID to "local-abc")))
        assertNull(
            ReplyIntents.parseReply(
                mapOf(
                    ReplyIntents.EXTRA_SESSION_ID to "local-abc",
                    ReplyIntents.KEY_REPLY_TEXT to "   ",
                ),
            ),
        )
    }

    @Test
    fun `mark read intent yields the session id`() {
        val sessionId = ReplyIntents.parseMarkRead(mapOf(ReplyIntents.EXTRA_SESSION_ID to " local-abc "))

        assertEquals("local-abc", sessionId)
    }

    @Test
    fun `mark read without a session id is null`() {
        assertNull(ReplyIntents.parseMarkRead(emptyMap()))
        assertNull(ReplyIntents.parseMarkRead(mapOf(ReplyIntents.EXTRA_SESSION_ID to "")))
    }
}
