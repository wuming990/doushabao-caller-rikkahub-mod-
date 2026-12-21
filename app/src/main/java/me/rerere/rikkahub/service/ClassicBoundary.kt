package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_SUMMARY_PREFIX
import me.rerere.rikkahub.data.model.Conversation

// v1068: same legacy marker shape as the overview. No change to how smart summaries enter requests.
internal fun UIMessage.isClassicPositionMarker(): Boolean = isContextCheckpoint ||
    (role == MessageRole.USER && (isSmartCompressionSummary ||
        (parts.singleOrNull() as? UIMessagePart.Text)?.text?.startsWith(COMPRESS_SUMMARY_PREFIX) == true))

/** A question and its replies (including split calls, results and automatic notices) are one selectable turn. */
internal class ClassicTimeline(val source: Conversation) {
    private val nodes = source.messageNodes
    val marker = nodes.indexOfLast { it.currentMessage.isClassicPositionMarker() }
    val starts = buildList {
        for (index in marker + 1 until nodes.size) {
            val m = nodes[index].currentMessage
            if (isEmpty() || (m.role == MessageRole.USER && !m.isSynthetic && !m.isNoticeOnly)) add(index)
        }
    }

    fun pick(id: Uuid): ClassicBoundary? {
        val index = nodes.indexOfFirst { it.id == id }
        if (index <= marker) return null
        val rank = starts.binarySearch(index).let { if (it >= 0) it else -it - 2 }
        if (rank <= 0) return null // There is no new turn before this one.
        return ClassicBoundary(source, starts[rank], rank, starts.size - rank)
    }
}

/** Only lives from preview to commit. References the existing immutable nodes; never persisted or sent. */
class ClassicBoundary internal constructor(
    internal val source: Conversation,
    internal val end: Int,
    internal val compressedRounds: Int = 0,
    internal val keptRounds: Int = 0,
) {
    internal val byPosition get() = keptRounds > 0
    internal val keep get() = source.messageNodes.size - end
    internal val canCompress get() = end > source.messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint } + 1
    internal val anchor get() = source.messageNodes.getOrNull(end)?.id
    // Number of still-active messages before a previous smart summary. Unlike a classic
    // checkpoint, a smart summary did not archive the prompts retained before it.
    internal val earlierActive: Int? by lazy {
        val nodes = source.messageNodes
        val marker = nodes.indexOfLast { it.currentMessage.isClassicPositionMarker() }
        if (marker < 0 || !byPosition) null
        else if (nodes[marker].currentMessage.isContextCheckpoint) 0
        else marker - nodes.indexOfLast { it.currentMessage.isContextCheckpoint } - 1
    }

    internal fun sameContent(a: UIMessage, b: UIMessage): Boolean = a === b ||
        a.copy(translation = b.translation, modelSnapshot = b.modelSnapshot) == b

    // Only pure tail appends may shift the number shown as kept. A changed selection or a new
    // checkpoint invalidates the plan even when all the visible text happens to be identical.
    internal fun matches(live: Conversation): Boolean {
        if (live.id != source.id) return false
        val before = source.messageNodes
        val now = live.messageNodes
        if (now.size < before.size) return false
        if (before === now) return true
        for (i in before.indices) {
            val left = before[i]; val right = now[i]
            if (left !== right && (left.id != right.id || left.selectIndex != right.selectIndex ||
                    !sameContent(left.currentMessage, right.currentMessage))) return false
        }
        return (before.size until now.size).none { now[it].currentMessage.isClassicPositionMarker() }
    }

    internal fun checkedEnd(live: Conversation): Int {
        if (!matches(live)) throw ClassicCompressionException(ClassicCompressionIssue.CONVERSATION_CHANGED)
        return end
    }

    internal companion object {
        fun count(source: Conversation, keep: Int) = ClassicBoundary(source, source.messageNodes.size - keep.coerceAtLeast(0))
    }
}
