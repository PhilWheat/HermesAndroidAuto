package com.wheat.hermesauto.hermes

/** A Hermes conversation session, normalized for UI use. */
data class SessionSummary(
    val id: String,
    val title: String,
    val preview: String?,
    val lastActiveMs: Long,
    val unread: Boolean,
    val pinned: Boolean,
    val model: String?,
    val source: String?,
    val archived: Boolean,
    val hidden: Boolean,
    val profile: String?,
)
