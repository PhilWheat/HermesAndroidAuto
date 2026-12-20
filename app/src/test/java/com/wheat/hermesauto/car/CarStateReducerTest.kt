package com.wheat.hermesauto.car

import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole
import com.wheat.hermesauto.hermes.SessionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarStateReducerTest {

    private fun row(
        id: String,
        lastActiveMs: Long = 1_000L,
        unread: Boolean = false,
    ) = SessionRow(
        summary = SessionSummary(
            id = id,
            title = "Session $id",
            preview = null,
            lastActiveMs = lastActiveMs,
            unread = unread,
            pinned = false,
            model = null,
            source = "local",
            archived = false,
            hidden = false,
            profile = "default",
        ),
        messages = emptyList(),
    )

    private val ready = CarStateReducer.onSessionsLoaded(
        listOf(row("s1", unread = true), row("s2"), row("s3")),
    ) as CarUiState.Ready

    @Test
    fun `loaded rows become the ready state`() {
        val state = CarStateReducer.onSessionsLoaded(listOf(row("a"), row("b")))

        assertTrue(state is CarUiState.Ready)
        assertEquals(2, (state as CarUiState.Ready).rows.size)
    }

    @Test
    fun `load failure becomes the error state`() {
        val state = CarStateReducer.onLoadFailed("Tailscale is down")

        assertEquals(CarUiState.Error("Tailscale is down"), state)
    }

    @Test
    fun `submit marks the session working and appends the spoken ask`() {
        val state = CarStateReducer.onSubmit(ready, "s2", "What changed today?") as CarUiState.Ready

        val row = state.rows.first { it.summary.id == "s2" }
        assertTrue(row.working)
        assertEquals(MessageRole.USER, row.messages.last().role)
        assertEquals("What changed today?", row.messages.last().body)
        // Other rows untouched.
        assertTrue(state.rows.first { it.summary.id == "s1" }.messages.isEmpty())
    }

    @Test
    fun `completion appends the reply and clears the working flag`() {
        val working = CarStateReducer.onSubmit(ready, "s2", "Hello?") as CarUiState.Ready
        val state = CarStateReducer.onComplete(working, "s2", "Here is your answer.", failed = false)
            as CarUiState.Ready

        val row = state.rows.first { it.summary.id == "s2" }
        assertTrue(!row.working)
        assertEquals(MessageRole.ASSISTANT, row.messages.last().role)
        assertEquals("Here is your answer.", row.messages.last().body)
        assertTrue(!row.messages.last().isRead)
    }

    @Test
    fun `failed completion surfaces the failure in the reply body`() {
        val working = CarStateReducer.onSubmit(ready, "s2", "Hello?") as CarUiState.Ready
        val state = CarStateReducer.onComplete(working, "s2", "permission denied", failed = true)
            as CarUiState.Ready

        val body = state.rows.first { it.summary.id == "s2" }.messages.last().body
        assertTrue(body.contains("permission denied"))
    }

    @Test
    fun `mark read flips the last message read flag`() {
        val state = CarStateReducer.onComplete(ready, "s1", "A reply.", failed = false) as CarUiState.Ready

        val marked = CarStateReducer.onMarkRead(state, "s1") as CarUiState.Ready

        assertTrue(marked.rows.first { it.summary.id == "s1" }.messages.last().isRead)
    }

    @Test
    fun `events for unknown sessions are ignored without corrupting state`() {
        val state = CarStateReducer.onSubmit(ready, "nope", "text")
        assertEquals(ready, state)

        val completed = CarStateReducer.onComplete(ready, "nope", "reply", failed = false)
        assertEquals(ready, completed)
    }

    @Test
    fun `submit and complete on non-ready states are no-ops`() {
        val loading: CarUiState = CarUiState.Loading
        assertEquals(loading, CarStateReducer.onSubmit(loading, "s1", "text"))
        assertEquals(loading, CarStateReducer.onComplete(loading, "s1", "text", failed = false))
    }

    @Test
    fun `session created prepends the new conversation at the top`() {
        val state = CarStateReducer.onSessionsLoaded(
            listOf(row("s1", lastActiveMs = 3_000), row("s2", lastActiveMs = 2_000), row("s3", lastActiveMs = 1_000)),
        ) as CarUiState.Ready

        val newRow = SessionRow(
            summary = SessionSummary(
                id = "new-1",
                title = "New conversation",
                preview = null,
                lastActiveMs = 10_000,
                unread = false,
                pinned = false,
                model = null,
                source = "local",
                archived = false,
                hidden = false,
                profile = "default",
            ),
            messages = emptyList(),
        )

        val withNew = CarStateReducer.onSessionCreated(state, newRow) as CarUiState.Ready

        assertEquals(listOf("new-1", "s1", "s2", "s3"), withNew.rows.map { it.summary.id })
    }

    @Test
    fun `session created rolls the least recently used conversation off the list`() {
        val state = CarStateReducer.onSessionsLoaded(
            listOf(
                row("s1", lastActiveMs = 5_000),
                row("s2", lastActiveMs = 4_000),
                row("s3", lastActiveMs = 3_000),
                row("s4", lastActiveMs = 2_000),
                row("s5", lastActiveMs = 1_000),
            ),
        ) as CarUiState.Ready

        val newRow = row("new-1", lastActiveMs = 10_000).copy(
            summary = row("new-1").summary.copy(title = "New conversation"),
        )

        val withNew = CarStateReducer.onSessionCreated(state, newRow) as CarUiState.Ready

        assertEquals(listOf("new-1", "s1", "s2", "s3", "s4"), withNew.rows.map { it.summary.id })
    }
}
