package me.rerere.rikkahub.service

import kotlinx.serialization.json.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.ai.core.MessageRole
import me.rerere.ai.agent.expandNotices
import me.rerere.rikkahub.data.ai.prompts.withoutGroupChatToolParts
import me.rerere.rikkahub.data.ai.prompts.withoutRoundTableToolParts
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.Conversation
import java.security.MessageDigest
import kotlin.uuid.Uuid

// v1064: the stored message is never the request view. Avoid retaining a second copy of large tool payloads.
internal fun UIMessage.canBrief(): Boolean = role == MessageRole.ASSISTANT && !isSynthetic &&
    !specialBriefContext() &&
    !isContextCheckpoint && !isSmartCompressionSummary && !isNoticeOnly &&
    finishedAt != null && !finishReason.isBrokenFinish() && parts.isNotEmpty() &&
    parts.none { (it is UIMessagePart.Tool && !it.isExecuted) || (it is UIMessagePart.ServerTool && !it.isFinished) } &&
    !(truncatedWithoutSentinel && finishReason.isNullOrBlank())

internal fun String?.isBrokenFinish(): Boolean {
    val reason = this?.trim()?.lowercase() ?: return false
    return reason in setOf("tool_use", "tool_calls", "function_call", "pause_turn", "length", "max_tokens", "max_output_tokens", "content_filter", "cancelled", "canceled", "error", "failed", "safety", "refusal") ||
        reason.startsWith("incomplete") || reason.startsWith("error:")
}

// File URLs change during a fork or restore. Attachment bytes are never replaced by a brief;
// always use the live attachment. Edits and regeneration get a different message identity.
private fun UIMessage.briefOrigin(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(s: String) {
        digest.update(s.length.toString().toByteArray()); digest.update(0.toByte())
        var start = 0
        while (start < s.length) {
            var end = minOf(s.length, start + 8192)
            if (end < s.length && s[end-1].isHighSurrogate()) end--
            digest.update(s.substring(start, end).toByteArray()); start = end
        }
    }
    fun read(p: UIMessagePart) {
        when (p) {
            is UIMessagePart.Text -> { add("text"); add(p.text) }
            is UIMessagePart.Tool -> {
                add("tool"); add(p.toolName); add(p.toolCallId); add(p.input); add(p.approvalState.toString())
                p.output.forEach(::read); add("/tool")
            }
            is UIMessagePart.ServerTool -> { add("remote"); add(p.toolName); add(p.status.name); add(p.input.toString()); add(p.output.toString()) }
            is UIMessagePart.Notice -> { add("notice"); add(p.text) }
            is UIMessagePart.Reasoning -> { add("reason"); add(p.reasoning) }
            is UIMessagePart.Document -> { add("document"); add(p.fileName) }
            is UIMessagePart.Audio -> add("audio")
            is UIMessagePart.Image -> add("image")
            is UIMessagePart.Video -> add("video")
            else -> add(p.toString())
        }
    }
    add(id.toString()); parts.forEach(::read)
    return digest.digest().toHexString()
}

internal fun UIMessage.createBrief(
    note: String = "", replaceBody: Boolean = false, enabled: Boolean = true, automatic: Boolean = false,
    modelName: String? = null, summaryUsage: TokenUsage? = null,
): ReplyBrief {
    require(canBrief() && (!replaceBody || note.isNotBlank()))
    return ReplyBrief(briefOrigin(), Uuid.random().toString(), note.trim(), replaceBody, enabled, automatic, modelName, summaryUsage)
}

// A missing attachment is replaced with text, so the part fingerprint changes. Carry a
// verified selection (even when disabled), never revive a summary invalidated by edits.
internal fun UIMessage.rebindForkBrief(original: UIMessage): UIMessage {
    val brief = original.replyBrief ?: return this
    return if (brief.origin == original.briefOrigin()) copy(replyBrief = brief.copy(
        origin = briefOrigin(), revision = Uuid.random().toString(), unmeasuredTokens = 0, estimateScope = null,
    )) else copy(replyBrief = null)
}

internal fun UIMessage.isBriefActive(): Boolean {
    val b = replyBrief ?: return false
    return b.enabled && canBrief() && (!b.replaceBody || b.note.isNotBlank()) && b.origin == briefOrigin()
}

internal fun UIMessagePart.Tool.protectedAnswer(): String? {
    val answer = when (val state = approvalState) {
        is ToolApprovalState.Answered -> state.answer
        is ToolApprovalState.Denied -> return if (toolName == "ask_user") {
            "[历史提问和选项] $input\n[用户拒绝] ${state.reason}"
        } else "[用户拒绝 $toolName] ${state.reason}"
        else -> if (toolName == "ask_user") output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text } else return null
    }
    return "[历史提问和选项] $input\n[用户原答] $answer"
}

private val agentRecords = setOf("spawn_agent", "wait_agents", "follow_up_agent", "resume_agent", "stop_agent", "close_agent")
private val safeId = Regex("[A-Za-z0-9_-]{1,80}")
private val knownStates = setOf("SUCCEEDED", "RUNNING", "QUEUED", "FAILED", "STOPPED", "CLOSED", "CANCELLED", "UNKNOWN")
private fun UIMessagePart.Tool.receipt(): String {
    val name = if (safeId.matches(toolName)) toolName else "工具"
    if (name !in agentRecords) return name
    val text = output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text ?: return name
    val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return name
    val items = (obj["threads"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: listOf(obj)
    val records = items.mapNotNull { item ->
        val id = (item["thread_id"] as? JsonPrimitive)?.content?.takeIf(safeId::matches) ?: return@mapNotNull null
        val state = (item["status"] as? JsonPrimitive)?.content?.takeIf { it in knownStates } ?: "未知"
        "$id:$state"
    }
    return if (records.isEmpty()) name else "$name ${records.joinToString()}"
}

internal fun UIMessage.briefParts(note: String = "", replaceBody: Boolean = false): List<UIMessagePart> = buildList {
    val calls = linkedMapOf<String, Int>()
    fun record(name: String) { calls[name] = (calls[name] ?: 0) + 1 }
    for (part in parts) when (part) {
        is UIMessagePart.Text -> if (!replaceBody) add(UIMessagePart.Text(part.text))
        is UIMessagePart.Tool -> {
            val answer = part.protectedAnswer()
            if (answer != null) add(UIMessagePart.Text(answer)) else record(part.receipt())
        }
        is UIMessagePart.ServerTool -> record("${part.toolName.takeIf(safeId::matches) ?: "服务端工具"}:${part.status.name}")
        is UIMessagePart.Reasoning -> Unit
        is UIMessagePart.Notice, is UIMessagePart.Document, is UIMessagePart.Image,
        is UIMessagePart.Audio, is UIMessagePart.Video -> add(part)
        else -> record("历史工具")
    }
    if (calls.isNotEmpty()) {
        add(UIMessagePart.Text("[历史调用记录，详细结果已精简，未标明的结果未知] " + calls.entries.joinToString("；") { (name,n) -> if (n == 1) name else "$name ×$n" }))
    }
    if (note.isNotBlank()) add(UIMessagePart.Text("[本条摘要]\n${note.trim()}"))
    if (none { it !is UIMessagePart.Notice && (it !is UIMessagePart.Text || it.text.isNotBlank()) }) add(UIMessagePart.Text("[已精简历史过程]"))
}

internal fun UIMessage.forRequest(): UIMessage {
    val brief = replyBrief ?: return this
    if (!isBriefActive()) return this
    return copy(parts = briefParts(brief.note, brief.replaceBody), replyBrief = null, annotations = emptyList(), translation = null)
}

// v1079: select effective history before a discussion can attribute old tool results to a speaker.
// Keep the smart card's protected words; a later classic checkpoint supersedes earlier cards.
// The caller projects each selected reply once, never the stored nodes or the live tool loop.
internal fun List<UIMessage>.discussionSource(): List<UIMessage> = forSmartRequest().limitContext(0)

internal fun List<UIMessage>.replyRequestView(keepWorkingTail: Boolean = false): List<UIMessage> {
    if (none { it.replyBrief?.enabled == true }) return this
    return mapIndexed { index, msg -> if (keepWorkingTail && index == lastIndex) msg else msg.forRequest() }
}

// Tie usage to the actual selected briefs, not the phone's clock. A restore also changes the key.
internal fun List<UIMessage>.briefContextKey(window: BriefWindow = BriefWindow()): String? {
    val scope = window.scope(this)
    if (none { it.replyBrief != null }) return scope
    val key = limitContext(0).mapNotNull { m -> m.replyBrief?.let { "${m.id}:${it.revision}" } }
    return if (key.isEmpty()) scope else MessageDigest.getInstance("SHA-256")
        .digest((scope.orEmpty() + key.joinToString()).toByteArray()).toHexString()
}

// v1064: the selected answer can change even when no brief is edited. Include the
// identity of every preceding selected version. The newly produced/continued tail is
// the receipt owner, not a prior selection. UIMessage ids survive forks and restores.
internal fun List<UIMessage>.boundReplyKey(window: BriefWindow): String {
    val history = limitContext(0)
    val sizeBeforeAnswer = history.size - if (history.lastOrNull()?.role == MessageRole.ASSISTANT) 1 else 0
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(history.briefContextKey(window).orEmpty().toByteArray())
    for (i in 0 until sizeBeforeAnswer) {
        val item=history[i]
        digest.update(item.id.toString().toByteArray())
        if (item.isSmartCompressionSummary || item.isForkSummary()) digest.update(item.toText().toByteArray())
    }
    return "selected:" + digest.digest().toHexString()
}

internal fun Conversation.matchesReplyReceipt(history: List<UIMessage>, last: UIMessage, window: BriefWindow): Boolean {
    if (last.briefReceiptKey?.startsWith("selected:") == true) {
        val view = if (history.firstOrNull()?.isSmartCard() == true) currentMessages.forSmartRequest() else history
        if (last.briefReceiptKey == view.boundReplyKey(window)) return true
        // A new reply did not yet exist in the request. Its addition may move the window by a
        // whole step. A tool continuation, in contrast, can already have an assistant tail.
        // Both candidates must still match the complete sent prefix, version ids and window.
        if (view.lastOrNull()?.id != last.id || last.role != MessageRole.ASSISTANT || last.replyBrief != null) return false
        val before = view.dropLast(1)
        return before.isNotEmpty() && before.last().role != MessageRole.ASSISTANT &&
            last.briefReceiptKey == before.boundReplyKey(window)
    }
    // Pre-feature receipts have no selection proof. Don't guess between multiple old versions.
    val from = messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }.coerceAtLeast(0)
    if ((from until messageNodes.lastIndex).any { messageNodes[it].messages.size > 1 }) return false
    return last.briefReceiptKey == history.briefContextKey(window)
}

internal data class ReplyEstimate(val body: Long, val tools: Long, val agents: Long, val other: Long, val mediaUnknown: Boolean) {
    val total get() = body + tools + agents + other
}

// Text is an estimate, not a bill. Never count the size of a base64 data URL as a token receipt.
internal fun UIMessage.replyEstimate(): ReplyEstimate {
    var body = 0L; var tools = 0L; var agents = 0L; var other = 0L; var media = false
    fun count(text: String) = (text.toByteArray().size.toLong() + 3) / 4
    fun size(p: UIMessagePart): Long = when (p) {
        is UIMessagePart.Text -> count(p.text)
        is UIMessagePart.Tool -> count(p.input) + p.output.sumOf(::size) + count(p.toolName) + 8L
        is UIMessagePart.ServerTool -> count(p.input.toString()) + count(p.output.toString()) + 8L
        is UIMessagePart.Reasoning -> count(p.reasoning)
        is UIMessagePart.Notice -> count(p.text)
        is UIMessagePart.Image, is UIMessagePart.Document, is UIMessagePart.Audio, is UIMessagePart.Video -> { media = true; 0L }
        else -> count(p.toString())
    }
    for (p in parts) when (p) {
        is UIMessagePart.Text -> body += size(p)
        is UIMessagePart.Tool -> if (p.toolName in agentRecords) agents += size(p) else tools += size(p)
        is UIMessagePart.ServerTool -> tools += size(p)
        else -> other += size(p)
    }
    return ReplyEstimate(body,tools,agents,other,media)
}

// Match the ordinary chat's filtration, notice expansion and effective sliding window.
internal data class BriefWindow(val limit: Int = 0, val cleanGroup: Boolean = false, val cleanRound: Boolean = false) {
    fun scope(history: List<UIMessage>): String? {
        val group = cleanGroup && history.any { it.fromGroupChat }
        val round = cleanRound && history.any { it.fromRoundTable || it.parts.any { p -> p.metadata?.containsKey("rt_role") == true } }
        if (limit <= 0) return if (group || round) "window:0:$group:$round" else null
        val filtered = history.replyRequestView().withoutGroupChatToolParts(cleanGroup)
        val segments = (if (cleanRound) filtered.withoutRoundTableToolParts() else filtered).expandNotices()
        val kept = segments.limitedWithSummary(limit)
        // Notice IDs are freshly minted; use the selected history boundary, not a generated UUID.
        val first = kept.firstOrNull { !it.isContextCheckpoint }
        val anchor = if (first?.isSynthetic == true) "notice:${first.toText().hashCode()}" else first?.id.toString()
        return "window:$limit:$group:$round:${segments.size - kept.size}:$anchor"
    }
}

private fun Conversation.briefHistory(window: BriefWindow): List<UIMessage> {
    val history = currentMessages.forSmartRequest().limitContext(0).replyRequestView().withoutGroupChatToolParts(window.cleanGroup)
    return (if (window.cleanRound) history.withoutRoundTableToolParts() else history).expandNotices().limitedWithSummary(window.limit)
}

// Unmeasured context belongs to one concrete trim only. A fresh request, branch switch,
// subsequent edit or window change invalidates it, including when the trimmed row scrolls out.
private fun Conversation.estimateScope(window: BriefWindow): String {
    val selected = currentMessages.forSmartRequest().limitContext(0)
    val tail = selected.lastOrNull()
    return "${selected.boundReplyKey(window)}:${tail?.id}:${tail?.cumulativeRequestCount}:${tail?.lastRequestUsage()}"
}

private fun Conversation.briefOverhead(window: BriefWindow, effective: List<UIMessage>): Long {
    val key = estimateScope(window)
    val visible = effective.mapTo(mutableSetOf()) { it.id }
    return currentMessages.lastOrNull { it.id in visible && it.replyBrief?.estimateScope == key }
        ?.replyBrief?.unmeasuredTokens?.coerceIn(0, Int.MAX_VALUE.toLong()) ?: 0L
}

internal fun Conversation.effectiveReplyTokens(window: BriefWindow = BriefWindow()): Long {
    val effective = briefHistory(window)
    return effective.sumOf { it.replyEstimate().total + 4L } + briefOverhead(window, effective)
}

internal fun Conversation.latestReplyTokens(window: BriefWindow): Long? {
    val history = currentMessages.limitContext(0)
    val last = history.lastOrNull() ?: return null
    if (last.role != MessageRole.ASSISTANT || !matchesReplyReceipt(history, last, window)) return null
    if (history.first().isContextCheckpoint && isPreCheckpointUsage(last, history.first())) return null
    val usage = last.lastRequestUsage() ?: return null
    if (usage.promptTokens <= 0 || last.billingRequests.lastOrNull()?.input == 0) return null
    return usage.promptTokens.toLong() + usage.completionTokens
}

internal fun Conversation.beforeReplyTokens(window: BriefWindow) = latestReplyTokens(window) ?: effectiveReplyTokens(window)

internal fun Conversation.replaceReplyBrief(nodeId: Uuid, original: UIMessage, next: ReplyBrief): Conversation? {
    val n = messageNodes.indexOfFirst { it.id == nodeId }
    if (n < 0 || n < messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }) return null
    val node = messageNodes[n]
    if (node.currentMessage != original || !original.canBrief() || next.origin != original.briefOrigin()) return null
    val changed = node.copy(messages = node.messages.toMutableList().also { it[node.selectIndex] = original.copy(replyBrief = next) })
    return copy(messageNodes = messageNodes.toMutableList().also { it[n] = changed })
}

internal fun Conversation.planReplyTrims(
    threshold: Long, enabled: Boolean, working: Uuid? = null, currentTokens: Long? = null,
    window: BriefWindow = BriefWindow(),
): Conversation {
    if (!enabled || threshold <= 0L) return this
    if (currentTokens != null && currentTokens < threshold) return this
    // A real usage figure triggers the first pass. Recalculate later decisions on the effective view.
    val effective = briefHistory(window)
    val estimate = effective.sumOf { it.replyEstimate().total + 4L }
    val triggering = currentTokens ?: (estimate + briefOverhead(window, effective))
    if (triggering < threshold) return this
    val extra = (triggering - estimate).coerceAtLeast(0L)
    val candidates = trimCandidates(window, effective, working)
    if (candidates.isEmpty()) return this
    val nodes = messageNodes.toMutableList()
    var projected = this
    for ((index, _) in candidates) {
        val node = nodes[index]
        val m = node.currentMessage
        nodes[index] = node.copy(messages = node.messages.toMutableList().also {
            it[node.selectIndex] = m.copy(replyBrief = m.createBrief(automatic = true))
        })
        projected = copy(messageNodes = nodes.toList())
        if (extra > 0) {
            val scope = projected.estimateScope(window)
            nodes[index] = nodes[index].let { row ->
                row.copy(messages = row.messages.toMutableList().also { versions ->
                    val selected = row.currentMessage
                    versions[row.selectIndex] = selected.copy(replyBrief = selected.replyBrief!!.copy(
                        unmeasuredTokens = extra, estimateScope = scope,
                    ))
                })
            }
            projected = copy(messageNodes = nodes.toList())
        }
        if (projected.effectiveReplyTokens(window) < threshold) break
    }
    return projected
}

internal fun Conversation.containsBriefSource(node: MessageNode): Boolean {
    val index = messageNodes.indexOfFirst { it.id == node.id }
    return index >= 0 && index > messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint } &&
        messageNodes[index].currentMessage == node.currentMessage && node.currentMessage.canBrief()
}

internal fun Conversation.endThresholdTokens(window: BriefWindow = BriefWindow()): Int? {
    val history = currentMessages.limitContext(0)
    val last = history.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return null
    if (matchesReplyReceipt(history, last, window)) return lastContextTokens()
    return effectiveReplyTokens(window).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

// A single commit against the exact snapshot that was previewed. Do not restore an entire
// stale conversation on failure: translations, newer versions and newly received rows may exist.
internal suspend fun ConversationSession.commitBriefChanges(
    source: Conversation, changed: Conversation, working: Uuid?, requireStableSelection: Boolean = true,
): Boolean {
    if (!isInitialized || changed === source || changed.id != id) return false
    val generation = incarnation
    val installed = source.messageNodes.mapIndexedNotNull { index, original ->
        val next = changed.messageNodes[index].currentMessage
        if (next.replyBrief == original.currentMessage.replyBrief) null
        else original.id to (original.currentMessage to next.replyBrief)
    }.toMap()
    if (installed.isEmpty()) return false
    currentCoroutineContext().ensureActive()
    tryUpdate { latest ->
        if (latest.messageNodes != source.messageNodes || latest.assistantId != source.assistantId ||
            latest.config != source.config || incarnation != generation ||
            (working == null && !canStartNextTurn) ||
            (working != null && (!isGenerating || latest.messageNodes.lastOrNull()?.currentMessage?.id != working ||
                installed.values.any { it.first.id == working }))
        ) null else latest.copy(messageNodes = changed.messageNodes)
    } ?: return false
    return withContext(NonCancellable) {
        try {
            val saved = flush()
            fun Conversation.containsSavedChanges() = installed.all { (nodeId, update) ->
                messageNodes.firstOrNull { it.id == nodeId }?.messages?.any {
                    it.id == update.first.id && it.replyBrief == update.second
                } == true
            }
            generation == incarnation && if (requireStableSelection) {
                saved.sameBriefSelection(changed) && state.value.sameBriefSelection(changed)
            } else {
                saved.containsSavedChanges() && state.value.containsSavedChanges()
            }
        } catch (error: Exception) {
            if (isInitialized) tryUpdate { live ->
                if (incarnation != generation) return@tryUpdate null
                live.copy(messageNodes = live.messageNodes.map { node ->
                    val (old, inserted) = installed[node.id] ?: return@map node
                    node.copy(messages = node.messages.map { message ->
                        if (message.id == old.id && message.replyBrief == inserted) message.copy(replyBrief = old.replyBrief)
                        else message
                    })
                })
            }
            throw error
        }
    }
}

internal suspend fun ConversationSession.commitManualBrief(source: Conversation, changed: Conversation) =
    commitBriefChanges(source, changed, working = null, requireStableSelection = false)

// Only the old, non-local path may load a newer copy. The opt-in path already verified
// this exact snapshot, so substituting some other selection could charge for a different chat.
internal suspend fun verifiedForkSource(
    conversation: Conversation, guard: (() -> Boolean)?, load: suspend () -> Conversation?,
): Conversation {
    if (guard == null) return load() ?: conversation
    check(guard()) { "对话或压缩设置已变化，未按旧内容压缩。" }
    return conversation
}

internal enum class BriefDecision { READY, OVER, HOLD }
internal fun briefDecision(committed: Boolean, under: Boolean) = when {
    !committed -> BriefDecision.HOLD
    under -> BriefDecision.READY
    else -> BriefDecision.OVER
}
internal fun ConversationInbox.holdAfterBriefFailure(content: List<UIMessagePart>) {
    pause()
    enqueue(content)
}

internal fun Conversation.withReplyTranslation(messageId: Uuid, value: String?): Conversation =
    copy(messageNodes = messageNodes.map { node ->
        if (node.messages.none { it.id == messageId }) node else node.copy(messages = node.messages.map { m ->
            if (m.id == messageId) m.copy(translation = value) else m
        })
    })

internal fun Conversation.allowReplyFallback(window: BriefWindow, threshold: Long): Boolean {
    val tail = messageNodes.lastOrNull()?.currentMessage ?: return false
    return tail.canBrief() && threshold > 0 && (latestReplyTokens(window) ?: return false) >= threshold
}

internal data class ToolPressure(val local: Boolean, val paid: Boolean, val tokens: Long)

// Last request usage precedes execution. Never charge because of the estimate; it is only a
// signal to remove old, already-completed tool payloads. The current work stays unmodified.
internal fun Conversation.afterToolPressure(
    message: UIMessage, window: BriefWindow, threshold: Long, batch: List<UIMessagePart.Tool> = emptyList(),
): ToolPressure {
    val head = if (messageNodes.lastOrNull()?.currentMessage?.id == message.id) messageNodes.dropLast(1) else messageNodes
    val next = copy(messageNodes = head + MessageNode.of(message))
    val receipt = next.latestReplyTokens(window)
    val paid = threshold > 0 && receipt != null && receipt >= threshold
    if (threshold <= 0) return ToolPressure(false, false, 0)
    val visible = next.briefHistory(window)
    if (next.trimCandidates(window, visible, message.id).isEmpty()) return ToolPressure(false, paid, receipt ?: 0L)
    val visibleCalls = visible.filter { it.id == message.id }.flatMap { it.getTools() }.mapTo(mutableSetOf()) { it.toolCallId }
    val delta = batch.filter { it.toolCallId in visibleCalls }.distinctBy { it.toolCallId }.sumOf { tool ->
        message.copy(parts = tool.output).replyEstimate().total
    }
    val active = visible.sumOf { it.replyEstimate().total + 4L } + next.briefOverhead(window, visible)
    val count = maxOf(active, (receipt ?: 0L) + delta)
    return ToolPressure(count >= threshold, paid, count)
}

internal fun UIMessage.specialBriefContext() = fromGroupChat || fromRoundTable ||
    parts.any { it is UIMessagePart.Text && it.metadata?.containsKey("rt_role") == true }

internal data class BriefPhase(val enabled: Boolean, val prefer: Boolean, val threshold: Long) {
    fun canContinue(now: BriefPhase) = enabled && threshold > 0 && this == now
    fun accepts(now: BriefPhase) = prefer && canContinue(now)
}

internal fun Conversation.sameBriefSelection(expected: Conversation): Boolean =
    id == expected.id && assistantId == expected.assistantId && messageNodes.size == expected.messageNodes.size &&
        messageNodes.indices.all { i ->
            val before = expected.messageNodes[i]
            val after = messageNodes[i]
            before.id == after.id && before.selectIndex == after.selectIndex &&
                (before.currentMessage === after.currentMessage ||
                    before.currentMessage.copy(modelSnapshot = after.currentMessage.modelSnapshot) == after.currentMessage)
        }

private fun Conversation.trimCandidates(window: BriefWindow, effective: List<UIMessage>, working: Uuid?): List<Pair<Int, Long>> {
    val visible = effective.groupingBy { it.id }.eachCount()
    val checkpoint = messageNodes.indexOfLast { it.currentMessage.isContextCheckpoint }
    val candidates = messageNodes.mapIndexedNotNull { index, node ->
        val m = node.currentMessage
        if (index <= checkpoint || m.id == working || m.replyBrief != null || !m.canBrief() ||
            m.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }) return@mapIndexedNotNull null
        // A message split by a notice may be partly outside the window; do not claim invisible savings.
        if (visible[m.id] == null || (window.limit > 0 &&
                visible[m.id] != listOf(m).expandNotices().count { it.id == m.id })) return@mapIndexedNotNull null
        val before = m.replyEstimate()
        val saved = before.total - m.copy(parts=m.briefParts()).replyEstimate().total
        if (saved <= 0) null else index to saved
    }.sortedByDescending { it.second }
    return candidates
}

// When the preference is turned off, a past selection-scoped receipt is still window-specific.
internal fun Conversation.usesReplyWindow(prefer: Boolean): Boolean = prefer || messageNodes.any {
    val message = it.currentMessage
    message.replyBrief != null || message.briefReceiptKey != null
}

// Never persist a copy of the input, or duplicate attachments, for the opt-in fallback.
// A failed/obsolete generation leaves only the original conversation and pending send.
internal suspend fun stageReplyFork(
    draft: Conversation, approved: () -> Boolean,
    summarize: suspend (confirm: () -> Boolean) -> List<MessageNode>,
    save: suspend (Conversation) -> Unit,
) {
    currentCoroutineContext().ensureActive()
    check(approved()) { "压缩条件已改变，未创建新对话。" }
    val result = summarize(approved)
    currentCoroutineContext().ensureActive()
    check(result.isNotEmpty() && approved()) { "压缩期间对话或设置已变化，未保存新分支。" }
    save(draft.copy(messageNodes = result, chatSuggestions = emptyList()))
}
