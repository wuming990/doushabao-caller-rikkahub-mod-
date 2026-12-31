package me.rerere.rikkahub.service

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.datastore.SettingsStore
import kotlin.uuid.Uuid

/** 悬浮窗要显示的会话，[expanded] 为 true 时展开成面板 */
data class FloatingChatWindow(
    val conversationId: Uuid,
    val expanded: Boolean,
    val retained: Set<Uuid> = emptySet(),
)

/**
 * 决定后台悬浮窗显示哪个会话、是否展开，不涉及窗口本身。
 *
 * 只在开关打开、应用在后台时工作：切到后台时正在生成的会话，以及之后开始生成的会话成为目标；
 * 生成结束后继续显示，方便直接回复推进，用户关掉后等下一个开始生成的会话。
 * 用了 Phone Use 的一轮结束时自动展开成面板。
 * 回到前台时全部重置，在应用里看着生成完的会话，切到后台不会再弹出来。
 */
class ChatFloatingTracker(
    appScope: AppScope,
    lazyChatService: Lazy<ChatService>,
    settingsStore: SettingsStore,
    private val phoneUseManager: PhoneUseManager,
) {
    // 只在后台用到，进程启动时不急着创建 ChatService
    private val chatService by lazyChatService

    // 启动时当作在前台：没有界面时启动的进程也没有用户在等的生成
    private val isForeground = MutableStateFlow(true)
    private val actions = MutableSharedFlow<Action>(extraBufferCapacity = 8)

    val window: StateFlow<FloatingChatWindow?> = combine(
        settingsStore.settingsFlow.map { it.displaySetting.enableFloatingChatWindow },
        isForeground,
    ) { enabled, foreground -> enabled && !foreground }
        .distinctUntilChanged()
        .flatMapLatest { active -> if (active) trackInBackground() else flowOf(null) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    init {
        appScope.launch {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> isForeground.value = true
                        Lifecycle.Event.ON_STOP -> isForeground.value = false
                        else -> {}
                    }
                }
            )
        }
        // 持有目标会话的引用，悬浮窗显示期间会话不会因为没有页面打开而被回收；换会话或不再显示时释放
        appScope.launch {
            // v1084：暂时被操控小窗盖住的待处理面板也要保持原会话，切换先接后放。
            var held = emptySet<Uuid>()
            try {
                window.map { state -> state?.let { it.retained + it.conversationId }.orEmpty() }
                    .distinctUntilChanged().collect { desired ->
                        (desired - held).forEach { chatService.addConversationReference(it) }
                        (held - desired).forEach { chatService.removeConversationReference(it) }
                        held = desired
                    }
            } finally {
                held.forEach { chatService.removeConversationReference(it) }
            }
        }
    }

    fun expand() {
        actions.tryEmit(Action.Expand)
    }

    fun collapse() {
        actions.tryEmit(Action.Collapse)
    }

    /** 关掉悬浮窗，等下一个开始生成的会话 */
    fun dismiss() {
        actions.tryEmit(Action.Dismiss)
    }

    // 每次切到后台从头开始，这时已经在生成的会话也算刚开始
    private fun trackInBackground(): Flow<FloatingChatWindow?> =
        merge(chatService.getConversationJobs().flatMapLatest { jobs ->
            // v1084：并行时手机工具也可能在另一会话稍后才开始。只监听正在运行的会话，
            // 用布尔变化触发重选，正文逐字更新不切换小窗。单会话无须额外订阅。
            val running = jobs.keys
            val states = if (running.size < 2) flowOf(Action.JobsChanged(running)) else {
                combine(running.map { id ->
                    combine(chatService.getConversationFlow(id), chatService.getReplyMessageIdFlow(id)) { c, reply ->
                        if (reply != null && c.messageNodes.asReversed().any { node ->
                            node.messages.any { it.id == reply && it.getTools().any { tool -> tool.toolName == PHONE_USE_TOOL_NAME } }
                        }) id else null
                    }.distinctUntilChanged()
                }) { phones -> Action.JobsChanged(running, phones.filterNotNull().toSet()) }
            }
            combine(states, phoneUseManager.operatorJob) { state, owner ->
                state.copy(operator = phoneOperator(jobs, owner))
            }.distinctUntilChanged()
        }, actions)
            .scan(TrackingState()) { state, action -> state.reduce(action, ::usedPhoneUse) }
            .map { it.window }

    // 生成结束时本轮的回复还留着，下一轮开始才清掉
    private fun usedPhoneUse(conversationId: Uuid): Boolean {
        val replyId = chatService.getReplyMessageIdFlow(conversationId).value ?: return false
        return chatService.getConversationFlow(conversationId).value.messageNodes.any { node ->
            node.messages.any { message ->
                message.id == replyId && message.getTools().any { it.toolName == PHONE_USE_TOOL_NAME }
            }
        }
    }

    internal sealed interface Action {
        data class JobsChanged(
            val running: Set<Uuid>, val phones: Set<Uuid>? = null, val operator: Uuid? = null,
        ) : Action
        data object Expand : Action
        data object Collapse : Action
        data object Dismiss : Action
    }

    // 状态转移是纯函数，单测直接覆盖
    internal data class TrackingState(
        val running: Set<Uuid> = emptySet(),
        val target: Uuid? = null,
        val expanded: Boolean = false,
        val dismissed: Set<Uuid> = emptySet(),
        val watched: Set<Uuid> = emptySet(),
        val panels: List<Uuid> = emptyList(),
    ) {
        val window: FloatingChatWindow? get() = target?.let {
            FloatingChatWindow(it, expanded, (watched + panels) - it)
        }

        /**
         * [expandWhenFinished] 决定目标会话这一轮结束时要不要自动展开面板。
         * Phone Use 的轮次停下来（做完、出错、等审批或等回答）时用户正看着别的应用，结果或要处理的事直接展开给他看；
         * 普通聊天不展开，切出去做别的事时不被打断。
         */
        fun reduce(action: Action, expandWhenFinished: (Uuid) -> Boolean = { false }): TrackingState = when (action) {
            is Action.JobsChanged -> {
                // 同时开始的会话任取一个
                val started = (action.running - running).lastOrNull()
                val hidden = dismissed.intersect(action.running)
                val phones = (action.phones ?: action.running.filterTo(mutableSetOf(), expandWhenFinished)) - hidden
                val operator = action.operator?.takeIf { it in action.running && it !in hidden }
                // 真正操作的任务先显示，松手后先还原已停下的审批/结果。仅有历史调用的
                // A 不能抢走 B 的问题；B 重新开始、手动收起或关闭都清掉这次待还原记录。
                val finished = (watched + listOfNotNull(target)).filter {
                    it in running && it !in action.running && it !in dismissed && expandWhenFinished(it)
                }
                val restore = (panels.filterNot { it in action.running } + finished).distinct()
                val pending = restore.lastOrNull()
                val next = operator ?: finished.lastOrNull()
                    ?: started?.takeIf { phones.isEmpty() } ?: pending
                    ?: target?.takeIf { it in phones } ?: phones.lastOrNull() ?: started ?: target
                copy(
                    running = action.running,
                    target = next,
                    expanded = expanded || (pending != null && pending == next),
                    dismissed = hidden,
                    watched = (watched + phones + listOfNotNull(operator)).intersect(action.running) - hidden,
                    panels = restore,
                )
            }

            Action.Expand -> copy(expanded = target != null)
            Action.Collapse -> copy(expanded = false, panels = panels.filterNot { it == target })
            Action.Dismiss -> {
                val remaining = panels.filterNot { it == target }
                val live = watched.filterTo(linkedSetOf()) { it != target && it in running && it !in dismissed }
                // 最后一张结束面板关闭后仍可能有别的手机任务在写字，不经过 null 清空它的草稿。
                copy(
                    target = remaining.lastOrNull() ?: live.lastOrNull(), expanded = remaining.isNotEmpty(),
                    panels = remaining,
                    watched = live,
                    dismissed = if (target != null && target in running) dismissed + target else dismissed,
                )
            }
        }
    }
}

// v1084：锁的持有者是工具协程。沿向上关系找实际生成任务，不能按启动时间或历史工具猜。
internal fun phoneOperator(jobs: Map<Uuid, Job?>, holder: Job?): Uuid? {
    var job = holder
    while (job != null) {
        jobs.entries.firstOrNull { it.value === job }?.let { return it.key }
        job = job.parent
    }
    return null
}
