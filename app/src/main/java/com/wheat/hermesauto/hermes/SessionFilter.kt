package com.wheat.hermesauto.hermes

/**
 * Selects the sessions the head unit should list: interactive chats for the
 * given profile (no cron/tool automations, nothing archived or hidden),
 * newest activity first, at most [count].
 */
object SessionFilter {

    /** Session sources that are machine-driven, never user conversations. */
    private val AUTOMATED_SOURCES = setOf("cron", "tool")

    fun selectInteractive(
        sessions: List<SessionSummary>,
        count: Int = 5,
        profile: String = "default",
    ): List<SessionSummary> =
        sessions.asSequence()
            .filter { it.profile == profile }
            .filter { it.source !in AUTOMATED_SOURCES }
            .filter { !it.archived && !it.hidden }
            .sortedByDescending { it.lastActiveMs }
            .take(count)
            .toList()
}
