package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import java.time.Instant
import kotlin.uuid.Uuid

/** v1075: one ordinary reply segment. Only the request to save is conflated, never model events. */
internal class StreamingReply(
    private val session: ConversationSession,
    history: List<UIMessage>,
    regenerateNode: Uuid?,
    private val canSave: suspend () -> Boolean,
    private val onSaveError: (Exception) -> Unit,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val incarnation = session.incarnation
    private val anchor = history.lastOrNull()?.id
    // v1078: after undoing a checkpoint two AI replies can be adjacent. A retry
    // belongs to its own node, never to the assistant at the end of its input.
    private val continued = history.lastOrNull()?.takeIf { regenerateNode == null && it.role == MessageRole.ASSISTANT }?.id
    private val existingNode = if (continued == null) regenerateNode else
        session.state.value.getMessageNodeByMessageId(continued)?.id
    private val nodeId = existingNode ?: Uuid.random()
    private val startSelection = existingNode?.let { id ->
        session.state.value.messageNodes.lastOrNull { it.id == id }?.currentMessage?.id
    }
    private var messageId: Uuid? = continued
    private val pending = Channel<Unit>(Channel.CONFLATED)
    private var stopped = false
    private var batchPreview: UIMessage? = null
    private var lastPublished: UIMessage? = null

    private fun ownsReply() = session.incarnation == incarnation && session.streamingReply === this

    /** Install only this reply, never an old copy of the request's history. The active branch may have changed. */
    fun publish(messages: List<UIMessage>, checkFiles: (Conversation, Conversation) -> Unit = { _, _ -> }): Boolean {
        val next = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return false
        var removedFrom: Conversation? = null
        val updated = session.tryUpdate { current ->
            if (!ownsReply() || stopped) return@tryUpdate null
            val node = current.messageNodes.lastOrNull { it.id == nodeId }
            val previous = node?.messages?.firstOrNull { it.id == messageId }
            if (messageId != null && previous == null) return@tryUpdate null // user removed that branch
            if (node == null) {
                if (existingNode != null) return@tryUpdate null
                if (anchor != null && current.getMessageNodeByMessageId(anchor) == null) return@tryUpdate null
            }
            val stored = previous?.takeIf { it.id == next.id }
            val value = if (stored == null) next else next.copy(
                modelSnapshot = next.modelSnapshot ?: stored.modelSnapshot?.takeIf { stored.modelId == next.modelId },
                translation = stored.translation,
            )
            if (stored != null) {
                val oldFiles = stored.parts.localFileUrls()
                if (oldFiles.isNotEmpty() && !value.parts.localFileUrls().containsAll(oldFiles)) removedFrom = current
            }
            val preserveSelection = node != null && stored == null && node.currentMessage.id != (messageId ?: startSelection)
            messageId = value.id
            lastPublished = value
            val nextState = current.upsertMessage(nodeId, value)
            if (!preserveSelection) nextState else {
                val nodes = nextState.messageNodes.toMutableList()
                val index = nodes.indexOfLast { it.id == nodeId }
                nodes[index] = nodes[index].copy(selectIndex = node.selectIndex)
                nextState.copy(messageNodes = nodes)
            }
        } ?: return false
        // Existing complete reference check includes other branches, nested tool results and queued files.
        removedFrom?.let { checkFiles(updated, it) }
        return true
    }

    // v1082: UI-only until the complete, ordered batch is published. Guard late callbacks by generation.
    internal fun previewTools(message: UIMessage) = synchronized(session) {
        if (ownsReply() && !stopped) {
            batchPreview = message
            LiveTools.show(session.id,nodeId,this,message)
        }
    }

    internal fun runningToolAnswer(): ApprovalReply? = synchronized(session) {
        if (!ownsReply() || stopped) null else (messageId ?: batchPreview?.id)?.let { ApprovalReply(nodeId, it) }
    }

    fun requestSave() { pending.trySend(Unit) }

    private suspend fun saveLatest(settle: Boolean = false) = session.persistReply(incarnation, settle) {
        ownsReply() && canSave() && ownsReply()
    }

    // v1075: a new send may acquire the job slot while a cancelled HTTP stream is still unwinding.
    fun settleStopped() = synchronized(session) {
        if (ownsReply() && !stopped) {
            catchUpTools()
            stopped = true
            finishVisibleReply()
            requestSave()
        }
    }

    // The IO producer may precede the first UI frame, or be in the next batch already.
    // Only when stopping, recover its confirmed slots if the visible reply is still our last
    // publication. Never overwrite an edit, resurrect a removed reply, or roll back newer text.
    private fun catchUpTools() {
        val preview = batchPreview ?: return
        val node = session.state.value.messageNodes.firstOrNull { it.id == nodeId }
        val visible = node?.messages?.firstOrNull { it.id == messageId }
        if (visible != null) {
            if (visible.id != preview.id) return
            val prior = lastPublished
            if (prior != null && visible.copy(modelSnapshot = prior.modelSnapshot) != prior) return
            val oldTools = visible.getTools()
            val upcoming = preview.getTools()
            if (oldTools.size > upcoming.size || oldTools.indices.any { i ->
                    val tool = oldTools[i]
                    val next = upcoming[i]
                    tool.isExecuted && tool != next || tool.toolCallId != next.toolCallId ||
                        !next.toolName.startsWith(tool.toolName) || !next.input.startsWith(tool.input)
                }) return
            if (oldTools.size == upcoming.size && oldTools.indices.all { oldTools[it].input == upcoming[it].input }) return
        }
        val current = preview.copy(parts = preview.parts.map { part ->
            if (part is UIMessagePart.Tool && !part.isExecuted) part.copy(startedAt=null,finishedAt=null,
                metadata=part.metadata?.let { kotlinx.serialization.json.JsonObject(it - me.rerere.rikkahub.data.ai.TIMING_KEY) })
            else part
        })
        publish(listOf(current))
    }

    private fun finishVisibleReply() {
        session.tryUpdate { current ->
            if (!ownsReply()) return@tryUpdate null
            val last = current.messageNodes.lastOrNull { it.id == nodeId }
                ?.messages?.firstOrNull { it.id == messageId }
            val settled = if (last == null) current else {
                val parts = LiveTools.parts(session.id,nodeId,last,this)
                current.upsertMessage(nodeId, last.copy(parts = parts).finishReasoning())
            }
            settled.copy(updateAt = Instant.now())
        }
        LiveTools.clear(session.id,nodeId,this)
        batchPreview = null
    }

    /** The writer is a child of the generation, not the page. A slow write may leave at most one wakeup. */
    fun <T> bind(upstream: Flow<T>): Flow<T> = flow {
        session.acquire()
        synchronized(session) {
            session.streamingReply?.settleStopped()
            session.streamingReply = this@StreamingReply
        }
        val writer = CoroutineScope(currentCoroutineContext()).launch(io) {
            for (signal in pending) {
                try {
                    saveLatest()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    onSaveError(failure)
                }
                // Start the cooldown AFTER writing; a slow disk cannot trigger back-to-back full writes.
                delay(1_000L)
            }
        }
        var cause: Throwable? = null
        try {
            emitAll(upstream)
        } catch (error: Throwable) {
            cause = error
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    pending.close()
                    writer.cancelAndJoin()
                    if (cause != null) synchronized(session) { if (ownsReply() && !stopped) catchUpTools() }
                    finishVisibleReply()
                    try {
                        withContext(io) { saveLatest(settle = true) }
                    } catch (failure: Exception) {
                        onSaveError(failure)
                        if (cause == null) throw failure
                        if (cause !== failure) cause.addSuppressed(failure)
                    }
                }
            } finally {
                synchronized(session) {
                    if (session.streamingReply === this@StreamingReply) session.streamingReply = null
                    LiveTools.clear(session.id,nodeId,this@StreamingReply)
                }
                session.release()
            }
        }
    }
}

// v1075: callbacks can outlive the screen snapshot that created them. Never copy its history.
internal fun Conversation.selectReplyBranch(nodeId: Uuid, selected: Uuid): Conversation {
    val index = messageNodes.indexOfFirst { it.id == nodeId }
    if (index < 0) return this
    val node = messageNodes[index]
    val branch = node.messages.indexOfFirst { it.id == selected }
    if (branch < 0 || node.selectIndex == branch) return this
    return copy(messageNodes = messageNodes.toMutableList().also { it[index] = node.copy(selectIndex = branch) })
}

internal fun Conversation.mergeReplyOptions(page: Conversation, change: Conversation): Conversation {
    if (id != page.id || id != change.id) return this
    fun Set<Uuid>.applyEdits(before: Set<Uuid>, after: Set<Uuid>): Set<Uuid> =
        if (before == after) this else (this - (before - after)) + (after - before)
    return copy(
        customSystemPrompt = if (change.customSystemPrompt != page.customSystemPrompt) change.customSystemPrompt else customSystemPrompt,
        workspaceCwd = if (change.workspaceCwd != page.workspaceCwd) change.workspaceCwd else workspaceCwd,
        modeInjectionIds = modeInjectionIds.applyEdits(page.modeInjectionIds, change.modeInjectionIds),
        lorebookIds = lorebookIds.applyEdits(page.lorebookIds, change.lorebookIds),
    )
}
