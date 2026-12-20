package com.wheat.hermesauto.hermes

/** Who authored a transcript row. */
enum class MessageRole { USER, ASSISTANT }

/** One chat row, ready for the car conversation view (oldest first). */
data class ChatMessage(
    val role: MessageRole,
    val body: String,
    val receivedAtMs: Long,
    val isRead: Boolean = true,
)

/** Recent transcript of a Hermes session. */
data class SessionMessages(
    val sessionId: String,
    val messages: List<ChatMessage>,
)
