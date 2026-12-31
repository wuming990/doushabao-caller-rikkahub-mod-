package me.rerere.rikkahub.service

import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.prompts.ROUND_TABLE_PAGE_META_ROLE
import kotlin.uuid.Uuid
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.IncrementalUsage
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.core.sum
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.data.ai.prompts.RoundTableRole
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.prompts.withoutGroupChatToolParts
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation

// v1079: an interrupted member may have a user interjection *after* its question. Only
// settle unresolved tools in the selected group message; never drop the node or run the tool.
internal fun Conversation.settleTableQuestions(): Conversation? {
    var changed = false
    val rows = messageNodes.map { node ->
        val original = node.currentMessage
        if (!original.fromGroupChat || original.getTools().none { !it.isExecuted }) return@map node
        val closed = original.finishPendingTools { tool ->
            val answered = (tool.approvalState as? ToolApprovalState.Answered)?.answer
            val output = if (tool.toolName == "ask_user" && answered != null) answered else
                """{"status":"cancelled","reason":"group discussion ended"}"""
            tool.copy(output = listOf(UIMessagePart.Text(output)))
        }
        changed = true
        node.copy(messages = node.messages.toMutableList().apply { set(node.selectIndex, closed) })
    }
    return if (changed) copy(messageNodes = rows) else null
}

// A preview with role metadata is not yet a proposal. Unmarked v212 pages remain usable.
internal fun tableProposalEligible(role: String?, usable: Boolean?): Boolean = role == null ||
    (usable == true && (role == RoundTableRole.EXPLORATION.name || role == RoundTableRole.MAIN_DRAFT.name))

// v1079: both streaming and settled manual summaries are conclusions. Even an interrupted
// manual summary must never enter the proposal list the next time the user asks to synthesize.
internal fun UIMessage.asTableConclusion(): UIMessage {
    val i = parts.indexOfFirst { it is UIMessagePart.Text }
    val tags = mapOf(ROUND_TABLE_PAGE_META_ROLE to JsonPrimitive(RoundTableRole.FINAL.name),
        "rt_usable" to JsonPrimitive(false))
    val tagged = parts.toMutableList()
    if (i < 0) tagged.add(0,UIMessagePart.Text("",JsonObject(tags))) else {
        val text = parts[i] as UIMessagePart.Text
        tagged[i] = text.copy(metadata = JsonObject(text.metadata.orEmpty() + tags))
    }
    return copy(parts=tagged, fromRoundTable=true)
}

/** 读回这一页的角色标记；v212 及更早的老数据没有标记，返回 null */
internal fun UIMessage.tableRole(): String? = parts.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull {
    (it.metadata?.get(ROUND_TABLE_PAGE_META_ROLE) as? JsonPrimitive)?.content
}

internal fun UIMessage.isTableProposal(): Boolean {
    val role = tableRole()
    // Only genuinely unmarked legacy pages predate both the role and the source flag.
    if (role == null && (fromRoundTable || parts.any { it.metadata?.containsKey("rt_notice") == true })) return false
    val usable = parts.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull {
        (it.metadata?.get("rt_usable") as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    }
    return tableProposalEligible(role, usable)
}

// Strip only unresolved protocol parts from the outgoing copy. Group questions already
// answered by the user are kept. Never label a cancellation as the user's own response.
private fun List<UIMessage>.tableReadyMessages(): List<UIMessage> = mapNotNull { message ->
    if (message.role != MessageRole.ASSISTANT) return@mapNotNull message
    val kept = message.parts.filterNot { part ->
        part is UIMessagePart.Tool && (!part.isExecuted || (message.fromGroupChat && part.toolName == "ask_user" &&
            part.approvalState is ToolApprovalState.Pending))
    }
    when {
        kept.size == message.parts.size -> message
        kept.all { it is UIMessagePart.Text && it.text.isBlank() } -> null
        else -> message.copy(parts = kept)
    }
}

// v1079: retries can outlive the original chat page. Only update brief decisions on the
// same messages before this table. Never append later turns or re-insert a hidden branch.
internal fun Conversation.refreshTableBriefs(
    frozen: List<UIMessage>, live: Conversation, page: Uuid,
): List<UIMessage> {
    val changed = "本场圆桌前的对话或回答版本已改变，请从当前对话重新开启圆桌。"
    val end = live.messageNodes.indexOfFirst { it.id == page }.let { if (it < 0) live.messageNodes.size else it }
    check(live.id == id && live.assistantId == assistantId && end == frozen.size && messageNodes.size >= end) { changed }
    return frozen.mapIndexed { i, entry ->
        val origin = messageNodes[i]
        val prior = origin.currentMessage
        val node = live.messageNodes[i]
        val selected = node.currentMessage
        check(origin.id == node.id && prior.id == entry.id && prior.id == selected.id &&
            prior.role == selected.role && prior.parts == selected.parts &&
            prior.isContextCheckpoint == selected.isContextCheckpoint &&
            prior.isSmartCompressionSummary == selected.isSmartCompressionSummary) { changed }
        if (entry.replyBrief == selected.replyBrief) entry else entry.copy(replyBrief = selected.replyBrief)
    }
}

// v1079: reject stale retries before submitCommand can cancel a job, switch the model,
// consume the old proposal or schedule a new call. The generation site checks again.
internal fun RoundTableRun.submitForTableHistory(
    seatId: String, command: RoundTableSeatCommand, original: Conversation,
    history: List<UIMessage>, live: Conversation,
): Boolean {
    try {
        original.refreshTableBriefs(history, live, nodeId)
    } catch (_: IllegalStateException) {
        return false
    }
    return submitCommand(seatId, command)
}

// v1079: only a published replacement may retire the exact old pages it replaced. A later
// user edit, another seat or the absence of a real new page must not cause any loss.
internal fun Conversation.swapTablePages(
    page: Uuid, next: Uuid, previous: Map<Uuid, UIMessage>,
): Conversation {
    if (previous.isEmpty() || next in previous) return this
    val i = messageNodes.indexOfFirst { it.id == page }
    val node = messageNodes.getOrNull(i) ?: return this
    if (node.messages.none { it.id == next && it.toText().isNotBlank() }) return this
    val keep = node.messages.filterNot { previous[it.id] == it }
    if (keep.size == node.messages.size) return this
    val selected = keep.indexOfFirst { it.id == node.currentMessage.id }.takeIf { it >= 0 }
        ?: keep.indexOfFirst { it.id == next }
    return copy(messageNodes = messageNodes.toMutableList().apply {
        set(i, node.copy(messages = keep, selectIndex = selected))
    })
}

/** v1066: a routing hint, not a provider-side conversation or a shared seat history. */
internal fun GenerationLoop.roundTableText(
    settings: Settings,
    model: Model,
    conversation: Conversation,
    assistant: Assistant,
    messages: List<UIMessage>,
    tools: List<Tool>,
    inputTransformers: List<InputMessageTransformer>,
    outputTransformers: List<OutputMessageTransformer>,
) = kotlinx.coroutines.flow.flow {
    val provider = model.findProvider(settings.providers)
    // v1095: one work record per seat. A synthetic/auxiliary generation never gets this marker.
    val progress = inputTransformers.filterIsInstance<RoundTableProgress>().singleOrNull() ?: RoundTableProgress()
    val prepared = inputTransformers.filterNot { it is RoundTableProgress } + progress
    val route = "round-table/v1:${conversation.id}:${provider?.id}:${model.id}"
    val session = if (provider is ProviderSetting.GeminiWeb) progress.webSession
        else Uuid.parse(UUID.nameUUIDFromBytes(route.encodeToByteArray()).toString())
    // Only Responses serializes adjacent local tools as one parallel batch. No account/agent state.
    val batches = when (provider) {
        is ProviderSetting.OpenAI -> if (provider.useResponseApi) RoundTableBatches() else null
        is ProviderSetting.Codex, is ProviderSetting.ChatGPT, is ProviderSetting.Grok -> RoundTableBatches()
        else -> null
    }
    generateText(
        // v1079: project the frozen, selected history for every stage, retry and manual summary.
        // Do not enable the main-chat generation flags or transform a seat's active tool batch.
        settings = settings, model = model, assistant = assistant,
        messages = messages.discussionSource().replyRequestView()
            .withoutGroupChatToolParts(dropReasoning = settings.groupChatCleanContext).tableReadyMessages(),
        conversationId = session,
        conversationSystemPrompt = conversation.customSystemPrompt,
        conversationModeInjectionIds = conversation.modeInjectionIds,
        conversationLorebookIds = conversation.lorebookIds,
        workspaceCwd = conversation.workspaceCwd, memories = emptyList(),
        inputTransformers = if (batches == null) prepared else prepared + batches,
        outputTransformers = outputTransformers, tools = tools,
        onExecutedBatch = batches?.let { it::record },
    ).collect { frame ->
        if (frame is me.rerere.rikkahub.data.ai.GenerationChunk.Messages) {
            frame.messages.lastOrNull()?.let(progress::remember)
        }
        emit(frame)
    }
}

/** v1066: created per collection. Only IDs of actually executed batches, never arguments/results.
 * Split the outbound working tail *after* context limiting and templates. Never change saved messages.
 * Old historical messages and a parallel batch with several calls stay as they were. */
internal class RoundTableBatches : InputMessageTransformer {
    private var previous = emptyList<String>()
    private var workingId: Uuid? = null
    private var pending: List<String> = emptyList()
    private val starts = mutableSetOf<Int>()

    fun record(batch: List<UIMessagePart.Tool>) {
        pending = batch.map { it.toolCallId }
    }

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        val tail = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return messages
        val ids = tail.getTools().filter { it.isExecuted }.map { it.toolCallId }
        if (workingId != null && tail.id != workingId) return messages
        if (ids.take(previous.size) != previous) return messages
        if (pending.isNotEmpty()) {
            // Some gateways also return pre-executed calls. Count the entire visible prefix, not
            // just locally executed IDs. A single provider reply is still a single parallel batch.
            var next = 0
            for (i in previous.size until ids.size) {
                if (ids[i] == pending[next] && ++next == pending.size) break
            }
            if (next != pending.size) return messages
            if (previous.isNotEmpty()) starts.add(previous.size)
            previous = ids
            workingId = tail.id
            pending = emptyList()
        }
        if (starts.isEmpty()) return messages
        var seen = 0
        var start = 0
        val slices = mutableListOf<UIMessage>()
        tail.parts.forEachIndexed { index, part ->
            if (part is UIMessagePart.Tool && part.isExecuted) {
                if (seen in starts && (tail.parts.getOrNull(index - 1) as? UIMessagePart.Tool)?.isExecuted == true) {
                    slices.add(tail.copy(parts = tail.parts.subList(start, index)))
                    start = index
                }
                seen++
            }
        }
        if (start == 0) return messages
        return messages.dropLast(1) + slices + tail.copy(parts = tail.parts.subList(start, tail.parts.size))
    }
}

/** v1066: sealed counters from prior attempts only. The process chat owns one raw record per attempt.
 * The main page is always prior + the latest absolute snapshot, not a sum of streaming snapshots.
 * Last-request context, content, finish reason, timestamps and tools stay on the current message. */
internal class RoundTablePageLedger {
    private data class Balance(
        val usage: TokenUsage?, val rows: List<BillingRequest>, val count: Int?, val steps: Int?,
        val response: Long?, val generation: Long?, val traffic: IncrementalUsage? = null,
    ) {
        fun plus(current: UIMessage): Balance = Balance(
            usage.sum(current.cumulativeUsage ?: current.usage ?: current.lastUsage),
            rows + current.knownBillingRequests().map { row ->
                if (row.modelId != null) row else row.copy(modelId = current.modelId?.toString())
            },
            count.add(current.cumulativeRequestCount), steps.add(current.stepCount),
            response.add(current.cumulativeResponseMs), generation.add(current.cumulativeGenerationMs),
            when {
                traffic == null -> current.incrementalUsage
                current.incrementalUsage == null -> traffic
                else -> current.incrementalUsage!!.let { new -> IncrementalUsage(
                    traffic.requests + new.requests, traffic.hits + new.hits, traffic.savedBytes + new.savedBytes,
                ) }
            },
        )

        private fun Int?.add(next: Int?) = if (this == null) next else this + (next ?: 0)
        private fun Long?.add(next: Long?) = if (this == null) next else this + (next ?: 0L)
    }
    private data class Page(val attempt: Int, val prior: Balance?)
    private val pages = mutableMapOf<Uuid, Page>()

    @Synchronized fun attemptOf(id: Uuid): Int? = pages[id]?.attempt

    // Stop and timeout can invalidate attempt numbers without issuing requests. Count only snapshots.
    @Synchronized fun begin(id: Uuid, attempt: Int, previous: UIMessage?) {
        val page = pages[id]
        if (page != null && page.attempt >= attempt) return
        val prior = if (previous != null && previous.id == id) {
            (page?.prior ?: Balance(null, emptyList(), null, null, null, null)).plus(previous)
        } else page?.prior
        pages[id] = Page(attempt, prior)
    }

    @Synchronized fun display(raw: UIMessage): UIMessage {
        val total = pages[raw.id]?.prior?.plus(raw) ?: return raw
        return raw.copy(
            cumulativeUsage = total.usage, cumulativeRequestCount = total.count,
            billingRequests = total.rows, stepCount = total.steps, incrementalUsage = total.traffic,
            cumulativeResponseMs = total.response, cumulativeGenerationMs = total.generation,
        )
    }
}

// v1066: on a continuation handoff, reconcile only receipts skipped by the process-view throttle.
internal fun roundTableReceiptChanged(saved: UIMessage?, raw: UIMessage): Boolean =
    (saved?.incrementalUsage != raw.incrementalUsage || saved?.cumulativeUsage != raw.cumulativeUsage || saved?.cumulativeRequestCount != raw.cumulativeRequestCount ||
        saved?.billingRequests.orEmpty() != raw.billingRequests || saved?.cumulativeResponseMs != raw.cumulativeResponseMs ||
        saved?.cumulativeGenerationMs != raw.cumulativeGenerationMs ||
        (raw.cumulativeUsage == null && raw.usage != null && saved?.usage != raw.usage)) &&
        (raw.incrementalUsage != null || raw.cumulativeUsage != null || raw.cumulativeRequestCount != null || raw.billingRequests.isNotEmpty() || raw.usage != null)

/** v1066: capture ownership before suspending. A stopped segment cannot charge its successor. */
internal class RoundTableSnapshot(val attempt: Int, val raw: UIMessage) {
    suspend fun settle(
        ledger: RoundTablePageLedger,
        main: Boolean,
        write: suspend (UIMessage) -> Unit,
        mirror: suspend (Int, UIMessage) -> Unit,
    ) {
        if (!roundTableReceiptChanged(null, raw)) return
        if (main && ledger.attemptOf(raw.id) == attempt) write(ledger.display(raw))
        mirror(attempt, raw)
    }
}

/** Patch only the exact response in an existing node, never recreate or select an answer. */
internal fun Conversation.withRoundTableReceipt(nodeId: Uuid, raw: UIMessage, lastMirror: UIMessage? = null): Conversation? {
    val at = messageNodes.indexOfFirst { it.id == nodeId }
    if (at < 0) return null
    val node = messageNodes[at]
    val index = node.messages.indexOfFirst { it.id == raw.id && it.modelId == raw.modelId && it.role == MessageRole.ASSISTANT }
    if (index < 0) return null
    val before = node.messages[index]
    // A stopped stream can have one final unsaved fragment. Only complete our own unchanged
    // process frame, never an edit. Main-page and pure accounting updates omit lastMirror.
    val finishFrame = lastMirror != null && before.parts == lastMirror.parts && before.id == lastMirror.id &&
        before.modelId == lastMirror.modelId && raw.parts != lastMirror.parts && before.replyBrief == null
    if (!finishFrame && !roundTableReceiptChanged(before, raw)) return null
    if ((before.cumulativeRequestCount ?: 0) > (raw.cumulativeRequestCount ?: 0)) return null
    val patched = before.copy(
        parts = if (finishFrame) raw.parts else before.parts,
        cumulativeUsage = raw.cumulativeUsage ?: raw.usage ?: before.cumulativeUsage,
        billingRequests = raw.billingRequests.ifEmpty { before.billingRequests },
        incrementalUsage = raw.incrementalUsage ?: before.incrementalUsage,
        cumulativeRequestCount = raw.cumulativeRequestCount ?: before.cumulativeRequestCount,
        cumulativeResponseMs = raw.cumulativeResponseMs ?: before.cumulativeResponseMs,
        cumulativeGenerationMs = raw.cumulativeGenerationMs ?: before.cumulativeGenerationMs,
        stepCount = raw.stepCount ?: before.stepCount,
    )
    if (patched == before) return null
    return copy(messageNodes = messageNodes.toMutableList().apply {
        this[at] = node.copy(messages = node.messages.toMutableList().apply { this[index] = patched })
    })
}

// A new draft may have been saved through the round-table writer since session initialization.
internal suspend fun ConversationSession.patchRoundTableReceipt(
    nodeId: Uuid, message: UIMessage, lastMirror: UIMessage? = null,
    slot: RoundTableWriteSlot? = null, anchor: Uuid? = null, main: Boolean = false,
    life: RoundTableNodeLife? = null, currentFrame: () -> Boolean = { true }, stillStored: suspend () -> Boolean,
) {
    val generation = incarnation
    if (!stillStored()) return
    val updated = tryUpdate { current ->
        if (generation != incarnation) return@tryUpdate null
        if (slot != null && currentFrame() && life?.permits(current, nodeId, true) != false) {
            slot.settle(current, nodeId, message, anchor, main, lastMirror)?.also { life?.published() }
        } else current.withRoundTableReceipt(nodeId, message)
    }
    // A throttled live frame may already be correct in memory but still not durable.
    // flush() itself skips lastWritten, so a repeated settlement cannot charge it again.
    if (generation == incarnation && (updated != null || state.value.messageNodes.any { node ->
            node.id == nodeId && node.messages.any { it.id == message.id && it.modelId == message.modelId }
        })) flush()
}

/** v1066: previews shorter than the normal dedup window can still be the old answer replaying.
 * Keep the existing page while ambiguous; the final result still uses the original validity policy. */
internal fun roundTablePreviewAllowed(prefix: String?, merged: String): Boolean {
    if (prefix.isNullOrBlank()) return true
    val prior = prefix.trim()
    val delta = merged.trim().removePrefix(prior).trimStart()
    if (delta.isEmpty()) return false
    return !prior.contains(delta)
}

/** v1066: distinguish a response waiting on its first write from a response removed afterwards.
 * The caller owns the seat/process lock; run inside the session's atomic current-state update.
 * Never infer first-write permission from a missing row alone. */
internal class RoundTableWriteSlot(private val order: Map<Uuid, Int> = emptyMap()) {
    private var publishedId: Uuid? = null
    private var lastParts: List<UIMessagePart>? = null

    fun published(value: UIMessage) {
        publishedId = value.id
        lastParts = value.parts
    }

    // The app finishes pending tools on stop. Recognize only the exact cancellation output,
    // with every other part unchanged except the associated reasoning completion timestamp.
    private fun ownsFrame(actual: List<UIMessagePart>): Boolean {
        val last = lastParts ?: return true
        if (last == actual) return true
        if (last.size != actual.size || last.none { it is UIMessagePart.Tool && !it.isExecuted }) return false
        return last.indices.all { i ->
            val old = last[i]
            val now = actual[i]
            when {
                old is UIMessagePart.Tool && !old.isExecuted -> {
                    val cancelled = UIMessagePart.Text("""{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}""")
                    now == old.copy(output = listOf(cancelled))
                }
                old is UIMessagePart.Reasoning && old.finishedAt == null && now is UIMessagePart.Reasoning ->
                    now.finishedAt != null && now == old.copy(finishedAt = now.finishedAt)
                else -> old == now
            }
        }
    }

    private fun ordered(node: me.rerere.rikkahub.data.model.MessageNode, rows: List<UIMessage>, selectId: Uuid?) =
        rows.sortedBy { order[it.id] ?: Int.MAX_VALUE }.let { sorted ->
            node.copy(messages = sorted, selectIndex = sorted.indexOfFirst { it.id == selectId }.coerceAtLeast(0))
        }

    // Called under the round-table page mutex AND inside the session's latest-state transform.
    fun publishPage(
        current: Conversation, nodeId: Uuid, value: UIMessage, select: Boolean, isCurrent: () -> Boolean,
    ): Conversation? {
        if (!isCurrent()) return null
        val nodes = current.messageNodes.toMutableList()
        val index = nodes.indexOfFirst { it.id == nodeId }
        val node = nodes.getOrNull(index)
        val prior = node?.messages?.find { it.id == value.id }
        if (publishedId != null && prior == null) return null
        if (prior != null && (prior.modelId != value.modelId || !ownsFrame(prior.parts))) {
            return current.withRoundTableReceipt(nodeId, value)
        }
        if (node == null) {
            nodes.add(me.rerere.rikkahub.data.model.MessageNode(id = nodeId, messages = listOf(value)))
        } else {
            val rows = if (prior == null) node.messages + value else node.messages.map { if (it.id == value.id) value else it }
            val selected = if (select) value.id else node.messages.getOrNull(node.selectIndex)?.id
            nodes[index] = ordered(node, rows, selected)
        }
        published(value)
        return current.copy(messageNodes = nodes, updateAt = java.time.Instant.now())
    }

    fun settle(
        current: Conversation, nodeId: Uuid, raw: UIMessage, anchor: Uuid?, main: Boolean,
        lastMirror: UIMessage? = null,
    ): Conversation? {
        val index = current.messageNodes.indexOfFirst { it.id == nodeId }
        val node = current.messageNodes.getOrNull(index)
        if (node != null && node.messages.any { it.id == raw.id }) {
            if (publishedId == null) published(node.messages.first { it.id == raw.id })
            return current.withRoundTableReceipt(nodeId, raw, lastMirror)
        }
        if (publishedId != null || anchor == null) return null
        if (node != null && !main) return null
        val anchorIndex = current.messageNodes.indexOfFirst { it.id == anchor }
        if (anchorIndex < 0) return null
        val created = raw.copy(fromRoundTable = main)
        val nodes = current.messageNodes.toMutableList()
        if (node == null) {
            // A process answer may precede a stop note. The main page must still follow its task.
            if (main && current.messageNodes.lastOrNull()?.id != anchor) return null
            nodes.add(anchorIndex + 1, me.rerere.rikkahub.data.model.MessageNode(id = nodeId, messages = listOf(created)))
        } else {
            if (index <= anchorIndex) return null
            nodes[index] = ordered(node, node.messages + created, node.messages.getOrNull(node.selectIndex)?.id)
        }
        published(created)
        return current.copy(messageNodes = nodes)
    }
}

/** v1066: a timed-out reasoning/tool step may own receipts without a single character of text. */
internal fun shouldClearRoundTableSummary(id: Uuid, previousPages: Set<Uuid>, prefix: String?): Boolean =
    prefix.isNullOrBlank() && id !in previousPages

/** The run owns the whole multi-page node, not just one newly allocated notice ID.
 * Mutated under the per-round write mutex. Only an explicit programmatic retry can reopen it. */
internal class RoundTableNodeLife(
    private val anchor: Uuid?, private val selected: Uuid?, @Volatile private var existed: Boolean,
) {
    fun published() { existed = true }
    fun removedForRetry() { existed = false }
    fun permits(live: Conversation, id: Uuid, currentRun: Boolean): Boolean {
        if (!currentRun) return false
        if (live.messageNodes.any { it.id == id }) return true
        if (existed || anchor == null) return false
        val tail = live.messageNodes.lastOrNull() ?: return false
        return tail.id == anchor && tail.messages.getOrNull(tail.selectIndex)?.id == selected
    }
}
