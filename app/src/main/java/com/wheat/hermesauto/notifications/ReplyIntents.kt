package com.wheat.hermesauto.notifications

/**
 * Pure parsing seam for notification action intents: the BroadcastReceiver
 * flattens framework intent extras into a map, and this object decides what
 * the intent means. Keeps the routing logic JVM-testable.
 */
object ReplyIntents {

    const val ACTION_REPLY = "com.wheat.hermesauto.ACTION_REPLY"
    const val ACTION_MARK_READ = "com.wheat.hermesauto.ACTION_MARK_READ"
    const val EXTRA_SESSION_ID = "hermes_session_id"
    const val KEY_REPLY_TEXT = "hermes_reply_text"

    data class ReplyPayload(val sessionId: String, val replyText: String)

    /** A voice reply: needs a session id and a non-blank transcription. */
    fun parseReply(extras: Map<String, String?>): ReplyPayload? {
        val sessionId = extras[EXTRA_SESSION_ID]?.trim()
        val replyText = extras[KEY_REPLY_TEXT]?.trim()
        if (sessionId.isNullOrEmpty() || replyText.isNullOrEmpty()) return null
        return ReplyPayload(sessionId, replyText)
    }

    /** A mark-read: just the session id. */
    fun parseMarkRead(extras: Map<String, String?>): String? =
        extras[EXTRA_SESSION_ID]?.trim()?.takeUnless { it.isNullOrEmpty() }
}
