package com.wheat.hermesauto.car

import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole
import com.wheat.hermesauto.hermes.SessionSummary

/** One session row in the head-unit list, with its recent transcript. */
data class SessionRow(
    val summary: SessionSummary,
    val messages: List<ChatMessage>,
    val working: Boolean = false,
)

/** Head-unit screen state. */
sealed interface CarUiState {
    /** Sessions are being fetched. */
    data object Loading : CarUiState

    /** The conversation list is ready to render. */
    data class Ready(val rows: List<SessionRow>) : CarUiState

    /** Nothing can be shown (no config, gateway down, auth failed). */
    data class Error(val message: String) : CarUiState
}

/**
 * Pure state transitions for the head-unit list. All transitions are total:
 * events for unknown sessions or non-ready states are ignored so late events
 * never corrupt state.
 */
object CarStateReducer {

    const val MAX_SESSIONS = 5

    fun onSessionsLoaded(rows: List<SessionRow>): CarUiState = CarUiState.Ready(rows)

    fun onLoadFailed(message: String): CarUiState = CarUiState.Error(message)

    /** The user's spoken reply was submitted to [sessionId]: mark it working and show the ask. */
    fun onSubmit(state: CarUiState, sessionId: String, text: String): CarUiState =
        updateRow(state, sessionId) { row ->
            row.copy(
                working = true,
                messages = row.messages + ChatMessage(
                    MessageRole.USER,
                    text,
                    System.currentTimeMillis(),
                ),
            )
        }

    /** Hermes finished (or failed) the turn: show the reply, clear the working flag. */
    fun onComplete(state: CarUiState, sessionId: String, replyText: String, failed: Boolean): CarUiState =
        updateRow(state, sessionId) { row ->
            row.copy(
                working = false,
                messages = row.messages + ChatMessage(
                    MessageRole.ASSISTANT,
                    if (failed) "Hermes hit a problem: $replyText" else replyText,
                    System.currentTimeMillis(),
                    isRead = false,
                ),
            )
        }

    fun onMarkRead(state: CarUiState, sessionId: String): CarUiState =
        updateRow(state, sessionId) { row ->
            row.copy(
                messages = row.messages.mapIndexed { index, message ->
                    if (index == row.messages.lastIndex) message.copy(isRead = true) else message
                },
            )
        }

    /** A newly created conversation: shown at the top, oldest row rolls off. */
    fun onSessionCreated(state: CarUiState, newRow: SessionRow): CarUiState =
        when (state) {
            is CarUiState.Ready -> CarUiState.Ready(
                (listOf(newRow) + state.rows).take(MAX_SESSIONS),
            )
            else -> state
        }

    private inline fun updateRow(
        state: CarUiState,
        sessionId: String,
        transform: (SessionRow) -> SessionRow,
    ): CarUiState = when (state) {
        is CarUiState.Ready -> CarUiState.Ready(
            state.rows.map { if (it.summary.id == sessionId) transform(it) else it },
        )
        else -> state
    }
}
