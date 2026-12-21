package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

/** 会话的持久化，由 ChatService 实现 */
interface ConversationStore {
    /**
     * 落库前对会话的补全（比如把助手配置固定到会话上），结果同样写回内存。
     * 返回的变换在最新状态上原子执行，不能挂起。
     */
    suspend fun prepareWrite(): (Conversation) -> Conversation

    /** [previous] 是上次落库或加载时的状态，从未落库的新会话为 null */
    suspend fun write(previous: Conversation?, current: Conversation)
}

/**
 * 一个会话在内存中的状态，加载之后它就是唯一的权威：所有修改都在最新状态上做变换，
 * 落库时写入内存此刻的内容，不接受外部传入的整份快照，数据库里的旧版本也不会再读回来覆盖内存。
 */
class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
) {
    // 会话状态
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<Conversation> = _state.asStateFlow()
    private val initializationMutex = Mutex()
    private val writeMutex = Mutex()

    @Volatile
    var isInitialized = false
        private set

    // 上次落库、加载或新建时的状态，内存还是这个实例就说明没有要落库的修改；只在 writeMutex 内修改
    private var lastWritten: Conversation = initial

    // v1075: newConversation is a transient UI hint and may outlive the initial INSERT.
    // A replacement or a successful write closes this one-shot draft path permanently.
    @Volatile private var firstPresetWrite = false
    internal fun markReplyStored() { firstPresetWrite = false }

    @Volatile
    var existsInDatabase = false
        private set

    // 每次 [replace] 加一：跨挂起点的操作据此发现会话已经被删除或整条换掉，不再把结果写进去
    @Volatile
    var incarnation = 0
        private set

    val inbox = ConversationInbox()

    /**
     * 页面切换和 SSE 重连只加载一次。[load] 返回 null 表示数据库里没有这个会话，改用 [create] 新建。
     * 加载完成前会话不接受修改，所以不会出现加载结果覆盖新内容的情况。
     */
    suspend fun initialize(
        load: suspend () -> Conversation?,
        create: suspend () -> Conversation = { throw IllegalStateException("Conversation $id not found") },
    ) {
        initializationMutex.withLock {
            if (isInitialized) return
            val loaded = load()
            val conversation = loaded ?: create()
            require(conversation.id == id)
            writeMutex.withLock {
                lastWritten = conversation
                existsInDatabase = loaded != null
                firstPresetWrite = conversation.newConversation
            }
            synchronized(this) {
                _state.value = conversation
                isInitialized = true
            }
        }
    }

    /** 在最新状态上修改会话，只改内存；需要落库时之后调用 [flush] */
    fun update(transform: (Conversation) -> Conversation): Conversation = checkNotNull(tryUpdate(transform))

    /** 同 [update]，[transform] 返回 null 表示没什么可改的，这时不修改并返回 null */
    @Synchronized
    fun tryUpdate(transform: (Conversation) -> Conversation?): Conversation? {
        check(isInitialized) { "Conversation $id is not loaded yet" }
        val updated = transform(_state.value) ?: return null
        require(updated.id == id)
        _state.value = updated
        return updated
    }

    /**
     * 把内存此刻的状态落库。落库串行执行，每次都读取最新状态，后执行的一定带着更新的内容；
     * 和上次落库相比没有修改，或者是还没内容的新会话时不写。
     */
    suspend fun flush(): Conversation {
        if (!isInitialized) return state.value
        return writeMutex.withLock {
            val latest = state.value
            if (latest === lastWritten) return@withLock latest
            // 还没内容的新会话不落库，也不能提前固定配置：会话开始前聊天页的修改要写回助手
            if (!existsInDatabase && latest.title.isBlank() && latest.messageNodes.isEmpty()) {
                return@withLock latest
            }
            val current = update(store.prepareWrite())
            store.write(previous = lastWritten.takeIf { existsInDatabase }, current = current)
            lastWritten = current
            existsInDatabase = true
            markReplyStored()
            current
        }
    }

    // v1075：进度写入也走同一把锁。只存最新内存，不把写入前抓的会话重新推给界面。
    // 普通生成的用户消息已经存过；这里永远是更新，不能把已删对话当成新对话插回。
    @Volatile internal var streamingReply: StreamingReply? = null
    @Volatile internal var generationRevision: Long = 0L
        private set

    internal suspend fun persistReply(
        expectedIncarnation: Int,
        settle: Boolean = false,
        allowed: suspend () -> Boolean,
    ) = writeMutex.withLock {
        do {
            if (!isInitialized || incarnation != expectedIncarnation || !allowed()) return@withLock
            if (state.value === lastWritten && existsInDatabase) return@withLock
            // Apply the same conversation-binding and model snapshot rules as flush(), to the live state.
            val current = update(store.prepareWrite())
            store.write(previous = lastWritten, current = current)
            lastWritten = current
            existsInDatabase = true
            markReplyStored()
            // Only the final barrier catches concurrent changes immediately. The progress writer coalesces.
        } while (settle && state.value !== lastWritten)
    }

    // Only the short insert/delete commits share this gate. A slow model must not block user edits.
    private val smartCommitMutex = Mutex()
    internal suspend fun <T> smartCommit(action: suspend () -> T): T = smartCommitMutex.withLock { action() }

    // v1076: never remove attachments before the history change has actually been saved.
    internal suspend fun commitSmartDelete(
        action: SmartDeletePlan,
        allowed: suspend () -> Boolean,
        checkFiles: (Conversation, Conversation) -> Unit,
    ) = smartCommit {
        val revision = incarnation
        writeMutex.withLock {
            check(isInitialized && existsInDatabase && revision == incarnation && allowed())
            val prepare = store.prepareWrite()
            val before = state.value
            check(incarnation == revision && getJob() == null)
            val changed = before.applySmartDelete(action)?.let(prepare) ?: error("对话内容已变化，请重新选择。")
            withContext(NonCancellable) {
                // Nothing is published on a write failure. A concurrent option/branch change must survive.
                store.write(lastWritten, changed)
                lastWritten = changed
                markReplyStored()
                val latest = update { live ->
                    if (live === before) changed else {
                        val removed = action.dependent.toSet() + action.target.id
                        val kept = live.messageNodes.mapNotNull { n ->
                            val versions = n.messages.filterNot { it.id in removed }
                            when {
                                versions.isEmpty() -> null
                                versions.size == n.messages.size -> n
                                else -> n.copy(messages=versions, selectIndex=versions.indexOfFirst { it.id == n.currentMessage.id }
                                    .takeIf { it >= 0 } ?: n.selectIndex.coerceAtMost(versions.lastIndex))
                            }
                        }
                        prepare(live.copy(messageNodes=kept))
                    }
                }
                checkFiles(latest, before)
            }
        }
    }

    // v1075: a preset answer can be regenerated before any send. Only an explicit action on
    // a fresh draft can create a row; the background progress writer above can never insert.
    internal suspend fun preparePresetReply(missing: suspend () -> Boolean) {
        if (!firstPresetWrite) return
        val revision = incarnation
        writeMutex.withLock {
            if (!isInitialized || incarnation != revision || !firstPresetWrite) return@withLock
            if (!missing()) { markReplyStored(); return@withLock }
            if (!firstPresetWrite) return@withLock
            if (state.value.messageNodes.isEmpty() && state.value.title.isBlank()) return@withLock
            val current = update(store.prepareWrite())
            store.write(previous = null, current = current)
            lastWritten = current
            existsInDatabase = true
            markReplyStored()
        }
    }

    // Apply only the requested edit to the live nodes, before looking up the database. Never
    // install the pre-suspension conversation again, even when a new stream arrived meanwhile.
    internal suspend fun changeReplyHistory(
        allowed: suspend () -> Boolean,
        checkFiles: (Conversation, Conversation) -> Unit,
        change: (Conversation) -> Conversation?,
    ): Boolean {
        val revision = incarnation
        var before: Conversation? = null
        val after = tryUpdate { current ->
            if (incarnation != revision) return@tryUpdate null
            before = current
            change(current)
        } ?: return false
        checkFiles(after, checkNotNull(before))
        persistReply(revision, allowed = allowed)
        return true
    }

    /**
     * 只修改还没落库的新会话，只改内存，首次落库时一并写入；会话已经落库时不修改，返回 false。
     * 在 [flush] 的锁内判断，不会和首次落库交错
     */
    internal suspend fun updateDraft(transform: (Conversation) -> Conversation): Boolean {
        return writeMutex.withLock {
            if (existsInDatabase) return@withLock false
            update(transform)
            true
        }
    }

    /**
     * 只更新部分列的元数据：改内存，再按列落库，不重写消息节点。
     * 修改和落库都在 [flush] 的锁内进行，落库的先后与内存修改的先后一致。
     *
     * @param expectedIncarnation 跨挂起点的操作在开始时记下的 [incarnation]。[replace] 在同一把锁内递增它，
     * 所以在锁内比较才可靠：会话在这期间被删除或整条换掉时不写入，返回 false
     */
    internal suspend fun updateMetadata(
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
        expectedIncarnation: Int = incarnation,
    ): Boolean {
        return writeMutex.withLock {
            if (incarnation != expectedIncarnation) return@withLock false
            val (before, updated) = synchronized(this) {
                val before = _state.value
                before to update(transform)
            }
            persist(updated)
            // 改之前内存和数据库一致，按列写完两边又一致了，回收时不必整份重写；
            // 之后如果又有别的修改，内存已经不是 updated 这个实例，仍然算作没落库
            if (existsInDatabase && lastWritten === before) lastWritten = updated
            true
        }
    }

    /**
     * 整条替换会话（删除、撤销删除）：先停止并等待所有任务，在锁内改写数据库，再把内存换成与之一致的状态。
     * 页面和 SSE 仍然持有同一个会话对象，直接看到新状态，引用计数也不受影响。
     *
     * @param write 改写数据库；参数是替换前的内存状态，会话还没加载时为 null
     */
    internal suspend fun replace(
        conversation: Conversation,
        existsInDatabase: Boolean,
        stopTimeoutMillis: Long? = null,
        write: suspend (previous: Conversation?) -> Unit,
    ) {
        require(conversation.id == id)
        if (stopTimeoutMillis == null) {
            cancelJobs().forEach { it.join() }
        } else {
            val stopped = kotlinx.coroutines.withTimeoutOrNull(stopTimeoutMillis) {
                cancelJobs().forEach { it.join() }
                true
            } ?: false
            check(stopped) { "Could not stop the conversation; nothing deleted" }
        }
        // 正在进行的加载结束后才替换，否则加载结果会盖掉替换后的状态
        initializationMutex.withLock {
            writeMutex.withLock {
                write(state.value.takeIf { isInitialized })
                synchronized(this) {
                    _state.value = conversation
                    isInitialized = true
                    incarnation++
                    streamingReply = null
                    markReplyStored()
                }
                lastWritten = conversation
                this.existsInDatabase = existsInDatabase
            }
        }
        processingStatus.value = null
        replyMessageId.value = null
        generationStartedAt.value = null
    }

    // 失败和取消也必须保存已收到的内容，且保存完成前不能释放生成任务。
    suspend fun finishGeneration(): Conversation = withContext(NonCancellable) {
        update { current ->
            current.copy(
                messageNodes = current.messageNodes.map { node ->
                    node.copy(messages = node.messages.map { it.finishReasoning() })
                },
                updateAt = Instant.now(),
            )
        }
        flush()
    }

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    var submittingMessage: QueuedMessage? = null
        internal set

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)

    // 最近一轮正在写的助手消息，这一轮还没有输出时为空。重新生成较早的消息时它不在会话末尾，
    // 生成期间那个节点还可能被切到别的分支，只能按 id 找
    val replyMessageId = MutableStateFlow<Uuid?>(null)

    // 最近一次生成任务开始的时间，用来认出这一轮报的错。在任务启动前同步记下，任务里报的错不会早于它
    val generationStartedAt = MutableStateFlow<Long?>(null)

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    private val activeJobs = mutableSetOf<Job>()
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    val isGenerating: Boolean get() = _generationJob.value?.isActive == true

    // 任务槽里的任务在做什么；槽空着时是 null。界面靠它区分生成回复和压缩上下文
    private val _activity = MutableStateFlow<SessionActivity?>(null)
    val activity: StateFlow<SessionActivity?> = _activity.asStateFlow()

    /**
     * 能否自动开始下一轮（收件箱派发、自动压缩）：任务槽空着，且这一轮没有在等工具审批。
     * 压缩也占任务槽，所以压缩期间同样不会开始。
     */
    val canStartNextTurn: Boolean
        get() = _generationJob.value == null && !state.value.isAwaitingToolApproval

    // v1077: a failed provider request is not a saved checkpoint.
    internal val compressionFailures = CompressionFailures()
    // 已成功中途压缩或已提交回复结束后的最后一次检查。
    @Volatile
    var autoCompressedReplyId: Uuid? = null
    @Volatile internal var midTurnSummaryRevision: Long? = null
    internal val compressionSlot = Mutex()
    @Volatile internal var approvalJob: Pair<Job, ApprovalReply>? = null
    @Volatile internal var finishedRetry: FinishedRetry? = null
    @Volatile internal var retryQuestion: FinishedRetry? = null

    val isInUse: Boolean
        get() = refCount.get() > 0 || _generationJob.value != null ||
            inbox.state.value.items.isNotEmpty()

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    internal fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
    }

    internal fun release(): Int = refCount.decrementAndGet().also {
        if (it <= 0) scheduleIdleCheck()
    }

    @Synchronized
    fun setJob(job: Job?, cancelPrevious: Boolean = true, activity: SessionActivity = SessionActivity.Generating) {
        val previous = _generationJob.value
        if (cancelPrevious && approvalJob?.first !== job) approvalJob = null
        // cancelPrevious=false is the continuation of a pending approval, not a new send.
        val prior = retryQuestion ?: finishedRetry
        retryQuestion = prior?.takeIf {
            !cancelPrevious && job != null && it.generation == generationRevision &&
                it.matches(state.value, incarnation) && state.value.isAwaitingToolApproval
        }?.copy(generation = generationRevision + 1)
        finishedRetry = null
        if (job != null) {
            generationRevision++
            generationStartedAt.value = System.currentTimeMillis()
        }
        // 先于任务槽更新，界面看到新任务时类型已经对了
        _activity.value = activity.takeIf { job != null }
        _generationJob.value = job
        if (cancelPrevious) previous?.cancel()
        if (job != null) activeJobs.add(job)
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                if (approvalJob?.first === job) approvalJob = null
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (!cancelPrevious && cause is CancellationException) previous?.cancel()
                // A replaced job must not clear or advance its successor.
                if (_generationJob.compareAndSet(job, null)) {
                    _activity.value = null
                    onGenerationFinished(id, cause)
                    if (refCount.get() <= 0) scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    fun getJob(): Job? = _generationJob.value

    /** 占着任务槽的任务中途换了在做的事（生成回复的中途压缩上下文）；槽空着时不改 */
    @Synchronized
    fun setActivity(activity: SessionActivity) {
        if (_generationJob.value != null) _activity.value = activity
    }

    @Synchronized
    fun cancelJobs(): List<Job> = activeJobs.toList().also { jobs ->
        // Cancel waiters first so a predecessor finishing cannot start the next approval.
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating) {
                // 回收前把只改了内存的内容落库；落库失败就留在内存里，等下次释放引用或生成结束时再检查。
                // 还没落过库的会话不在这里新建：只打开过、没发过消息的新会话不该留下记录
                try {
                    if (existsInDatabase) flush()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to persist conversation $id before eviction", e)
                    return@launch
                }
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        _generationJob.value = null
        cancelJobs()
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}

/** Serialize approval saves without cancelling earlier decisions; stopping cancels the whole chain. */
/** 会话任务槽里的任务类型 */
enum class SessionActivity {
    /** 生成回复：发送、重新生成、审批后继续 */
    Generating,

    /** 压缩上下文：手动或自动 */
    Compressing,
}

internal suspend fun afterPreviousGeneration(previous: Job?, block: suspend () -> Unit) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        previous?.cancel()
        withContext(NonCancellable) { previous?.join() }
        throw e
    }
}
