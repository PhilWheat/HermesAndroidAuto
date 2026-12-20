package com.wheat.hermesauto.notifications

import com.wheat.hermesauto.car.SessionRow
import com.wheat.hermesauto.hermes.ChatMessage
import com.wheat.hermesauto.hermes.MessageRole

/** What to pin: the newest conversation and the text it surfaces in the hub. */
data class PinnedConversation(val row: SessionRow, val latestText: String)

/**
 * Chooses the conversation a pre-templated car reaches through the Messages
 * hub: the newest row ([SessionRow] lists are newest-first), with its last
 * assistant message as the notification's latest text. A conversation with no
 * messages pins with the starter text so Reply is still offered.
 */
object PinSelection {

    const val STARTER_TEXT = "Say anything to start this conversation."

    fun from(rows: List<SessionRow>): PinnedConversation? {
        val newest = rows.firstOrNull() ?: return null
        val latest = newest.messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.body
            ?: newest.messages.lastOrNull()?.body
            ?: STARTER_TEXT
        return PinnedConversation(newest, latest)
    }

    /**
     * The message list the pinned notification shows: the conversation's own
     * rows as-is (never duplicating the last message), or — for an empty
     * conversation — a single unread starter so the hub offers Reply.
     */
    fun history(row: SessionRow, latestText: String): List<ChatMessage> =
        if (row.messages.isEmpty()) {
            listOf(
                ChatMessage(
                    MessageRole.ASSISTANT,
                    latestText,
                    receivedAtMs = System.currentTimeMillis(),
                    isRead = false,
                ),
            )
        } else {
            row.messages.takeLast(MAX_HISTORY)
        }

    const val MAX_HISTORY = 4
}
