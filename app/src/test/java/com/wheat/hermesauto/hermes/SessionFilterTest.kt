package com.wheat.hermesauto.hermes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionFilterTest {

    private fun session(
        id: String,
        lastActiveMs: Long,
        source: String? = "local",
        archived: Boolean = false,
        hidden: Boolean = false,
        profile: String? = "default",
        title: String = id,
    ) = SessionSummary(
        id = id,
        title = title,
        preview = null,
        lastActiveMs = lastActiveMs,
        unread = false,
        pinned = false,
        model = null,
        source = source,
        archived = archived,
        hidden = hidden,
        profile = profile,
    )

    @Test
    fun `keeps only interactive default-profile sessions`() {
        val sessions = listOf(
            session("chat-1", 1000),
            session("cron-1", 9999, source = "cron"),
            session("tool-1", 9998, source = "tool"),
            session("archived-1", 9997, archived = true),
            session("hidden-1", 9996, hidden = true),
            session("alpha-1", 9995, profile = "alpha"),
        )

        val result = SessionFilter.selectInteractive(sessions, count = 5, profile = "default")

        assertEquals(listOf("chat-1"), result.map { it.id })
    }

    @Test
    fun `sorts by most recent activity first`() {
        val sessions = listOf(
            session("old", 1_000),
            session("newest", 3_000),
            session("middle", 2_000),
        )

        val result = SessionFilter.selectInteractive(sessions, count = 5, profile = "default")

        assertEquals(listOf("newest", "middle", "old"), result.map { it.id })
    }

    @Test
    fun `takes at most five sessions`() {
        val sessions = (1..9).map { session("chat-$it", lastActiveMs = 1_000L + it) }

        val result = SessionFilter.selectInteractive(sessions, count = 5, profile = "default")

        assertEquals(5, result.size)
        assertTrue(result.all { it.id in setOf("chat-9", "chat-8", "chat-7", "chat-6", "chat-5") })
    }

    @Test
    fun `empty input yields empty output`() {
        assertTrue(SessionFilter.selectInteractive(emptyList()).isEmpty())
    }
}
