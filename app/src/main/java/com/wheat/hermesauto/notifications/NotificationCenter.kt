package com.wheat.hermesauto.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import com.wheat.hermesauto.R
import com.wheat.hermesauto.car.SessionRow
import com.wheat.hermesauto.hermes.MessageRole

/**
 * Posts Hermes replies as MessagingStyle notifications (the notification-
 * powered messaging companion): Android Auto shows them on the head unit,
 * speaks them aloud, and offers voice reply through the action's RemoteInput.
 */
class NotificationCenter(private val context: Context) {

    private val manager: NotificationManagerCompat = NotificationManagerCompat.from(context)

    fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Hermes replies",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Hermes agent replies and voice-reply actions"
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    /** Posts [replyText] for [row]'s conversation with reply / mark-read actions. */
    fun postReply(row: SessionRow, replyText: String) {
        ensureChannel()
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return

        val hermes = Person.Builder().setName("Hermes").setKey("hermes").build()
        val self = Person.Builder().setName("Me").setKey("self").build()
        val now = System.currentTimeMillis()

        // MessagingStyle's user is the person using THIS device; Hermes is the
        // remote party. History excludes the reply (already appended by the
        // reducer) — it is added exactly once as the latest message.
        val style = NotificationCompat.MessagingStyle(self)
        val split = NotificationContent.split(row, replyText)
        split.history.forEach { message ->
            style.addMessage(
                NotificationCompat.MessagingStyle.Message(
                    message.body,
                    message.receivedAtMs,
                    if (message.role == MessageRole.USER) self else hermes,
                ),
            )
        }
        style.addMessage(NotificationCompat.MessagingStyle.Message(split.latestText, now, hermes))

        val sessionId = row.summary.id
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(row.summary.title)
            .setStyle(style)
            .setWhen(now)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .addAction(markReadAction(sessionId))
            .addAction(replyAction(sessionId))
            // The officially documented automotive extension: lets Android Auto
            // associate this notification with the conversation.
            .extend(NotificationCompat.CarExtender())
            .build()

        manager.notify(sessionId.hashCode(), notification)
    }

    /** Posts a conversation notification (the Messages-hub surface for older
     *  receivers): history as-is, never duplicating the last message. */
    fun pinConversation(row: com.wheat.hermesauto.car.SessionRow, latestText: String) {
        ensureChannel()
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return

        val hermes = Person.Builder().setName("Hermes").setKey("hermes").build()
        val self = Person.Builder().setName("Me").setKey("self").build()
        val now = System.currentTimeMillis()

        val style = NotificationCompat.MessagingStyle(self)
        PinSelection.history(row, latestText).forEach { message ->
            style.addMessage(
                NotificationCompat.MessagingStyle.Message(
                    message.body,
                    message.receivedAtMs.takeIf { it > 0 } ?: now,
                    if (message.role == MessageRole.USER) self else hermes,
                ),
            )
        }

        val sessionId = row.summary.id
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(row.summary.title)
            .setStyle(style)
            .setWhen(now)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(false)
            .setOngoing(true)
            .addAction(markReadAction(sessionId))
            .addAction(replyAction(sessionId))
            .extend(NotificationCompat.CarExtender())
            .build()

        manager.notify(sessionId.hashCode(), notification)
    }

    /** Clears the conversation's notification (mark-read / conversation opened). */
    fun cancel(sessionId: String) {
        manager.cancel(sessionId.hashCode())
    }

    private fun replyAction(sessionId: String): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(ReplyIntents.KEY_REPLY_TEXT)
            .setLabel("Reply to Hermes")
            .build()
        val intent = Intent(context, HermesReplyReceiver::class.java)
            .setAction(ReplyIntents.ACTION_REPLY)
            .putExtra(ReplyIntents.EXTRA_SESSION_ID, sessionId)
        val pending = PendingIntent.getBroadcast(
            context,
            sessionId.hashCode() * 31 + 1,
            intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Action.Builder(0, "Reply", pending)
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()
    }

    private fun markReadAction(sessionId: String): NotificationCompat.Action {
        val intent = Intent(context, HermesReplyReceiver::class.java)
            .setAction(ReplyIntents.ACTION_MARK_READ)
            .putExtra(ReplyIntents.EXTRA_SESSION_ID, sessionId)
        val pending = PendingIntent.getBroadcast(
            context,
            sessionId.hashCode() * 31 + 2,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Action.Builder(0, "Mark read", pending).build()
    }

    companion object {
        const val CHANNEL_ID = "hermes_replies"
    }
}
