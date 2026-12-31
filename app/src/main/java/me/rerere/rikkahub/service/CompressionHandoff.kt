package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.ToolMonitor
import me.rerere.rikkahub.data.ai.waitingForBatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.ai.ui.finishPendingTools
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

// v1078: the request range is needed for *every* retry. Only a retry with later
// messages must skip mid-turn summaries. Never promote a missing target to a new turn.
internal fun Conversation.allowsToolCompression(range: ClosedRange<Int>?, target: Uuid?): Boolean {
    if (range == null) return true
    val tail = messageNodes.lastOrNull() ?: return false
    return target == tail.id && tail.currentMessage.role == MessageRole.ASSISTANT &&
        range.start == 0 && range.endInclusive == messageNodes.lastIndex - 1
}

// The first segment writes an alternative. Once a checkpoint exists the rest is a
// new reply AFTER that checkpoint; a failed/local-only attempt continues the same version.
internal fun segmentReplyTarget(original: Uuid?, checkpointWritten: Boolean): Uuid? =
    if (checkpointWritten) null else original

// Never discard the stopped answer or a prior version. Close only unfinished
// tools through the target, so a stale approval cannot operate on a later reply.
internal fun Conversation.prepareRetryHistory(target: Uuid): Conversation {
    val index = messageNodes.indexOfFirst { it.id == target }
    check(index >= 0) { "原回答已变化，请重新选择。" }
    val nodes = messageNodes.mapIndexed { i, node ->
        if (i > index || node.currentMessage.getTools().none { !it.isExecuted }) return@mapIndexed node
        val kept = node.currentMessage.finishPendingTools { it.cancelledForRetry() }
        node.copy(messages = node.messages.toMutableList().apply { set(node.selectIndex, kept) })
    }
    return copy(messageNodes = nodes)
}

private fun UIMessagePart.Tool.cancelledForRetry() = copy(output = listOf(
    UIMessagePart.Text("""{"status":"cancelled","error":"The user requested a new answer before this tool completed."}""")
))

internal fun Conversation.tailApprovalOwner(call: String): Uuid? = messageNodes.lastOrNull()?.currentMessage
    ?.takeIf { m -> m.role == MessageRole.ASSISTANT && m.getTools().any { it.toolCallId == call && it.isPending } }?.id

// A still-selected question on an earlier regenerated node belongs to that exact
// version, not to the current tail. Older replies never own a mid-turn checkpoint.
internal data class ApprovalReply(val node: Uuid, val answer: Uuid)

internal fun Conversation.pendingApproval(call: String, selected: ApprovalReply? = null): ApprovalReply? {
    // Legacy callers without a card may resolve a unique call only. Provider-supplied
    // IDs need not be unique between rounds or even between vendors.
    val row = messageNodes.singleOrNull { n ->
        (selected == null || (selected.node == n.id && selected.answer == n.currentMessage.id)) &&
            n.currentMessage.role == MessageRole.ASSISTANT &&
            n.currentMessage.getTools().count { it.isPending && it.toolCallId == call } == 1
    } ?: return null
    return ApprovalReply(row.id, row.currentMessage.id)
}

internal fun Conversation.respondTo(owner: ApprovalReply, call: String, decision: ToolApprovalState): Conversation? {
    if (pendingApproval(call, owner) != owner) return null
    val current = messageNodes.firstOrNull { it.id == owner.node && it.currentMessage.id == owner.answer }?.currentMessage ?: return null
    val updated = current.copy(parts = current.parts.map { part ->
        if (part is UIMessagePart.Tool && part.isPending && part.toolCallId == call) part.copy(approvalState = decision) else part
    })
    return upsertMessage(owner.node, updated)
}

internal suspend fun ConversationSession.acceptApproval(
    owner: ApprovalReply, call: String, decision: ToolApprovalState,
): Boolean {
    val instance = incarnation
    val targets = kotlinx.coroutines.currentCoroutineContext()[ToolMonitor]
    val changed = tryUpdate { latest ->
        if (instance != incarnation) return@tryUpdate null
        val approved = latest.respondTo(owner, call, decision) ?: return@tryUpdate null
        if (targets == null) return@tryUpdate approved
        val response = approved.messageNodes.first { it.id == owner.node }.currentMessage
        // v1082: legacy records have no binding. Bind on the FIRST tap, before another pending
        // decision can move to a different workspace. Auto mutations still require their own decision.
        val marked = response.parts.map { part ->
            if (part is UIMessagePart.Tool && !part.isExecuted) {
                part.waitingForBatch(targets.target(part.toolName),true,legacyTap=true)
            } else part
        }
        if (marked == response.parts) approved else approved.upsertMessage(owner.node,response.copy(parts = marked))
    } ?: return false
    val expected = changed.getMessageNodeByMessageId(owner.answer)?.currentMessage ?: return false
    try { flush() }
    catch (failure: Exception) {
        // Undo just our unsaved decision, never the user's concurrent selection.
        tryUpdate { latest ->
            if (instance != incarnation) return@tryUpdate null
            val row = latest.messageNodes.firstOrNull { it.id == owner.node } ?: return@tryUpdate null
            val current = row.messages.firstOrNull { it.id == owner.answer } ?: return@tryUpdate null
            val reverted = current.copy(parts = current.parts.map { p ->
                if (p is UIMessagePart.Tool && p.toolCallId == call && !p.isExecuted && p.approvalState == decision)
                    p.copy(approvalState = ToolApprovalState.Pending()) else p
            })
            latest.upsertMessage(owner.node, reverted)
        }
        throw failure
    }
    val live = state.value.messageNodes.firstOrNull { it.id == owner.node }?.currentMessage ?: return false
    return instance == incarnation && live.id == expected.id && live.getTools() == expected.getTools()
}

internal fun ConversationSession.runningToolAnswer(): ApprovalReply? = synchronized(this) {
    // The live segment supersedes a pre-checkpoint approval; a waiting job never
    // owns tools until it actually starts the approved batch.
    streamingReply?.runningToolAnswer() ?: approvalJob?.second ?: replyMessageId.value?.let { id ->
        state.value.getMessageNodeByMessageId(id)?.let { ApprovalReply(it.id, id) }
    }
}

internal fun Conversation.mayExecuteApproval(expected: Conversation, owner: ApprovalReply, range: ClosedRange<Int>?): Boolean {
    if (!sameBriefSelection(expected) || config != expected.config) return false
    val i = messageNodes.indexOfFirst { it.id == owner.node && it.currentMessage.id == owner.answer }
    if (i < 0 || messageNodes[i].currentMessage.getTools().none { it.canResumeExecution }) return false
    return if (i == messageNodes.lastIndex) range == null else range == 0..i
}

internal fun Conversation.finishStoppedTools(owner: ApprovalReply, cancel: (UIMessagePart.Tool) -> UIMessagePart.Tool): Conversation? {
    val node = messageNodes.firstOrNull { it.id == owner.node } ?: return null
    val old = node.messages.firstOrNull { it.id == owner.answer } ?: return null
    val settled = old.finishPendingTools(cancel)
    return if (settled == old) null else upsertMessage(owner.node, settled)
}

internal fun Conversation.waitsForApproval(owner: ApprovalReply) = messageNodes
    .firstOrNull { it.id == owner.node && it.currentMessage.id == owner.answer }
    ?.currentMessage?.getTools()?.any { it.isPending } != false

internal fun Conversation.approvalRange(owner: ApprovalReply): IntRange? {
    val index = messageNodes.indexOfFirst { it.id == owner.node && it.currentMessage.id == owner.answer }
    check(index >= 0 && messageNodes[index].currentMessage.getTools().any { it.canResumeExecution }) { "原提问已经变化。" }
    return if (index == messageNodes.lastIndex) null else 0..index
}

internal fun needsSeparateAnswer(target: Uuid?, input: List<UIMessage>) =
    target != null && input.lastOrNull()?.role == MessageRole.ASSISTANT

// The producer may finish a batch before the UI collector has published the new version.
internal fun Conversation.retryPressureView(target: Uuid?): Conversation =
    if (target != null && messageNodes.lastOrNull()?.id == target) copy(messageNodes = messageNodes.dropLast(1)) else this

internal data class FinishedRetry(val generation: Long, val incarnation: Int, val node: Uuid, val answer: Uuid)

internal fun FinishedRetry.matches(chat: Conversation, instance: Int): Boolean {
    val tail = chat.messageNodes.lastOrNull() ?: return false
    return incarnation == instance && tail.id == node && tail.currentMessage.id == answer
}

// Mark the selected pending question before the UI is able to approve it. This is
// ownership only, never permission to compress a failed/cancelled approval.
internal fun ConversationSession.observeRetryQuestion(generation: Long, instance: Int, target: Uuid, old: Uuid) {
    val last = state.value.messageNodes.lastOrNull() ?: return
    if (last.id != target || last.currentMessage.id == old || last.currentMessage.id != replyMessageId.value ||
        last.currentMessage.getTools().none { it.isPending }) return
    synchronized(this) {
        if (generationRevision == generation && incarnation == instance && isGenerating) {
            retryQuestion = FinishedRetry(generation, instance, target, last.currentMessage.id)
        }
    }
}

internal fun ConversationSession.finishApprovalRetry(generation: Long, instance: Int) = synchronized(this) {
    val prior = retryQuestion ?: return@synchronized
    if (generation == generationRevision && generation == prior.generation && instance == incarnation && isGenerating &&
        prior.matches(state.value, instance) && prior.answer == replyMessageId.value) finishedRetry = prior
}

internal fun ConversationSession.noteSuccessfulRetry(generation: Long, instance: Int, target: Uuid, old: Uuid) {
    val last = state.value.messageNodes.lastOrNull() ?: return
    val answer = last.currentMessage
    if (generation == generationRevision && instance == incarnation && isGenerating &&
        last.id == target && answer.role == MessageRole.ASSISTANT && answer.id != old &&
        answer.id == replyMessageId.value) {
        finishedRetry = FinishedRetry(generation, instance, target, answer.id)
    }
}

// A user-initiated, successfully finished retry may be summarized even when an old
// outbound queue stays paused. Never resume, take or dispatch anything from that queue.
internal fun ConversationSession.canCheckFinishedCompression(): Boolean {
    if (!canStartNextTurn) return false
    if (!inbox.state.value.paused) return true
    val completed = finishedRetry ?: return false
    val last = state.value.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
    return generationRevision == completed.generation && incarnation == completed.incarnation &&
        replyMessageId.value == completed.answer && last?.id == completed.node && last.currentMessage.id == completed.answer
}

// No message parts, attachment URLs or temporary database conversations in this index.
internal data class ForkNotice(
    val source: Uuid, val ticket: Uuid, val assistant: Uuid, val folder: Uuid?, val title: String,
    val checking: Boolean, val target: Uuid? = null, val previousUser: Uuid = Uuid.NIL,
    val staging: Uuid? = null, val visited: Boolean = false,
) {
    val creating get() = !checking && target == null
    fun inDrawer(owner: Uuid, folderId: Uuid?) = creating && owner == assistant && folder == folderId
}

/** Owned by the app, not a disappearing chat page. Source and attempt both have to match. */
internal class CompressionForks {
    // Only serializes folder placement and fresh fork storage. No AI work, settings
    // transfer or network request can hold this mutex.
    val placement = Mutex()
    suspend fun initializeStored(target: ConversationSession, load: suspend () -> Conversation?) {
        placement.withLock {
            var loadedHere = false
            target.initialize(load = { loadedHere = true; load() })
            if (!loadedHere) {
                // Another page (e.g. pin) may have started a load before the folder move.
                val saved = checkNotNull(load()) { "新对话已不存在。" }
                target.tryUpdate { latest ->
                    if (latest.assistantId == saved.assistantId && latest.folderId != saved.folderId)
                        latest.copy(folderId = saved.folderId) else null
                }
            }
        }
    }

    private val current = MutableStateFlow<Map<Uuid, ForkNotice>>(emptyMap())
    val items = current.asStateFlow()

    @Synchronized fun begin(source: Conversation, ticket: Uuid, checking: Boolean) {
        val pending = ForkNotice(source.id, ticket, source.assistantId, source.folderId,
            source.title.trim().take(80), checking)
        current.value = current.value + (source.id to pending)
    }

    fun owns(id: Uuid, ticket: Uuid) = current.value[id]?.ticket == ticket

    @Synchronized fun summarizing(id: Uuid, ticket: Uuid) {
        val row = current.value[id]?.takeIf { it.ticket == ticket && it.checking } ?: return
        current.value = current.value + (id to row.copy(checking = false))
    }

    @Synchronized fun stage(id: Uuid, ticket: Uuid, target: Uuid): Boolean {
        val row = current.value[id]?.takeIf { it.ticket == ticket && it.creating && it.staging == null } ?: return false
        current.value = current.value + (id to row.copy(staging = target))
        return true
    }

    @Synchronized fun delivered(id: Uuid, ticket: Uuid, target: Uuid, previousUser: Uuid) {
        val row = current.value[id]?.takeIf { it.ticket == ticket && it.creating && it.staging == target } ?: return
        if (row.visited) { current.value = current.value - id; return }
        current.value = current.value + (id to row.copy(target = target, previousUser = previousUser))
    }

    @Synchronized fun finished(id: Uuid, ticket: Uuid) {
        if (owns(id, ticket) && current.value[id]?.target == null) current.value = current.value - id
    }

    @Synchronized fun take(active: Uuid, item: ForkNotice): ForkNotice? {
        if (active != item.source || item.target == null || current.value[active] != item) return null
        current.value = current.value - active
        return item
    }

    @Synchronized fun opened(id: Uuid) {
        if (current.value.values.any { it.target == id || it.staging == id }) {
            current.value = current.value.filterValues { it.target != id }.mapValues { (_, row) ->
                if (row.staging == id) row.copy(visited = true) else row
            }
        }
    }

    @Synchronized fun forget(id: Uuid) {
        current.value = current.value.filterValues { it.source != id && it.target != id && it.staging != id }
    }
}

internal fun allowForkRedirect(node: String?, text: String?, hasFiles: Boolean, explicitPage: Boolean) =
    node == null && text.isNullOrEmpty() && !hasFiles && !explicitPage

internal fun Conversation.withFirstForkInput(input: List<UIMessagePart>): Conversation =
    copy(messageNodes = messageNodes + UIMessage(role = MessageRole.USER, parts = input).toMessageNode())

// One insert for both summary and user input. A late indexing failure can be raised
// after commit: re-read the identity rather than scheduling a second paid generation.
internal suspend fun persistForkInput(
    value: Conversation, save: suspend (Conversation) -> Unit, read: suspend () -> Conversation?,
) {
    try { save(value) }
    catch (cancel: CancellationException) { throw cancel }
    catch (issue: Exception) {
        val live = try { read() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue.addSuppressed(e); throw issue }
        if (live?.id != value.id || live.messageNodes.lastOrNull()?.id != value.messageNodes.last().id) throw issue
    }
}

internal fun Conversation.previousForkAnchor(): Uuid = messageNodes.dropLast(1).lastOrNull { node ->
    val m = node.currentMessage
    node.role == MessageRole.USER && !m.isNoticeOnly && !m.isContextCheckpoint && !m.isSmartCompressionSummary
}?.id ?: Uuid.NIL

// Called synchronously before a stale batch unwinds. StreamingReply.bind's final
// non-cancellable persistence writes this update as well, even on a hidden branch.
internal fun ConversationSession.retainInterruptedApproval(
    owner: ApprovalReply, expected: Conversation, completed: List<UIMessagePart.Tool>,
) {
    val source = expected.messageNodes.firstOrNull { it.id == owner.node }?.currentMessage
        ?.takeIf { it.id == owner.answer } ?: return
    val requested = source.getTools().filterNot { it.isExecuted }
    if (requested.isEmpty()) return
    tryUpdate { live ->
        val row = live.messageNodes.firstOrNull { it.id == owner.node } ?: return@tryUpdate null
        val message = row.messages.firstOrNull { it.id == owner.answer } ?: return@tryUpdate null
        var i = 0
        val kept = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || part.isExecuted) return@map part
            val index = i++
            if (requested.getOrNull(index) != part) return@map part
            val done = completed.getOrNull(index)
            if (done != null && done.toolCallId == part.toolCallId && done.toolName == part.toolName &&
                done.input == part.input && done.isExecuted) done else part.copy(output = listOf(UIMessagePart.Text(
                    """{"status":"cancelled","error":"The selected answer changed before this action could complete."}"""
                )))
        }
        if (i == 0) null else live.upsertMessage(row.id, message.copy(parts = kept))
    }
}
