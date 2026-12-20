package com.wheat.hermesauto.notifications

import com.wheat.hermesauto.car.SessionRow
import com.wheat.hermesauto.hermes.ChatMessage

/** The pieces a MessagingStyle notification is built from, without duplication. */
data class NotificationSplit(
    val history: List<ChatMessage>,
    val latestText: String,
)

/**
 * Splits a completed session row into notification content. By the time this
 * runs, the reducer has already appended the reply to `row.messages`, so the
 * history excludes that last message — the reply is carried once, as
 * [NotificationSplit.latestText].
 */
object NotificationContent {

    const val MAX_HISTORY = 3

    fun split(row: SessionRow, latestText: String): NotificationSplit =
        NotificationSplit(
            history = row.messages.dropLast(1).takeLast(MAX_HISTORY),
            latestText = latestText,
        )
}
