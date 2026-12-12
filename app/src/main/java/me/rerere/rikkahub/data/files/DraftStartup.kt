package me.rerere.rikkahub.data.files

import kotlin.uuid.Uuid

// v1057: keep “open a new conversation” for existing/sent threads. Resume an unsent scratchpad instead of creating another empty one.
internal suspend fun selectStartupConversation(
    createNew: Boolean,
    last: String?,
    hasUnsentScratchpad: suspend (Uuid) -> Boolean,
): Uuid {
    val previous = last?.let(Uuid::parseOrNull)
    return if (previous != null && (!createNew || hasUnsentScratchpad(previous))) previous else Uuid.random()
}
