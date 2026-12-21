package me.rerere.rikkahub.agent.repo

import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.agent.db.AgentObservedRow
import me.rerere.rikkahub.agent.db.AgentDatabase
import me.rerere.rikkahub.agent.db.AgentEventEntity
import me.rerere.rikkahub.agent.db.AgentMessageEntity
import me.rerere.rikkahub.agent.db.AgentThreadEntity
import me.rerere.rikkahub.agent.model.AGENT_EVENT_TYPE_FOLLOW_UP_TURN
import me.rerere.rikkahub.agent.model.AGENT_EVENT_TYPE_RESUME_CHECKPOINT
import me.rerere.rikkahub.agent.model.AGENT_EVENT_TYPE_TOKEN_USAGE
import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentFollowUpTurn
import me.rerere.rikkahub.agent.model.AgentMessage
import me.rerere.rikkahub.agent.model.AgentRole
import me.rerere.rikkahub.agent.model.AgentThread
import me.rerere.rikkahub.agent.model.AgentThreadStatus
import me.rerere.rikkahub.agent.model.followUpTurnEventId
import java.time.Instant

/**
 * v218：代理线程仓库接口。
 * 生产实现走独立 AgentDatabase；测试/演示用 InMemory 实现。
 */
interface AgentThreadRepository {
    suspend fun insertThread(thread: AgentThread)
    suspend fun updateThread(thread: AgentThread)
    suspend fun thread(threadId: String): AgentThread?
    fun threadsFlow(conversationId: String): Flow<List<AgentThread>>
    suspend fun activeCount(): Int

    suspend fun insertMessage(message: AgentMessage)
    fun messagesFlow(threadId: String): Flow<List<AgentMessage>>
    suspend fun messages(threadId: String): List<AgentMessage>
    suspend fun markInterruptedOnBoot()

    suspend fun insertEvent(event: AgentEvent)
    fun eventsFlow(threadId: String): Flow<List<AgentEvent>>

    /**
     * v1032：该对话下所有子代理的 token 用量事件（TOKEN_USAGE，界面不可见的那一类）。
     *
     * 交给 `agentThreadUsageOf` 汇总；界面只订阅这一条 Flow，不再自己攒状态。
     */
    fun tokenUsageEventsFlow(conversationId: String): Flow<List<AgentEvent>>

    /**
     * v251：读取该线程最近一次续跑检查点（未裁剪的完整原文）。
     * 没有检查点（旧线程 / 从未运行过）返回 null。
     */
    suspend fun resumeCheckpoint(threadId: String): String?

    suspend fun codexBinding(threadId: String): String?
    suspend fun pictureReads(threadId: String, eventId: String): String?
    suspend fun followUpTurnCount(threadId: String): Int
    suspend fun followUpMcpPaused(threadId: String, eventId: String): Boolean
    suspend fun collectThread(thread: AgentThread)
    fun followUpTurnsFlow(threadId: String): Flow<List<AgentFollowUpTurn>>

    /** 同事务存档上一轮并更新线程；previous 是调用方读到的旧快照。 */
    suspend fun stageFollowUp(previous: AgentThread, next: AgentThread, turn: AgentFollowUpTurn): Boolean

    /** 仍是此次暂存的行和标记才撤回，不删除其他历史。 */
    suspend fun rollbackFollowUp(previous: AgentThread, next: AgentThread, turn: AgentFollowUpTurn)

    /** 只读该轮确切 id 的检查点，不回退到此前的检查点。 */
    suspend fun followUpCheckpoint(threadId: String, checkpointId: String): String?
}

/** 生产实现：独立 AgentDatabase（Room） */
class RoomAgentThreadRepository(
    private val database: AgentDatabase,
) : AgentThreadRepository {

    private val dao = database.agentThreadDao()

    override suspend fun insertThread(thread: AgentThread): Unit = database.withTransaction {
        dao.insertThread(thread.toEntity())
        if (thread.fileOrigin != null) saveCursor(thread)
        if (thread.imageIds.isNotEmpty() || thread.imageScope != null) savePictures(thread)
    }

    override suspend fun updateThread(thread: AgentThread) =
        dao.updateThread(thread.toEntity())

    override suspend fun thread(threadId: String): AgentThread? =
        dao.observedThread(threadId)?.model()

    override fun threadsFlow(conversationId: String): Flow<List<AgentThread>> =
        dao.threadsFlow(conversationId).map { dao.observedThreads(conversationId).map { row -> row.model() } }.distinctUntilChanged()

    override suspend fun activeCount(): Int = dao.activeCount()

    override suspend fun insertMessage(message: AgentMessage) =
        dao.insertMessage(
            AgentMessageEntity(
                id = message.id,
                threadId = message.threadId,
                role = message.role,
                content = message.content,
                createdAt = message.createdAt.toEpochMilli(),
            )
        )

    override fun messagesFlow(threadId: String): Flow<List<AgentMessage>> =
        dao.messagesFlow(threadId).map { list ->
            list.map {
                AgentMessage(
                    id = it.id,
                    threadId = it.threadId,
                    role = it.role,
                    content = it.content,
                    createdAt = Instant.ofEpochMilli(it.createdAt),
                )
            }
        }

    override suspend fun messages(threadId: String): List<AgentMessage> =
        dao.messages(threadId).map {
            AgentMessage(
                id = it.id,
                threadId = it.threadId,
                role = it.role,
                content = it.content,
                createdAt = Instant.ofEpochMilli(it.createdAt),
            )
        }

    override suspend fun markInterruptedOnBoot() =
        dao.markInterruptedOnBoot(Instant.now().toEpochMilli())

    override suspend fun insertEvent(event: AgentEvent) =
        dao.insertEvent(event.toEntity())

    override fun eventsFlow(threadId: String): Flow<List<AgentEvent>> =
        dao.eventsFlow(threadId).map { list ->
            list.map {
                AgentEvent(
                    id = it.id,
                    threadId = it.threadId,
                    type = it.type,
                    detail = it.detail,
                    createdAt = Instant.ofEpochMilli(it.createdAt),
                )
            }
        }

    override suspend fun resumeCheckpoint(threadId: String): String? =
        dao.resumeCheckpoint(threadId)

    // v1070: private event, committed/rolled back alongside the corresponding question.
    private suspend fun savePictures(thread: AgentThread) {
        dao.insertEvent(AgentEvent(id = "v1070:images:${thread.id}", threadId = thread.id,
            type = "AGENT_PICTURES", detail = thread.imageIds.joinToString(",") + (thread.imageScope?.joinToString(",",prefix="|") ?: "")).toEntity())
    }

    private suspend fun saveCursor(thread: AgentThread) {
        dao.insertEvent(AgentEvent(id = "v1055:cursor:${thread.id}", threadId = thread.id, type = "LOCAL_THREAD_CURSOR",
            detail = "${thread.observedTurn}:${thread.collectedFrom?.name.orEmpty()}:${thread.fileOrigin.orEmpty()}").toEntity())
    }

    override suspend fun collectThread(thread: AgentThread): Unit = database.withTransaction {
        val collected = thread.copy(status = AgentThreadStatus.CLOSED, collectedFrom = thread.status)
        dao.updateThread(collected.toEntity()); saveCursor(collected)
    }

    override suspend fun pictureReads(threadId: String, eventId: String) = dao.pictureReads(threadId,eventId)

    override suspend fun codexBinding(threadId: String) = dao.codexBinding(threadId, "v1058:account:$threadId")

    override suspend fun followUpMcpPaused(threadId: String,eventId: String) = dao.followUpMcpPaused(threadId,eventId)

    override suspend fun followUpTurnCount(threadId: String): Int = dao.followUpTurnCount(threadId)

    override fun followUpTurnsFlow(threadId: String): Flow<List<AgentFollowUpTurn>> =
        dao.followUpTurnDetailsFlow(threadId).distinctUntilChanged().map(::decodeFollowUpTurns)

    override suspend fun stageFollowUp(
        previous: AgentThread,
        next: AgentThread,
        turn: AgentFollowUpTurn,
    ): Boolean = database.withTransaction {
        if (previous.id != next.id || turn.number <= 0) return@withTransaction false
        // 按落库精度比较，同时保留旧行的可空白名单等字段的模型语义。
        if (dao.thread(previous.id)?.toModel() != previous.toEntity().toModel()) return@withTransaction false
        if (dao.followUpTurnCount(previous.id) != turn.number - 1) return@withTransaction false
        if (dao.insertFollowUpTurn(turn.toEvent(previous.id).toEntity()) == -1L) return@withTransaction false
        dao.updateThread(next.toEntity()); saveCursor(next.copy(observedTurn = turn.number, collectedFrom = null))
        if (previous.imageIds != next.imageIds || previous.imageScope != next.imageScope) savePictures(next)
        true
    }

    override suspend fun rollbackFollowUp(
        previous: AgentThread,
        next: AgentThread,
        turn: AgentFollowUpTurn,
    ): Unit = database.withTransaction {
        // 比较实际写入的毫秒级实体，而不是可能带纳秒的 next 模型。
        if (previous.id != next.id || dao.thread(next.id) != next.toEntity()) return@withTransaction
        // 即使后续一轮的线程内容碰巧一样，也不能撤掉历史轮次。
        if (dao.followUpTurnCount(next.id) != turn.number) return@withTransaction
        val eventId = followUpTurnEventId(next.id, turn.number)
        if (dao.deleteFollowUpTurn(next.id, eventId, followUpTurnJson.encodeToString(turn)) != 1) return@withTransaction
        dao.updateThread(previous.toEntity()); saveCursor(previous)
        if (previous.imageIds != next.imageIds || previous.imageScope != next.imageScope) savePictures(previous)
    }

    override suspend fun followUpCheckpoint(threadId: String, checkpointId: String): String? =
        dao.followUpCheckpoint(threadId, checkpointId)

    override fun tokenUsageEventsFlow(conversationId: String): Flow<List<AgentEvent>> =
        dao.tokenUsageEventsFlow(conversationId).map { list ->
            list.map {
                AgentEvent(
                    id = it.id,
                    threadId = it.threadId,
                    type = it.type,
                    detail = it.detail,
                    createdAt = Instant.ofEpochMilli(it.createdAt),
                )
            }
        }
}

/** 内存实现：单元测试与无数据库演示用 */
class InMemoryAgentThreadRepository : AgentThreadRepository {

    private data class ThreadEvents(
        val threads: List<AgentThread> = emptyList(),
        val events: List<AgentEvent> = emptyList(),
    )

    // 同一快照发布线程和轮次标记；所有线程/事件写入共用这把事务锁。
    private val transactionMutex = Mutex()
    private val state = MutableStateFlow(ThreadEvents())
    private val threads = state.map { it.threads }.distinctUntilChanged()
    private val events = state.map { it.events }.distinctUntilChanged()
    private val messages = MutableStateFlow<List<AgentMessage>>(emptyList())

    override suspend fun insertThread(thread: AgentThread) = transactionMutex.withLock {
        val current = state.value
        state.value = current.copy(threads = current.threads + thread)
    }

    override suspend fun updateThread(thread: AgentThread) = transactionMutex.withLock {
        val current = state.value
        state.value = current.copy(threads = current.threads.map { if (it.id == thread.id) thread else it })
    }

    override suspend fun thread(threadId: String): AgentThread? =
        state.value.threads.firstOrNull { it.id == threadId }

    override fun threadsFlow(conversationId: String): Flow<List<AgentThread>> =
        threads.map { list -> list.filter { it.conversationId == conversationId } }

    override suspend fun activeCount(): Int =
        state.value.threads.count { !it.status.isTerminal }

    override suspend fun insertMessage(message: AgentMessage) {
        // v222：与生产实现（REPLACE 冲突策略）保持一致的 upsert 语义。
        // 流式生成会用同一个稳定 id 反复写同一条消息，必须覆盖而不是不断追加。
        messages.update { list ->
            val index = list.indexOfFirst { it.id == message.id }
            if (index >= 0) list.toMutableList().also { it[index] = message } else list + message
        }
    }

    override fun messagesFlow(threadId: String): Flow<List<AgentMessage>> =
        messages.map { list -> list.filter { it.threadId == threadId } }

    override suspend fun messages(threadId: String): List<AgentMessage> =
        messages.value.filter { it.threadId == threadId }

    override suspend fun pictureReads(threadId: String, eventId: String) = state.value.events.firstOrNull {
        it.threadId == threadId && it.id == eventId && it.type == "AGENT_PICTURE_READS"
    }?.detail

    override suspend fun markInterruptedOnBoot() {
        // 内存实现不跨进程，无需处理
    }

    override suspend fun insertEvent(event: AgentEvent) = transactionMutex.withLock {
        // v222：同 insertMessage，按 id upsert，与生产实现语义一致
        val current = state.value
        val list = current.events
        val index = list.indexOfFirst { it.id == event.id }
        val updated = if (index >= 0) list.toMutableList().also { it[index] = event } else list + event
        state.value = current.copy(events = updated)
    }

    override fun eventsFlow(threadId: String): Flow<List<AgentEvent>> =
        events.map { list ->
            // v1032：TOKEN_USAGE 与续跑检查点同为内部事件，内存实现也必须一样排除，
            // 否则单测里能看到的脏事件在生产里看不到，测试就白跑。
            list.filter {
                it.threadId == threadId &&
                    it.type != AGENT_EVENT_TYPE_RESUME_CHECKPOINT &&
                    it.type != AGENT_EVENT_TYPE_TOKEN_USAGE &&
                    it.type != AGENT_EVENT_TYPE_FOLLOW_UP_TURN && it.type != "CODEX_AGENT_BINDING" && it.type != "AGENT_PICTURES" && it.type != "AGENT_PICTURE_READS"
            }
        }

    override fun tokenUsageEventsFlow(conversationId: String): Flow<List<AgentEvent>> =
        // 顺序与 lambda 形参必须一一对应：combine(threads, events) 的第一个参数才会进 storedThreads。
        // 写反过的版本会把事件列表当线程列表用，编译期就炸 —— 这里留一行说明防止再翻。
        combine(threads, events) { storedThreads, storedEvents ->
            val owned = storedThreads
                .filter { it.conversationId == conversationId }
                .map { it.id }
                .toSet()
            storedEvents.filter { it.type == AGENT_EVENT_TYPE_TOKEN_USAGE && it.threadId in owned }
        }

    override suspend fun resumeCheckpoint(threadId: String): String? =
        state.value.events
            .filter { it.threadId == threadId && it.type == AGENT_EVENT_TYPE_RESUME_CHECKPOINT }
            .maxByOrNull { it.createdAt }
            ?.detail

    override suspend fun collectThread(thread: AgentThread) = updateThread(thread.copy(status = AgentThreadStatus.CLOSED, collectedFrom = thread.status))

    override suspend fun codexBinding(threadId: String) = state.value.events.firstOrNull {
        it.threadId == threadId && it.id == "v1058:account:$threadId" && it.type == "CODEX_AGENT_BINDING"
    }?.detail

    override suspend fun followUpMcpPaused(threadId: String,eventId: String) = state.value.events.any {
        it.id == eventId && it.threadId == threadId && it.type == "FOLLOW_UP_MCP_PAUSED"
    }

    override suspend fun followUpTurnCount(threadId: String): Int = state.value.events.count { it.isFollowUpTurnOf(threadId) }

    override fun followUpTurnsFlow(threadId: String): Flow<List<AgentFollowUpTurn>> =
        events.map { list -> list.filter { it.isFollowUpTurnOf(threadId) }.map { it.detail } }
            .distinctUntilChanged()
            .map(::decodeFollowUpTurns)

    override suspend fun stageFollowUp(
        previous: AgentThread,
        next: AgentThread,
        turn: AgentFollowUpTurn,
    ): Boolean = transactionMutex.withLock {
        val threadId = previous.id
        if (threadId != next.id || turn.number <= 0) return@withLock false
        val current = state.value
        if (current.threads.singleOrNull { it.id == threadId } != previous) return@withLock false
        if (current.events.count { it.isFollowUpTurnOf(threadId) } != turn.number - 1) return@withLock false
        val event = turn.toEvent(threadId)
        if (current.events.any { it.id == event.id }) return@withLock false
        state.value = ThreadEvents(
            threads = current.threads.map { if (it.id == threadId) next else it },
            events = current.events + event,
        )
        true
    }

    override suspend fun rollbackFollowUp(
        previous: AgentThread,
        next: AgentThread,
        turn: AgentFollowUpTurn,
    ) = transactionMutex.withLock {
        val threadId = next.id
        if (previous.id != threadId) return@withLock
        val current = state.value
        if (current.threads.singleOrNull { it.id == threadId } != next) return@withLock
        if (current.events.count { it.isFollowUpTurnOf(threadId) } != turn.number) return@withLock
        val eventId = followUpTurnEventId(threadId, turn.number)
        val detail = followUpTurnJson.encodeToString(turn)
        val remaining = current.events.filterNot {
            it.isFollowUpTurnOf(threadId) && it.id == eventId && it.detail == detail
        }
        if (remaining.size == current.events.size) return@withLock
        state.value = ThreadEvents(
            threads = current.threads.map { if (it.id == threadId) previous else it },
            events = remaining,
        )
    }

    override suspend fun followUpCheckpoint(threadId: String, checkpointId: String): String? =
        state.value.events.firstOrNull {
            it.threadId == threadId && it.type == AGENT_EVENT_TYPE_RESUME_CHECKPOINT && it.id == checkpointId
        }?.detail
}

private val followUpTurnJson = Json { ignoreUnknownKeys = true }

private fun AgentFollowUpTurn.toEvent(threadId: String) = AgentEvent(
    id = followUpTurnEventId(threadId, number),
    threadId = threadId,
    type = AGENT_EVENT_TYPE_FOLLOW_UP_TURN,
    detail = followUpTurnJson.encodeToString(this),
)

private fun AgentEvent.isFollowUpTurnOf(threadId: String): Boolean =
    this.threadId == threadId && type == AGENT_EVENT_TYPE_FOLLOW_UP_TURN

private fun decodeFollowUpTurns(details: List<String>): List<AgentFollowUpTurn> =
    details.mapNotNull { runCatching { followUpTurnJson.decodeFromString<AgentFollowUpTurn>(it) }.getOrNull() }
        .sortedBy { it.number }

private fun AgentEvent.toEntity() = AgentEventEntity(
    id = id,
    threadId = threadId,
    type = type,
    detail = detail,
    createdAt = createdAt.toEpochMilli(),
)

private fun AgentThread.toEntity() = AgentThreadEntity(
    id = id,
    conversationId = conversationId,
    parentMessageNodeId = parentMessageNodeId,
    task = task,
    role = role.name,
    modelId = modelId,
    workspaceId = workspaceId,
    contextSummary = contextSummary,
    status = status.name,
    reportJson = reportJson,
    error = error,
    finishReason = finishReason,
    truncated = truncated,
    resumeCount = resumeCount,
    writablePaths = encodeWritablePaths(writablePaths),
    activeModelId = activeModelId,
    createdAt = createdAt.toEpochMilli(),
    startedAt = startedAt?.toEpochMilli(),
    finishedAt = finishedAt?.toEpochMilli(),
)

private fun AgentObservedRow.model(): AgentThread {
    val parts = cursor.orEmpty().split(':', limit = 3)
    val turn = parts.firstOrNull()?.toIntOrNull() ?: 0
    val from = parts.getOrNull(1)?.let { name -> AgentThreadStatus.entries.firstOrNull { it.name == name } }
    return entry.toModel().copy(observedTurn = turn, collectedFrom = from.takeIf { entry.status == "CLOSED" },
        imageIds = pictures?.substringBefore('|')?.takeIf { it.isNotBlank() }?.split(',').orEmpty(),
        imageScope = pictures?.takeIf { '|' in it }?.substringAfter('|')?.let { if (it.isEmpty()) emptyList() else it.split(',') },
        fileOrigin = parts.getOrNull(2)?.takeIf { it.isNotBlank() })
}

private fun AgentThreadEntity.toModel() = AgentThread(
    id = id,
    conversationId = conversationId,
    parentMessageNodeId = parentMessageNodeId,
    task = task,
    role = runCatching { AgentRole.valueOf(role) }.getOrDefault(AgentRole.DEFAULT),
    modelId = modelId,
    workspaceId = workspaceId,
    contextSummary = contextSummary,
    status = runCatching { AgentThreadStatus.valueOf(status) }.getOrDefault(AgentThreadStatus.INTERRUPTED),
    reportJson = reportJson,
    error = error,
    finishReason = finishReason,
    truncated = truncated,
    resumeCount = resumeCount,
    writablePaths = decodeWritablePaths(writablePaths),
    activeModelId = activeModelId,
    createdAt = Instant.ofEpochMilli(createdAt),
    startedAt = startedAt?.let { Instant.ofEpochMilli(it) },
    finishedAt = finishedAt?.let { Instant.ofEpochMilli(it) },
)

/**
 * v236：白名单编解码（换行分隔）。
 *
 * 路径里不会有换行，所以这是无歧义的；空列表存空串而不是 null，
 * 与迁移的 DEFAULT '' 保持一致，避免出现「null 和空串两种空」的歧义。
 */
internal fun encodeWritablePaths(paths: List<String>): String =
    paths.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

internal fun decodeWritablePaths(raw: String?): List<String> =
    raw?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
