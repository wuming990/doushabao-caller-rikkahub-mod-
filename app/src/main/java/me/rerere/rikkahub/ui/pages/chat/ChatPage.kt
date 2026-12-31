package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.ui.pages.home.isHomeTwoPane
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.datastore.ChatScrollMode
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import me.rerere.ui.components.RikkaConfirmDialog
import me.rerere.ui.toast.ToastType
import me.rerere.ui.toast.ToasterState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import me.rerere.rikkahub.data.codex.CODEX_VIDEO_BYTES
import me.rerere.rikkahub.data.codex.CodexVideoPick
import me.rerere.rikkahub.data.gemini.WebPhotoOrder
import me.rerere.rikkahub.data.gemini.WebPickerTarget
import me.rerere.rikkahub.data.gemini.WebAttachmentPick
import me.rerere.rikkahub.data.gemini.webPickRoute
import me.rerere.rikkahub.data.codex.videoDestinationAllowed
import me.rerere.rikkahub.data.codex.canUseCodexVideo
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Share04
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.hooks.AttachmentPending
import me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GroupChatConfig
import me.rerere.rikkahub.data.model.canForkFromCheckpoint
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.BackgroundShellStatus
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.GroupPickOutcome
import me.rerere.rikkahub.service.RoundTableTaskGuard
import me.rerere.rikkahub.service.approxConversationTokens
import me.rerere.rikkahub.service.buildContextUsageInfo
import me.rerere.rikkahub.service.reportedConversationTokens
import me.rerere.rikkahub.data.model.autoPlanFor
import me.rerere.rikkahub.service.SmartDeletePlan
import me.rerere.rikkahub.service.smartDeletePlan
import me.rerere.rikkahub.service.inlineUsage
import me.rerere.rikkahub.service.isSmartCard
import me.rerere.rikkahub.service.briefContextKey
import me.rerere.rikkahub.service.effectiveReplyTokens
import me.rerere.rikkahub.service.latestReplyTokens
import me.rerere.rikkahub.service.usesReplyWindow
import me.rerere.rikkahub.service.replyWindow
import me.rerere.rikkahub.service.containsBriefSource
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.ai.BackgroundTasksSheet
import me.rerere.rikkahub.service.ClassicBoundary
import me.rerere.rikkahub.service.ClassicTimeline
import me.rerere.rikkahub.ui.components.ai.ChatCompressionDialog
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.ChatTopBarCapsule
import me.rerere.rikkahub.ui.components.ai.ChatFileBrowserSheet
import me.rerere.rikkahub.ui.components.ai.ChatImageTarget
import me.rerere.rikkahub.ui.components.ai.ChatImageTargetDialog
import me.rerere.rikkahub.data.db.dao.ConversationTokenStats
import me.rerere.rikkahub.ui.components.ai.ConversationCost
import me.rerere.rikkahub.ui.components.ai.ConversationTokenStatsDialog
import me.rerere.rikkahub.ui.components.ai.ConversationTokenStatsLine
import me.rerere.rikkahub.ui.components.ai.FilesPicker
import me.rerere.rikkahub.ui.components.ai.SearchMode
import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.croppedJpegMime
import me.rerere.rikkahub.ui.components.ai.AttachmentPanelCloseGate
import me.rerere.rikkahub.ui.components.ai.useScopedCropLauncher
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.HeifImageCompat
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import java.io.File
import kotlin.uuid.Uuid

@Composable
fun ChatPage(
    id: Uuid,
    text: String?,
    files: List<Uri>,
    nodeId: Uuid? = null,
    // v224：从圆桌「查看过程」跳进来的过程对话，顶栏要给一个明确的返回按钮，
    // 用户原话：「需要保证可以正常回到主对话」。
    showBack: Boolean = false,
    submittedAfter: Uuid? = null,
    assistantId: Uuid? = null,
) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString(), assistantId?.toString())
        }
    )
    // v300：每次进入本对话页都检查一次「本对话上次用的模型」。
    // VM 在导航返回时会被复用、init 只跑一次，所以不能只靠 VM 初始化。
    LaunchedEffect(Unit) { vm.restoreRememberedModel() }
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    me.rerere.rikkahub.ui.pages.setting.components.AcpConversationPrompt(conversation.id.toString())
    val loadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    // v323：会话视角助手（官方 3.1 口径），搜索开关等会话配置以它为准
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    // v323：搜索开关改成对话级配置（官方 3.1 的会话模型）
    val enableWebSearch = conversation.config?.enableWebSearch ?: assistant.enableWebSearch
    val errors by vm.errors.collectAsStateWithLifecycle()

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current

    val imMode = navController.isImMode
    // Handle back press when drawer is open
    BackHandler(enabled = !imMode && drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // isOpen 要等展开动画结束才变，期间键盘和光标手柄会盖在抽屉上；targetValue 在动画开始时就变（#2439）
    val focusManager = LocalFocusManager.current
    LaunchedEffect(drawerState.targetValue, imMode) {
        if (!imMode && drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val inputState = vm.inputState

    // v1057: restored local drafts win over replayed share arguments, without replacing our attachment pipeline.
    val incomingToaster = LocalToaster.current
    val incomingScope: AppScope = koinInject()
    LaunchedEffect(vm, files, text) {
        vm.applyIncomingContent(files.isNotEmpty() || !text.isNullOrEmpty()) {
            text?.base64Decode()?.takeIf { it.isNotEmpty() }?.let(inputState::setMessageText)
            val destination = setting.getChatModelOf(conversation)
            startAttachCopy(files, incomingScope, filesManager, inputState, incomingToaster,
                webFileRoute = webPickRoute(destination?.findProvider(setting.providers),
                    !showBack && setting.groupChatConfigs[conversation.id]?.enabled != true,
                    assistant.customHeaders + destination?.customHeaders.orEmpty()))
        }
    }

    val chatListState = rememberLazyListState()
    var submittedAnchorUsed by rememberSaveable(id.toString(), submittedAfter?.toString()) { mutableStateOf(false) }
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (index >= 0) {
                    chatListState.scrollToItem(index)
                }
            } else if (submittedAfter == null) {
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    when {
        // v1061: never write a null folder to an existing conversation from the all-chats list.
        imMode -> {
            ChatPageContent(
                inputState = inputState,
                loadingJob = loadingJob,
                processingStatus = processingStatus,
                setting = setting,
                conversation = conversation,
                drawerState = drawerState,
                navController = navController,
                vm = vm,
                chatListState = chatListState,
                enableWebSearch = enableWebSearch,
                currentChatModel = currentChatModel,
                bigScreen = isHomeTwoPane(),
                errors = errors,
                onDismissError = { vm.dismissError(it) },
                onClearAllErrors = { vm.clearAllErrors() },
                showBack = showBack || !isHomeTwoPane(),
                processView = showBack,
                submittedAfter = submittedAfter?.takeUnless { submittedAnchorUsed },
                onSubmittedAnchorUsed = { submittedAnchorUsed = true },
            )
        }
        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting
                    )
                }
            ) {
                ChatPageContent(
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = true,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    showBack = showBack,
                    submittedAfter = submittedAfter?.takeUnless { submittedAnchorUsed },
                    onSubmittedAnchorUsed = { submittedAnchorUsed = true },
                )
            }
        }

        else -> {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting
                    )
                }
            ) {
                ChatPageContent(
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = false,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    showBack = showBack,
                    submittedAfter = submittedAfter?.takeUnless { submittedAnchorUsed },
                    onSubmittedAnchorUsed = { submittedAnchorUsed = true },
                )
            }
            BackHandler(drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
    }
}

@Composable
private fun ChatPageContent(
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    // v224：圆桌「查看过程」进来的过程对话，顶栏用返回箭头代替抽屉按钮
    showBack: Boolean = false,
    processView: Boolean = showBack,
    submittedAfter: Uuid? = null,
    onSubmittedAnchorUsed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    // v2.5.0 合并：语音模式入口与队列状态（官方）——本层作用域内定义
    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // v255：附件条的「添加 / 重试 / 移除」要在面板关闭后也能用，所以这一层也要拿到这两个依赖
    val filesManager: FilesManager = koinInject()
    val appScope: AppScope = koinInject()
    val sessionActivity by vm.sessionActivity.collectAsStateWithLifecycle()
    var previewMode by rememberSaveable { mutableStateOf(false) }
    val selectionState = rememberChatSelectionState()
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // 等用户选择分支从哪里开始的消息
    var forkingMessageId by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    val forkAt: (Uuid, Boolean) -> Unit = { messageId, fromLastCheckpoint ->
        scope.launch {
            val fork = try {
                vm.forkMessage(messageId, fromLastCheckpoint) { count ->
                    toaster.show("分支已创建，$count 个缺失的附件已标记。", type = ToastType.Warning)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                toaster.show(me.rerere.rikkahub.service.forkFailureText(failure), type = ToastType.Warning)
                return@launch
            }
            navigateToChatPage(navController, chatId = fork.id)
        }
    }
    var pendingSmartDelete by remember(conversation.id) { mutableStateOf<SmartDeletePlan?>(null) }
    val hazeState = rememberHazeState()
    // v323：官方 3.1 的会话视角助手 —— 模型/思考档/MCP/技能以会话配置为准。
    // 旧写法 setting.getCurrentAssistant() 是「全局当前助手」，bind 过 config 的会话里
    // 改一次思考档就会把会话选好的模型/MCP/技能覆盖成助手默认值。
    val assistant by vm.assistant.collectAsStateWithLifecycle()
        var showFilesSheet by remember { mutableStateOf(false) }
    // v213：圆桌座位状态；控制面板据此显示每个位置由谁负责、跑到哪一步
    val roundTableRun by vm.roundTableRun.collectAsStateWithLifecycle()
    // v313：群讨论状态（与圆桌并列、互不引用）
    val groupRun by vm.groupRun.collectAsStateWithLifecycle()
    var showGroupSettings by remember { mutableStateOf(false) }
    // v314：「我要插话」按钮的信号 —— 每自增一次，就把光标送进输入框一次
    var groupInterjectSignal by remember { mutableStateOf(0) }
    // v316：v315 那个「先弹框写题目」的确认框已撤 —— 用户拍板改走输入框
    // （能顺手加图片/文件）。开始讨论的入口见 GroupChatPanel 的 onContinue / onStartWithTopic。
    val groupConfig = setting.groupChatConfigs[conversation.id]
    // v1067: never start a paid discussion with an attachment meant for the local Codex reader.
    fun videoNotReady(discussion: Boolean = false): Boolean {
        if (!inputState.hasPendingRoutedVideo() && inputState.messageContent.none { it is UIMessagePart.Video }) return false
        val originalVideos = if (inputState.isEditing()) inputState.toDraft().editingParts.orEmpty()
            .filterIsInstance<UIMessagePart.Video>().map { it.url }.toSet() else emptySet()
        val parts = if (discussion || originalVideos.isEmpty()) inputState.messageContent else
            inputState.messageContent.filterNot { it is UIMessagePart.Video && it.url in originalVideos }
        val issue = when {
            inputState.hasPendingRoutedVideo() -> "视频还未就绪，请稍候或重试失败的附件"
            !parts.any { it is UIMessagePart.Video } -> return false
            !videoDestinationAllowed(parts, currentChatModel, currentChatModel?.findProvider(setting.providers), discussion) ->
                if (discussion) "所选视频仅用于普通聊天，已保留在输入框"
                else "当前渠道与所选视频不匹配，请切回原模型或重新选择视频"
            else -> return false
        }
        toaster.show(issue, type = ToastType.Warning)
        return true
    }
    val manualCompressionJob by vm.manualCompressionJob.collectAsStateWithLifecycle()
    val allowPosition = !processView && groupConfig?.enabled != true
    var keepRound by remember(conversation.id, allowPosition) { mutableStateOf<ClassicBoundary?>(null) }
    keepRound?.let { picked ->
        ChatCompressionDialog(
            conversation = conversation, assistant = assistant, settings = setting,
            initialBoundary = picked, runningCompressionJob = manualCompressionJob,
            onCompressContext = { prompt, source, custom -> vm.handleCompressContext(prompt, source, custom) },
            onCompressContextClassic = { prompt, keep, protect ->
                vm.handleCompressContextClassic(prompt, keep, protect, ClassicBoundary.count(conversation, keep))
            },
            onCompressAt = { prompt, cut, protect -> vm.handleCompressContextClassic(prompt, cut.keep, protect, cut) },
            onDismiss = { keepRound = null },
        )
    }
    var replyTarget by remember(conversation.id) { mutableStateOf<MessageNode?>(null) }
    val pendingBrief by vm.replyDraft.collectAsStateWithLifecycle()
    replyTarget?.let { chosen ->
        androidx.compose.runtime.key(conversation.id, chosen.id, chosen.currentMessage.id) {
            ReplyCompressionSheet(
                chosen, conversation, setting, vm, pendingBrief,
                busy = loadingJob != null || manualCompressionJob != null,
                close = { replyTarget = null },
            )
        }
    }
    // v314：成员是否够两个。删过模型之后配置还在、但讨论开不起来，面板要据此说清楚
    //（不然用户只会看到「点了没反应」—— 审查位 v314 抓的那类体验问题）。
    val groupMembersEnough = remember(groupConfig, setting.providers) {
        val config = groupConfig ?: return@remember false
        val existing = setting.providers
            .flatMap { provider -> provider.models }
            .map { it.id }
            .toSet()
        config.memberModelIds.count { it in existing } >= GroupChatConfig.MIN_MEMBERS
    }
    val agentThreads by vm.agentThreads.collectAsStateWithLifecycle()
    // v1023：只上移显示状态，不碰代理任务；换对话时默认收起。
    var agentPanelExpanded by remember(conversation.id) { mutableStateOf(false) }
    val agentPanelAvailable = setting.enableAgentTools && assistant.enableAgentTools &&
        visibleAgentThreads(agentThreads).isNotEmpty()
    // v1055：已收起的记录不放回活动面板；即使没有未关闭线程，历史入口仍独立可用。
    val closedThreads = remember(agentThreads) { closedAgentThreads(agentThreads) }
    val closedAgentCount = if (setting.enableAgentTools && assistant.enableAgentTools) closedThreads.size else 0
    var showClosedAgentTasks by remember(conversation.id, closedAgentCount > 0) { mutableStateOf(false) }
    // v1023：旧组件移出页面后会忘记展开态；保留这一点，清完/关闭后下批代理默认收起。
    LaunchedEffect(conversation.id, agentPanelAvailable) {
        if (!agentPanelAvailable) agentPanelExpanded = false
    }
    val onToggleGroupPanel: () -> Unit = {
        vm.updateSettings { current ->
            current.copy(
                displaySetting = current.displaySetting.copy(
                    groupPanelCollapsed = !current.displaySetting.groupPanelCollapsed
                )
            )
        }
    }
    // v209：圆桌确认框的待确认请求；非空时弹框。放在这一层，底部面板关掉也不会跟着消失。
    var roundTableRequest by remember { mutableStateOf<RoundTableConfirmRequest?>(null) }

    // 输入框上方常显的「当前上下文占用」。
    // 真实用量的读取很便宜，可以跟着对话实时更新；没有真实用量时才需要遍历全文估算，
    // 那条路径按消息节点数量做节流，避免流式输出过程中每收到一个字都把整段对话重算一遍。
    val auto = setting.autoPlanFor(assistant)
    val contextUsage = if (setting.displaySetting.showContextUsage) {
        val window = setting.replyWindow(conversation)
        val briefKey = remember(conversation.messageNodes) { conversation.currentMessages.briefContextKey() }
        val countTools = conversation.usesReplyWindow(auto.enabled && auto.localFirst)
        val reportedTokens = remember(conversation.messageNodes, window, countTools, auto.inPlace) {
            if (auto.inPlace) conversation.inlineUsage(window)?.toLong()
            else if (countTools) conversation.latestReplyTokens(window) else reportedConversationTokens(conversation)
        }
        val selectedVersions = if (countTools) conversation.messageNodes.map { it.currentMessage.id } else null
        val approxTokens = remember(conversation.id, conversation.messageNodes.size, reportedTokens == null, briefKey, selectedVersions,
            window, countTools, loadingJob == null, conversation.messageNodes.lastOrNull()?.currentMessage?.id) {
            if (reportedTokens != null) 0L else if (countTools) conversation.effectiveReplyTokens(window)
            else approxConversationTokens(conversation)
        }
        // 分母跟着「特殊模型」表走：当前模型单独设过就用它自己的值
        val triggerTokens = auto.limit(setting.getChatModelOf(conversation))
        remember(reportedTokens, approxTokens, auto.enabled, triggerTokens) {
            buildContextUsageInfo(
                assistant = assistant.copy(enableAutoCompress = auto.enabled),
                triggerTokens = triggerTokens,
                reportedTokens = reportedTokens,
                approxTokens = approxTokens,
            )
        }
    } else {
        null
    }

    val completionProviders = remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
        assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                )
            )
        }.orEmpty()
    }

    // 列表滚到标题栏下面时才显示胶囊背景，空页面或在顶部时按钮直接浮在背景上
    // 概览页有自己的列表，切过去后跟着它判断
    val previewListState = rememberLazyListState()
    val scrollingOn = setting.displaySetting.enableAutoScroll
    val chatScrollAnchor = remember(conversation.id, scrollingOn, setting.displaySetting.chatScrollMode) {
        ChatScrollAnchorState(followReply = !scrollingOn || setting.displaySetting.chatScrollMode == ChatScrollMode.FOLLOW_REPLY)
    }
    LaunchedEffect(chatScrollAnchor, submittedAfter, conversation.messageNodes) {
        val previous = submittedAfter ?: return@LaunchedEffect
        val newUser = routedUserAnchor(conversation.messageNodes, previous) ?: return@LaunchedEffect
        onSubmittedAnchorUsed()
        chatScrollAnchor.anchorTo(newUser)
    }
    val draftReady by vm.draftReady.collectAsStateWithLifecycle()
    val draftSaveFailed by vm.draftSaveFailed.collectAsStateWithLifecycle()
    val listScrolledUnderTopBar by remember(chatListState, previewListState) {
        derivedStateOf {
            if (previewMode) previewListState.canScrollBackward else chatListState.canScrollBackward
        }
    }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)

    BackHandler(previewMode) {
        previewMode = false
    }

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        AssistantBackground(setting = setting, modifier = Modifier.hazeSource(hazeState))
        Scaffold(
            topBar = {
                TopBar(
                    settings = setting,
                    conversation = conversation,
                    // v323：会话视角（否则切完模型顶栏还显示旧模型）
                    assistant = assistant,
                    currentChatModel = currentChatModel,
                    // v297：本对话 token 累计（顶栏小字，可在设置里关掉）
                    tokenStats = vm.conversationTokenStats.collectAsStateWithLifecycle().value,
                    // v301：按自填单价估算的花费（没填过价时为 null，弹窗里整行不出现）
                    tokenCost = vm.conversationTokenCost.collectAsStateWithLifecycle().value,
                    showTokenStats = setting.displaySetting.showConversationTokenStats,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
                    hazeState = hazeState,
                    showCapsuleBackground = listScrolledUnderTopBar,
                    onNewChat = {
                        navigateToChatPage(navController)
                    },
                    onShowOverview = {
                        selectionState.selecting = false
                        previewMode = true
                    },
                    onExport = {
                        // 跟消息上的分享一样进入多选，默认全选，用户可以再挑
                        previewMode = false
                        selectionState.start(conversation.messageNodes.map { it.id })
                    },
                    onDelete = {
                        showDeleteConfirm = true
                    },
                    onUpdateTitle = {
                        vm.updateTitle(it)
                    },
                    onBack = if (showBack) {
                        { navController.popBackStack() }
                    } else {
                        null
                    },
                )
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val backgroundTasks by vm.backgroundTasks.collectAsStateWithLifecycle()
                var showBackgroundTasks by remember { mutableStateOf(false) }
                if (showBackgroundTasks) {
                    BackgroundTasksSheet(
                        tasks = backgroundTasks,
                        onStop = vm::stopBackgroundTask,
                        onDismiss = { showBackgroundTasks = false },
                    )
                }
                Column {
                    // v218：独立子代理活动面板（与圆桌无关）
                    // v224：子代理总开关关掉后完全不显示，不再占着输入框上方的位置、
                    // 也不会挡住圆桌面板（用户原话：「不要散落在外面影响我启用圆桌模式」）。
                    if (setting.enableAgentTools) {
                        // v284：助手级分闸。总闸开着时，仍由当前助手自己决定要不要子代理
                        // （用户原话：「我需要这个助手开子代理，另外一个助手关闭都做不到」）。
                        // 外层这个 if 是 v224 的门禁（有测试按原文钉住），所以分闸套在里面。
                        if (assistant.enableAgentTools) {
                            val openAgentThreadChat: (String) -> Unit = { threadId ->
                                navController.navigate(Screen.AgentThreadChat(threadId, conversation.id.toString()))
                            }
                            AgentActivityPanel(
                                threads = agentThreads,
                                expanded = agentPanelExpanded,
                                onToggleExpanded = { agentPanelExpanded = !agentPanelExpanded },
                                onStop = { vm.stopAgent(it) },
                                onMerge = { vm.mergeAgentReport(it) },
                                onClose = { vm.closeAgent(it) },
                                onCloseFinished = { vm.closeFinishedAgents(it) },
                                onOpenThreadChat = openAgentThreadChat,
                            )
                            if (showClosedAgentTasks && closedAgentCount > 0) {
                                FinishedAgentTasksDialog(
                                    threads = closedThreads,
                                    onDismiss = { showClosedAgentTasks = false },
                                    onOpenThreadChat = { threadId ->
                                        showClosedAgentTasks = false
                                        openAgentThreadChat(threadId)
                                    },
                                )
                            }
                        }
                    }
                    // v213：圆桌进行中显示座位控制面板（停止/换模型/重试/跳过 + 缺席检查点）
                    RoundTableSeatPanel(
                        state = roundTableRun,
                        providers = setting.providers,
                        onCommand = { seatId, command ->
                            vm.controlRoundTableSeat(seatId, command)
                        },
                        onToggleInclude = { seatId, include ->
                            vm.setRoundTableSeatIncluded(seatId, include)
                        },
                        onGapDecision = { decision ->
                            vm.resolveRoundTableGap(decision)
                        },
                        // v224：直接进这个位置自己的对话看过程（原生聊天页，返回即回主对话）
                        onOpenSeatChat = { seatConversationId ->
                            navController.navigate(
                                Screen.Chat(
                                    id = seatConversationId,
                                    showBack = true,
                                )
                            )
                        },
                    )
                    // v313：群讨论面板。没建过群、也没在讨论时完全不渲染，普通对话看不到痕迹。
                    GroupChatPanel(
                        state = groupRun,
                        hasConfig = groupConfig != null,
                        // v315：暂停态（配置留着但不用）走单独分支，只给「重新启用」
                        paused = groupConfig?.enabled == false,
                        // v315：不再直接开跑 —— 先弹框让用户写「这次想讨论什么」
                        // v316 改口径（用户拍板 B）：不弹框，「直接开始」就是立刻开跑；
                        // 想写题目/配附件走下面的 onStartWithTopic（光标进输入框那条路）。
                        onContinue = { vm.startGroupDiscussion() },
                        // v316：写题目开始 —— 复用输入框，图片/文件都能带着一起发。
                        // 与「我要插话」同一条底层通道（tryGroupInterjection 会把消息原样
                        // 入库并在讨论停着时自动开批），所以这里只给焦点和一句人话提示。
                        onStartWithTopic = {
                            groupInterjectSignal += 1
                            toaster.show(
                                "在下面输入框写这次想讨论什么，可以加图片/文件，一发出去讨论就开始",
                                type = ToastType.Info,
                            )
                        },
                        onStop = { vm.stopGroupDiscussion() },
                        onSkipQuestion = { vm.skipGroupQuestion() },
                        // v314：把光标送进输入框 —— 用户直接打字就是「插话」。
                        // 这里只负责给焦点和一句人话提示，内容怎么进讨论由服务层决定。
                        onInterject = {
                            groupInterjectSignal += 1
                            toaster.show(
                                "在下面输入框打字发送就行，你这句话会进入讨论",
                                type = ToastType.Info,
                            )
                        },
                        onResumeGroup = { vm.setGroupEnabled(true) },
                        membersEnough = groupMembersEnough,
                        // v319：点名条要的成员名单（顺序与群里一致；模型已被删掉的自动跳过，
                        // 不留一个点不动的空按钮骗人）
                        memberNames = (groupConfig?.memberModelIds ?: emptyList()).mapNotNull { id ->
                            setting.findModelById(id)?.let { id to it.displayName }
                        },
                        onPickSpeaker = { id ->
                            // v319：每种结果各给一句人话，不留「点了没反应」（审查位 v319 抓的 P1）
                        // v320：新增「当场换人」这一种（还没出声就不该让用户等他说完）
                            when (vm.requestGroupSpeaker(id)) {
                                GroupPickOutcome.STARTED -> toaster.show(
                                    "已让他说，正在开口",
                                    type = ToastType.Info,
                                )
                                GroupPickOutcome.INTERRUPTED -> toaster.show(
                                    "已撤掉还没开口的这位，正在让他说",
                                    type = ToastType.Info,
                                )
                                GroupPickOutcome.QUEUED -> toaster.show(
                                    "已记下：这位已经开口了，等他说完就轮到他（不打断、不丢他写下的内容）",
                                    type = ToastType.Info,
                                )
                                // 没有启用中的群：服务层已在对话里贴了错误卡片，不再叠一条
                                GroupPickOutcome.NO_GROUP -> Unit
                            }
                        },
                        onOpenSettings = { showGroupSettings = true },
                        // v317：整块可折叠（用户：「这个太占空间了，给我做一个可以折叠起来的」）。
                        // 偏好存 DisplaySetting.groupPanelCollapsed —— 全局记住，换对话/重启都保持；
                        // 走设置 JSON，不动数据库（AppDatabase 必须停在 25）。
                        collapsed = setting.displaySetting.groupPanelCollapsed,
                        onToggleCollapsed = onToggleGroupPanel,
                        showCollapsedHeader = false,
                    )
                    // v1023：收起的两项共用一排小入口；只有一项也按内容收紧，不铺满底板。
                    CompactActivityBar(
                        agents = if (setting.enableAgentTools && assistant.enableAgentTools && !agentPanelExpanded) {
                            compactAgentActivitySummary(agentThreads)
                        } else null,
                        group = if (setting.displaySetting.groupPanelCollapsed) {
                            compactGroupActivitySummary(
                                state = groupRun,
                                hasConfig = groupConfig != null,
                                paused = groupConfig?.enabled == false,
                                membersEnough = groupMembersEnough,
                            )
                        } else null,
                        onExpandAgents = { agentPanelExpanded = true },
                        onExpandGroup = onToggleGroupPanel,
                        closedAgentCount = closedAgentCount,
                        onShowClosedAgentTasks = { showClosedAgentTasks = true },
                    )
                    // v1024：压缩在本对话后台继续，不盖住侧栏和新建对话入口。
                    ManualCompressionNotice(manualCompressionJob)
                    if (!processView) ForkCompressionNotice(vm.forkTransfers, navController, conversation.id, inputState, draftReady)
                    pendingBrief?.let { task ->
                        ReplyDraftBar(task, conversation, vm) { replyTarget = it }
                    }
                    if (draftSaveFailed) {
                        Text(stringResource(R.string.chat_private_draft_not_saved), style = MaterialTheme.typography.bodySmall)
                    }
                    if (!draftReady) {
                        if (draftSaveFailed) {
                            TextButton(onClick = vm::ensureInputReady) { Text(stringResource(R.string.chat_private_draft_retry)) }
                        } else Text(stringResource(R.string.chat_private_draft_loading), modifier = Modifier.padding(12.dp))
                    } else ChatInput(
                        onStartVoiceMode = if (
                            setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                            voiceState.phase == VoicePhase.Off
                        ) {
                            {
                                showFilesSheet = false
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                startVoiceMode()
                            }
                        } else null,
                        voiceState = voiceState,
                        onStopVoiceMode = vm.voiceSession::stop,
                        // v314：群面板「我要插话」按钮点了就把光标送进输入框
                        focusRequestSignal = groupInterjectSignal,
                        messageQueue = messageQueue,
                        onRemoveQueuedMessage = vm::removeQueuedMessage,
                        onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                        onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                        onResumeMessageQueue = vm::resumeMessageQueue,
                        runningBackgroundTasks = backgroundTasks.count { it.status == BackgroundShellStatus.RUNNING },
                        onShowBackgroundTasks = { showBackgroundTasks = true },
                        state = inputState,
                        loading = loadingJob != null,
                        settings = setting,
                        assistant = assistant,
                        chatModel = currentChatModel,
                        hazeState = hazeState,
                        completionProviders = completionProviders,
                        contextUsage = contextUsage,
                        onCancelClick = { vm.stopGeneration() },
                        onSendClick = {
                            if (currentChatModel == null) {
                                toaster.show("请先选择模型", type = ToastType.Error)
                                return@ChatInput
                            }
                            if (videoNotReady(groupConfig?.enabled == true || processView)) return@ChatInput
                            // v255/v323：附件还在处理中 / 有失败附件时不让发送。
                            // 官方 3.1 重做聊天页时丢了这个拦截，附件还在复制就能点发送。
                            if (inputState.hasPendingProcessing()) {
                                toaster.show("附件还在准备中，请稍候", type = ToastType.Warning)
                                return@ChatInput
                            }
                            if (inputState.hasFailedPending()) {
                                toaster.show("有附件处理失败，请点红色附件重试或移除", type = ToastType.Warning)
                                return@ChatInput
                            }
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                val contents = inputState.getContents()
                                // v268/v323：发送前「自动压缩分叉」。官方 3.1 重做聊天页时
                                // 把这段覆盖掉了，ChatVM 里的两个函数变成死代码 —— 用户的
                                // 自动压缩设置看起来还在，实际从不生效。
                                if (auto.forSend && (groupConfig?.enabled == true || processView || loadingJob != null)) {
                                    chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                    vm.handleMessageSend(contents)
                                } else if (auto.forSend && (auto.localFirst || vm.shouldAutoCompressBeforeSend())) {
                                    val accepted = vm.submitWithBriefCheck(contents)
                                    if (accepted == null) {
                                        val pending = vm.forkTransfers.items.value[conversation.id]
                                        toaster.show(if (pending?.creating == true) "正在压缩并另开对话，当前输入已保留。"
                                            else "正在检查上一条消息，当前输入已保留。", type = ToastType.Info)
                                        return@ChatInput
                                    }
                                    chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                    // v1078: the source page observes a completed handoff even after recreation.
                                } else {
                                    chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                    vm.handleMessageSend(contents)
                                }
                            }
                            inputState.clearInput()
                        },
                        onLongSendClick = {
                            if (videoNotReady(groupConfig?.enabled == true || processView)) return@ChatInput
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                vm.handleMessageSend(content = inputState.getContents(), answer = false)
                            }
                            inputState.clearInput()
                        },
                        onUpdateChatModel = vm::setChatModel,
                        onUpdateAssistant = vm::updateAssistant,
                        onMoreClick = { showFilesSheet = true },
                        onAddMoreAttachment = { showFilesSheet = true },
                        onRetryPendingAttachment = { uriString ->
                            retryAttachCopy(
                                uriString = uriString,
                                scope = appScope,
                                filesManager = filesManager,
                                inputState = inputState,
                                toaster = toaster,
                            )
                        },
                        onRemovePendingAttachment = { uriString ->
                            inputState.removePending(uriString)
                        },
                    )
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            ChatList(
                innerPadding = innerPadding,
                conversation = conversation,
                state = chatListState,
                previewListState = previewListState,
                selectionState = selectionState,
                scrollAnchor = chatScrollAnchor,
                loading = loadingJob != null,
                compressing = sessionActivity == SessionActivity.Compressing,
                processingStatus = processingStatus,
                previewMode = previewMode,
                onPreviewModeChange = { previewMode = it },
                settings = setting,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = {
                    if (scrollingOn) chatScrollAnchor.anchorTurnOf(conversation.messageNodes, it.id)
                    vm.regenerateAtMessage(it)
                },
                onEdit = {
                    if (vm.draftReady.value) {
                        inputState.editingMessage = it.id
                        inputState.setContents(it.parts)
                    } else toaster.show(context.getString(R.string.chat_private_draft_loading), type = ToastType.Info)
                },
                onKeepRound = if (!allowPosition || manualCompressionJob != null) null else { node ->
                    keepRound = ClassicTimeline(conversation).pick(node.id)
                },
                onCompressReply = if (processView || groupConfig?.enabled == true) null else { node ->
                    if (conversation.containsBriefSource(node)) replyTarget = node
                },
                onForkMessage = {
                    if (conversation.canForkFromCheckpoint(it.id)) {
                        forkingMessageId = it.id
                    } else {
                        forkAt(it.id, false)
                    }
                },
                onQuote = {
                    if (draftReady && vm.draftReady.value) {
                        inputState.quoteText(it)
                        inputState.focusRequester.requestFocus()
                    } else toaster.show(context.getString(R.string.chat_private_draft_loading), type = ToastType.Info)
                },
                onDelete = {
                    if (loadingJob != null) {
                        vm.showDeleteBlockedWhileGeneratingError()
                    } else {
                        val action = conversation.smartDeletePlan(it.id)
                        when {
                            action == null -> vm.deleteMessage(it)
                            action.confirm -> pendingSmartDelete = action
                            else -> vm.confirmSmartAction(action)
                        }
                    }
                },
                onUpdateMessage = vm::selectReplyBranch,
                onClickSuggestion = { suggestion ->
                    if (vm.draftReady.value) {
                        inputState.exitEditing()
                        inputState.setMessageText(suggestion)
                    } else toaster.show(context.getString(R.string.chat_private_draft_loading), type = ToastType.Info)
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                onJumpToMessage = { index ->
                    previewMode = false
                    scope.launch {
                        chatListState.requestScrollToItem(index)
                    }
                },
                onToolApproval = { node, toolCallId, approved, reason ->
                    vm.handleToolApproval(toolCallId, approved, reason, node)
                },
                onToolAnswer = { node, toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer, node)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node)
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateReplyOptions(conversation, conversation.copy(customSystemPrompt = newPrompt))
                },
            )
        }

        pendingSmartDelete?.let { action ->
            val reverting = action.target.isSmartCard()
            RikkaConfirmDialog(
                show = true,
                title = if (reverting) "取消这次和后面的智能压缩？" else "删除发言并取消相关智能压缩？",
                confirmText = if (reverting) "取消压缩" else "确认删除",
                dismissText = stringResource(R.string.cancel),
                onConfirm = {
                    pendingSmartDelete = null
                    if (loadingJob == null) vm.confirmSmartAction(action) else vm.showDeleteBlockedWhileGeneratingError()
                },
                onDismiss = { pendingSmartDelete = null },
                text = { Text(if (reverting) "将取消 ${action.dependent.size + 1} 次智能压缩，后续聊天保留。"
                    else "将同时取消 ${action.dependent.size} 次智能压缩。其他消息不变，已引用这句话的回复不会被改写。") },
            )
        }
        RikkaConfirmDialog(
            show = showDeleteConfirm,
            title = stringResource(R.string.confirm_delete),
            confirmText = stringResource(R.string.delete),
            dismissText = stringResource(R.string.cancel),
            onConfirm = {
                showDeleteConfirm = false
                scope.launch {
                    vm.deleteConversation(conversation).join()
                    if (navController.isImMode) navController.popBackStack() else navigateToChatPage(navController)
                }
            },
            onDismiss = { showDeleteConfirm = false },
            text = { Text(stringResource(R.string.chat_page_delete_conversation_confirm)) },
        )

        forkingMessageId?.let { messageId ->
            ForkConversationDialog(
                onDismiss = { forkingMessageId = null },
                onFork = { fromLastCheckpoint ->
                    forkingMessageId = null
                    forkAt(messageId, fromLastCheckpoint)
                },
            )
        }

        if (showFilesSheet) {
            ChatFilesPickerSheet(
                allowPosition = allowPosition,
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                onDismiss = { showFilesSheet = false },
                onRequestRoundTable = { autoSummarize ->
                    if (videoNotReady(discussion = true)) return@ChatFilesPickerSheet
                    val contents = inputState.getContents()
                    roundTableRequest = RoundTableConfirmRequest(
                        autoSummarize = autoSummarize,
                        text = contents.filterIsInstance<UIMessagePart.Text>()
                            .joinToString("\n") { it.text }
                            .trim(),
                        attachmentCount = contents.count { it !is UIMessagePart.Text },
                    )
                },
                // v313：群设置弹窗的状态留在这一层（面板与弹窗都要读写它），
                // 内层只透传一个入口回来 —— 与 onRequestRoundTable 同一做法。
                onOpenGroupSettings = { showGroupSettings = true },
            )
        }

        // v313：群设置弹窗
        if (showGroupSettings) {
            GroupChatSettingsDialog(
                initial = groupConfig ?: GroupChatConfig(),
                providers = setting.providers,
                // v321：全局「讨论只保留发言正文」的真值递进弹窗；改的是全局设置，
                // 不是 groupChatConfigs（所以它不受「彻底删除群配置」影响）。
                cleanContext = setting.groupChatCleanContext,
                onCleanContextChange = { on ->
                    vm.updateSettings { setting.copy(groupChatCleanContext = on) }
                },
                // v319：设置里也能点名 —— 当场生效，不必先保存、再关窗、再点继续。
                // 提示口径与面板上那条点名条完全一致（审查位 v319 抓的 P1：不许静默）。
                onPickSpeaker = { id ->
                    when (vm.requestGroupSpeaker(id)) {
                        GroupPickOutcome.STARTED -> toaster.show(
                            "已让他说，正在开口",
                            type = ToastType.Info,
                        )
                        GroupPickOutcome.INTERRUPTED -> toaster.show(
                            "已撤掉还没开口的这位，正在让他说",
                            type = ToastType.Info,
                        )
                        GroupPickOutcome.QUEUED -> toaster.show(
                            "已记下：这位已经开口了，等他说完就轮到他（不打断、不丢他写下的内容）",
                            type = ToastType.Info,
                        )
                        GroupPickOutcome.NO_GROUP -> Unit
                    }
                },
                // v315：暂停与彻底删除分开 —— 暂停把配置全留着，彻底删除才是真清空
                onPauseToggle = { enabled ->
                    vm.setGroupEnabled(enabled)
                    showGroupSettings = false
                    toaster.show(
                        if (enabled) {
                            "已重新启用讨论群"
                        } else {
                            "已暂停：成员和设置都留着，随时能回来"
                        },
                        type = ToastType.Info,
                    )
                },
                onDelete = {
                    vm.deleteGroupConfig()
                    showGroupSettings = false
                    toaster.show(
                        "已删除群设置，这个对话恢复成普通聊天（聊天记录都在）",
                        type = ToastType.Info,
                    )
                },
                // v316：用户自己攒的方案（全局共享，存在 setting.groupChatPresets）
                presets = setting.groupChatPresets,
                onSaveAsPreset = { name, config -> vm.requestSaveGroupPreset(name, config) },
                onOverwritePreset = { id, config -> vm.requestOverwriteGroupPreset(id, config) },
                onRenamePreset = { id, name -> vm.requestRenameGroupPreset(id, name) },
                onDeletePreset = { id -> vm.requestDeleteGroupPreset(id) },
                onNotify = { message, isError ->
                    toaster.show(message, type = if (isError) ToastType.Error else ToastType.Info)
                },
                onDismiss = { showGroupSettings = false },
                onSave = { config ->
                    vm.saveGroupConfig(config)
                    showGroupSettings = false
                    toaster.show("群设置已保存", type = ToastType.Info)
                },
            )
        }

        // v316：方案写操作的回执。成败由 ChatVM 落库结果说话（复审位抓的 P2：
        // 用返回值报成功会在写失败时说谎）。报完即清，避免同一个回执反复弹。
        val groupPresetOp by vm.groupPresetOp.collectAsStateWithLifecycle()
        LaunchedEffect(groupPresetOp) {
            groupPresetOp?.let { result ->
                val (message, isError) = me.rerere.rikkahub.data.model.presetOpMessage(result)
                toaster.show(message, type = if (isError) ToastType.Error else ToastType.Info)
                vm.consumeGroupPresetOp()
            }
        }

        // v316：撤掉 v315 的「开始讨论前弹框写题目」—— 用户拍板改走输入框（可加图片/文件）。
        // 服务层 startGroupDiscussion(topic) 的 topic 形参与 saveGroupTopic 一并留着不用：
        // 插话通道已经把用户消息（含附件）原样入库，再走一遍 topic 入库会重复一条。
        // （ChatService 本轮一行未改，禁区 #13 的隔离口径不变。）

        // v209：圆桌确认框。先让用户看清并可以修改本轮任务，确认后才真正开始花钱。
        roundTableRequest?.let { request ->
            var taskText by remember(request) { mutableStateOf(request.text) }
            val roundTable = setting.roundTableSetting
            val memberCount = roundTable.memberModelIds.distinct()
                .count { setting.findModelById(it) != null }
            val estimatedCalls = memberCount +
                (if (roundTable.enableContractStage) 1 else 0) +
                (if (roundTable.enableMainDraft) 1 else 0) +
                (if (request.autoSummarize && roundTable.enableRebuttalStage) 1 else 0) +
                (if (request.autoSummarize) 1 else 0)
            val hasHistory = conversation.currentMessages.isNotEmpty()
            // v229：预设内容不算「用户说过的话」。
            // 旧写法 canStart = taskText.isNotBlank() || hasHistory 会让配了预设内容的助手
            // 在新建对话时「空任务也能开跑」，圆桌整轮跑完没有一个模型拿到用户的要求，
            // 而输入框里的字还被清空了（真机事故）。
            val canStart = RoundTableTaskGuard.canStart(
                taskText = taskText,
                hasAttachment = request.attachmentCount > 0,
                userTexts = conversation.currentMessages
                    .filter { it.role == MessageRole.USER }
                    .map { it.toText() },
                presetTexts = assistant.presetMessages.map { it.toText() },
            )
            AlertDialog(
                onDismissRequest = { roundTableRequest = null },
                title = { Text(stringResource(R.string.round_table_confirm_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(
                                R.string.round_table_confirm_desc,
                                estimatedCalls,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedTextField(
                            value = taskText,
                            onValueChange = { taskText = it },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 3,
                            maxLines = 8,
                            placeholder = {
                                Text(stringResource(R.string.round_table_confirm_placeholder))
                            },
                        )
                        if (request.attachmentCount > 0) {
                            Text(
                                text = stringResource(
                                    R.string.round_table_confirm_attachments,
                                    request.attachmentCount,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        if (taskText.isBlank() && hasHistory) {
                            Text(
                                text = stringResource(R.string.round_table_confirm_empty_with_history),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = canStart,
                        onClick = {
                            if (videoNotReady(discussion = true)) return@TextButton
                            val contents = inputState.getContents()
                            val attachments = contents.filterNot { it is UIMessagePart.Text }
                            val task = taskText.trim()
                            val parts = buildList {
                                if (task.isNotEmpty()) add(UIMessagePart.Text(task))
                                addAll(attachments)
                            }
                            vm.runRoundTable(parts, request.autoSummarize)
                            // v229：只有本轮真的带上了任务或附件才清空输入框。
                            // 旧行为是无条件清空，于是「任务为空却被放行」时，
                            // 用户打的字既没存进对话、也被输入框清掉，等于凭空消失。
                            if (parts.isNotEmpty()) {
                                inputState.clearInput()
                            }
                            roundTableRequest = null
                            toaster.show(
                                context.getString(
                                    R.string.round_table_toast_started,
                                    memberCount,
                                ),
                                type = ToastType.Info,
                            )
                        },
                    ) {
                        Text(stringResource(R.string.round_table_confirm_start))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { roundTableRequest = null }) {
                        Text(stringResource(R.string.chat_page_cancel))
                    }
                },
            )
        }
    }
}

/** v209：圆桌确认框的待确认请求。attachmentCount 只用于提示，附件本身在确认时重新从输入框取 */
private data class RoundTableConfirmRequest(
    val autoSummarize: Boolean,
    val text: String,
    val attachmentCount: Int,
)

/**
 * v255：附件统一处理（非 Composable，聊天页内层面板与外层输入框共用同一套逻辑）。
 *
 * 流程：数量/大小校验 → 标记「处理中」→ 复制到本地上传目录（IO 线程）→
 * 成功进输入框（图片可另存工作区）/ 失败标记「失败，点一下重试」。
 *
 * 刻意要求传入 [scope] 而不是自己 rememberCoroutineScope：选完文件后底部面板会立刻关闭，
 * 面板作用域会随之取消，复制会中途断掉。调用方应传应用级 AppScope。
 */
private fun startAttachCopy(
    uris: List<Uri>,
    scope: CoroutineScope,
    filesManager: FilesManager,
    inputState: ChatInputState,
    toaster: ToasterState,
    generatedCropJpeg: Boolean = false,
    pickedVideoRoute: String? = null,
    webFileRoute: String? = null,
    retryPick: CodexVideoPick? = null,
    webRetry: WebAttachmentPick? = null,
    orderWebPhotos: Boolean = false,
    retryOrder: WebPhotoOrder? = null,
    onLocalImageReady: (List<Uri>) -> Unit = {},
): List<Job> {
    if (uris.isEmpty()) return emptyList()
    val copies = mutableListOf<Job>()
    val existingCount = inputState.messageContent.size + inputState.pendingAttachments.size
    if (existingCount + uris.size > FilesManager.MAX_ATTACH_COUNT) {
        toaster.show(
            "附件最多 ${FilesManager.MAX_ATTACH_COUNT} 个，请先减少数量再试",
            type = ToastType.Warning,
        )
        return emptyList()
    }
    val web = webRetry?.owner ?: pickedVideoRoute?.takeIf { it.startsWith("web:") } ?: webFileRoute
    if (web != null) {
        val queue = inputState.webPickOrder
        uris.forEach { uri ->
            if (inputState.pendingAttachments[uri.toString()]?.status != AttachmentPendingStatus.PROCESSING) {
                val pick = webRetry?.retry() ?: WebAttachmentPick(web, pickedVideoRoute != null, queue, queue.reserve(inputState.messageContent))
                copies += pick.start(uri, scope, filesManager, inputState, copies.lastOrNull())
            }
        }
        return copies
    }
    var lastVideoCopy: Job? = null
    uris.forEach { uri ->
        val name = filesManager.getFileNameFromUri(uri) ?: "附件"
        val mime = croppedJpegMime(filesManager.getFileMimeType(uri), generatedCropJpeg)
        val route = pickedVideoRoute
        val kind = if (route != null) FilesManager.AttachmentKind.VIDEO else filesManager.classifyAttachment(mime)
        val sizeBytes = filesManager.getUriSizeBytes(uri)
        val limit = if (route != null) {
            CODEX_VIDEO_BYTES
        } else if (kind == FilesManager.AttachmentKind.IMAGE) {
            FilesManager.MAX_ATTACH_IMAGE_BYTES
        } else {
            FilesManager.MAX_ATTACH_DOC_BYTES
        }
        // 取不到大小（返回 null 或 -1）时不拦，交给复制本身去失败
        if (sizeBytes != null && sizeBytes > 0 && sizeBytes > limit) {
            toaster.show(
                "$name 超过 ${limit / 1024 / 1024}MB，已跳过",
                type = ToastType.Warning,
            )
            return@forEach
        }
        val key = uri.toString()
        if (inputState.pendingAttachments[key]?.status == AttachmentPendingStatus.PROCESSING) return@forEach
        if (route != null) {
            val pick = retryPick?.retry() ?: CodexVideoPick(route)
            val editTarget = inputState.editingMessage
            val item = AttachmentPending(name, AttachmentPendingStatus.PROCESSING, copyRequest = pick)
            inputState.updatePending(key, item)
            val previous = lastVideoCopy
            fun wanted() = inputState.pendingAttachments[key]?.copyRequest === pick && inputState.editingMessage == editTarget
            val job = scope.launch {
                previous?.join() // selected order, including slow large files and cancelled picks
                if (!wanted()) return@launch
                try {
                    filesManager.importPickedVideo(uri, name, limit, ::wanted) { saved, _ ->
                        inputState.messageContent = pick.insert(inputState.messageContent,saved.toString())
                        inputState.removePending(key)
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (e: Exception) {
                    if (wanted()) inputState.updatePending(key, item.copy(status = AttachmentPendingStatus.FAILED,
                        error = "视频导入失败，请检查格式、大小和空间后重试"))
                }
            }
            lastVideoCopy = job
            copies += job
            return@forEach
        }
        val photoOrder = retryOrder?.order ?: if (orderWebPhotos && kind == FilesManager.AttachmentKind.IMAGE)
            inputState.webPickOrder.reserve(inputState.messageContent) else null
        val pending = AttachmentPending(displayName = name, status = AttachmentPendingStatus.PROCESSING,
            copyRequest = photoOrder?.let(::WebPhotoOrder) ?: Any())
        inputState.updatePending(key, pending)
        copies += scope.launch {
            runCatching { filesManager.copyChatFile(uri) }
                .onSuccess { localUri ->
                    // 用户在复制途中点了移除 → 不再塞进输入框，避免出现删不掉的孤儿附件
                    if (inputState.pendingAttachments[key]?.copyRequest !== pending.copyRequest) return@onSuccess
                    inputState.removePending(key)
                    val displayName = filesManager.getFileNameFromUri(localUri) ?: name
                    when (kind) {
                        FilesManager.AttachmentKind.IMAGE -> {
                            if (photoOrder == null) inputState.addImages(listOf(localUri))
                            else inputState.messageContent = inputState.webPickOrder.insert(
                                inputState.messageContent, UIMessagePart.Image(localUri.toString()), photoOrder)
                            onLocalImageReady(listOf(localUri))
                        }

                        FilesManager.AttachmentKind.VIDEO -> inputState.addVideos(listOf(localUri))

                        FilesManager.AttachmentKind.AUDIO -> inputState.addAudios(listOf(localUri))

                        FilesManager.AttachmentKind.DOCUMENT -> inputState.addFiles(
                            listOf(
                                UIMessagePart.Document(
                                    url = localUri.toString(),
                                    fileName = displayName,
                                    mime = mime ?: "text/*",
                                )
                            )
                        )
                    }
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    if (inputState.pendingAttachments[key]?.copyRequest !== pending.copyRequest) return@onFailure
                    inputState.updatePending(
                        key,
                        AttachmentPending(
                            displayName = name,
                            status = AttachmentPendingStatus.FAILED,
                            error = e.message ?: "处理失败，点击重试",
                            copyRequest = pending.copyRequest,
                        ),
                    )
                }
        }
    }
    return copies
}

/** v255：重试一条失败的附件（附件条上点红色 chip 触发） */
private fun retryAttachCopy(
    uriString: String,
    scope: CoroutineScope,
    filesManager: FilesManager,
    inputState: ChatInputState,
    toaster: ToasterState,
) {
    val prior = inputState.pendingAttachments[uriString] ?: return
    inputState.removePending(uriString)
    val uri = runCatching { uriString.toUri() }.getOrNull() ?: return
    startAttachCopy(
        uris = listOf(uri),
        pickedVideoRoute = (prior.copyRequest as? CodexVideoPick)?.owner,
        retryPick = prior.copyRequest as? CodexVideoPick,
        webRetry = prior.copyRequest as? WebAttachmentPick,
        retryOrder = prior.copyRequest as? WebPhotoOrder,
        scope = scope,
        filesManager = filesManager,
        inputState = inputState,
        toaster = toaster,
    )
}

@Composable
private fun ChatFilesPickerSheet(
    allowPosition: Boolean,
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    onDismiss: () -> Unit,
    onRequestRoundTable: (autoSummarize: Boolean) -> Unit,
    /** v313：群设置弹窗由外层持有状态，这里只透传入口（与 onRequestRoundTable 同一做法） */
    onOpenGroupSettings: () -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    // v2.5.0 合并：语音模式入口与队列状态（官方）——本层作用域内定义
    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val filesManager: FilesManager = koinInject()
    val workspaceRepository: WorkspaceRepository = koinInject()
    val appScope: AppScope = koinInject()
    val workspaces by workspaceRepository.listFlow()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    val manualCompressionJob by vm.manualCompressionJob.collectAsStateWithLifecycle()
    var showFileBrowser by remember { mutableStateOf(false) }
    var browserTarget by remember { mutableStateOf<WebPickerTarget?>(null) }
    fun currentFileTarget(): WebPickerTarget {
        val chosen = setting.getChatModelOf(conversation)
        val route = webPickRoute(chosen?.findProvider(setting.providers), allowPosition,
            assistant.customHeaders + chosen?.customHeaders.orEmpty())
        return WebPickerTarget(route, conversation.id.toString(), inputState.editingMessage?.toString())
    }
    var showImageTargetDialog by remember { mutableStateOf(false) }
    val photoPanel = remember { AttachmentPanelCloseGate() }
    var choosingGallery by remember { mutableStateOf<Any?>(null) }
    data class GalleryRequest(val ticket: Any, val target: ChatImageTarget)
    var awaitingGalleryResult by remember { mutableStateOf<GalleryRequest?>(null) }

    fun dismissAll() {
        photoPanel.invalidate()
        showInjectionSheet = false
        showCompressDialog = false
        showFileBrowser = false
        showImageTargetDialog = false
        onDismiss()
    }

    /**
     * 圆桌入口（v208 从输入框快捷栏移到这里；v209 改为先让上层弹确认框）。
     * 这里只把请求交出去，不启动、不清空输入框、不花钱。
     */
    fun startRoundTable(autoSummarize: Boolean) {
        onRequestRoundTable(autoSummarize)
    }

    /**
     * 选择“保存到工作区”时，把已经落到本地上传目录的图片再复制一份到工作区。
     * 使用 AppScope，避免底部弹窗关闭后协程被取消导致复制中断。
     */
    fun saveImagesToWorkspaceIfNeeded(localUris: List<Uri>, pickedTarget: ChatImageTarget) {
        val target = pickedTarget as? ChatImageTarget.Workspace ?: return
        if (localUris.isEmpty()) return
        appScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    var saved = 0
                    localUris.forEachIndexed { index, uri ->
                        val file = runCatching { uri.toFile() }.getOrNull() ?: return@forEachIndexed
                        if (!file.isFile) return@forEachIndexed
                        file.inputStream().use { input ->
                            workspaceRepository.importFile(
                                id = target.workspaceId,
                                area = WorkspaceStorageArea.FILES,
                                destinationPath = ChatImageWorkspaceNaming.DIRECTORY,
                                fileName = ChatImageWorkspaceNaming.fileName(file.name, index),
                                inputStream = input,
                            )
                        }
                        saved++
                    }
                    saved
                }
            }.onSuccess { saved ->
                if (saved > 0) {
                    toaster.show(
                        context.getString(
                            R.string.chat_image_saved_to_workspace,
                            saved,
                            target.workspaceName,
                        ),
                        type = ToastType.Success,
                    )
                } else {
                    toaster.show(
                        context.getString(R.string.chat_image_saved_to_workspace_failed),
                        type = ToastType.Error,
                    )
                }
            }.onFailure {
                Log.e("ChatFilesPickerSheet", "Failed to copy picked images into workspace", it)
                toaster.show(
                    context.getString(R.string.chat_image_saved_to_workspace_failed),
                    type = ToastType.Error,
                )
            }
        }
    }

    /**
     * v255：统一附件入口 —— 校验（数量 / 类型 / 大小）→ 标记「处理中」→ 异步复制到本地 →
     * 成功进输入框（并按需保存到工作区）/ 失败标记「失败，可点击重试」。
     */
    fun attachSources(
        uris: List<Uri>,
        kind: FilesManager.AttachmentKind,
        pickedTarget: ChatImageTarget = ChatImageTarget.AiOnly,
        pickedVideoRoute: String? = null,
        afterLaunch: () -> Unit = ::dismissAll,
    ) {
        if (uris.isEmpty()) return
        // v255：复制走应用级作用域 —— 面板马上会关闭，用面板自己的作用域会把复制掐断
        startAttachCopy(
            uris = uris,
            scope = appScope,
            filesManager = filesManager,
            inputState = inputState,
            toaster = toaster,
            // v1067: only this video picker gets the larger import allowance, not documents.
            pickedVideoRoute = pickedVideoRoute?.takeIf { kind == FilesManager.AttachmentKind.VIDEO },
            orderWebPhotos = kind == FilesManager.AttachmentKind.IMAGE && currentFileTarget().owner != null,
            webFileRoute = if (kind == FilesManager.AttachmentKind.DOCUMENT) currentFileTarget().owner else null,
            onLocalImageReady = { localUris -> saveImagesToWorkspaceIfNeeded(localUris, pickedTarget) },
        )
        afterLaunch()
    }

    // v255：Kotlin 局部函数必须先声明后使用 —— attachPickedImages 依赖 attachSources，
    // 所以放在它后面
    fun attachPickedImages(uris: List<Uri>, request: GalleryRequest) {
        if (uris.isEmpty()) return
        attachSources(uris, FilesManager.AttachmentKind.IMAGE, request.target) {
            photoPanel.complete(request.ticket, ::dismissAll)
        }
    }

    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    data class CameraRequest(val ticket: Any, val uri: Uri, val file: File)
    var awaitingCameraResult by remember { mutableStateOf<CameraRequest?>(null) }
    // v1017: official 3.1.1 crop launcher manages the cropped output and cleanup internally.
    val openScopedCrop = useScopedCropLauncher()
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        val request = awaitingCameraResult ?: return@rememberLauncherForActivityResult
        awaitingCameraResult = null
        if (!captureSuccessful) {
            request.file.delete()
        } else if (setting.displaySetting.skipCropImage) {
            try { inputState.addImages(filesManager.createChatFilesByContents(listOf(request.uri))) }
            finally { request.file.delete() }
            photoPanel.complete(request.ticket, ::dismissAll)
        } else {
            openScopedCrop(request.uri, { request.file.delete(); Unit }) { croppedUri ->
                inputState.addImages(filesManager.createChatFilesByContents(listOf(croppedUri)))
                photoPanel.complete(request.ticket, ::dismissAll)
            }
        }
    }
    val onLaunchCamera: () -> Unit = {
        if (awaitingCameraResult == null) {
            val ticket = photoPanel.start()
            if (cameraPermission.allRequiredPermissionsGranted) {
                val output = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", output)
                awaitingCameraResult = CameraRequest(ticket, uri, output)
                cameraLauncher.launch(uri)
            } else {
                cameraPermission.requestPermissions()
            }
        }
    }

    // v1017: official 3.1.1 crop launcher manages the picked image itself.
    fun launchImageCrop(source: Uri, request: GalleryRequest, ownedSource: File? = null) {
        openScopedCrop(source, ownedSource?.let { file -> { file.delete(); Unit } }) { croppedUri ->
            val copying = startAttachCopy(listOf(croppedUri), appScope, filesManager, inputState, toaster,
                generatedCropJpeg = true, orderWebPhotos = currentFileTarget().owner != null, onLocalImageReady = { saveImagesToWorkspaceIfNeeded(it, request.target) })
            // The crop launcher deletes its temporary JPEG immediately after this suspending callback returns.
            // Leaving the sheet doesn't cancel the app-scoped copy or release the file while it is being read.
            withContext(NonCancellable) {
                copying.joinAll()
                val key = croppedUri.toString()
                if (inputState.pendingAttachments[key]?.status == AttachmentPendingStatus.FAILED) {
                    inputState.removePending(key)
                    toaster.show(context.getString(R.string.chat_private_crop_copy_failed), type = ToastType.Error)
                }
            }
            currentCoroutineContext().ensureActive()
            photoPanel.complete(request.ticket, ::dismissAll)
        }
    }
    val imagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            val request = awaitingGalleryResult ?: return@rememberLauncherForActivityResult
            awaitingGalleryResult = null
            if (selectedUris.isNotEmpty()) {
                Log.d("ImagePickButton", "Selected URIs: $selectedUris")
                if (setting.displaySetting.skipCropImage) {
                    attachPickedImages(selectedUris, request)
                } else if (selectedUris.size == 1) {
                    val tempFile = File(context.appTempFolder, "pick_temp_${Uuid.random()}.jpg")
                    runCatching {
                        val source = selectedUris.first()
                        // HEIF/HEIC（尤其 HDR HEIF）进裁剪器前先解码转为 JPEG，规避裁剪解码失败（v1017：官方删了 ImageUtils 里的这两个函数，改用 HeifImageCompat）
                        val converted = HeifImageCompat.isHeifImage(context, source) &&
                            HeifImageCompat.convertHeifToJpeg(context, source, tempFile)
                        if (!converted) {
                            context.contentResolver.openInputStream(source)?.use { input ->
                                tempFile.outputStream().use { output -> input.copyTo(output) }
                            }
                        }
                        launchImageCrop(tempFile.toUri(), request, ownedSource = tempFile)
                    }.onFailure {
                        tempFile.delete()
                        Log.e("ImagePickButton", "Failed to copy image to temp, falling back", it)
                        launchImageCrop(selectedUris.first(), request)
                    }
                } else {
                    attachPickedImages(selectedUris, request)
                }
            } else {
                Log.d("ImagePickButton", "No images selected")
            }
        }

    var selectedVideoOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedVideoChat by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedVideoEdit by rememberSaveable { mutableStateOf<String?>(null) }
    fun scopedVideoDestination(): String? {
        val chosen = setting.getChatModelOf(conversation)
        val actual = chosen?.findProvider(setting.providers)
        return currentFileTarget().owner ?: actual?.id?.toString()?.takeIf { canUseCodexVideo(actual,chosen) }
    }
    val videoPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            val owner = selectedVideoOwner
            val chat = selectedVideoChat
            val editing = selectedVideoEdit
            selectedVideoEdit = null
            selectedVideoOwner = null
            selectedVideoChat = null
            if (selectedUris.isNotEmpty()) {
                if (owner != scopedVideoDestination() || (owner != null &&
                    (chat != conversation.id.toString() || editing != inputState.editingMessage?.toString()))) {
                    toaster.show("对话或模型已切换，请重新选择视频", type = ToastType.Warning)
                } else attachSources(selectedUris, FilesManager.AttachmentKind.VIDEO, pickedVideoRoute = owner)
            }
        }

    val audioPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                attachSources(selectedUris, FilesManager.AttachmentKind.AUDIO)
            }
        }

    fun attachDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (browserTarget?.matches(currentFileTarget()) != true) {
            toaster.show("对话或账号已切换，请重新选择文件", type = ToastType.Warning)
            return
        }
        attachSources(uris, FilesManager.AttachmentKind.DOCUMENT)
    }

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
    ) {
        // v1017 合并官方 3.1.1：联网搜索入口从输入框迁到「+」面板。
        // 文案必须在 Composable 作用域取（stringResource 不能在普通回调里调），
        // 再把这两个字符串交给回调里的 toast 用。
        val webSearchOnMsg = stringResource(R.string.web_search_enabled)
        val webSearchOffMsg = stringResource(R.string.web_search_disabled)
        FilesPicker(
            ordinaryChat = allowPosition,
            onUpdateSearchMode = { mode ->
                vm.updateSearch(
                    enableWebSearch = mode == SearchMode.LOCAL,
                    builtInSearch = mode == SearchMode.BUILT_IN,
                )
                val enabled = mode != SearchMode.OFF
                toaster.show(
                    message = if (enabled) webSearchOnMsg else webSearchOffMsg,
                    duration = 1.seconds,
                    type = if (enabled) ToastType.Success else ToastType.Normal,
                )
            },
            onUpdateSearchService = { index ->
                vm.updateSettings { it.copy(searchServiceSelected = index) }
            },
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            runningCompressionJob = manualCompressionJob,
            onCompressContext = { additionalPrompt, modelSource, customPrompt ->
                vm.handleCompressContext(additionalPrompt, modelSource, customPrompt)
            },
            // v268：经典压缩（官方旧版流程）
            onCompressContextClassic = { additionalPrompt, keepRecentMessages, protectUserMessages ->
                vm.handleCompressContextClassic(additionalPrompt, keepRecentMessages, protectUserMessages,
                    ClassicBoundary.count(conversation, keepRecentMessages))
            },
            onCompressAt = if (!allowPosition) null else { prompt, cut, protect ->
                vm.handleCompressContextClassic(prompt, cut.keep, protect, cut)
            },
            // v323：必须走 VM（ChatService.updateChatAssistant → withoutConversationFields 剥掉会话字段）。
            // 旧写法直接把「会话视角助手」整份写回 settings.assistants：以前 assistant 是全局助手
            // 所以无害，改成会话视角后，在 + 面板里改工作区/MCP/技能就会污染该助手的全局默认值，
            // 影响其它对话与新建对话（审查位抓，本轮引入的 P0）。
            onUpdateAssistant = vm::updateAssistant,
            onUpdateSettings = { updated -> vm.updateSettings { latest ->
                updated.copy(assistants=latest.assistants,autoCompressModelOverrides=latest.autoCompressModelOverrides)
            } },
            onCompressionSettings = { edit -> vm.updateSettings(edit) },
            onUpdateConversation = { change -> vm.updateReplyOptions(conversation, change) },
            showInjectionSheet = showInjectionSheet,
            onShowInjectionSheetChange = { showInjectionSheet = it },
            showCompressDialog = showCompressDialog,
            onShowCompressDialogChange = { showCompressDialog = it },
            onDismiss = { dismissAll() },
            onTakePic = onLaunchCamera,
            onPickImage = {
                choosingGallery = photoPanel.start()
                showImageTargetDialog = true
            },
            onPickVideo = {
                photoPanel.invalidate()
                selectedVideoChat = conversation.id.toString()
                selectedVideoEdit = inputState.editingMessage?.toString()
                selectedVideoOwner = scopedVideoDestination()
                videoPickerLauncher.launch("video/*")
            },
            onPickAudio = { photoPanel.invalidate(); audioPickerLauncher.launch("audio/*") },
            onPickFile = { photoPanel.invalidate(); browserTarget = currentFileTarget(); showFileBrowser = true },
            onStartVoiceMode = if (
                setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    dismissAll()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    startVoiceMode()
                }
            } else null,
            onRunRoundTable = {
                startRoundTable(autoSummarize = true)
            },
            onRunRoundTableProposalsOnly = {
                startRoundTable(autoSummarize = false)
            },
            onSummarizeRoundTable = {
                val nodeId = vm.findLatestRoundTableNodeId()
                if (nodeId == null) {
                    toaster.show(
                        context.getString(R.string.round_table_error_no_proposals),
                        type = ToastType.Error,
                    )
                } else {
                    vm.summarizeRoundTableNode(nodeId)
                }
            },
            // v313：讨论群组入口。本组件看不到 ChatPageContent 的局部状态，
            // 所以照 onRequestRoundTable 的做法透传给外层去开弹窗。
            onOpenGroupSettings = onOpenGroupSettings,
        )
    }

    if (showImageTargetDialog) {
        ChatImageTargetDialog(
            workspaces = workspaces,
            onSelect = { target ->
                val ticket = choosingGallery
                choosingGallery = null
                showImageTargetDialog = false
                if (ticket != null) {
                    awaitingGalleryResult = GalleryRequest(ticket, target)
                    imagePickerLauncher.launch("image/*")
                }
            },
            onDismiss = { choosingGallery = null; showImageTargetDialog = false },
        )
    }

    if (showFileBrowser) {
        ChatFileBrowserSheet(
            onDismiss = { showFileBrowser = false; browserTarget = null },
            onFilesSelected = ::attachDocuments,
        )
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    conversation: Conversation,
    // v323：会话视角的助手与模型（官方 3.1 口径，顶栏与实际请求必须一致）
    assistant: Assistant,
    currentChatModel: Model?,
    // v297：本对话 token 累计（点开展示口径说明；开关关闭时整行不渲染）
    tokenStats: ConversationTokenStats = ConversationTokenStats(),
    // v301：花费估算（用户自己填的单价算出来的）
    tokenCost: ConversationCost? = null,
    showTokenStats: Boolean = false,
    drawerState: DrawerState,
    bigScreen: Boolean,
    hazeState: HazeState,
    showCapsuleBackground: Boolean,
    onNewChat: () -> Unit,
    onShowOverview: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onUpdateTitle: (String) -> Unit,
    // v224：非空时顶栏左侧显示返回箭头（圆桌过程对话用）
    onBack: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    // v297：点顶栏那行 token 小字弹出的明细窗
    var showTokenStatsDialog by remember { mutableStateOf(false) }
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }

    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(HugeIcons.ArrowLeft01, stringResource(R.string.round_table_seat_chat_back))
                }
            } else if (!bigScreen) {
                ChatTopBarCapsule(
                    hazeState = hazeState,
                    displaySetting = settings.displaySetting,
                    showBackground = showCapsuleBackground,
                    modifier = Modifier.padding(start = 8.dp, end = 4.dp),
                ) {
                    IconButton(
                        onClick = {
                            scope.launch { drawerState.open() }
                        }
                    ) {
                        Icon(HugeIcons.Menu03, stringResource(R.string.chat_page_open_conversation_list))
                    }
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            Surface(
                onClick = {
                    if (conversation.messageNodes.isNotEmpty()) {
                        titleState.open(conversation.title)
                    } else {
                        toaster.show(editTitleWarning, type = ToastType.Warning)
                    }
                },
                color = Color.Transparent,
            ) {
                Column {
                    // v323：顶栏必须用会话视角（与 vm.assistant / currentChatModel 同源）。
                    // 旧写法读 settings.getCurrentAssistant()/getCurrentChatModel()，
                    // 在 bind 过 config 的会话里切完模型，顶栏还显示旧模型。
                    val provider = currentChatModel?.findProvider(providers = settings.providers, checkOverwrite = false)
                    Text(
                        text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (currentChatModel != null && provider != null) {
                        Text(
                            text = "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${currentChatModel.displayName} (${provider.name})",
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 8.sp,
                            )
                        )
                    }
                    // v297：本对话 token 累计（开关关 / 没有用量数据时都不渲染，不占位置）
                    if (showTokenStats) {
                        ConversationTokenStatsLine(
                            stats = tokenStats,
                            onClick = { showTokenStatsDialog = true },
                        )
                    }
                }
            }
        },
        actions = {
            ChatTopBarCapsule(
                hazeState = hazeState,
                displaySetting = settings.displaySetting,
                showBackground = showCapsuleBackground,
                modifier = Modifier.padding(start = 4.dp, end = 8.dp),
            ) {
                IconButton(
                    onClick = {
                        onNewChat()
                    }
                ) {
                    Icon(HugeIcons.MessageAdd01, stringResource(R.string.chat_page_new_conversation))
                }
                ChatPageMenu(
                    enabled = conversation.messageNodes.isNotEmpty(),
                    onShowOverview = onShowOverview,
                    onExport = onExport,
                    onDelete = onDelete,
                )
            }
        },
    )
    // v297：本对话 token 明细（含统计口径说明：不含后台调用与子代理）
    if (showTokenStatsDialog) {
        ConversationTokenStatsDialog(
            stats = tokenStats,
            cost = tokenCost,
            onDismiss = { showTokenStatsDialog = false },
        )
    }
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}

// 顶栏右侧的会话菜单；空对话没有内容可概览、导出或删除，菜单项全部置灰
@Composable
private fun ChatPageMenu(
    enabled: Boolean,
    onShowOverview: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    @Composable
    fun MenuItem(
        text: String,
        icon: ImageVector,
        index: Int,
        count: Int,
        destructive: Boolean = false,
        onClick: () -> Unit,
    ) {
        DropdownMenuItem(
            text = { Text(text) },
            onClick = {
                expanded = false
                onClick()
            },
            shape = MenuDefaults.itemShape(index = index, count = count).shape,
            leadingIcon = { Icon(icon, contentDescription = null) },
            enabled = enabled,
            colors = if (destructive) {
                val errorColor = MaterialTheme.colorScheme.error
                MenuDefaults.itemColors(textColor = errorColor, leadingIconColor = errorColor)
            } else {
                MenuDefaults.itemColors()
            },
        )
    }

    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options))
        }
        DropdownMenuPopup(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 0, count = 2)) {
                MenuItem(
                    text = stringResource(R.string.chat_page_conversation_map),
                    icon = HugeIcons.LeftToRightListBullet,
                    index = 0,
                    count = 2,
                    onClick = onShowOverview,
                )
                MenuItem(
                    text = stringResource(R.string.export_title),
                    icon = HugeIcons.Share04,
                    index = 1,
                    count = 2,
                    onClick = onExport,
                )
            }
            Spacer(Modifier.height(MenuDefaults.GroupSpacing))
            DropdownMenuGroup(shapes = MenuDefaults.groupShape(index = 1, count = 2)) {
                MenuItem(
                    text = stringResource(R.string.delete),
                    icon = HugeIcons.Delete01,
                    index = 0,
                    count = 1,
                    destructive = true,
                    onClick = onDelete,
                )
            }
        }
    }
}
