package me.rerere.rikkahub.ui.floating

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.generationPhase
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.phoneUseActionOf
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.phoneuse.PhoneWatchHost
import me.rerere.rikkahub.phoneuse.WatchOwner
import me.rerere.rikkahub.phoneuse.PhoneWatchWindow
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatFloatingTracker
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.ui.overlay.OverlayAnimation
import me.rerere.ui.overlay.OverlayDock
import me.rerere.ui.overlay.OverlayEdge
import me.rerere.ui.overlay.OverlayPlacement
import me.rerere.ui.overlay.OverlayWindow
import me.rerere.ui.overlay.canDrawOverlays
import me.rerere.ui.overlay.overlaySafeArea
import kotlin.uuid.Uuid

private const val TAG = "ChatFloatingWindows"
private val PANEL_TOP_OFFSET = 8.dp

private const val PREFS_NAME = "chat_floating_window"
private const val KEY_BUBBLE_EDGE = "bubble_edge"
private const val KEY_BUBBLE_BIAS = "bubble_bias"
private val DEFAULT_BUBBLE_DOCK = OverlayDock(OverlayEdge.Right, verticalBias = 0.4f)

/**
 * 把 [ChatFloatingTracker] 的结果显示成系统悬浮窗：收起时是贴边的小图标，展开是固定在顶部的面板。
 * 两个窗口共用这里汇总的一份 [FloatingChatUiState]。窗口只能在主线程操作，协程都跑在 AppScope 上。
 */
class ChatFloatingWindows(
    private val context: Application,
    private val appScope: AppScope,
    private val tracker: ChatFloatingTracker,
    private val phoneUseManager: PhoneUseManager,
    lazyChatService: Lazy<ChatService>,
) {
    private val chatService by lazyChatService
    private var bubble: OverlayWindow? = null
    private var panel: OverlayWindow? = null

    // 悬浮窗显示期间一直汇总，气泡和面板切换时直接拿到当前状态，不会先空一帧
    private val uiState: StateFlow<FloatingChatUiState?> = tracker.window
        .map { it?.conversationId }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else chatState(id) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    // 悬浮窗的 Context 不是 Activity，默认的 UriHandler 打开链接时缺少 NEW_TASK 会崩溃
    private val uriHandler = object : UriHandler {
        override fun openUri(uri: String) {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "openUri: no activity for $uri", e)
            }
        }
    }

    private var watch: PhoneWatchWindow? = null
    private var opened: Pair<Uuid, Uuid>? = null
    private var rendered: Boolean? = null
    private val drafts = FloatingDraft()

    init {
        phoneUseManager.beforePhoneAction = {
            withContext(Dispatchers.Main.immediate) {
                opened = null
                refresh()
            }
        }
        appScope.launch {
            // 这些都是刷新信号。每次只读最新值，不能让排队的展开/晚到的正文解除截图让位。
            merge(
                tracker.window.map { Unit }, uiState.map { Unit },
                phoneUseManager.acting.map { Unit }, phoneUseManager.controller.map { Unit },
            ).collect { refresh() }
        }
    }

    // v1084：保留原有输入、审批、停止及排队面板。专用窗不接管聊天或对话历史。
    private fun refresh() {
        val target = tracker.window.value
        drafts.forChat(target?.conversationId, target?.retained.orEmpty())
        val state = uiState.value?.takeIf { it.conversationId == target?.conversationId }
        val acting = phoneUseManager.acting.value
        val service = phoneUseManager.controller.value as? PhoneWatchHost
        val available = target != null && canDrawOverlays(context)
        val reply = state?.phoneReply
        val key = if (state != null && reply != null) state.conversationId to reply else null
        if (key != opened || !available || state?.generating != true) opened = null
        val wantsWatch = available && key != null && service != null && state != null &&
            state.useWatch(key.first) && (opened != key || acting)
        val next = if (wantsWatch) service.phoneWindow else null
        if (watch !== next) {
            watch?.hide()
            watch = next
        }
        if (next != null && state != null && key != null) {
            val job = state.phoneJob
            val visible = next.show(
                owner = WatchOwner(key.first, key.second, job),
                status = state.watchStatus(context),
                text = state.phoneText ?: state.preview,
                expand = {
                    if (isCurrent(state)) {
                        opened = key
                        tracker.expand()
                        refresh()
                    }
                },
                stop = {
                    appScope.launch {
                        if (isCurrent(state) && job != null && job.isActive &&
                            chatService.getGenerationJobStateFlow(key.first).first() === job && isCurrent(state)
                        ) chatService.stopGeneration(key.first)
                    }
                },
            )
            if (visible) {
                setOrdinary(null)
                return
            }
        }
        val waiting = state?.phoneReply != null && state.generating && state.pendingTools.isNotEmpty()
        setOrdinary(when {
            !available || acting -> null
            waiting || opened != null -> true
            else -> target.expanded
        })
    }

    private fun collapsePanel() {
        opened = null
        tracker.collapse()
        refresh()
    }

    private fun isCurrent(state: FloatingChatUiState): Boolean {
        return state.ownsControls(uiState.value, tracker.window.value?.conversationId)
    }

    private fun setOrdinary(expanded: Boolean?) {
        if (rendered == expanded) return
        if (expanded == null && rendered != null) yieldScreen()
        render(expanded)
        rendered = expanded
    }

    /**
     * Phone Use 截图或执行手势时让出屏幕：悬浮窗不能出现在截图里，也不能挡住落在它位置上的点击。
     * 不用带退场动画的 hide()：先让普通窗口透明且不接收触摸，再由 render(null) 立即撤窗，释放输入焦点。
     * 透明度要改窗口参数而不是 View：Android 12 起，触摸穿过不透明的悬浮窗落到别的应用上会被系统丢弃，
     * 系统看的是窗口的透明度。
     */
    private fun yieldScreen() {
        // 不把暂时让出屏幕写成用户手动收起，否则后续更新只能看到小球。
        listOfNotNull(bubble, panel).forEach { window ->
            window.alpha = 0f
            window.touchable = false
        }
    }

    private fun chatState(id: Uuid): Flow<FloatingChatUiState> {
        // 只显示这一轮的错误。开始时间要用启动任务时记下的，等这里观察到任务再取会晚于快速失败时报的错
        val error = combine(chatService.errors, chatService.getGenerationStartedAtFlow(id)) { errors, since ->
            since?.let { errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
        }
        val conversation = combine(chatService.getConversationFlow(id), chatService.getReplyMessageIdFlow(id), ::Pair)
        return combine(
            conversation,
            chatService.getGenerationJobStateFlow(id),
            chatService.getProcessingStatusFlow(id),
            chatService.getInboxFlow(id),
            error,
        ) { (conversation, replyMessageId), job, processingStatus, queue, error ->
            buildFloatingChatUiState(conversation, replyMessageId, job != null, processingStatus, queue, error)
                .let { if (it.phoneReply == null) it else it.copy(phoneJob = job) }
        }.flowOn(Dispatchers.Default)
    }

    private fun render(expanded: Boolean?) {
        // 后台弹不出权限申请页，没有权限就不显示
        if (expanded == null || !canDrawOverlays(context)) {
            bubble?.dispose()
            panel?.dispose()
            bubble = null
            panel = null
            return
        }
        val bubble = bubble ?: createBubble().also { bubble = it }
        if (expanded) {
            bubble.hide()
            (panel ?: createPanel().also { panel = it }).show()
        } else {
            panel?.hide()
            bubble.show()
        }
    }

    private fun createBubble(): OverlayWindow = OverlayWindow(
        context = context,
        placement = OverlayPlacement.EdgeDocked(
            margin = 8.dp,
            initial = loadBubbleDock(),
            onDockChanged = ::saveBubbleDock,
        ),
        animation = OverlayAnimation.Scale,
    ) {
        WindowContent { state -> ChatFloatingBubble(state = state, onClick = tracker::expand) }
    }

    private fun createPanel(): OverlayWindow = OverlayWindow(
        context = context,
        placement = OverlayPlacement.Top(offset = PANEL_TOP_OFFSET),
        animation = OverlayAnimation.Fade,
        // 面板里有输入框，窗口要能获得焦点才能弹键盘；收起时窗口不可见，不会抢走其他应用的焦点
        focusable = true,
        onBackPressed = {
            collapsePanel()
            true
        },
    ) {
        WindowContent { state ->
            val conversationId = state.conversationId
            ChatFloatingPanel(
                state = state,
                maxHeight = rememberPanelMaxHeight(),
                draft = drafts.forChat(conversationId, tracker.window.value?.retained.orEmpty()),
                onCollapse = ::collapsePanel,
                onDismiss = tracker::dismiss,
                onOpenConversation = { openConversation(conversationId) },
                onToolApproval = { toolCallId, approved ->
                    chatService.handleToolApproval(conversationId, toolCallId, approved)
                },
                onStop = { appScope.launch { chatService.stopGeneration(conversationId) } },
                onSend = { text -> chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text))) },
                onResumeQueue = { chatService.resumeInbox(conversationId) },
            )
        }
    }

    private fun loadBubbleDock(): OverlayDock {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val edge = prefs.getString(KEY_BUBBLE_EDGE, null)?.let { name -> OverlayEdge.entries.find { it.name == name } }
            ?: return DEFAULT_BUBBLE_DOCK
        return OverlayDock(edge, prefs.getFloat(KEY_BUBBLE_BIAS, DEFAULT_BUBBLE_DOCK.verticalBias))
    }

    private fun saveBubbleDock(dock: OverlayDock) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_BUBBLE_EDGE, dock.edge.name)
            putFloat(KEY_BUBBLE_BIAS, dock.verticalBias)
        }
    }

    // 窗口隐藏时生命周期退回 STARTED，只在显示时订阅，流式输出不会让隐藏的窗口跟着重组
    @Composable
    private fun WindowContent(content: @Composable (FloatingChatUiState) -> Unit) {
        val state by uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        RikkahubTheme {
            CompositionLocalProvider(LocalUriHandler provides uriHandler) {
                state?.takeIf { it.conversationId == tracker.window.value?.conversationId }?.let { content(it) }
            }
        }
    }

    // 面板窗口是 wrap_content，内容多了会伸出屏幕底部，按安全区里剩下的高度封顶
    @Composable
    private fun rememberPanelMaxHeight(): Dp {
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        return remember(configuration, density) {
            with(density) { overlaySafeArea(context).height().toDp() } - PANEL_TOP_OFFSET
        }
    }

    private fun openConversation(conversationId: Uuid) {
        // 有悬浮窗权限的应用允许从后台启动 Activity
        context.startActivity(
            conversationIntent(context, conversationId.toString()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/** [replyMessageId] 是本轮正在写的助手消息，这一轮还没有输出时为空 */
internal fun buildFloatingChatUiState(
    conversation: Conversation,
    replyMessageId: Uuid?,
    generating: Boolean,
    processingStatus: String?,
    queue: InboxState,
    error: ChatError?,
): FloatingChatUiState {
    // 不看末尾也不看节点选中的分支：重新生成较早的消息时，后面的节点还在，用户也可能切回了旧回复
    val reply = replyMessageId?.let { id ->
        conversation.messageNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } }
    }
    val phoneReply = reply?.takeIf { message ->
        message.parts.any { it is UIMessagePart.Tool && it.toolName == PHONE_USE_TOOL_NAME }
    }?.id
    val text = reply?.parts?.filterIsInstance<UIMessagePart.Text>()
        ?.lastOrNull { phoneReply == null || it.text.isNotBlank() }?.text?.trim().orEmpty()
    val reasoning = reply?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.lastOrNull()?.reasoning?.trim().orEmpty()
    return FloatingChatUiState(
        conversationId = conversation.id,
        title = conversation.title,
        generating = generating,
        processingStatus = processingStatus,
        phase = reply?.generationPhase() ?: GenerationPhase.Waiting,
        hasReply = reply != null,
        // 还没写正文时显示思考内容。按 Markdown 渲染，不能截断，切在代码块中间后面会整段错乱
        preview = text.ifEmpty { reasoning },
        previewIsReasoning = text.isEmpty(),
        // 和 ChatService 判断是否在等审批用同一个条件，否则快速回复会被审批挡住却看不到原因
        pendingTools = conversation.pendingToolCalls,
        queuedCount = queue.items.size,
        queuePaused = queue.paused,
        error = error,
        phoneReply = phoneReply,
        phoneText = if (phoneReply == null) null else reply.parts.asSequence()
            .filterIsInstance<UIMessagePart.Text>().map { it.text }.filter { it.isNotBlank() }
            .joinToString("\n\n").takeIf { it.isNotEmpty() },
    )
}

internal fun FloatingChatUiState.useWatch(target: Uuid): Boolean =
    conversationId == target && generating && phoneReply != null && pendingTools.isEmpty()

internal fun FloatingChatUiState.phoneAction(): String? = (phase as? GenerationPhase.RunningTool)
    ?.takeIf { it.toolName == PHONE_USE_TOOL_NAME }?.let { phoneUseActionOf(it.input) }

private fun FloatingChatUiState.watchStatus(context: Application): String = processingStatus ?: when (phase) {
    is GenerationPhase.RunningTool -> context.getString(R.string.notification_live_update_tool,
        phoneAction()?.let { action -> phoneWatchAction(context, action) } ?: phase.toolName)
    is GenerationPhase.Thinking -> context.getString(R.string.notification_live_update_thinking)
    is GenerationPhase.Writing -> context.getString(R.string.notification_live_update_writing)
    GenerationPhase.Waiting -> context.getString(R.string.notification_live_update_title)
}

private fun phoneWatchAction(context: Application, action: String): String = context.getString(when (action) {
    "tap" -> R.string.chat_message_tool_phone_use_tap
    "long_press" -> R.string.chat_message_tool_phone_use_long_press
    "find" -> R.string.chat_message_tool_phone_use_find
    "observe" -> R.string.chat_message_tool_phone_use_observe
    "screenshot" -> R.string.chat_message_tool_phone_use_screenshot
    "swipe", "scroll" -> R.string.chat_message_tool_phone_use_swipe
    "type" -> R.string.chat_message_tool_phone_use_type
    "open_app" -> R.string.chat_message_tool_phone_use_open_app
    "list_apps" -> R.string.chat_message_tool_phone_use_list_apps
    else -> R.string.assistant_page_local_tools_phone_use_title
})

internal fun FloatingChatUiState.ownsControls(current: FloatingChatUiState?, target: Uuid?): Boolean =
    conversationId == target && current?.conversationId == target && phoneReply != null &&
        current.phoneReply == phoneReply && phoneJob != null && current.phoneJob === phoneJob && current.generating

// Keep unsent drafts in the background window only, including temporarily interrupted phone panels.
internal class FloatingDraft {
    private val drafts = mutableMapOf<Uuid, androidx.compose.runtime.MutableState<String>>()
    private val empty = mutableStateOf("")

    fun forChat(id: Uuid?, retained: Set<Uuid> = emptySet()): androidx.compose.runtime.MutableState<String> {
        if (id == null) {
            drafts.clear()
            return empty
        }
        drafts.keys.removeAll { it != id && it !in retained }
        return drafts.getOrPut(id) { mutableStateOf("") }
    }
}
