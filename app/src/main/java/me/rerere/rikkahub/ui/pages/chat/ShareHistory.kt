package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.forSmartRequest
import me.rerere.rikkahub.service.isForkSummary
import me.rerere.rikkahub.service.isSmartCard

// v1087: choose only from the checked branches. An unchecked checkpoint cannot silently
// import its summary. No message-count limit, no changes to the stored record/undo stack.
internal fun List<UIMessage>.selectedShareHistory(): List<UIMessage> {
    val cut = indexOfLast { it.isContextCheckpoint }
    if (cut < 0) return this
    val summary = this[cut]
    // A classic checkpoint already contains its own verbatim appendix if enabled. The
    // smart one keeps selected words separately, exactly as it does on the next request.
    val protected = if (summary.isSmartCard()) {
        subList(0, cut + 1).forSmartRequest().dropLast(1).associateBy { it.id }
    } else emptyMap()
    return buildList {
        for (index in 0 until cut) {
            val old = this@selectedShareHistory[index]
            if (old.role != MessageRole.USER || old.isSynthetic || old.isContextCheckpoint ||
                old.isSmartCompressionSummary || old.isForkSummary()) continue
            val words = protected[old.id]
            val pictures = old.parts.filterIsInstance<UIMessagePart.Image>()
            if (pictures.isEmpty()) {
                if (words != null) add(words)
            } else {
                // Archived user photos are still selected, unlike process screenshots or old tool outputs.
                val parts = if (words != null && old.toText().trim() == words.toText()) {
                    old.parts.filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                } else words?.parts.orEmpty() + pictures
                add(old.copy(parts = parts, annotations = emptyList(), translation = null, replyBrief = null))
            }
        }
        addAll(this@selectedShareHistory.subList(cut, this@selectedShareHistory.size))
    }
}

internal fun UIMessage.shareSummaryLabel(): String? = when {
    isSmartCompressionSummary -> "智能压缩总结"
    isContextCheckpoint || isForkSummary() -> "经典压缩总结"
    else -> null
}
