package me.rerere.rikkahub.service

import kotlinx.coroutines.NonCancellable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.prompts.COMPRESS_RETAINED_USER_MESSAGE_MAX_TOKENS
import kotlinx.serialization.json.buildJsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.deleteMessage
import me.rerere.rikkahub.data.model.toMessageNode
import kotlin.uuid.Uuid

// A single request slot belongs to the source conversation, never to an uncommitted fork.
internal suspend fun <T> ConversationSession.oneSummary(block: suspend () -> T): T {
    check(compressionSlot.tryLock()) { "这条对话正在压缩，未重复请求。" }
    return try { block() } finally { compressionSlot.unlock() }
}

internal fun Conversation.inlineUsage(window: BriefWindow): Int? {
    val last = messageNodes.lastOrNull()?.currentMessage?.takeIf { it.role == MessageRole.ASSISTANT } ?: return null
    if (last.billingRequests.lastOrNull()?.input == 0 || (last.lastRequestUsage()?.promptTokens ?: 0) <= 0) return null
    if (!last.specialBriefContext() && usesReplyWindow(false)) {
        return latestReplyTokens(window)?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    }
    if (currentMessages.limitContext(0).firstOrNull()?.let { it.isContextCheckpoint && isPreCheckpointUsage(last,it) } == true) return null
    return lastContextTokens()
}

internal fun classicForkResult(summary: String, input: List<UIMessage>, protect: Boolean): List<MessageNode> {
    check(summary.isNotBlank()) { "没有生成摘要，保留原对话。" }
    // Preserve actual protected words as separate text messages, not a nested quotation of an AI summary.
    val words = if (protect) CodexCompaction.retainedUserMessages(
        input.filterNot { it.isContextCheckpoint || it.isSynthetic || it.isSmartCompressionSummary || it.isForkSummary() },
        maxTokens = CLASSIC_VERBATIM_NO_LIMIT,
    ) else emptyList()
    val marker = buildJsonObject { put(FORK_SUMMARY,JsonPrimitive(true)) }
    val result = UIMessage.user(summary).copy(parts = listOf(UIMessagePart.Text(summary, marker)))
    return words.map { UIMessage.user(it).toMessageNode() } + result.toMessageNode()
}

private const val FORK_SUMMARY = "doushabao_classic_fork_summary"
internal fun UIMessage.isForkSummary(): Boolean = role == MessageRole.USER &&
    parts.firstOrNull()?.metadata?.get(FORK_SUMMARY) == JsonPrimitive(true)

/** A v1042 smart label alone was only a display marker. Old replacements are not reversible. */
internal fun UIMessage.isSmartCard() = role == MessageRole.USER && isContextCheckpoint && isSmartCompressionSummary

// v1076: preserve the physical nodes, including all versions, receipts and attachments. Rebuild
// only the original smart algorithm's bounded text view; don't store a second copy of user text.
internal fun Conversation.withSmartCard(summary: UIMessage): Conversation {
    require(summary.role == MessageRole.USER && summary.toText().isNotBlank())
    return copy(messageNodes = messageNodes + summary.copy(isContextCheckpoint = true,
        isSmartCompressionSummary = true).toMessageNode(), chatSuggestions = emptyList())
}

// v1098: the head/tail omission notice itself costs a few tokens. A checkpoint-only
// fork already contains this bounded view, not the original oversized text. Do not
// truncate its notice a second time. A new checkpoint or an edit invalidates the tag.
private const val FORK_WORD = "_forkSmartWordOf"
internal fun List<UIMessage>.smartForkWords(): List<UIMessage> {
    val owner = last().id.toString()
    return forSmartRequest().dropLast(1).map { message ->
        val text = message.parts.single() as UIMessagePart.Text
        message.copy(parts = listOf(text.copy(metadata = buildJsonObject { put(FORK_WORD, JsonPrimitive(owner)) })))
    }
}

internal fun List<UIMessage>.forSmartRequest(): List<UIMessage> {
    val cut = indexOfLast { it.isSmartCard() }
    if (cut < 0) return this
    // A later classic checkpoint also supersedes all original records before it. In particular,
    // previews for titles and suggestions must never fall back to the uncompressed originals.
    val later = indexOfLast { it.isContextCheckpoint }
    if (later > cut) return subList(later, size)
    val start = subList(0, cut).indexOfLast { it.isContextCheckpoint && !it.isSmartCard() } + 1
    val users = subList(start, cut).filter { m ->
        m.role == MessageRole.USER && !m.isContextCheckpoint && !m.isSmartCompressionSummary && !m.isForkSummary() && !m.isSynthetic &&
            m.isValidToUpload() && CodexCompaction.userWords(m).let { it.isNotEmpty() && !CodexCompaction.isSummaryMessage(it) }
    }
    val alreadySelected = users.isNotEmpty() && users.all { m ->
        val part = m.parts.singleOrNull() as? UIMessagePart.Text
        (part?.metadata?.get(FORK_WORD) as? JsonPrimitive)?.contentOrNull == this[cut].id.toString()
    } && users.sumOf { CodexCompaction.approxTokenCount(it.toText()).toLong() } <=
        COMPRESS_RETAINED_USER_MESSAGE_MAX_TOKENS + 12L
    val words = if (alreadySelected) users.map { it.toText() } else CodexCompaction.retainedUserMessages(users)
    val offset = users.size - words.size
    return buildList {
        words.forEachIndexed { i, text ->
            val original = users[offset + i]
            add(UIMessage(id = original.id, role = MessageRole.USER, createdAt = original.createdAt,
                parts = listOf(UIMessagePart.Text(text))))
        }
        // No second copy in the record. This is the same user role/position as old smart compaction.
        add(this@forSmartRequest[cut].copy(isContextCheckpoint = false))
        addAll(this@forSmartRequest.subList(cut + 1, this@forSmartRequest.size))
    }
}

// A summary and its protected quotes count as the compression prefix, not recent turns.
// Standard chats and official checkpoints continue to use the original count limiter unchanged.
internal fun List<UIMessage>.limitedWithSummary(limit: Int): List<UIMessage> {
    val checkpoint = indexOfLast { it.isContextCheckpoint }
    val marker = indexOfLast { it.isSmartCompressionSummary || it.isForkSummary() }
    if (marker < 0 || checkpoint >= marker) return limitContext(limit)
    val tail = subList(marker + 1, size)
    // A count-based classic cut may sit inside the protected text of a later fork summary.
    return subList(checkpoint.coerceAtLeast(0), marker + 1) + tail.limitContext(limit)
}

internal fun Conversation.requireCurrentCompressionSource(source: Conversation) {
    check(acceptsSummarySource(source)) { "原发言或压缩摘要已变化，未再次发送旧内容。" }
}

internal fun List<UIMessage>.smartUserWords(): List<String> = CodexCompaction.retainedUserMessages(
    filterNot { it.isContextCheckpoint || it.isSmartCompressionSummary || it.isSynthetic || it.isNoticeOnly || it.isForkSummary() }
)

// v1099: only for automatic smart "open a new chat". The model's bounded input is
// NOT the source archive. Read selected originals, not a pasted ledger, past tool
// outputs, other versions or edited-away text. Leave manual forkSlice and undo alone.
internal fun Conversation.autoSmartForkResult(summary: UIMessage): List<MessageNode> {
    require(summary.role == MessageRole.USER && summary.isSmartCompressionSummary &&
        !summary.isContextCheckpoint && summary.toText().isNotBlank())
    return buildList {
        for (node in messageNodes) {
            val original = node.currentMessage
            if (original.role != MessageRole.USER || original.isSynthetic || original.isNoticeOnly ||
                original.isContextCheckpoint || original.isSmartCompressionSummary || original.isForkSummary()) continue
            // Before v1099 an edited standalone summary could lose its label.
            // Its older version in the same node still identifies the summary.
            val initial = node.messages.first()
            if (node.selectIndex > 0 && initial.role == MessageRole.USER &&
                initial.isSmartCompressionSummary && !initial.isContextCheckpoint) continue
            val text = CodexCompaction.forkUserWords(original) ?: continue
            add(UIMessage.user(text).copy(createdAt = original.createdAt).toMessageNode())
        }
        // A standalone smart marker (not a checkpoint) keeps this prefix ahead of
        // the normal message-count window without claiming that the fork can undo it.
        add(summary.toMessageNode())
    }
}

internal fun Settings.compressionModel(source: CompressionModelSource, conversation: Conversation): Model? =
    when (source) {
        CompressionModelSource.CURRENT_CHAT -> getChatModelOf(conversation)
        CompressionModelSource.FIXED -> findModelById(compressModelId)
    }

internal fun Conversation.sameSummaryContext(source: Conversation) =
    assistantId == source.assistantId && config == source.config && customSystemPrompt == source.customSystemPrompt &&
        workspaceCwd == source.workspaceCwd && modeInjectionIds == source.modeInjectionIds && lorebookIds == source.lorebookIds

internal fun Conversation.acceptsSummarySource(source: Conversation) =
    id == source.id && sameSummaryContext(source) &&
        ClassicBoundary.count(source, 0).matches(this)

internal data class SmartDeletePlan(
    val conversationId: Uuid, val nodeId: Uuid, val selectedId: Uuid, val target: UIMessage, val dependent: List<Uuid>,
) {
    val confirm get() = dependent.isNotEmpty()
}

internal fun Conversation.smartDeletePlan(id: Uuid): SmartDeletePlan? {
    val index = messageNodes.indexOfFirst { node -> node.messages.any { it.id == id } }
    if (index < 0) return null
    val node = messageNodes[index]
    val message = node.messages.first { it.id == id }
    if (message.role != MessageRole.USER || message.isSynthetic || message.isNoticeOnly) return null
    val dependent = messageNodes.subList(index + 1, messageNodes.size).mapNotNull { n ->
        n.currentMessage.takeIf { it.isSmartCard() }?.id
    }
    if (!message.isSmartCard() && dependent.isEmpty()) return null
    return SmartDeletePlan(this.id,node.id,node.currentMessage.id,message,dependent)
}

internal fun Conversation.applySmartDelete(plan: SmartDeletePlan): Conversation? {
    if (plan.conversationId != id || smartDeletePlan(plan.target.id) != plan) return null
    val removed = deleteMessage(plan.target.id) ?: return null
    val next = if (plan.selectedId == plan.target.id) removed else removed.copy(messageNodes = removed.messageNodes.map { n ->
        if (n.id != plan.nodeId) n else n.copy(selectIndex=n.messages.indexOfFirst{it.id==plan.selectedId}.coerceAtLeast(0))
    })
    val dependent = plan.dependent.toSet()
    // Only remove cards we checked, never the intervening or following chat messages.
    return next.copy(messageNodes = next.messageNodes.filterNot { n ->
        n.currentMessage.isSmartCard() && n.currentMessage.id in dependent
    })
}

internal suspend fun ConversationSession.commitSmartCard(
    source: Conversation, summary: UIMessage, revision: Int, during: Boolean = false, allowed: suspend () -> Boolean,
) = smartCommit {
    currentCoroutineContext().ensureActive()
    check(allowed()) { "压缩条件已变化，未写入摘要。" }
    currentCoroutineContext().ensureActive()
    val card = source.withSmartCard(summary).messageNodes.last()
    val size = source.messageNodes.size
    var suggestions = emptyList<String>()
    update { latest ->
        check(incarnation == revision && (if (during) isGenerating else canStartNextTurn) &&
            size > 0 && latest.acceptsSummarySource(source) && (!during || latest.messageNodes.size == size)) {
            "压缩期间原对话内容已改变，本次压缩未覆盖新内容"
        }
        suggestions = latest.chatSuggestions
        latest.copy(messageNodes = latest.messageNodes.take(size) + card + latest.messageNodes.drop(size),
            chatSuggestions = if (latest.messageNodes.size == size) emptyList() else suggestions)
    }
    try {
        withContext(NonCancellable) {
            check(incarnation == revision && allowed()) { "原对话或压缩设置已变化，本次压缩未写入。" }
            flush()
            Unit
        }
    } catch (e: Exception) {
        tryUpdate { live ->
            if (incarnation != revision || live.messageNodes.none { it.id == card.id }) null
            else live.copy(messageNodes=live.messageNodes.filterNot { it.id==card.id },
                chatSuggestions=live.chatSuggestions.ifEmpty { suggestions })
        }
        throw e
    }
}
