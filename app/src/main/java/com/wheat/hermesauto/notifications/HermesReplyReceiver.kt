package com.wheat.hermesauto.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.wheat.hermesauto.car.CarRuntimeHolder

/** Handles voice replies and mark-read from messaging notifications. */
class HermesReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val runtime = CarRuntimeHolder.runtime ?: return
        when (intent.action) {
            ReplyIntents.ACTION_REPLY -> {
                val spoken = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(ReplyIntents.KEY_REPLY_TEXT)
                    ?.toString()
                val payload = ReplyIntents.parseReply(
                    mapOf(
                        ReplyIntents.EXTRA_SESSION_ID to intent.getStringExtra(ReplyIntents.EXTRA_SESSION_ID),
                        ReplyIntents.KEY_REPLY_TEXT to spoken,
                    ),
                ) ?: return
                runtime.submit(payload.sessionId, payload.replyText)
            }

            ReplyIntents.ACTION_MARK_READ -> {
                val sessionId = ReplyIntents.parseMarkRead(
                    mapOf(ReplyIntents.EXTRA_SESSION_ID to intent.getStringExtra(ReplyIntents.EXTRA_SESSION_ID)),
                ) ?: return
                runtime.markRead(sessionId)
                NotificationCenter(context).cancel(sessionId)
            }
        }
    }
}
