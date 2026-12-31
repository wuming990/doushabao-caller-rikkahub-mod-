package me.rerere.rikkahub.service

import me.rerere.rikkahub.ui.hooks.ChatDraftEditors
import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ReplyBrief
import me.rerere.rikkahub.data.ai.ReplySummaryTarget
import me.rerere.rikkahub.data.ai.ReplySummaryDraft
import me.rerere.rikkahub.data.ai.replySummaryTarget
import me.rerere.rikkahub.data.ai.replySummarySource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishPendingTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.buildCompressPrompt
import me.rerere.rikkahub.data.ai.prompts.RoundTableMaterial
import me.rerere.rikkahub.data.ai.prompts.RoundTableProposal
import me.rerere.rikkahub.data.ai.prompts.RoundTableRole
import me.rerere.rikkahub.data.ai.prompts.ROUND_TABLE_CONTINUE_INSTRUCTION
import me.rerere.rikkahub.data.ai.prompts.buildRoundTableStageMessage
import me.rerere.rikkahub.data.ai.prompts.buildCompactionPrompt
import me.rerere.rikkahub.data.ai.prompts.buildRoundTableSummaryMessage
import me.rerere.rikkahub.data.ai.prompts.withoutRoundTableToolParts
import me.rerere.rikkahub.data.ai.prompts.ROUND_TABLE_PAGE_META_ROLE
import me.rerere.rikkahub.data.ai.stripResumeDuplication
import me.rerere.rikkahub.data.ai.tools.createConversationTools
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.providerHostOf
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.ai.tools.createSearchToolsForGeneration
import me.rerere.rikkahub.data.ai.tools.createSkillTools
import me.rerere.rikkahub.data.ai.tools.createRoundTableReadOnlyWorkspaceTools
import me.rerere.rikkahub.agent.model.AgentReport
import me.rerere.rikkahub.agent.model.buildAgentModelCatalog
import me.rerere.rikkahub.agent.tools.createAgentControlTools
import me.rerere.rikkahub.agent.tools.AgentPictures
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.skills.SkillManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.ToolMonitor
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.tools.readyWorkspacesOf
import me.rerere.rikkahub.data.ai.tools.createDocumentTools
import me.rerere.rikkahub.data.ai.tools.attachedDocuments
import me.rerere.rikkahub.data.ai.workspaceBatchOrigin
import me.rerere.rikkahub.data.ai.primaryTarget
import me.rerere.rikkahub.data.ai.primaryPluginTargets
import me.rerere.rikkahub.data.ai.tools.createPrimaryWorkspaceTools
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.ChatExportImages
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEvent.GenerationEndReason
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.AutoCompressModelOverride
import me.rerere.rikkahub.data.datastore.MAX_ROUND_TABLE_MEMBERS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.settingsAfterFork
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.codex.AndroidVideoReader
import me.rerere.rikkahub.data.codex.CodexVideoSession
import me.rerere.rikkahub.data.codex.tagCodexEdit
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.gemini.GeminiSearchClient
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.fillModelSnapshots
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.GroupChatConfig
import me.rerere.rikkahub.data.model.clampResumeMax
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.AutoCompressModelSource
import me.rerere.rikkahub.data.model.AutoPlan
import me.rerere.rikkahub.data.model.autoPlanFor
import me.rerere.rikkahub.data.model.keepingCompressionFrom
// v1034 合并官方 3.2.0：自动压缩阈值要读上一轮真实上下文占用
import me.rerere.rikkahub.data.model.lastContextTokens
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.sanitizeGroupMembers
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.data.model.getStoredAssistantOf
import me.rerere.rikkahub.data.model.withAssistantUpdate
import me.rerere.rikkahub.data.model.withoutConversationFields
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.forkSlice
import me.rerere.rikkahub.data.files.MissingForkSource
import me.rerere.rikkahub.data.model.mapLocalFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.utils.applyPlaceholders
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"
private const val GENERATION_CHECKPOINT_INTERVAL_MS = 1_000L

/** 圆桌各阶段允许使用的唯一"读文件"工具；写/改/执行/发布不会被构造出来 */
private const val ROUND_TABLE_READ_FILE_TOOL = "workspace_read_file"

/** v209: 单个阶段遇到网络/服务端故障时自动重来的次数（不含首次） */
private const val ROUND_TABLE_STAGE_RETRIES = 1

/** 重试前的等待，给临时性网络故障一点恢复时间 */
private const val ROUND_TABLE_RETRY_DELAY_MS = 1_500L

/**
 * v209: 少于这个份数就不进入最后的拍板阶段。
 * 只有 1 份材料时，拍板只是把同一段内容重说一遍，而那是整轮最贵的一次调用。
 */
private const val MIN_ROUND_TABLE_SUMMARY_PROPOSALS = 2


internal fun backgroundTextGenerationParams(
    model: Model,
    conversationId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    // v306 合并上游 2.5.3：官方给后台生成（标题/建议/压缩）补上会话级 session id，
    // 与主对话一致，便于服务端按会话归组。
    sessionId = conversationId.toString(),
)

/** Codex compaction 继承当前助手思考档位；摘要输出不设置应用层 maxTokens。 */
internal fun compressionTextGenerationParams(
    model: Model,
    assistant: Assistant,
    conversationId: Uuid? = null,
): TextGenerationParams = backgroundTextGenerationParams(
    model = model,
    conversationId = conversationId ?: Uuid.random(),
    reasoningLevel = assistant.reasoningLevel,
).copy(
    maxTokens = null,
)

/** 自动压缩阈值是直接触发值，不再进行 90% 换算。 */
internal fun shouldAutoCompressAtTokenCount(
    assistant: Assistant,
    estimatedTokens: Long,
    triggerTokens: Int = assistant.autoCompressTriggerTokens,
): Boolean = assistant.enableAutoCompress &&
    triggerTokens > 0 &&
    estimatedTokens >= triggerTokens.toLong()

/**
 * 解析当前该用哪个触发值。
 *
 * 规则：当前聊天模型如果被列进「特殊模型」表且值有效，就用它自己的值；
 * 否则回退到所在助手的自定义触发值。这样只需要给上下文特别大或特别小的那几个模型单独设一次。
 *
 * @param chatModelId 当前对话实际使用的聊天模型（不是压缩用的模型）
 */
internal fun resolveAutoCompressTriggerTokens(
    assistant: Assistant,
    chatModelId: Uuid?,
    overrides: List<AutoCompressModelOverride>,
): Int {
    val override = chatModelId?.let { id ->
        overrides.firstOrNull { it.modelId == id && it.triggerTokens > 0 }
    }
    return override?.triggerTokens ?: assistant.autoCompressTriggerTokens
}

/**
 * 服务商返回的真实 token 用量: 取最近一条带用量的消息的 prompt + completion。
 * 没有任何真实用量时返回 null。
 */
internal fun Settings.replyWindow(conversation: Conversation) = BriefWindow(
    getAssistantOf(conversation).contextMessageLimit, groupChatCleanContext, roundTableSetting.keepOnlySpeechBody,
)

internal fun reportedConversationTokens(conversation: Conversation): Long? {
    // v1019：官方经典检查点前的用量已失效；保留尾部也可能带着压缩前的旧用量。
    // 无检查点时完全保留旧行为，不改变智能压缩的计数口径。
    val messages = conversation.currentMessages.limitContext(0)
    val checkpoint = messages.firstOrNull()?.takeIf { it.isContextCheckpoint }
    val viewKey = messages.briefContextKey()
    return messages.asReversed().firstNotNullOfOrNull { message ->
        if (checkpoint != null && isPreCheckpointUsage(message, checkpoint)) return@firstNotNullOfOrNull null
        if (message.usage != null || message.lastUsage != null) {
            if (message.briefReceiptKey?.startsWith("selected:") == true) {
                if (!conversation.matchesReplyReceipt(messages, message, BriefWindow())) return null
            } else if (message.briefReceiptKey != viewKey) return null
        }
        (if (viewKey != null) message.lastRequestUsage() else message.usage)?.let { usage ->
            val total = usage.promptTokens + usage.completionTokens
            if (total > 0) total.toLong() else null
        }
    }?.takeIf { it > 0L }
}

/** 本地估算 token: 按 Codex 的 approx_token_count，UTF-8 字节数 / 4 (向上取整)。 */
internal fun approxConversationTokens(conversation: Conversation): Long =
    if (conversation.currentMessages.briefContextKey() != null || conversation.currentMessages.any { it.briefReceiptKey != null })
        conversation.effectiveReplyTokens()
    else conversation.currentMessages.forSmartRequest().limitContext(0).sumOf {
        CodexCompaction.approxTokenCount(it.summaryAsText(maxLength = Int.MAX_VALUE)).toLong()
    }

/**
 * 估算当前对话占用的 token 数。优先真实用量，否则本地估算。
 * 自动压缩判定与界面常显的「上下文占用」共用同一口径，保证界面数字到达触发值时确实会压缩。
 */
internal fun estimateConversationTokensOf(conversation: Conversation): Long =
    reportedConversationTokens(conversation) ?: approxConversationTokens(conversation)

/**
 * 输入框上方常显的「上下文占用」信息。
 *
 * @param usedTokens 当前对话已占用的 token 数
 * @param limitTokens 分母。取自助手的自动压缩触发值; 自动压缩关闭时为 0，表示没有参照上限
 * @param isEstimated true 表示这个数字是本地估算（尚无服务商真实用量），界面需要标注「约」
 */
data class ContextUsageInfo(
    val usedTokens: Long,
    val limitTokens: Int,
    val isEstimated: Boolean,
) {
    /** 是否有可用的参照上限（即自动压缩已开启且触发值有效）。 */
    val hasLimit: Boolean get() = limitTokens > 0

    /** 进度条比例，钳制在 0..1。 */
    val fraction: Float
        get() = if (hasLimit) {
            (usedTokens.toDouble() / limitTokens.toDouble()).coerceIn(0.0, 1.0).toFloat()
        } else {
            0f
        }

    /** 百分比，可以超过 100（已越过触发值但还没来得及压缩时）。 */
    val percent: Int
        get() = if (hasLimit) {
            (usedTokens * 100 / limitTokens).coerceAtMost(999L).toInt()
        } else {
            0
        }

    /** 接近上限（>= 80%），界面用提醒色。 */
    val nearLimit: Boolean get() = hasLimit && percent >= 80

    /** 已达到或超过触发值，界面用警示色。 */
    val overLimit: Boolean get() = hasLimit && usedTokens >= limitTokens.toLong()
}

/**
 * 组装当前上下文占用信息。纯函数，便于单元测试。
 * 分母只在自动压缩开启时才给出，避免在压缩关闭时显示一个不会发生任何事情的「上限」。
 *
 * @param triggerTokens 已经按「特殊模型」规则解析过的触发值，见 [resolveAutoCompressTriggerTokens]
 * @param reportedTokens 服务商返回的真实用量，没有则传 null
 * @param approxTokens 本地估算值，只在没有真实用量时使用
 */
internal fun buildContextUsageInfo(
    assistant: Assistant,
    triggerTokens: Int,
    reportedTokens: Long?,
    approxTokens: Long,
): ContextUsageInfo = ContextUsageInfo(
    usedTokens = reportedTokens ?: approxTokens,
    limitTokens = if (assistant.enableAutoCompress) {
        triggerTokens.coerceAtLeast(0)
    } else {
        0
    },
    isEstimated = reportedTokens == null,
)

private val forkTitleSuffixRegex = Regex("""\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    // 源标题已带 (N) 后缀时递增序号，避免多次 fork 后叠加成 xxx(1)(1)(1)
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.plus(1) ?: 1
    return generateSequence(start) { it + 1 }
        .map { "$baseTitle($it)" }
        .first { it !in existingTitles }
}

internal suspend fun stageForkCopies(
    originals: Collection<String>, copy: suspend (String) -> String,
    rollback: suspend (Collection<String>) -> Unit,
): Map<String,String> {
    val copies = linkedMapOf<String,String>()
    val unique = originals.toSet()
    try {
        for (url in unique) {
            currentCoroutineContext().ensureActive()
            val uri = try { copy(url) } catch (_: MissingForkSource) { continue }
            check(uri.isNotBlank() && uri !in unique && uri !in copies.values)
            copies[url] = uri
        }
        currentCoroutineContext().ensureActive()
        return copies
    } catch (failure: Throwable) {
        withContext(NonCancellable) { rollback(copies.values) }
        throw failure
    }
}

internal fun UIMessagePart.copyForkAttachment(copy: (String) -> String?): UIMessagePart =
    mapLocalFileUrls { url ->
        checkNotNull(copy(url)?.takeIf { it.isNotBlank() && it != url }) { "分支附件复制失败，原对话保留。" }
    }

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    // v306 合并上游 2.5.3：分支标题按「原名(N)」自动避让同助手已有标题。
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
    config = source.config,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    val isCompression: Boolean = false,
    val compressionRecovered: Boolean = false,
    val autoDismiss: Boolean = !isCompression,
) {
    fun isVisibleIn(id: Uuid) = conversationId == null || conversationId == id
}

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

enum class CompressionModelSource {
    CURRENT_CHAT,
    FIXED,
}

private val inputTransformers by lazy {
    listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer,
        OcrTransformer,
    )
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val chatToolFactory: ChatToolFactory,
    // v1019：仅经典压缩复用官方请求工厂，智能/自动压缩和主对话不换路。
    // v1098: 同目标 Codex 智能摘要只复用其构造，不改变经典和普通聊天。
    private val requestFactory: ChatRequestFactory,
    private val toolApprovalReviewer: me.rerere.rikkahub.data.ai.ToolApprovalReviewer,
    private val documentReader: me.rerere.rikkahub.data.files.DocumentReader,
    // v2.5.0 合并保留：官方把它们收进 ChatToolFactory 了，但圆桌与子代理的
    // 工具组装（localTools.getTools / skillManager.listSkills）仍在使用这两个依赖。
    private val localTools: LocalTools,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
    private val agentThreadManager: me.rerere.rikkahub.agent.runtime.AgentThreadManager,
    // v310：谷歌账号通道的独立搜索工具（google_search）用同一个客户端执行
    private val geminiSearchClient: GeminiSearchClient,
    // 官方 3.1.2：后台命令的生命周期与完成通知
    private val backgroundShellManager: BackgroundShellManager,
    private val draftEditors: ChatDraftEditors,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    // v306 合并上游 2.5.3：底层换成官方 ConversationSessionManager（生命周期、引用计数、
    // 空闲回收都在里面），下面 getOrCreateSession / launchWithConversationReference 等
    // 调用名全部保留，作为转发层，避免 2707 行二改（圆桌等）跟着官方重构重写。
    // v323 合并 3.1.0：官方把会话落库抽成 ConversationStore。这里用现有仓库实现，
    // 行为与官方一致：新会话插入、已有会话更新。文件清理维持原 ChatService 的路径，不额外接管。
    private val conversationStore = object : ConversationStore {
        override suspend fun prepareWrite(): (Conversation) -> Conversation {
            val settings = settingsStore.settingsFlow.value
            return { it.bindConfig(settings).fillModelSnapshots(settings) }
        }

        override suspend fun write(previous: Conversation?, current: Conversation) {
            if (previous == null && !conversationRepo.existsConversationById(current.id)) {
                conversationRepo.insertConversation(current)
            } else {
                conversationRepo.updateConversation(current)
            }
        }
    }

    private val sessionManager = ConversationSessionManager(
        store = conversationStore,
        scope = appScope,
        createInitialConversation = { id ->
            Conversation.ofId(
                id = id,
                assistantId = settingsStore.settingsFlow.value.getCurrentAssistant().id
            )
        },
        onGenerationFinished = ::onSessionGenerationFinished,
    )

    // v306：per-session 写锁。官方 ConversationSession 的 state 是只读 StateFlow，
    // 不能再像旧版那样用 MutableStateFlow.update{} 做原子读改写（见 mutateAndSaveConversation
    // 的 v229 KDoc）。这把锁把「读 → 改 → 写回」整段串行化，恢复 v229 关闭的竞争窗口。
    private val conversationWriteLocks = ConcurrentHashMap<Uuid, Mutex>()

    private fun conversationWriteLock(conversationId: Uuid): Mutex =
        conversationWriteLocks.computeIfAbsent(conversationId) { Mutex() }

    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearErrors(conversationId: Uuid) {
        _errors.update { list -> list.filterNot { it.isVisibleIn(conversationId) } }
    }

    fun clearAllErrors(conversationId: Uuid? = null) {
        _errors.update { all -> if (conversationId == null) emptyList() else all.filterNot { it.visibleIn(conversationId) } }
    }

    private fun compressionError(error: Throwable, id: Uuid, title: String) {
        if (error is CancellationException) return
        val item = ChatError(title = title, error = error, conversationId = id, isCompression = true)
        _errors.update { it.addingCompressionError(item) }
    }

    private fun compressionSaved(id: Uuid) {
        _errors.update { all -> all.map { item ->
            if (item.isCompression && item.conversationId == id && !item.compressionRecovered)
                item.copy(compressionRecovered = true) else item
        } }
    }

    // v1024：手动压缩脱离页面生命周期；只管理这两条手动入口，不改主对话或自动压缩。
    internal val replyDrafts = me.rerere.rikkahub.data.ai.ReplyDrafts(appScope)
    private val manualCompressionTasks = ManualCompressionTaskRegistry(appScope)

    fun getManualCompressionJobFlow(conversationId: Uuid): Flow<Job?> =
        manualCompressionTasks.jobs.map { it[conversationId.toString()] }

    fun startManualCompression(
        conversationId: Uuid,
        additionalPrompt: String,
        modelSource: CompressionModelSource,
        customPrompt: String,
        autoCheck: (() -> Boolean)? = null,
    ): Job = manualCompressionTasks.launch(conversationId.toString()) {
        sessionManager.withSession(conversationId) {
            try {
                it.oneSummary {
                    // v1024：请求只使用本任务捕获的提示词/设置，全局写回只记下次默认值。
                    val taskPrompt = customPrompt.trim().ifBlank { DEFAULT_COMPRESS_PROMPT }
                    val taskSettings = settingsStore.awaitLoaded()
                    if (autoCheck == null) settingsStore.update { current ->
                        current.copy(
                            compressPrompt = taskPrompt,
                            compressUseClassicMode = false,
                        )
                    }
                    val session = getOrCreateSession(conversationId)
                    session.initialize(load = { conversationRepo.getConversationById(conversationId) })
                    val source = session.state.value
                    if (autoCheck?.invoke() == false) return@oneSummary
                    check(session.canStartNextTurn) { "请先结束当前回复或回答待处理的提问。" }
                    compressConversation(conversationId, source, additionalPrompt, modelSource,
                        confirmBeforeRequest = autoCheck,
                        expectedManualSource = source,
                        expectedManualIncarnation = session.incarnation,
                        manualPromptOverride = taskPrompt,
                        manualSettingsOverride = taskSettings).getOrThrow()
                    compressionSaved(conversationId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                compressionError(e, conversationId, context.getString(R.string.error_title_compress_conversation))
            }
        }
    }

    suspend fun cancelManualCompression(conversationId: Uuid) {
        manualCompressionTasks.cancel(conversationId.toString())?.join()
    }

    fun startManualClassicCompression(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int,
        // v1032：用户发言保护，和「上次选的是哪种压缩模式」一样全局记住，下次打开对话框还停在用户上次的选择。
        protectUserMessages: Boolean = false,
        boundary: ClassicBoundary? = null,
        autoCheck: (() -> Boolean)? = null,
    ): Job = manualCompressionTasks.launch(conversationId.toString()) {
        sessionManager.withSession(conversationId) {
            try {
                it.oneSummary {
                    // v1024：经典模式同样固定本任务设置；后续切对话不改变已发起任务的模型上下文。
                    val taskSettings = settingsStore.awaitLoaded()
                    // v1068: picking a position is a one-off, not an automatic mode change.
                    if (autoCheck == null && boundary?.byPosition != true) settingsStore.update {
                        it.copy(
                            compressUseClassicMode = true,
                            compressClassicProtectUserMessages = protectUserMessages,
                        )
                    }
                    if (autoCheck?.invoke() == false) return@oneSummary
                    compressConversationClassic(
                        conversationId, additionalPrompt, keepRecentMessages, protectUserMessages,
                        autoCheck = autoCheck,
                        manualSettingsOverride = taskSettings,
                        boundary = boundary,
                    ).getOrThrow()
                    compressionSaved(conversationId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                compressionError(e, conversationId, context.getString(R.string.error_title_compress_conversation))
            }
        }
    }

    // 生成完成流
    private val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // v1057: an explicit user deletion owns both the old row and the private draft record.
    // Mark before the DB commit so cold startup cannot mistake an interrupted delete for a new scratchpad.
    suspend fun deleteWithDraftBoundary(id: Uuid, deleteRow: suspend () -> Unit) = draftEditors.withinConfirmedDeletion {
        withContext(NonCancellable) {
            draftEditors.markDeleting(id)
            try { deleteRow() }
            catch (failure: Exception) {
                // If it actually committed, keep the marker for recovery; never re-admit a deleted draft.
                try { if (conversationRepo.existsConversationById(id)) draftEditors.unmarkDeleting(id) }
                catch (probe: Exception) { failure.addSuppressed(probe) }
                throw failure
            }
            sessionManager.get(id)?.markReplyStored()
            forkTransfers.forget(id)
            replyDrafts.dismiss(id)
            clearDeletedDraft(id)
        }
    }

    private suspend fun clearDeletedDraft(id: Uuid) {
        try { draftEditors.discard(id) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Log.w(TAG, "Could not remove private draft: ${failure.javaClass.simpleName}") }
    }

    fun cleanup() = runCatching { sessionManager.cleanup() }

    init {
        appScope.launch {
            backgroundShellManager.noticeEvents.collect { event ->
                when (event) {
                    is BackgroundShellNoticeEvent.Posted -> postNotice(event.conversationId, event.key, event.notice)
                    is BackgroundShellNoticeEvent.Withdrawn ->
                        sessionManager.get(event.conversationId)?.inbox?.withdraw(event.key)
                }
            }
        }
    }

    // ---- Session 管理 ----

    private fun onSessionGenerationFinished(session: ConversationSession, cause: Throwable?) {
        // 取消只来自停止（已自行暂停）或删除，这里再暂停会盖掉停止后用户发送时恢复的队列
        if (cause != null && cause !is CancellationException) session.inbox.pause()
        if (session.state.value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) {
            session.inbox.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
        }
        appScope.launch {
            // v1034 合并官方 3.2.0：先试自动压缩，压缩任务结束时会自己再回到 dispatchInbox。
            // 开关默认关闭（settings.enableAutoCompress = false），关掉时这里直接返回 null，
            // 与 v1033 行为逐字节一致。
            if (cause == null) {
                val settings = settingsStore.settingsFlow.value
                val special = session.state.value.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
                    ?.currentMessage?.specialBriefContext() == true
                val plan = settings.getAssistantById(session.state.value.assistantId)?.let { settings.autoPlanFor(it) }
                if (plan?.inPlace == true && plan.localFirst && !special && settings.groupChatConfigs[session.id]?.enabled != true) {
                    val fallback = trimAfterReplyIfNeeded(session)
                    if (fallback != null && launchAutoCompressIfNeeded(session, fallback) != null) return@launch
                } else if (launchAutoCompressIfNeeded(session) != null) return@launch
            }
            dispatchInbox(session.id)
        }
    }

    /**
     * v1034：官方 3.2.0 新增的「对话过长时自动压缩历史」——**只收官方的触发时机，
     * 执行一律走我们已有的那条压缩（智能 / 经典二选一）**。
     *
     * 为什么不照抄官方的 insertCompressionCheckpoint：
     * ① 官方那条只用它自己的摘要提示词、不读我们的 compressModelId（固定压缩模型）、
     *    也不带「用户原话逐字账本」——照抄等于把用户在我们设置里做的选择悄悄作废，
     *    这正是合并上游最该防的静默退化（PROJECT-MANUAL §5）；
     * ② 官方把压缩塞进生成任务槽（期间界面卡住、消息排队），而 v1024 是用户明确要的
     *    「压缩期间照样能切对话、能发消息」。
     * 所以这里分派给 startManualCompression / startManualClassicCompression：模式、
     * 压缩模型、用户发言保护、错误提示、后台任务登记全部沿用现状。
     */
    private class BriefFallback(val source: Conversation, val count: Int, val window: BriefWindow, val modelId: Uuid, val plan: AutoPlan)

    private fun launchAutoCompressIfNeeded(session: ConversationSession, fallback: BriefFallback? = null): Job? {
        synchronized(session) {
            val settings = settingsStore.settingsFlow.value
            if (!session.isInitialized || settings.getAssistantById(session.state.value.assistantId) == null) return null
            val plan = settings.autoPlanFor(session.state.value)
            if (!plan.inPlace || manualCompressionTasks.jobs.value[session.id.toString()] != null) return null
            // 正在生成 / 等审批 / 队列暂停时都不插队
            if (!session.canCheckFinishedCompression()) return null
            val conversation = session.state.value
            val reply = conversation.messageNodes.lastOrNull()?.currentMessage?.takeIf { it.role == MessageRole.ASSISTANT } ?: return null
            if (session.replyMessageId.value?.let { it != reply.id } == true || session.compressionSlot.isLocked) return null
            // v1077: terminal refusals never replay at the end. A temporary failure can use a newer measured step.
            if (reply.id == session.autoCompressedReplyId || (plan.during && session.midTurnSummaryRevision == session.generationRevision)) return null
            val model = settings.getChatModelOf(conversation) ?: return null
            if (!session.compressionFailures.permits(reply, settings.summaryRoute(plan, model),
                    settings.networkSetting.enableAutoRetry)) return null
            val measured = if (fallback != null) {
                if (!plan.localFirst || plan != fallback.plan || conversation.messageNodes != fallback.source.messageNodes ||
                    model.id != fallback.modelId || fallback.window != settings.replyWindow(conversation) ||
                    settings.groupChatConfigs[session.id]?.enabled == true) return null
                fallback.count
            } else conversation.inlineUsage(settings.replyWindow(conversation))
            if (!reachesAutoCompressThreshold(plan, model, measured)) return null
            val revision = session.incarnation
            val stillCurrent = {
                val live = settingsStore.settingsFlow.value
                val latest = session.state.value
                session.incarnation == revision && session.canCheckFinishedCompression() &&
                    latest.assistantId == conversation.assistantId && live.getAssistantById(latest.assistantId) != null &&
                    live.autoPlanFor(latest) == plan &&
                    live.getChatModelOf(latest)?.id == model.id && live.compressModelId == settings.compressModelId &&
                    live.compressPrompt == settings.compressPrompt &&
                    latest.messageNodes.lastOrNull { it.role == MessageRole.ASSISTANT }?.currentMessage?.id == reply.id
            }

            session.autoCompressedReplyId = reply.id
            return if (plan.classic) {
                startManualClassicCompression(
                    conversationId = session.id,
                    additionalPrompt = "",
                    keepRecentMessages = 0,
                    protectUserMessages = plan.protect,
                    autoCheck = stillCurrent,
                )
            } else {
                startManualCompression(
                    conversationId = session.id,
                    additionalPrompt = "",
                    modelSource = plan.summaryModel(),
                    customPrompt = settings.compressPrompt,
                    autoCheck = stillCurrent,
                )
            }
        }
    }

    /**
     * v1034 官方 3.2.0 的阈值判据：本轮上下文占用 ≥ 聊天模型窗口 × autoCompressThreshold。
     * 只在 enableAutoCompress 打开时才可能为 true；读不到占用、或模型没声明窗口长度时不压
     * （宁可不压，也不能拿 0 去比，那样每轮都会压一次）。
     */
    // v1076: percentage is only imported once. Both routes compare the exact same number.
    private fun reachesAutoCompressThreshold(plan: AutoPlan, model: Model, contextTokens: Int?): Boolean {
        if (!plan.inPlace || contextTokens == null) return false
        return plan.reached(contextTokens, model)
    }

    private fun AutoPlan.summaryModel() = when (modelSource) {
        AutoCompressModelSource.CURRENT_CHAT -> CompressionModelSource.CURRENT_CHAT
        AutoCompressModelSource.FIXED -> CompressionModelSource.FIXED
    }

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession =
        sessionManager.getOrCreate(conversationId)

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        sessionManager.acquire(conversationId)
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessionManager.release(conversationId)
    }

    // 转发层：语义与官方 launchWithSession 一致（acquire -> block -> release），
    // 保留无参 block 签名，既有调用点（含圆桌）一行不改。
    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = sessionManager.launchWithSession(conversationId) { block() }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> =
        sessionManager.getConversationFlow(conversationId)

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        sessionManager.getGenerationJobStateFlow(conversationId)

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        sessionManager.getProcessingStatusFlow(conversationId)

    // v1017: expose official floating-window/session state without changing existing ChatService behavior.
    fun getReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        sessionManager.getReplyMessageIdFlow(conversationId)

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        sessionManager.getGenerationStartedAtFlow(conversationId)

    // 2.4.13：后台生成保活。生成仍归 ChatService 管，这里只借前台服务的生命周期，
    // 让切到后台后流式生成不被系统杀进程打断。
    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        block: suspend () -> Unit,
    ): Job {
        if (!keepAliveInBackground) return appScope.launch(start = CoroutineStart.LAZY) { block() }

        return appScope.launch(start = CoroutineStart.LAZY) {
            val generationId = Uuid.random()
            val foregroundStarted = ChatGenerationForegroundService.acquire(
                context = context,
                generationId = generationId,
                conversationId = conversationId,
                activity = activity,
            )
            try {
                block()
            } finally {
                if (foregroundStarted) {
                    ChatGenerationForegroundService.release(context, generationId)
                }
            }
        }
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> = sessionManager.getConversationJobs()

    /** 任务槽里的任务在做什么，槽空着时是 null（v1034 合并官方 3.2.0） */
    fun getActivityFlow(conversationId: Uuid): Flow<SessionActivity?> =
        sessionManager.getActivityFlow(conversationId)

    // ---- 初始化对话 ----

    suspend fun initializeConversation(conversationId: Uuid, assistantId: Uuid? = null) {
        // v306 合并上游 2.5.3：官方 initialize(load: suspend () -> Conversation) 取代了
        // 旧 initializeOnce，并用 withSession 包住（acquire/release 引用计数，防止查库
        // 挂起期间会话被空闲回收）。官方 initialize 的并发安全（initializationMutex +
        // initialized 标志 + synchronized 双重检查）比旧版强，但 v229 硬保护必须保留 ——
        // 把判断搬进 load 闭包：生成中或内存已有消息时返回内存态（Session 内部不会覆盖）。
        sessionManager.withSession(conversationId) { session ->
        session.initialize(load = load@{
            // 生成已经开始时，内存态比数据库新，绝不能用旧快照覆盖。
            if (session.isGenerating) {
                Log.i(TAG, "initializeConversation: keep active in-memory state for $conversationId")
                return@load session.state.value
            }
            // v229 硬保护：内存里只要已经有消息，就绝不允许用「空的新对话」覆盖。
            // 旧版只看 isGenerating 这个瞬时状态，判断落空就会把刚写进去的用户消息冲掉。
            if (session.state.value.messageNodes.isNotEmpty()) {
                Log.i(TAG, "initializeConversation: memory already has messages, skip for $conversationId")
                return@load session.state.value
            }
            val conversation = conversationRepo.getConversationById(conversationId)
            if (session.isGenerating) {
                Log.i(TAG, "initializeConversation: generation started while loading $conversationId; keep memory")
                return@load session.state.value
            }
            if (session.state.value.messageNodes.isNotEmpty()) {
                Log.i(TAG, "initializeConversation: messages appeared while loading $conversationId; keep memory")
                return@load session.state.value
            }
            if (conversation != null) {
                settingsStore.updateAssistant(conversation.assistantId)
                conversation
            } else {
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.settingsFlowRaw.first()
                // v1061: pin the chosen IM assistant before building the preset, never override an existing chat.
                val assistant = assistantId?.let { currentSettings.getAssistantById(it) }
                    ?: currentSettings.getCurrentAssistant()
                if (assistantId != null) settingsStore.updateAssistant(assistant.id)
                Conversation.ofId(
                    id = conversationId,
                    assistantId = assistant.id,
                    newConversation = true
                ).updateCurrentMessages(assistant.presetMessages)
            }
        })
        }
    }

    // ---- 发送消息 ----

    fun getInboxFlow(conversationId: Uuid): StateFlow<InboxState> =
        getOrCreateSession(conversationId).inbox.state

    fun removeInboxItem(conversationId: Uuid, messageId: Uuid) {
        (sessionManager.get(conversationId)?.inbox?.remove(messageId) as? QueuedMessage)?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessionManager.get(conversationId)?.inbox?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        sessionManager.get(conversationId)?.inbox?.finishEdit(messageId, parts)
            ?.let(::cleanupQueuedAttachments)
        dispatchInbox(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessionManager.snapshot()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.map { it.state.value },
                    pendingMessages = currentSessions.flatMap {
                        it.inbox.state.value.messages + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeInbox(conversationId: Uuid) {
        sessionManager.get(conversationId)?.inbox?.resume()
        dispatchInbox(conversationId)
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true) {
        if (content.isEmptyInputMessage()) return
        // v314：群讨论里的「插话」——用户这句话进入讨论时间线本身，由群成员接着回应，
        // 不再交给助手单独回一条（用户 v314 拍板「A：我说的话成为讨论的一部分」）。
        // 判据只有一条：这个对话建过群。**没有群配置时这里什么都不做**，
        // 下面原样走官方路径，普通对话行为一字不变（PROJECT-MANUAL §4 禁区 #13）。
        if (answer && tryGroupInterjection(conversationId, content)) return
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(content, answer)
            dispatchInbox(conversationId)
        }
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!session.inbox.state.value.paused || session.inbox.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.inbox.state.value.messages.isEmpty()) session.inbox.resume()
            session.inbox.enqueue(listOf(UIMessagePart.Text(text)), reply = reply)
            dispatchInbox(conversationId)
        }
        return reply
    }

    /**
     * 放入一条运行时通知，例如后台命令结束。
     * 正在生成时这一轮在下一步请求模型前取走；空闲时主动开一轮，不用等用户再发消息。
     */
    fun postNotice(conversationId: Uuid, key: String, notice: UIMessagePart.Notice) {
        sessionManager.getOrCreate(conversationId).inbox.post(key, notice)
        dispatchInbox(conversationId)
    }

    /** 会话空闲时从收件箱开始下一轮：先发用户输入，只剩通知时单独开一轮 */
    private val homeDeleting = ConcurrentHashMap.newKeySet<Uuid>()

    private fun dispatchInbox(conversationId: Uuid): Job? {
        if (conversationId in homeDeleting || conversationRepo.wasRemovedFromHome(conversationId)) return null
        val session = sessionManager.get(conversationId) ?: return null
        synchronized(session) {
            // A pending tool approval is still part of the current turn.
            // v1034：官方 3.2.0 把「任务槽被占（含压缩任务）+ 等审批」收成一条 canStartNextTurn；
            // 我们原来那条「压缩中就不插队」的标记判据跟着没了（会话里这个字段已被官方删除），
            // 但**我们自己的「任何待处理工具」判据保留**——它比官方的 isAwaitingToolApproval 更严，
            // 是 v306 时代为了不重复回复加的，不能因为官方换了写法就放宽。
            if (!session.canStartNextTurn) return null
            if (session.state.value.currentMessages.any { message ->
                    message.parts.any { it is UIMessagePart.Tool && it.isPending }
                }) return null
            return when (val next = session.inbox.takeNext() ?: return null) {
                is InboxTurn.Message -> {
                    session.submittingMessage = next.message
                    sendQueuedMessage(session, next.message)
                }

                InboxTurn.Notices -> sendQueuedNotices(session)
            }
        }
    }

    /** 只有通知在等时开的一轮：通知存成一个 user 节点，模型的回复是它的下一个节点 */
    private fun sendQueuedNotices(session: ConversationSession): Job {
        val conversationId = session.id
        session.replyMessageId.value = null
        val job = launchGenerationJob(conversationId = conversationId) {
            try {
                val notices = session.inbox.takeNotices()
                if (notices.isEmpty()) return@launchGenerationJob
                val currentConversation = session.state.value
                val newConversation = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + notices.toNoticeNode(),
                )
                saveConversation(conversationId, newConversation)
                handleMessageComplete(conversationId)
                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.inbox.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_generation))
            }
        }
        session.setJob(job)
        return job
    }

    private fun List<UIMessagePart.Notice>.toNoticeNode() =
        UIMessage(role = MessageRole.USER, parts = this).toMessageNode()

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage): Job {
        val conversationId = session.id
        val content = queued.parts
        val answer = queued.answer
        // v1035：新回复在附件预处理前清掉旧小窗预览；只保存用户消息时不清。
        if (answer) session.trackFloatingReply(emptyList())
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
        ) {
            try {
                finishInterruptedPendingTools(conversationId)

                val currentConversation = session.state.value
                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: settings.getCurrentAssistant()
                // v1067: the picker, not the current queue consumer, owns the destination.
                val processedContent = preprocessUserInputParts(content, assistant)

                // 添加消息到列表
                // 等待中的通知存成用户消息之前的节点；不回复时留在收件箱，这一轮结束后单独开一轮
                val notices = if (answer) session.inbox.takeNotices() else emptyList()
                val newConversation = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes +
                        listOfNotNull(notices.takeIf { it.isNotEmpty() }?.toNoticeNode()) +
                        UIMessage(
                            role = MessageRole.USER,
                            parts = processedContent,
                        ).toMessageNode(),
                )
                saveConversation(conversationId, newConversation)
                session.submittingMessage = null

                // 开始补全
                if (answer) {
                    // v1067: save the message first, but never silently forward the clip after a queue switch.
                    if (processedContent.any { it is UIMessagePart.Video }) {
                        val now = settingsStore.settingsFlow.value
                        val chosen = now.getChatModelOf(newConversation)
                        check(me.rerere.rikkahub.data.codex.codexVideoDestinationMatches(processedContent,
                            chosen, chosen?.findProvider(now.providers))) {
                            "视频已保留，未转发到其他渠道。请切回选择视频时使用的模型后重新生成。"
                        }
                    }
                    handleMessageComplete(conversationId)
                }

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    check(!session.inbox.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT }
                        .joinToString("\n") { it.toText() }
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (queued.reply == null) _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                session.inbox.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            }
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
        }
        session.setJob(job)
        return job
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        // v1035：重生成期间不能把另一条旧回复当作本轮预览；不生成时保持原状。
        if (message.role == MessageRole.USER || regenerateAssistantMsg) session.trackFloatingReply(emptyList())

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = message.role == MessageRole.USER || regenerateAssistantMsg,
        ) {
            try {
                previousJob?.join()
                val conversation = session.state.value

                if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val node = conversation.getMessageNodeByMessageId(message.id)
                    val indexAt = conversation.messageNodes.indexOf(node)
                    val newConversation = conversation.copy(
                        messageNodes = conversation.messageNodes.subList(0, indexAt + 1)
                    )
                    saveConversation(conversationId, newConversation)
                    handleMessageComplete(conversationId)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessageId(message.id)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        if (nodeIndex < 0) return@launchGenerationJob
                        ensurePresetRow(session)
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex)
                    } else {
                        saveConversation(conversationId, conversation)
                    }
                }

                _generationDoneFlow.emit(conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.inbox.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
    }

    // ---- 圆桌模式 (v208: 主导式流程，照抄「单 AI 主导模式」的角色分工) ----

    /**
     * 页序槽位：数字小的排在前面。
     * 并发阶段谁先跑完不影响翻页顺序，避免同一组模型每次跑出来页序都不一样。
     */
    private object RoundTableSlot {
        const val CONTRACT = 0
        const val MEMBER_BASE = 100
        const val MAIN_DRAFT = 500
        const val REBUTTAL = 600

        /** v213：缺席检查点说明页，排在最终拍板之前 */
        const val GAP = 650
        const val SUMMARY = 700
    }

    /**
     * 本进程内记录哪些 node 是圆桌产物。
     * 「综合已有方案」据此精确定位，不会误抓用户普通换模型重新生成产生的多页消息。
     * 进程重启后记录会丢，此时退化为「最后一个多页助手节点」。
     */
    private val roundTableNodes = ConcurrentHashMap<Uuid, MutableSet<Uuid>>()

    private fun markRoundTableNode(conversationId: Uuid, nodeId: Uuid) {
        roundTableNodes
            .getOrPut(conversationId) { ConcurrentHashMap.newKeySet<Uuid>() }
            .add(nodeId)
    }

    fun findLatestRoundTableNodeId(conversationId: Uuid): Uuid? {
        val conversation = getConversationFlow(conversationId).value
        val known: Set<Uuid> = roundTableNodes[conversationId] ?: emptySet()
        conversation.messageNodes.lastOrNull { it.id in known }?.let { return it.id }
        return conversation.messageNodes.lastOrNull {
            it.role == MessageRole.ASSISTANT && it.messages.size > 1
        }?.id
    }

    /** 一次圆桌运行期间共享的上下文；原始 Conversation 只读，不被改写 */
    private class RoundTableContext(
        val conversationId: Uuid,
        val nodeId: Uuid,
        val settings: Settings,
        val assistant: Assistant,
        val conversation: Conversation,
        val baseMessages: List<UIMessage>,
        val tools: List<Tool>,
        val mainModel: Model,
        val writeMutex: Mutex,
        val pageLedger: RoundTablePageLedger = RoundTablePageLedger(),
        val pageWrites: MutableMap<Uuid, RoundTableWriteSlot> = mutableMapOf(),
        val slots: MutableMap<Uuid, Int>,
    ) {
        var owner: RoundTableRun? = null
        // v1079: previous pages stay visible until a real replacement is accepted.
        val replacing = mutableMapOf<Int, Map<Uuid, UIMessage>>()
        val life = RoundTableNodeLife(
            conversation.messageNodes.lastOrNull()?.id,
            conversation.messageNodes.lastOrNull()?.currentMessage?.id,
            conversation.messageNodes.any { it.id == nodeId },
        )
    }

    // v1079: use current compression decisions even when resuming a previously finished seat.
    // Validate the original page boundary without importing anything after the round started.
    private suspend fun currentTableHistory(ctx: RoundTableContext): List<UIMessage> =
        sessionManager.withSession(ctx.conversationId) { session ->
            if (!session.isInitialized) {
                session.initialize(load = { conversationRepo.getConversationById(ctx.conversationId) })
            }
            ctx.writeMutex.withLock {
                val live = session.state.value
                val active = ctx.owner == null || roundTableRuns[ctx.conversationId] === ctx.owner
                check(ctx.life.permits(live, ctx.nodeId, active)) { "这场圆桌已改变，请重新开启。" }
                ctx.conversation.refreshTableBriefs(ctx.baseMessages, live, ctx.nodeId)
            }
        }

    /**
     * 各阶段共用的助手副本。
     *
     * 只读操作（联网搜索、列目录、找文件、搜内容、读文件、查历史对话、时间）在并发下互不影响，
     * 每个角色都完整保留，不因为"它只是反驳员"就削弱检索能力。
     * 会改变东西的操作一律关掉：记忆写入、MCP（外部服务不可控）、技能（会引导模型动手）、
     * 剪贴板 / 朗读 / 向用户追问（多个模型同时用会互相打架）。
     */
    private fun asProposalOnlyAssistant(
        assistant: Assistant,
        allowReadOnlyTools: Boolean,
    ): Assistant = assistant.copy(
        enableMemory = false,
        mcpServers = emptySet(),
        enabledSkills = emptySet(),
        localTools = if (allowReadOnlyTools) {
            assistant.localTools.filter { it == LocalToolOption.TimeInfo }
        } else {
            emptyList()
        },
        enableWebSearch = allowReadOnlyTools && assistant.enableWebSearch,
        enableRecentChatsReference = allowReadOnlyTools && assistant.enableRecentChatsReference,
    )

    /**
     * 圆桌各阶段可用的工具集：只读检索，全角色相同。
     * 写入 / 修改 / 删除 / 执行 / 发布在这里根本不构造，不依赖提示词自律。
     */
    private suspend fun buildRoundTableTools(
        settings: Settings,
        assistant: Assistant,
        conversation: Conversation,
        allowReadOnlyTools: Boolean,
    ): List<Tool> {
        if (!allowReadOnlyTools) return emptyList()
        return buildList {
            if (assistant.enableWebSearch) addAll(createSearchTools(settings))
            // v300：这里**故意不传** host/modelId。本地工具在圆桌已被过滤到只剩时间提醒，
            // ask_user 根本不在名单里；不传即沿用默认值 = 行为与改前一字不差。
            addAll(localTools.getTools(assistant.localTools))
            if (assistant.enableRecentChatsReference) {
                addAll(createConversationTools(conversationRepo, assistant.id))
            }
            val workspaceId = assistant.workspaceId?.toString()
            // 列目录 / 按文件名找 / 搜内容（不需要 rootfs 安装）
            addAll(createRoundTableReadOnlyWorkspaceTools(workspaceId, workspaceRepository))
            // 读文件复用官方实现（支持 bind mount 与 rootfs 内部路径），只取只读那一个
            addAll(
                createWorkspaceToolsIfReady(workspaceId, conversation.workspaceCwd)
                    .filter { it.name == ROUND_TABLE_READ_FILE_TOOL || it.name == "workspace_read_lines" }
            )
        }
    }

    private fun roundTableInputTransformers(tools: List<Tool>) = buildList {
        addAll(inputTransformers)
        add(templateTransformer)
        // 有任意工作区工具时才注入工作区提示，否则模型会去调用不存在的工具
        if (tools.any { it.name.startsWith("workspace_") }) add(workspaceReminderTransformer)
    }

    private fun roundTableRoleLabel(role: RoundTableRole): String = context.getString(
        when (role) {
            RoundTableRole.CONTRACT -> R.string.round_table_role_contract
            RoundTableRole.MAIN_DRAFT -> R.string.round_table_role_main_draft
            RoundTableRole.EXPLORATION -> R.string.round_table_role_exploration
            RoundTableRole.REBUTTAL -> R.string.round_table_role_rebuttal
            RoundTableRole.FINAL -> R.string.round_table_role_final
        }
    )

    /**
     * 跑一个阶段。整个生成过程只在本协程的内存里进行，中途不碰共享的 Conversation 状态，
     * 因此并发阶段的多个模型可以真正同时跑而不互相覆盖（等价于各开一个分支的隔离效果，
     * 但不建临时对话、不改数据库）。
     *
     * @param materials 本阶段临时附加材料；不会写回对话，原始聊天记录保持不变
     */
    private suspend fun generateRoundTableProposal(
        settings: Settings,
        model: Model,
        assistant: Assistant,
        conversation: Conversation,
        baseMessages: List<UIMessage>,
        tools: List<Tool>,
        role: RoundTableRole,
        materials: List<RoundTableMaterial>,
        continueFrom: String? = null,
        stableMessageId: Uuid? = null,
        progress: RoundTableProgress,
        onProgress: (Int) -> Unit,
        onStream: suspend (UIMessage) -> Unit = {},
    ): UIMessage {
        var lastMessage: UIMessage? = null
        val stageMessage = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(buildRoundTableStageMessage(role, materials))),
        )
        // v223 续跑：把这个位置已经产出的内容作为上文回灌，并明确要求接着写。
        // 不这样做的话「继续」只会让模型从头重写一遍，钱花两次、内容还重复。
        val continuationMessages = progress.continuationMessages.ifEmpty {
            if (continueFrom.isNullOrBlank()) emptyList() else listOf(
                UIMessage.assistant(continueFrom), UIMessage.user(ROUND_TABLE_CONTINUE_INSTRUCTION),
            )
        }
        generationLoop.roundTableText(
            settings = settings,
            model = model,
            conversation = conversation,
            // 原始上文 + 本阶段临时说明（+ 续跑上文）；临时部分不入库
            messages = baseMessages + stageMessage + continuationMessages,
            assistant = assistant,
            inputTransformers = roundTableInputTransformers(tools) + progress,
            outputTransformers = outputTransformers,
            tools = tools,
        ).collect { chunk ->
            when (chunk) {
                is GenerationChunk.Messages -> {
                    chunk.messages.lastOrNull()?.let { last ->
                        // 续跑时把已产出内容与新增内容拼成一份完整产出，
                        // 这样字数判定、拍板材料、页面显示都是完整的
                        val merged = mergeRoundTableContinuation(
                            prefix = continueFrom, priorParts = progress.priorParts,
                            message = last.copy(modelId = model.id),
                        ).let { message ->
                            stableMessageId?.let { message.copy(id = it) } ?: message
                        }
                        lastMessage = merged
                        // v276：续跑字数只报本次新增，不要把旧前缀算成新模型产出
                        onProgress(
                            roundTableContinuationDelta(continueFrom, merged.toText())
                        )
                        onStream(merged)
                    }
                }
            }
        }
        return lastMessage
            ?: error(context.getString(R.string.round_table_error_empty))
    }

    /**
     * v223：把续跑产出与之前已经写好的内容拼成一份完整产出。
     *
     * 只拼接，不加任何过渡语；用户在面板上通过「已续跑 N 次」知道这一页是接着写的。
     * 注意用 copy 保留原消息的 id 与 finishReason —— 前者保证覆盖同一页而不是新增一页，
     * 后者是截断识别的依据。
     *
     * v272：拼接前先做程序级去重 —— 模型无视「从中断处接着写」、把旧内容从头复述
     * 一遍时（真机实锤），剪掉新增内容开头逐字复述旧前缀的部分，否则用户看到的
     * 就是「续跑=推倒重来」。主对话 v268 起就有这道保护，圆桌此前没有。
     */
    private fun mergeRoundTableContinuation(
        prefix: String?, priorParts: List<UIMessagePart>, message: UIMessage,
    ): UIMessage {
        if (prefix.isNullOrBlank() && priorParts.isEmpty()) return message
        val deduped = stripRoundTableContinuationDuplication(message, prefix.orEmpty().trim())
        val prior = priorParts.ifEmpty { listOf(UIMessagePart.Text(prefix.orEmpty().trimEnd())) }
        return deduped.copy(parts = prior + deduped.parts)
    }

    /**
     * v272：圆桌续跑的去重入口（复用主对话的 [stripResumeDuplication]，含 60 字
     * 逐字阈值与「从头重写 / 复述结尾」双向匹配，短内容与巧合重合不会被误剪）。
     * 命中时把新增内容里的全部 Text part 折叠成去重后的一份；思考等非 Text part 原位保留。
     */
    // v1095：不再折叠；只移除重复前缀，保留工具之间的正文顺序。
    private fun stripRoundTableContinuationDuplication(
        message: UIMessage,
        prefix: String,
    ): UIMessage {
        if (prefix.isBlank()) return message
        val textParts = message.parts.filterIsInstance<UIMessagePart.Text>()
        if (textParts.isEmpty()) return message
        val newText = textParts.joinToString("") { it.text }
        val dedupedText = tableResumeText(prefix, newText) { old, fresh -> stripResumeDuplication(old, fresh) }
        if (dedupedText == newText) return message
        val rebuilt = mutableListOf<UIMessagePart>()
        // v1095: remove only repeated characters. Leave tool calls between their original texts.
        var skip = newText.length - dedupedText.length
        message.parts.forEach { part ->
            if (part is UIMessagePart.Text && skip > 0) {
                if (skip < part.text.length) rebuilt.add(part.copy(text = part.text.drop(skip)))
                skip = (skip - part.text.length).coerceAtLeast(0)
            } else rebuilt.add(part)
        }
        return message.copy(parts = rebuilt)
    }

    /**
     * 把一页写进指定 node（不存在则新建）。读-改-写整体在 mutex 内串行，
     * 保证多个模型同时落笔时不会互相覆盖；页内顺序按 slot 稳定排序。
     */
    private suspend fun writeRoundTablePage(
        ctx: RoundTableContext,
        message: UIMessage,
        slot: Int,
        select: Boolean,
        persist: Boolean,
        replacePrevious: Boolean = false,
        isCurrent: () -> Boolean = { true },
    ) = ctx.writeMutex.withLock {
        if (!isCurrent()) return@withLock
        // v1029：给圆桌页打上来源标记。对话里仍然保留搜索、工具与思考记录（用户能回看），
        // 只有「讨论只保留发言正文」打开时，拼下一次请求才会剥掉它们。
        // 不在这里裁剪数据 —— 与讨论群组同一口径：只影响请求，不删记录。
        // v1066: add completed attempts only to the main page. Process chat rows remain per-attempt.
        val stored = ctx.pageLedger.display(message.copy(fromRoundTable = true))
        ctx.slots[stored.id] = slot
        val writer = ctx.pageWrites.getOrPut(stored.id) { RoundTableWriteSlot(ctx.slots) }
        // select=false 时保持用户当前正在看的那一页，不把焦点抢走
        sessionManager.withSession(ctx.conversationId) { target ->
            if (!target.isInitialized) {
                val initial = conversationRepo.getConversationById(ctx.conversationId) ?: return@withSession
                target.initialize(load = { initial })
            }
            if (persist && conversationRepo.wasRemovedFromHome(ctx.conversationId)) return@withSession
            val updated = target.tryUpdate { live ->
                val owner = ctx.owner
                val active = owner == null || roundTableRuns[ctx.conversationId] === owner
                if (!ctx.life.permits(live, ctx.nodeId, active)) return@tryUpdate null
                val published = writer.publishPage(live, ctx.nodeId, stored, select, isCurrent) ?: return@tryUpdate null
                ctx.life.published()
                if (replacePrevious && isCurrent()) {
                    val previous = ctx.replacing[slot].orEmpty()
                    val swapped = published.swapTablePages(ctx.nodeId, stored.id, previous)
                    if (swapped !== published) {
                        ctx.replacing.remove(slot)
                        val kept = swapped.messageNodes.first { it.id == ctx.nodeId }.messages.mapTo(hashSetOf()) { it.id }
                        previous.keys.filterNot { it in kept }.forEach { ctx.slots.remove(it) }
                    }
                    swapped
                } else published
            }
            if (persist && updated != null) target.flush()
        }
    }

    // v1079: queue the original slots, not their later edits. A validation failure or a failed
    // request leaves the previous proposal on the main page, not just in the process chat.
    private suspend fun stageTableReplacement(ctx: RoundTableContext, slot: Int) = ctx.writeMutex.withLock {
        val row = sessionManager.get(ctx.conversationId)?.state?.value?.messageNodes?.firstOrNull { it.id == ctx.nodeId }
        if (row != null) {
            val previous = row.messages.filter { ctx.slots[it.id] == slot }.associateBy { it.id }
            if (previous.isNotEmpty()) ctx.replacing[slot] = previous + ctx.replacing[slot].orEmpty()
        }
    }

    /** v209：删掉某个槽位已经写下的页（用于拍板重试前清掉上一次没写完的残页） */
    private suspend fun removeRoundTablePages(ctx: RoundTableContext, slot: Int) =
        ctx.writeMutex.withLock {
            val ids = ctx.slots.filterValues { it == slot }.keys.toSet()
            if (ids.isEmpty()) return@withLock
            val conversation = getConversationFlow(ctx.conversationId).value
            val nodes = conversation.messageNodes.toMutableList()
            val nodeIndex = nodes.indexOfFirst { it.id == ctx.nodeId }
            if (nodeIndex < 0) return@withLock
            val node = nodes[nodeIndex]
            val kept = node.messages.filterNot { it.id in ids }
            // 有其它消息保留：只删掉属于这个槽位的页（保持原行为）
            if (kept.isNotEmpty() && kept.size != node.messages.size) {
                val keepSelectedId = node.messages.getOrNull(node.selectIndex)?.id
                val newSelectIndex = kept.indexOfFirst { it.id == keepSelectedId }
                    .let { if (it >= 0) it else kept.lastIndex }
                nodes[nodeIndex] = node.copy(messages = kept, selectIndex = newSelectIndex)
            } else if (kept.isEmpty()) {
                // v276：整个圆桌节点里的页都被删空时，删除整节点而不是留下空节点。
                // 只有这个节点全是待删页时才会走到这（contains其它消息时 kept 非空），
                // 因此不会误删包含其它消息的节点。
                nodes.removeAt(nodeIndex)
            } else {
                // kept.size == node.messages.size：没有匹配的页，什么都不用改
                return@withLock
            }
            ids.forEach { ctx.slots.remove(it) }
            if (kept.isEmpty()) ctx.life.removedForRetry()
            saveConversation(
                ctx.conversationId,
                conversation.copy(messageNodes = nodes, updateAt = Instant.now()),
            )
        }

    // ---- v224：圆桌位置的「独立对话」----

    /**
     * v224：每个圆桌位置对应一条**真实对话**。
     *
     * 用户原话：「我想要的是点击『查看过程』可以直接进入那个对话观看过程，不要这种」。
     *
     * v223 的做法是自绘一个只读页面去读主对话里的那一页，看着就不像对话；
     * 现在改成位置开跑时真的建一条 Conversation，模型的思考 / 工具调用 / 正文
     * 实时写进去，界面只负责跳转到普通聊天页（[Screen.Chat]），
     * 于是气泡、思考折叠、工具卡片、Markdown、自动滚动、长按复制全部是原生的。
     *
     * 这些过程对话统一归到助手下的「圆桌过程」文件夹：抽屉里的对话列表只列
     * 未归类会话（`getUnfiledConversationsOfAssistantPaging`），所以不会挤占
     * 用户平时的对话列表，但随时能点进去，圆桌结束后也能回头翻。
     */
    private val roundTableFolderMutex = Mutex()

    private suspend fun ensureRoundTableProcessFolder(assistantId: Uuid): Uuid? =
        roundTableFolderMutex.withLock {
            runCatching {
                val name = context.getString(R.string.round_table_seat_folder_name)
                folderRepository.getFoldersOfAssistant(assistantId).first()
                    .firstOrNull { it.name == name }
                    ?.id
                    ?: folderRepository.createFolder(assistantId, name).id
            }.onFailure {
                Log.w(TAG, "ensureRoundTableProcessFolder failed", it)
            }.getOrNull()
        }

    /** 为某个位置新建过程对话；建不出来也不能影响圆桌本身，失败返回 null */
    private suspend fun createRoundTableSeatConversation(
        ctx: RoundTableContext,
        seat: RoundTableSeat,
    ): Uuid? = runCatching {
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = ctx.assistant.id,
            title = context.getString(
                R.string.round_table_seat_chat_title,
                roundTableSeatLabel(seat),
                seat.modelName.ifBlank { "-" },
            ),
            messageNodes = emptyList(),
            folderId = ensureRoundTableProcessFolder(ctx.assistant.id),
            workspaceCwd = ctx.conversation.workspaceCwd,
        )
        conversationRepo.insertConversation(conversation)
        conversation.id
    }.onFailure {
        Log.w(TAG, "createRoundTableSeatConversation failed", it)
    }.getOrNull()

    /**
     * 一轮「提问 + 回答」在过程对话里占的两个节点。
     *
     * 每次尝试（首跑 / 重试 / 换模型 / 续跑，都会让 attempt +1）都是新的一轮，
     * 于是过程对话看起来就是一问一答往下接，用户能看清「我喊过继续」这件事。
     */
    private class RoundTableSeatTurn(
        val userNodeId: Uuid = Uuid.random(),
        val userMessageId: Uuid = Uuid.random(),
        val assistantNodeId: Uuid = Uuid.random(),
    ) {
        // v1066: one immutable reference while streaming, guarded by seatChatMutex.
        var lastMirror: UIMessage? = null
        private val processId = Uuid.random()
        var carriedParts = 0
        var carriedText = false
        fun currentOnly(page: UIMessage): UIMessage {
            if (carriedParts == 0) return page.copy(id = processId)
            val first = page.parts.firstOrNull()
            val pad = if (!carriedText && first is UIMessagePart.Text && first.text.isEmpty() &&
                first.metadata?.containsKey(ROUND_TABLE_PAGE_META_ROLE) == true) 1 else 0
            return page.copy(id = processId, parts = page.parts.drop(carriedParts + pad))
        }
        val firstWrite = RoundTableWriteSlot()
    }

    /**
     * 把一轮内容写进位置自己的过程对话（幂等：同一轮反复调用是原地更新）。
     *
     * v1095：先发布到最新会话内存，再按普通聊天的串行保存机制落库。
     */
    private suspend fun mirrorRoundTableSeatTurn(
        conversationId: Uuid,
        turn: RoundTableSeatTurn,
        userText: String?,
        assistantMessage: UIMessage?,
        isCurrent: () -> Boolean,
    ) {
        try {
            sessionManager.withSession(conversationId) { target ->
                if (!target.isInitialized) {
                    val original = conversationRepo.getConversationById(conversationId) ?: return@withSession
                    target.initialize(load = { original })
                }
                if (!isCurrent() || conversationRepo.wasRemovedFromHome(conversationId) ||
                    !conversationRepo.existsConversationById(conversationId)) return@withSession
                val generation = target.incarnation
                val update = target.tryUpdate { current ->
                    if (!isCurrent() || generation != target.incarnation) return@tryUpdate null
                    if (userText != null) {
                        if (current.messageNodes.any { it.id == turn.userNodeId }) return@tryUpdate null
                        val user = UIMessage.user(userText).copy(id = turn.userMessageId)
                        current.copy(messageNodes = current.messageNodes + MessageNode(
                            id = turn.userNodeId, messages = listOf(user), selectIndex = 0), updateAt = Instant.now())
                    } else {
                        val value = assistantMessage ?: return@tryUpdate null
                        val anchor = current.messageNodes.firstOrNull { it.id == turn.userNodeId }
                        if (anchor?.currentMessage?.id != turn.userMessageId) return@tryUpdate null
                        val node = current.messageNodes.firstOrNull { it.id == turn.assistantNodeId }
                        val prior = turn.lastMirror
                        if (prior == null && node != null || prior != null &&
                            (node?.currentMessage?.id != prior.id || node.currentMessage.parts != prior.parts ||
                                node.currentMessage.replyBrief != null)) return@tryUpdate null
                        val next = if (node == null) turn.firstWrite.settle(current, turn.assistantNodeId, value,
                            turn.userNodeId, false) else turn.firstWrite.publishPage(current,turn.assistantNodeId,value,false,isCurrent)
                        if (next != null) turn.lastMirror = value
                        next
                    }
                }
                if (update != null) target.persistReply(generation) { isCurrent() &&
                    !conversationRepo.wasRemovedFromHome(conversationId) && conversationRepo.existsConversationById(conversationId) }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Log.w(TAG, "mirrorRoundTableSeatTurn failed", failure) }
    }

    /** 往过程对话追加一条独立的助手说明（超时、被停止、模型缺失等），单独占一个节点 */
    private suspend fun appendRoundTableSeatNote(
        conversationId: Uuid,
        text: String,
        modelId: Uuid?,
        isCurrent: () -> Boolean,
    ) {
        if (text.isBlank()) return
        runCatching {
            val note = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(text)),
                modelId = modelId,
            )
            sessionManager.withSession(conversationId) { target ->
                if (!target.isInitialized) {
                    val original = conversationRepo.getConversationById(conversationId) ?: return@withSession
                    target.initialize(load = { original })
                }
                if (conversationRepo.wasRemovedFromHome(conversationId) || !conversationRepo.existsConversationById(conversationId)) return@withSession
                val change = target.tryUpdate { live ->
                    if (!isCurrent()) null else live.copy(
                        messageNodes = live.messageNodes + note.toMessageNode(), updateAt = Instant.now(),
                    )
                }
                if (change != null) target.flush()
            }
        }.onFailure {
            Log.w(TAG, "appendRoundTableSeatNote failed", it)
        }
    }

    /**
     * 主模型最终拍板。结果作为最后一页；只在第一次出现时选中它，
     * 之后的流式更新不再抢焦点，用户可以随时翻回去看前面的方案。
     *
     * v213：拍板模型改为传入（座位上的模型可以被换掉），并把进度回报出去供看门狗判活。
     */
    private suspend fun summarizeRoundTable(
        ctx: RoundTableContext,
        proposals: List<RoundTableProposal>,
        rebuttal: String,
        sharedMaterials: List<RoundTableMaterial>,
        summaryPrompt: String,
        model: Model = ctx.mainModel,
        continueFrom: String? = null,
        stableMessageId: Uuid? = null,
        progress: RoundTableProgress = RoundTableProgress(),
        onActivity: (Int) -> Unit = {},
        onSnapshot: suspend (UIMessage) -> Unit = {},
        isCurrent: () -> Boolean = { true },
    ): UIMessage? {
        val summaryMessages = currentTableHistory(ctx) + UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text(
                    buildRoundTableSummaryMessage(
                        basePrompt = summaryPrompt,
                        proposals = proposals,
                        rebuttal = rebuttal,
                        sharedMaterials = sharedMaterials,
                    )
                )
            ),
        )
        // v223 续跑拼接（与 generateRoundTableProposal 一致）
        val continuationMessages = progress.continuationMessages.ifEmpty {
            if (continueFrom.isNullOrBlank()) emptyList() else listOf(
                UIMessage.assistant(continueFrom), UIMessage.user(ROUND_TABLE_CONTINUE_INSTRUCTION),
            )
        }
        var lastCheckpointAt = 0L
        var lastPreviewAt = 0L
        var firstWrite = true
        var summaryMessage: UIMessage? = null
        withTablePreviews { previews ->
            generationLoop.roundTableText(
                settings = ctx.settings,
                model = model,
                conversation = ctx.conversation,
                messages = summaryMessages + continuationMessages,
                assistant = ctx.assistant,
                inputTransformers = roundTableInputTransformers(ctx.tools) + progress,
                outputTransformers = outputTransformers,
                tools = ctx.tools,
            ).collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        chunk.messages.lastOrNull()?.let { last ->
                            val merged = mergeRoundTableContinuation(
                                prefix = continueFrom, priorParts = progress.priorParts,
                                message = last.copy(modelId = model.id),
                            ).let { message ->
                                stableMessageId?.let { message.copy(id = it) } ?: message
                            }
                            summaryMessage = merged
                            // v276：续跑字数只报本次新增，不要把旧前缀算成新模型产出
                            onActivity(
                                roundTableContinuationDelta(continueFrom, merged.toText())
                            )
                            onSnapshot(merged)
                            if (!roundTablePreviewAllowed(continueFrom, merged.toText())) return@let
                            val now = SystemClock.elapsedRealtime()
                            if (lastPreviewAt != 0L && now - lastPreviewAt < 90L) return@let
                            lastPreviewAt = now
                            previews.offer {
                                val save = now - lastCheckpointAt >= GENERATION_CHECKPOINT_INTERVAL_MS
                                if (save) lastCheckpointAt = now
                                writeRoundTablePage(
                                    ctx = ctx, message = merged.asTableConclusion(), slot = RoundTableSlot.SUMMARY,
                                    select = firstWrite, persist = save, isCurrent = isCurrent,
                                )
                                firstWrite = false
                            }
                        }
                    }
                }
            }
        }
        val finished = summaryMessage?.finishReasoning()
        if (finished != null && (continueFrom.isNullOrBlank() || roundTableContinuationDelta(continueFrom, finished.toText()) > 0)) {
            withContext(NonCancellable) {
                writeRoundTablePage(
                    ctx = ctx,
                    message = finished.asTableConclusion(),
                    slot = RoundTableSlot.SUMMARY,
                    select = false,
                    persist = true,
                    isCurrent = isCurrent,
                )
            }
        }
        return finished
    }

    // ---- v213：圆桌座位运行时（每个位置都能单独停止、换模型、重试、跳过）----

    /** 一页圆桌产物的座位标记，写进 Text part 的 metadata；不会发给模型，只用于本地识别 */
    private val ROUND_TABLE_META_ROLE = ROUND_TABLE_PAGE_META_ROLE
    private val ROUND_TABLE_META_SEAT = "rt_seat"
    private val ROUND_TABLE_META_ATTEMPT = "rt_attempt"
    private val ROUND_TABLE_META_USABLE = "rt_usable"
    private val ROUND_TABLE_META_NOTICE = "rt_notice"

    private val roundTableRuns = ConcurrentHashMap<Uuid, RoundTableRun>()
    private val roundTableRunStates = ConcurrentHashMap<Uuid, MutableStateFlow<RoundTableRunState?>>()

    /**
     * v223：最近一轮圆桌的续跑控制器。
     *
     * 原来的生命周期在 runRoundTable finally 中会销毁协调器；这样「只出方案」模式一结束，
     * 用户即使看到某个座位被截断，也没有任何执行者可以接住 Continue 指令。
     * 保留这个轻量句柄（不保留网络连接，只保留纯内存协调对象和材料闭包），
     * 直到下一轮圆桌覆盖它，保证结束后仍能对单个座位续跑。
     */
    private data class RoundTableContinuationContext(
        val history: RoundTableContext,
        val coordinator: RoundTableCoordinator,
        val freezeReceipts: () -> Unit,
        val materialsFor: (RoundTableSeat) -> List<RoundTableMaterial>,
    )

    private val roundTableContinuationContexts = ConcurrentHashMap<Uuid, RoundTableContinuationContext>()

    private fun roundTableNow(): Long = SystemClock.elapsedRealtime()

    private fun roundTableRunStateFlow(conversationId: Uuid): MutableStateFlow<RoundTableRunState?> =
        roundTableRunStates.getOrPut(conversationId) { MutableStateFlow(null) }

    /** 界面订阅它来显示圆桌控制面板（每个座位一行，带停止/换人/跳过按钮） */
    internal fun getRoundTableRunFlow(conversationId: Uuid): StateFlow<RoundTableRunState?> =
        roundTableRunStateFlow(conversationId).asStateFlow()

    private fun publishRoundTableState(run: RoundTableRun) {
        val snapshot = run.snapshot()
        roundTableRunStateFlow(snapshot.conversationId).value = snapshot
    }

    /**
     * 对某一个座位下指令：停止 / 跳过 / 重试 / 换模型。
     *
     * 只影响这一个位置：别的模型该跑的继续跑，已经出结果的一律保留。
     */
    internal fun controlRoundTableSeat(
        conversationId: Uuid,
        seatId: String,
        command: RoundTableSeatCommand,
    ): Boolean {
        val run = roundTableRuns[conversationId] ?: return false
        val before = run.snapshot()
        val beforeSeat = before.seat(seatId) ?: return false

        // v229：这些指令会让座位重新开跑
        val revives = command is RoundTableSeatCommand.Retry ||
            command is RoundTableSeatCommand.Replace ||
            command is RoundTableSeatCommand.Continue
        // 当前有没有执行协程在负责这个座位
        val scheduled = run.isSeatClaimed(seatId)
        // v239：上一条指令还挂在那儿没人接住 —— 说明负责这个座位的执行协程
        // 已经被卡死的上游拖住了。用户这次点击必须走「不等任何人」的强制通道。
        val commandStuck = run.peekCommand(seatId) != null

        // v229 修复死锁：没人负责这个座位时，停止 / 跳过必须**就地落终态**。
        // 旧行为是把指令排进队列等执行协程消费，可是那一组的调度器可能早就退出了
        // （例如最终综合阶段跑完），于是指令永远没人处理：界面停在「排队中」，
        // 「停止」按了没反应、「重试」「继续输出」按钮又都不显示，整个位置焊死。
        //
        // v239 把判据从「没人负责」扩大到「没人负责 **或** 上一条指令没人接」。
        // 真机事故：座位明明有执行协程（scheduled=true），但那个协程卡在一个
        // 「连接不断、一个字不推」的上游上，于是停止指令排进队列后永远不被消费 ——
        // 停止按钮变灰、跳过点了没反应、整场焊死，前面几个位置跑出来的方案一起作废。
        if ((!scheduled || commandStuck) && !revives) {
            when (command) {
                is RoundTableSeatCommand.Stop,
                is RoundTableSeatCommand.Timeout,
                    -> {
                    if (beforeSeat.status.isTerminal) return false
                    // 先断开连接、作废这次尝试，再落终态。
                    // 顺序反了的话，那个上游稍后吐出来的结果会把「已停止」覆盖回去。
                    run.invalidateAttempt(seatId)
                    run.markStopped(seatId)
                    publishRoundTableState(run)
                    forceSettleRoundTablePage(conversationId, seatId, skipped = false)
                    return true
                }

                is RoundTableSeatCommand.Skip -> {
                    run.invalidateAttempt(seatId)
                    run.markSkipped(seatId)
                    publishRoundTableState(run)
                    forceSettleRoundTablePage(conversationId, seatId, skipped = true)
                    return true
                }

                else -> Unit
            }
        }

        // v229：复活类指令在没人负责时，必须自己补起一个执行协程。
        // 这条路径同时覆盖两种情况：圆桌已经收工，以及某一阶段的调度器刚退出的窗口期。
        val rescueContext = if (revives && !scheduled) {
            roundTableContinuationContexts[conversationId] ?: return false
        } else {
            null
        }
        if (!revives && before.isFinished) return false

        val accepted = if (revives) {
            val ctx = roundTableContinuationContexts[conversationId]?.history ?: return false
            val live = sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
            if (live != null && ctx.life.permits(live, ctx.nodeId, ctx.owner === run) &&
                run.submitForTableHistory(seatId, command, ctx.conversation, ctx.baseMessages, live)) true
            else {
                addError(IllegalStateException("本场圆桌前的对话或回答版本已改变，已保留原方案，请从当前对话重新开启圆桌。"), conversationId)
                false
            }
        } else run.submitCommand(seatId, command)
        if (!accepted) return false

        if (rescueContext != null) {
            // 补跑：把阶段恢复成这个座位所属的阶段，并单独跑它一个
            run.setPhase(
                when (beforeSeat.role) {
                    RoundTableRole.FINAL -> RoundTableRunPhase.SUMMARY
                    RoundTableRole.REBUTTAL -> RoundTableRunPhase.REBUTTAL
                    else -> RoundTableRunPhase.PROPOSALS
                }
            )
            publishRoundTableState(run)
            appScope.launch {
                try {
                    rescueContext.coordinator.runGroup(listOf(seatId)) {
                        rescueContext.materialsFor(run.seat(seatId) ?: beforeSeat)
                    }
                } catch (e: CancellationException) {
                    // 新一轮圆桌或 App 生命周期取消时不吞掉取消信号；座位状态由 finally 统一收尾
                    throw e
                } finally {
                    if (run.snapshot().activeSeats.isEmpty()) {
                        run.setPhase(RoundTableRunPhase.FINISHED)
                        publishRoundTableState(run)
                    }
                }
            }
        } else {
            publishRoundTableState(run)
        }
        return true
    }

    /**
     * v239：强制处置一个座位之后，把「半截内容 / 说明页」补写进对话。
     *
     * 座位状态已经在调用处就地改好（界面立刻有反应），这里只负责事后补页面：
     * 写页面要碰数据库、可能慢，但绝不能让它挡住状态更新 —— 那正是旧死锁的教训。
     */
    private fun forceSettleRoundTablePage(
        conversationId: Uuid,
        seatId: String,
        skipped: Boolean,
    ) {
        val coordinator = roundTableContinuationContexts[conversationId]?.coordinator ?: return
        val stopped = coordinator.run.seat(seatId) ?: return
        val expected = if (skipped) RoundTableSeatStatus.SKIPPED else RoundTableSeatStatus.STOPPED
        if (stopped.status != expected) return
        appScope.launch {
            if (!coordinator.run.isCurrentAttempt(seatId, stopped.attempt)) return@launch
            runCatching { coordinator.writeForcedSettleNotice(seatId, skipped, stopped.attempt) }
        }
    }

    /**
     * v239：把主对话原文 + 本会话已派出子代理的最新结论，组装成一段纯文本给子代理看。
     *
     * 用户原话：「可以自己选择给不给全部上文，但不能做不到给不了全部上文。」
     * 在此之前主模型没有任何办法导出自己的对话原文，`context_summary` 只能是手打转述。
     *
     * 刻意每次调用时**重新读一遍最新对话**（而不是复用装配工具那一刻的快照）：
     * 主模型往往是在一轮对话进行到一半时才派子代理，用旧快照就会漏掉最近几条，
     * 也漏掉刚刚跑完的那几个子代理的结论 —— 而那恰恰是最该带上的部分。
     *
     * 组装放在 service 侧、agent 包只收字符串，所以三向隔离红线不动。
     */
    private suspend fun buildAgentFullContext(
        conversationId: Uuid,
        maxChars: Int,
    ): String {
        val latest = getConversationFlow(conversationId).value
        val digests = runCatching {
            agentThreadManager.list(conversationId.toString()).map { thread ->
                AgentContextFeed.ThreadDigest(
                    id = thread.id,
                    role = thread.role.name,
                    status = thread.status.name,
                    activeModelId = thread.activeModelId,
                    taskPreview = thread.task,
                    conclusion = AgentReport.decode(thread.reportJson)?.conclusion
                        ?: thread.reportJson.orEmpty(),
                )
            }
        }.getOrDefault(emptyList())
        return AgentContextFeed.render(
            messages = latest.currentMessages,
            threads = digests,
            maxChars = maxChars,
        )
    }

    /** 手动把"疑似无效"的那一页重新算进（或排除出）最终拍板材料 */
    fun setRoundTableSeatIncluded(conversationId: Uuid, seatId: String, include: Boolean) {
        val run = roundTableRuns[conversationId] ?: return
        run.setIncludeInSummary(seatId, include)
        publishRoundTableState(run)
    }

    /** 缺席检查点上的选择：补齐 / 用现有材料继续 / 结束本轮 */
    internal fun resolveRoundTableGap(conversationId: Uuid, decision: RoundTableGapDecision): Boolean {
        val run = roundTableRuns[conversationId] ?: return false
        val accepted = run.resolveGap(decision)
        if (accepted) publishRoundTableState(run)
        return accepted
    }

    /** 座位的展示名：独立探索要带序号，其它按角色 */
    private fun roundTableSeatLabel(seat: RoundTableSeat): String = when (seat.role) {
        RoundTableRole.EXPLORATION ->
            context.getString(R.string.round_table_seat_exploration, seat.ordinal)

        else -> roundTableRoleLabel(seat.role)
    }

    /** 顶部那一行简要状态；详细状态在控制面板里 */
    private fun buildRoundTableStatusText(state: RoundTableRunState): String {
        // v313：判据从「phase == PROPOSAL_GAP」改成「有没有打开的检查点提示」。
        // 旧写法只认出方案那一种检查点：反驳 / 最终拍板的检查点会把 phase 设回原阶段名，
        // 于是明明在等用户点按钮，这行字却说「主模型正在综合各方案…」。
        if (state.gapPrompt != null) {
            return context.getString(R.string.round_table_status_gap_waiting)
        }
        val now = roundTableNow()
        val running = state.seats.filter { it.status == RoundTableSeatStatus.RUNNING }
        // v313：没有座位在输出时，按**真实阶段**报，不再一律写成「正在综合各方案」。
        // 旧行为是硬编码兜底（真机症状：看着像卡在最后一步，实际早就跑完在别处等），
        // 用户据此无法判断是软件在等、还是中转站没挂断连接。
        if (running.isEmpty()) return roundTablePhaseText(state.phase)
        return running.joinToString(" ｜ ") { seat ->
            val label = roundTableSeatLabel(seat)
            if (RoundTableStallPolicy.isSoftStalled(seat, now)) {
                context.getString(
                    R.string.round_table_status_stalled,
                    label,
                    seat.modelName,
                    (seat.idleMillis(now) / 60_000L).coerceAtLeast(1L).toInt(),
                )
            } else {
                context.getString(
                    R.string.round_table_status_stage,
                    label,
                    seat.modelName,
                    seat.chars,
                )
            }
        }
    }

    /**
     * v313：没有座位在输出时，按真实阶段报状态。
     *
     * 旧实现这里只有一句硬编码的「主模型正在综合各方案…」，于是任务合同、出方案、
     * 反驳三个阶段之间的空档（上一个位置刚结束、下一组还没起来）也全都被说成「正在总结」。
     * 用户据此判断不出软件到底停在哪，也无法区分「软件在等」和「中转站没挂断连接」。
     */
    private fun roundTablePhaseText(phase: RoundTableRunPhase): String = context.getString(
        when (phase) {
            RoundTableRunPhase.CONTRACT -> R.string.round_table_status_phase_contract
            RoundTableRunPhase.PROPOSALS -> R.string.round_table_status_phase_proposals
            RoundTableRunPhase.PROPOSAL_GAP -> R.string.round_table_status_gap_waiting
            RoundTableRunPhase.REBUTTAL -> R.string.round_table_status_phase_rebuttal
            RoundTableRunPhase.SUMMARY -> R.string.round_table_status_summarizing
            RoundTableRunPhase.FINISHED -> R.string.round_table_status_phase_finished
        }
    )

    /**
     * 建座位表。
     *
     * 座位一旦建好，整轮圆桌都不变；模型只是"当前坐在这个位置上的人"，可以随时换。
     */
    private fun buildRoundTableSeats(
        enableContract: Boolean,
        enableMainDraft: Boolean,
        enableRebuttal: Boolean,
        autoSummarize: Boolean,
        members: List<Model>,
        mainModel: Model,
        contractModel: Model,
        rebuttalModel: Model,
    ): List<RoundTableSeat> = buildList {
        if (enableContract) {
            add(
                RoundTableSeat(
                    seatId = RoundTableSeatIds.CONTRACT,
                    role = RoundTableRole.CONTRACT,
                    slot = RoundTableSlot.CONTRACT,
                    modelId = contractModel.id,
                    modelName = contractModel.displayName,
                )
            )
        }
        members.forEachIndexed { index, model ->
            add(
                RoundTableSeat(
                    seatId = RoundTableSeatIds.explorer(index),
                    role = RoundTableRole.EXPLORATION,
                    slot = RoundTableSlot.MEMBER_BASE + index,
                    ordinal = index + 1,
                    modelId = model.id,
                    modelName = model.displayName,
                )
            )
        }
        if (enableMainDraft) {
            add(
                RoundTableSeat(
                    seatId = RoundTableSeatIds.MAIN_DRAFT,
                    role = RoundTableRole.MAIN_DRAFT,
                    slot = RoundTableSlot.MAIN_DRAFT,
                    modelId = mainModel.id,
                    modelName = mainModel.displayName,
                )
            )
        }
        if (autoSummarize && enableRebuttal) {
            add(
                RoundTableSeat(
                    seatId = RoundTableSeatIds.REBUTTAL,
                    role = RoundTableRole.REBUTTAL,
                    slot = RoundTableSlot.REBUTTAL,
                    modelId = rebuttalModel.id,
                    modelName = rebuttalModel.displayName,
                )
            )
        }
        if (autoSummarize) {
            add(
                RoundTableSeat(
                    seatId = RoundTableSeatIds.SUMMARY,
                    role = RoundTableRole.FINAL,
                    slot = RoundTableSlot.SUMMARY,
                    modelId = mainModel.id,
                    modelName = mainModel.displayName,
                )
            )
        }
    }

    /** 给圆桌产出的页打上座位标记，重启后仍能认出这一页是谁、什么角色、算不算有效材料 */
    private fun tagRoundTablePage(
        message: UIMessage,
        seat: RoundTableSeat,
        attempt: Int,
        usable: Boolean?,
        notice: String? = null,
    ): UIMessage {
        val tag = buildMap {
            put(ROUND_TABLE_META_ROLE, JsonPrimitive(seat.role.name))
            put(ROUND_TABLE_META_SEAT, JsonPrimitive(seat.seatId))
            put(ROUND_TABLE_META_ATTEMPT, JsonPrimitive(attempt))
            if (usable != null) put(ROUND_TABLE_META_USABLE, JsonPrimitive(usable))
            if (notice != null) put(ROUND_TABLE_META_NOTICE, JsonPrimitive(notice))
        }
        var tagged = false
        val parts = message.parts.map { part ->
            if (!tagged && part is UIMessagePart.Text) {
                tagged = true
                part.copy(metadata = JsonObject((part.metadata ?: JsonObject(emptyMap())) + tag))
            } else {
                part
            }
        }
        // v223：模型可能先长时间只返回 Reasoning / Tool、还没有 Text。
        // 此时也必须加一个空文本标记，否则「查看过程」页无法认出这条实时消息属于哪个座位。
        // 空文本不会改变 toText()、不会显示空气泡，只承担本地 metadata 载体。
        return if (tagged) {
            message.copy(parts = parts)
        } else {
            message.copy(
                parts = listOf(
                    UIMessagePart.Text(
                        text = "",
                        metadata = JsonObject(tag),
                    )
                ) + message.parts
            )
        }
    }

    private fun roundTableNoticeText(seat: RoundTableSeat, notice: RoundTableSeatNotice): String {
        val label = roundTableSeatLabel(seat)
        val model = seat.modelName
        return when (notice) {
            is RoundTableSeatNotice.Stopped ->
                context.getString(R.string.round_table_notice_stopped, label, model)

            is RoundTableSeatNotice.Skipped ->
                context.getString(R.string.round_table_notice_skipped, label)

            is RoundTableSeatNotice.ModelMissing ->
                context.getString(R.string.round_table_notice_model_missing, label)

            is RoundTableSeatNotice.TimedOut ->
                context.getString(
                    R.string.round_table_notice_timeout,
                    label,
                    model,
                    (notice.idleMillis / 60_000L).coerceAtLeast(1L).toInt(),
                )

            is RoundTableSeatNotice.AutoContinuing ->
                context.getString(
                    if (notice.timedOut) {
                        R.string.round_table_notice_auto_continue_timeout
                    } else {
                        R.string.round_table_notice_auto_continue
                    },
                    label,
                    model,
                    notice.attemptNo,
                    notice.maxAttempts,
                )

            // v276：续跑没有新增内容，明确告诉用户旧内容已保留、可以再次继续或换模型
            RoundTableSeatNotice.NoProgress ->
                context.getString(R.string.round_table_notice_no_progress, label, model)

            is RoundTableSeatNotice.Failed -> buildString {
                append(
                    context.getString(
                        R.string.round_table_stage_failed_body,
                        label,
                        model,
                        notice.reason.ifBlank { context.getString(R.string.round_table_error_empty) },
                    )
                )
                if (notice.autoRetries > 0) {
                    append(
                        context.getString(
                            R.string.round_table_stage_retry_note,
                            notice.autoRetries,
                        )
                    )
                }
                append(context.getString(R.string.round_table_notice_failed_hint))
            }
        }
    }

    /** 缺席检查点说明页：写清楚少了哪些位置、继续还要花几次调用 */
    private suspend fun writeRoundTableGapPage(
        ctx: RoundTableContext,
        run: RoundTableRun,
        usableCount: Int,
        missingCount: Int,
        remainingCalls: Int,
        /**
         * v276：要展示为「缺席」的座位 id 集合。为空/未传时保持旧行为——按 countsAsGap 推导
         * （PROPOSALS 缺口沿用）。REVIEW / SUMMARY 检查点由调用方按真实可用结果集合传入，
         * 避免「停在检查点」与「显示哪些位置缺席」口径不一致（截断/失败/停止要显示出来）。
         */
        missingSeatIds: Set<String>? = null,
    ) {
        val missingLabels = if (missingSeatIds != null) {
            run.snapshot().seats
                .filter { it.seatId in missingSeatIds }
                .joinToString("、") { roundTableSeatLabel(it) }
        } else {
            run.snapshot().seats
                .filter { it.status.countsAsGap }
                .joinToString("、") { roundTableSeatLabel(it) }
        }
        writeRoundTablePage(
            ctx = ctx,
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text(
                        text = context.getString(
                            R.string.round_table_gap_body,
                            usableCount,
                            missingCount,
                            missingLabels,
                            remainingCalls,
                        ),
                        metadata = JsonObject(
                            mapOf(ROUND_TABLE_META_NOTICE to JsonPrimitive("gap"))
                        ),
                    )
                ),
                modelId = ctx.mainModel.id,
            ),
            slot = RoundTableSlot.GAP,
            select = true,
            persist = true,
        )
    }

    /**
     * v229：阶段结束后的「审阅检查点」——整场停下来等用户，后面的阶段绝不先开跑。
     *
     * 两个触发场景（都是用户明确要求的）：
     * 1. [RoundTableGapStage.REVIEW]：这一组里出现「疑似无效」（太短 / 复述角色说明 /
     *    只说要去做什么）。用户原话是不要自动续跑这种情况，先让他看过再决定算不算进方案，
     *    否则模型会在一点点内容上硬编，产生噪音；**并且后续流程必须一起暂停**。
     * 2. [RoundTableGapStage.SUMMARY]：最终综合没拿到可用结果。用户原话是不能跳过最后一步，
     *    否则前功尽弃，所以这里不允许直接收工，必须停下来允许重试 / 换模型 / 续跑。
     *
     * 用户在检查点选「先补齐」之后，只要对某个座位下重试 / 换模型 / 继续输出，
     * [controlRoundTableSeat] 会自动补一个执行协程把它跑起来，这里只负责等它跑完再复查。
     */
    private suspend fun awaitRoundTableReview(
        ctx: RoundTableContext,
        run: RoundTableRun,
        coordinator: RoundTableCoordinator,
        session: ConversationSession,
        seatIds: List<String>,
        stage: RoundTableGapStage,
        remainingCalls: Int,
    ): RoundTableGapDecision {
        var decision = RoundTableGapDecision.CONTINUE_WITH_CURRENT
        while (true) {
            currentCoroutineContext().ensureActive()
            val seats = run.snapshot().seats.filter { it.seatId in seatIds }
            if (seats.isEmpty()) return decision
            // v276：以 coordinator.usableResults 的真实可用结果集合为准，而不是只看 status。
            // REVIEW 只要「非跳过的座位里有一个没有可用材料」（失败/停止/中断/截断未纳入
            // 摘要）就必须停下；SUMMARY 是真实可用集合为空才停下。
            val usableIdSet = coordinator.usableResults(seatIds).map { it.first.seatId }.toSet()
            val needsReview = roundTableStageNeedsReview(stage, seats, usableIdSet)
            if (!needsReview) return decision

            val usableCount = usableIdSet.size
            val missingCount = roundTableMissingSeatIds(stage, seats, usableIdSet).size
            writeRoundTableGapPage(
                ctx,
                run,
                usableCount,
                missingCount,
                remainingCalls,
                missingSeatIds = roundTableMissingSeatIds(stage, seats, usableIdSet),
            )
            val answer = run.openGap(
                RoundTableGapPrompt(
                    usableCount = usableCount,
                    missingCount = missingCount,
                    remainingCalls = remainingCalls,
                    stage = stage,
                    // v313：把座位清单交给界面，让它按当前勾选状态实时重算可用份数
                    seatIds = seatIds.toSet(),
                    seatsWithResults = coordinator.seatIdsWithResults(seatIds),
                )
            )
            publishRoundTableState(run)
            session.processingStatus.value =
                context.getString(R.string.round_table_status_gap_waiting)
            decision = answer.await()
            publishRoundTableState(run)

            // 结束本轮：保留检查点说明页，作为"为什么停在这里"的记录
            if (decision == RoundTableGapDecision.END_RUN) return decision
            removeRoundTablePages(ctx, RoundTableSlot.GAP)
            if (decision == RoundTableGapDecision.CONTINUE_WITH_CURRENT) return decision

            // 先补齐：等用户复活某个座位，再等它跑完，然后回到循环顶部复查
            run.setPhase(
                when (stage) {
                    RoundTableGapStage.SUMMARY -> RoundTableRunPhase.SUMMARY
                    RoundTableGapStage.REVIEW -> run.snapshot().phase
                    RoundTableGapStage.PROPOSALS -> RoundTableRunPhase.PROPOSALS
                }
            )
            publishRoundTableState(run)
            run.state.first { state ->
                state.seats.any { it.seatId in seatIds && !it.status.isTerminal }
            }
            run.state.first { state ->
                state.seats.filter { it.seatId in seatIds }.all { it.status.isTerminal }
            }
        }
    }

    /**
     * v213：把"真正调模型、真正写页面"接给调度器。
     *
     * 调度器（[RoundTableCoordinator]）只负责座位状态、并发与指令；
     * 具体怎么生成、结果怎么落页、失败怎么写说明，都在这里。
     */
    private inner class RoundTableSeatExecutor(
        private val ctx: RoundTableContext,
        private val run: RoundTableRun,
        private val session: ConversationSession,
        private val summaryPrompt: String,
        private val sharedMaterials: () -> List<RoundTableMaterial>,
    ) : RoundTableSeatCallbacks {
        lateinit var coordinator: RoundTableCoordinator
        var proposalSeatIds: List<String> = emptyList()
        var rebuttalText: String = ""

        /**
         * v215：每个座位最近一次流式快照。
         *
         * 用户点「停止」时模型往往已经说了一部分，直接丢掉太浪费；
         * 这里把最后一次收到的消息留着，停止时写成一页（默认不算进结论）。
         */
        private val partialSnapshots = ConcurrentHashMap<String, RoundTableSnapshot>()
        // Owned by this meeting; never use a process page, another model or a sibling as a checkpoint.
        private val work = ConcurrentHashMap<String, Pair<Uuid?, RoundTableProgress>>()
        private fun workOf(seat: RoundTableSeat) = work[seat.seatId]?.takeIf { it.first == seat.modelId }?.second

        /** v223：当前座位/本次尝试对应的稳定页面 ID，流式刷新时原地覆盖而不是新增页面 */
        private val livePageIds = ConcurrentHashMap<String, Uuid>()

        /** v223：非最终座位的实时页每秒最多写一次，避免每个 token 都触发数据库写入 */
        private val lastLivePageAt = ConcurrentHashMap<String, Long>()

        /** v224：座位 → 它自己的过程对话（真实 Conversation） */
        private val seatChats = ConcurrentHashMap<String, Uuid>()

        /** v224：`座位#尝试次数` → 该轮在过程对话里占的节点 */
        private val seatTurns = ConcurrentHashMap<String, RoundTableSeatTurn>()

        /** v224：同一个位置的过程对话串行写，避免流式刷新与终态落盘互相覆盖 */
        private val seatChatMutexes = ConcurrentHashMap<String, Mutex>()

        private fun turnKey(seat: RoundTableSeat, attempt: Int): String = "${seat.seatId}#$attempt"

        private fun seatChatMutex(seatId: String): Mutex =
            seatChatMutexes.getOrPut(seatId) { Mutex() }

        /**
         * v224：确保这个位置有过程对话，并把 ID 回填到座位上（界面据此显示「查看过程」）。
         *
         * 建不出来只是看不到过程，不影响圆桌本身，因此失败返回 null 后照常继续跑。
         */
        private suspend fun ensureSeatChat(seat: RoundTableSeat): Uuid? {
            seatChats[seat.seatId]?.let { return it }
            val existing = run.seat(seat.seatId)?.chatConversationId
                ?.let { id -> runCatching { Uuid.parse(id) }.getOrNull() }
            if (existing != null) {
                seatChats[seat.seatId] = existing
                return existing
            }
            val created = createRoundTableSeatConversation(ctx, seat) ?: return null
            seatChats[seat.seatId] = created
            run.bindSeatConversation(seat.seatId, created.toString())
            onStateChanged()
            return created
        }

        /** v224：把这一轮的模型输出同步到过程对话（幂等，可反复调用） */
        private suspend fun mirrorSeatChat(
            seat: RoundTableSeat,
            attempt: Int,
            userText: String?,
            assistantMessage: UIMessage?,
        ) {
            val conversationId = ensureSeatChat(seat) ?: return
            val turn = seatTurns.getOrPut(turnKey(seat, attempt)) { RoundTableSeatTurn() }
            seatChatMutex(seat.seatId).withLock {
                if (!run.isCurrentAttempt(seat.seatId, attempt)) return@withLock
                val earlier = workOf(seat)?.priorParts.orEmpty()
                turn.carriedParts = earlier.size
                turn.carriedText = earlier.any { it is UIMessagePart.Text }
                mirrorRoundTableSeatTurn(
                    conversationId = conversationId,
                    turn = turn,
                    userText = userText,
                    assistantMessage = assistantMessage?.let { turn.currentOnly(it) },
                    isCurrent = { roundTableRuns[ctx.conversationId] === run && run.isCurrentAttempt(seat.seatId, attempt) },
                )
            }
        }

        private val frozenReceipts = mutableMapOf<String, Int>()

        // v1066: detach a fixed list before cancellation returns. Never wait for an upstream stream.
        fun freezeReceipts() {
            val frozen = synchronized(partialSnapshots) {
                run.snapshot().seats.mapNotNull { seat ->
                    val snap = partialSnapshots[seat.seatId] ?: return@mapNotNull null
                    if (frozenReceipts[seat.seatId] == snap.attempt) return@mapNotNull null
                    frozenReceipts[seat.seatId] = snap.attempt
                    seat to snap
                }
            }
            if (frozen.isNotEmpty()) appScope.launch(Dispatchers.IO) {
                frozen.forEach { (seat, snapshot) -> settleReceipt(seat, snapshot, main = true) }
            }
        }

        // v1066: terminal/transition receipts must not depend on a second continuation.
        // Each sink operates on its live state. No old answer, branch or deleted turn is reinserted.
        private suspend fun settleReceipt(seat: RoundTableSeat, snapshot: RoundTableSnapshot, main: Boolean) {
            snapshot.settle(ctx.pageLedger, main, write = { total ->
                ctx.writeMutex.withLock {
                    if (ctx.pageLedger.attemptOf(total.id) == snapshot.attempt &&
                        livePageIds[seat.seatId] == total.id
                    ) {
                        val tagged = tagRoundTablePage(total, seat, snapshot.attempt, usable = false)
                        ctx.slots.putIfAbsent(total.id, seat.slot)
                        val first = ctx.pageWrites.getOrPut(total.id) { RoundTableWriteSlot(ctx.slots) }
                        patchReceipt(ctx.conversationId, ctx.nodeId, tagged, slot = first,
                            anchor = ctx.conversation.messageNodes.lastOrNull()?.id, main = true) {
                            roundTableRuns[ctx.conversationId] === run && seat.modelId == total.modelId &&
                                livePageIds[seat.seatId] == total.id && ctx.pageLedger.attemptOf(total.id) == snapshot.attempt
                        }
                    }
                }
            }, mirror = { owner, raw ->
                val id = seatChats[seat.seatId] ?: return@settle
                val turn = seatTurns[turnKey(seat, owner)] ?: return@settle
                seatChatMutex(seat.seatId).withLock {
                    patchReceipt(id, turn.assistantNodeId, turn.currentOnly(raw),
                        turn.lastMirror, slot = turn.firstWrite, anchor = turn.userNodeId)
                }
            })
        }

        private suspend fun patchReceipt(
            id: Uuid, nodeId: Uuid, message: UIMessage, lastMirror: UIMessage? = null,
            slot: RoundTableWriteSlot? = null, anchor: Uuid? = null, main: Boolean = false,
            currentFrame: () -> Boolean = { true },
        ) {
            try {
                sessionManager.withSession(id) { target ->
                    if (!target.isInitialized) {
                        val original = conversationRepo.getConversationById(id) ?: return@withSession
                        target.initialize(load = { original })
                    }
                    target.patchRoundTableReceipt(nodeId, message, lastMirror, slot, anchor, main,
                        if (main) ctx.life else null, currentFrame) {
                        !conversationRepo.wasRemovedFromHome(id) && conversationRepo.existsConversationById(id)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never replay a model request due to a local receipt sync error.
                Log.w(TAG, "Round table receipt sync failed", e)
            }
        }

        /** v224：往过程对话里补一条说明（超时 / 被停止 / 模型缺失…） */
        private suspend fun noteSeatChat(seat: RoundTableSeat, text: String) {
            val conversationId = seatChats[seat.seatId] ?: return
            seatChatMutex(seat.seatId).withLock {
                if (run.isCurrentAttempt(seat.seatId, seat.attempt)) {
                    appendRoundTableSeatNote(conversationId, text, seat.modelId) {
                        roundTableRuns[ctx.conversationId] === run && run.isCurrentAttempt(seat.seatId, seat.attempt)
                    }
                }
            }
        }

        private fun livePageKey(seat: RoundTableSeat): String = seat.seatId

        private fun stablePageId(
            seat: RoundTableSeat,
            continueFrom: String?,
            previousSnapshot: UIMessage?,
        ): Uuid {
            val key = livePageKey(seat)
            if (!continueFrom.isNullOrBlank()) {
                // 续跑尽量复用上一页 ID，让旧页原地长大，不产生第二份重复结果
                val previousId = coordinator.resultOf(seat.seatId)?.id ?: previousSnapshot?.id
                if (previousId != null) {
                    livePageIds[key] = previousId
                    return previousId
                }
            }
            // 同一座位跨重试/换模型也固定使用一页；attempt metadata 会更新，
            // 这样主对话不会堆出多份同座位残页。
            return livePageIds.getOrPut(key) { previousSnapshot?.id ?: Uuid.random() }
        }

        /** v223：把探索/合同/反驳的流式快照按固定页面实时写回当前圆桌节点 */
        private suspend fun streamSeatSnapshot(
            seat: RoundTableSeat,
            attempt: Int,
            message: UIMessage,
            continueFrom: String?,
            previews: TablePreviews,
        ) {
            // 被换掉/重试掉的旧请求即使无视取消继续吐流，也绝不能覆盖新模型页面。
            if (!run.isCurrentAttempt(seat.seatId, attempt)) return
            val normalized = message.copy(
                modelId = seat.modelId,
                id = livePageIds[livePageKey(seat)] ?: message.id,
            )
            synchronized(partialSnapshots) {
                if (!run.isCurrentAttempt(seat.seatId, attempt)) return
                partialSnapshots[seat.seatId] = RoundTableSnapshot(attempt, normalized)
            }
            val now = SystemClock.elapsedRealtime()
            val last = lastLivePageAt[seat.seatId]
            if (last != null && now - last < GENERATION_CHECKPOINT_INTERVAL_MS) return
            lastLivePageAt[seat.seatId] = now
            previews.offer {
                if (roundTablePreviewAllowed(continueFrom, normalized.toText())) writeRoundTablePage(
                    ctx = ctx,
                    message = tagRoundTablePage(
                        message = normalized,
                        seat = seat,
                        attempt = attempt,
                        usable = false, // v1079: a streaming preview is not an accepted proposal.
                    ),
                    slot = seat.slot,
                    select = false,
                    persist = false,
                    isCurrent = { run.isCurrentAttempt(seat.seatId, attempt) },
                )
                // v224：同一个节流点把过程同步到位置自己的对话，
                // 用户点「查看过程」进去看到的就是这份，边生成边刷新。
                mirrorSeatChat(
                    seat = seat,
                    attempt = attempt,
                    userText = null,
                    assistantMessage = normalized,
                )
            }
        }

        /**
         * v224：最终拍板位置的流式镜像。
         *
         * 拍板本来就会实时写进主对话，这里只额外同步到它自己的过程对话，
         * 让「查看过程」对所有位置一致可用。
         */
        private suspend fun streamFinalSnapshot(
            seat: RoundTableSeat,
            attempt: Int,
            raw: UIMessage,
            previews: TablePreviews,
        ) {
            // v239：守卫必须在写快照之前。
            // 顺序反了的话，被换掉 / 被强制停止的旧请求即使无视取消继续吐流，
            // 也会把 partialSnapshots 覆盖成它的内容，于是「保留半截内容」保下来的
            // 是那个已经作废的版本。
            if (!run.isCurrentAttempt(seat.seatId, attempt)) return
            synchronized(partialSnapshots) {
                if (!run.isCurrentAttempt(seat.seatId, attempt)) return
                val message = RoundTableSnapshot(attempt, raw)
                partialSnapshots[seat.seatId] = message
            }
            val now = SystemClock.elapsedRealtime()
            val last = lastLivePageAt[seat.seatId]
            if (last != null && now - last < GENERATION_CHECKPOINT_INTERVAL_MS) return
            lastLivePageAt[seat.seatId] = now
            previews.offer {
                mirrorSeatChat(
                    seat = seat,
                    attempt = attempt,
                    userText = null,
                    assistantMessage = raw,
                )
            }
        }

        /** 可用的方案（按座位顺序）；疑似无效和被跳过的不算 */
        fun proposals(): List<RoundTableProposal> =
            coordinator.usableResults(proposalSeatIds).map { (seat, message) ->
                RoundTableProposal(
                    modelName = seat.modelName,
                    text = message.toText().trim(),
                    isMainModelDraft = seat.role == RoundTableRole.MAIN_DRAFT,
                )
            }

        /** 反驳阶段要看的材料：一份方案一条，标明出自谁 */
        fun proposalMaterials(): List<RoundTableMaterial> =
            proposals().mapIndexed { index, proposal ->
                RoundTableMaterial(
                    label = context.getString(
                        if (proposal.isMainModelDraft) {
                            R.string.round_table_material_main_draft
                        } else {
                            R.string.round_table_material_proposal
                        },
                        index + 1,
                        proposal.modelName,
                    ),
                    text = proposal.text,
                )
            }

        override suspend fun generate(
            seat: RoundTableSeat,
            attempt: Int,
            materials: List<RoundTableMaterial>,
            continueFrom: String?,
            onActivity: (Int) -> Unit,
        ): UIMessage {
            // 续跑可能需要复用停止/失败前的快照 ID；先保存，再清空本次尝试的快照
            if (!run.isCurrentAttempt(seat.seatId, attempt)) throw CancellationException("Replaced round-table attempt")
            val previous = partialSnapshots[seat.seatId]
            if (previous != null && previous.raw.modelId != seat.modelId) {
                clearSeatOutput(seat)
            } else if (previous != null && previous.attempt < attempt) settleReceipt(seat, previous, main = true)
            if (previous != null && previous.attempt < attempt) seatChatMutex(seat.seatId).withLock {
                seatTurns[turnKey(seat, previous.attempt)]?.lastMirror = null
            }
            val progress = if (continueFrom != null) workOf(seat)?.resume() ?: RoundTableProgress()
                else RoundTableProgress()
            progress.onHiddenActivity = onActivity
            val row = if (ctx.tools.any { it.name == "workspace_read_lines" })
                ctx.assistant.workspaceId?.let { workspaceRepository.getById(it.toString()) } else null
            if (row?.capabilities()?.localFiles == true) {
                progress.allowParallelReads { path -> workspaceRepository.largeLocalRead(row, path) }
            }
            val pageId = synchronized(partialSnapshots) {
                if (!run.isCurrentAttempt(seat.seatId, attempt)) throw CancellationException("Replaced round-table attempt")
                work[seat.seatId] = seat.modelId to progress
                val previousSnapshot = partialSnapshots.remove(seat.seatId)?.raw
                val page = stablePageId(seat, continueFrom, previousSnapshot)
                ctx.pageLedger.begin(page, attempt, previousSnapshot)
                lastLivePageAt.remove(seat.seatId)
                page
            }
            val model = seat.modelId?.let { ctx.settings.findModelById(it) }
                ?: error(
                    context.getString(
                        R.string.round_table_notice_model_missing,
                        roundTableSeatLabel(seat),
                    )
                )
            // v224：先把这一轮真正发给模型的「提问」写进位置自己的过程对话，
            // 用户点进去看到的就是完整的一问一答（续跑那一轮显示的是「继续」指令），
            // 而不是只有半截回答、看不出模型在答什么。
            mirrorSeatChat(
                seat = seat,
                attempt = attempt,
                userText = when {
                    continueFrom != null && (progress.hasPrior || continueFrom.isNotBlank()) -> ROUND_TABLE_CONTINUE_INSTRUCTION
                    seat.role == RoundTableRole.FINAL -> buildRoundTableSummaryMessage(
                        basePrompt = summaryPrompt,
                        proposals = proposals(),
                        rebuttal = rebuttalText,
                        sharedMaterials = sharedMaterials(),
                    )

                    else -> buildRoundTableStageMessage(seat.role, materials)
                },
                assistantMessage = null,
            )
            return withTablePreviews { previews ->
                if (seat.role == RoundTableRole.FINAL) {
                    // 换人或重试之前先清掉上一次没写完的残页，避免出现两段半截结论
                    // v1066: keep the existing page and its receipts until a continuation has an update.
                    val clearOldSummary = ctx.writeMutex.withLock {
                        shouldClearRoundTableSummary(pageId, ctx.pageWrites.keys, continueFrom)
                    }
                    if (clearOldSummary && run.isCurrentAttempt(seat.seatId, attempt)) {
                        stageTableReplacement(ctx, RoundTableSlot.SUMMARY)
                    }
                    return@withTablePreviews summarizeRoundTable(
                        ctx = ctx, progress = progress,
                        model = model,
                        proposals = proposals(),
                        rebuttal = rebuttalText,
                        sharedMaterials = sharedMaterials(),
                        summaryPrompt = summaryPrompt,
                        continueFrom = continueFrom,
                        stableMessageId = pageId,
                        onActivity = onActivity,
                        onSnapshot = { streamFinalSnapshot(seat, attempt, it, previews) },
                        isCurrent = { run.isCurrentAttempt(seat.seatId, attempt) },
                    ) ?: error(context.getString(R.string.round_table_error_empty))
                }
                generateRoundTableProposal(
                    settings = ctx.settings, progress = progress,
                    model = model,
                    assistant = ctx.assistant,
                    conversation = ctx.conversation,
                    baseMessages = currentTableHistory(ctx),
                    tools = ctx.tools,
                    role = seat.role,
                    materials = materials,
                    continueFrom = continueFrom,
                    stableMessageId = pageId,
                    onProgress = onActivity,
                    onStream = { streamSeatSnapshot(seat, attempt, it, continueFrom, previews) },
                )
            }
        }

        override suspend fun writeResult(
            seat: RoundTableSeat,
            attempt: Int,
            message: UIMessage,
            verdict: RoundTableContentVerdict,
            truncated: Boolean,
        ) {
            // v223：被截断的产出页尾补一句醒目说明，避免用户误以为模型就只写了这么短
            val notice = if (truncated) {
                "\n\n⚠ " + context.getString(R.string.round_table_notice_truncated)
            } else {
                ""
            }
            val tagged = tagRoundTablePage(
                message = message.copy(
                    parts = message.parts + if (notice.isNotBlank()) {
                        listOf(UIMessagePart.Text(notice))
                    } else {
                        emptyList()
                    }
                ),
                seat = seat,
                attempt = attempt,
                usable = verdict.isUsable && !truncated,
            )
            writeRoundTablePage(
                ctx = ctx,
                message = tagged,
                slot = seat.slot,
                // 最终结论那一页需要自动翻到，其它页不抢用户正在看的位置
                select = seat.role == RoundTableRole.FINAL,
                persist = true,
                replacePrevious = verdict.isUsable && !truncated,
                isCurrent = { run.isCurrentAttempt(seat.seatId, attempt) },
            )
            // v224：终态内容同步到位置自己的过程对话，确保用户在那边看到的是最终完整版
            mirrorSeatChat(
                seat = seat,
                attempt = attempt,
                userText = null,
                assistantMessage = tagged,
            )
        }

        override fun hasCompletedTools(seat: RoundTableSeat) = workOf(seat)?.hasTools() == true

        override fun partialTextOf(seat: RoundTableSeat): String =
            workOf(seat)?.body()?.takeIf { it.isNotBlank() } ?: partialSnapshots[seat.seatId]?.raw
                ?.takeIf { it.modelId == seat.modelId }?.toText()?.trim().orEmpty()

        /**
         * v276：换模型 / 重试时清掉这个座位的旧输出。
         *
         * 清掉流式快照、实时页节流计数、稳定页 ID，并删除该座位 slot 的旧圆桌页，
         * 避免旧模型的内容冒充新模型产出。**保留**该座位自己的过程对话历史
         * （seatChats / seatTurns 不清）——那是用户随时能点「查看过程」翻看的历史。
         */
        override suspend fun clearSeatOutput(seat: RoundTableSeat) {
            work.remove(seat.seatId)
            val old = synchronized(partialSnapshots) {
                lastLivePageAt.remove(seat.seatId)
                livePageIds.remove(seat.seatId)
                partialSnapshots.remove(seat.seatId)
            }
            if (old != null) {
                // Already detached from the live map: finish this local receipt even on whole-round cancellation.
                withContext(NonCancellable) { settleReceipt(seat, old, main = false) }
                seatChatMutex(seat.seatId).withLock { seatTurns[turnKey(seat, old.attempt)]?.lastMirror = null }
            }
            stageTableReplacement(ctx, seat.slot)
        }

        override suspend fun writeNotice(seat: RoundTableSeat, notice: RoundTableSeatNotice) {
            if (!run.isCurrentAttempt(seat.seatId, seat.attempt)) return
            partialSnapshots[seat.seatId]?.takeIf { it.attempt <= seat.attempt }?.let {
                settleReceipt(seat, it, main = true)
            }
            if (!run.isCurrentAttempt(seat.seatId, seat.attempt)) return
            writeRoundTablePage(
                ctx = ctx,
                message = tagRoundTablePage(
                    message = UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text(roundTableNoticeText(seat, notice))),
                        modelId = seat.modelId,
                    ),
                    seat = seat,
                    attempt = seat.attempt,
                    usable = false,
                    notice = notice::class.simpleName,
                ),
                slot = seat.slot,
                select = false,
                persist = true,
                isCurrent = { run.isCurrentAttempt(seat.seatId, seat.attempt) },
            )
            if (!run.isCurrentAttempt(seat.seatId, seat.attempt)) return
            // v224：过程对话里也补一条说明，避免用户在那边看不出这个位置为什么停了
            noteSeatChat(seat, roundTableNoticeText(seat, notice))
        }

        override suspend fun writePartialResult(
            seat: RoundTableSeat,
            notice: RoundTableSeatNotice,
        ): UIMessage? {
            val source = partialSnapshots[seat.seatId] ?: return null
            if (source.attempt > seat.attempt || !run.isCurrentAttempt(seat.seatId, seat.attempt)) return null
            val snapshot = source.raw
            if (snapshot.modelId != seat.modelId) {
                settleReceipt(seat, source, main = false)
                return null
            }
            if (snapshot.toText().isBlank()) {
                settleReceipt(seat, source, main = true)
                return null
            }
            // 在半截内容末尾补一句说明，避免用户误以为这是完整产出
            val message = snapshot.copy(
                parts = snapshot.parts + UIMessagePart.Text(
                    context.getString(
                        R.string.round_table_notice_stopped_partial,
                        roundTableSeatLabel(seat),
                        seat.modelName,
                    )
                ),
                modelId = seat.modelId,
            )
            val tagged = tagRoundTablePage(
                message = message,
                seat = seat,
                attempt = seat.attempt,
                usable = false,
                notice = notice::class.simpleName,
            )
            writeRoundTablePage(
                ctx = ctx,
                message = tagged,
                slot = seat.slot,
                select = false,
                persist = true,
                isCurrent = { run.isCurrentAttempt(seat.seatId, seat.attempt) },
            )
            // v224：半截内容同样落到过程对话，用户点进去能看到「停在哪一句」
            // v1066: never recreate/replace an edited process node. Preserve the attempt that sent it.
            val id = seatChats[seat.seatId]
            val turn = seatTurns[turnKey(seat, source.attempt)]
            if (id != null && turn != null) seatChatMutex(seat.seatId).withLock {
                val last = turn.lastMirror.takeIf { run.isCurrentAttempt(seat.seatId, seat.attempt) }
                patchReceipt(id, turn.assistantNodeId, turn.currentOnly(tagged), last, turn.firstWrite, turn.userNodeId) {
                    run.isCurrentAttempt(seat.seatId, seat.attempt)
                }
            }
            if (!run.isCurrentAttempt(seat.seatId, seat.attempt)) return null
            return message
        }

        override fun resolveModelName(seat: RoundTableSeat): String? =
            seat.modelId?.let { ctx.settings.findModelById(it)?.displayName }

        override fun onStateChanged() {
            val snapshot = run.snapshot()
            session.processingStatus.value = buildRoundTableStatusText(snapshot)
            roundTableRunStateFlow(snapshot.conversationId).value = snapshot
        }
    }
    /**
     * 主导式圆桌。
     *
     * 流程（照抄用户「单 AI 主导模式」）：
     * 1) 任务合同与共享事实（可关）：把目标、范围、完成标准、缺失信息结构化，并把查到的事实固定下来；
     * 2) 并发：各成员模型独立探索 + 主模型独立初案（可关）——彼此看不到对方，避免互相带偏；
     * 3) 针对性反驳（可关）：逐条检查具体主张是否成立；
     * 4) 主模型最终拍板：看到全部材料后自己判断，给出最终方案、验证、止损与回滚。
     *
     * 原始聊天上文全程只读；各阶段说明与材料只作为临时输入，不写回对话。
     *
     * @param content 用户这一轮的输入；为空表示直接对已有上文跑圆桌
     * @param autoSummarize true = 一路跑到最终拍板；false = 只跑到出方案就停
     */
    fun runRoundTable(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        autoSummarize: Boolean,
    ) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch {
            val senderName = context.getString(R.string.round_table_sender_name)
            var endReason = GenerationEndReason.COMPLETED
            // v213：本轮的座位运行时；即使中途被取消也要在 finally 里收尾
            var activeRun: RoundTableRun? = null
            var activeExecutor: RoundTableSeatExecutor? = null
            try {
                runCatching { previousJob?.join() }
                val settings = settingsStore.settingsFlow.first()
                val roundTable = settings.roundTableSetting
                val members = roundTable.memberModelIds
                    .distinct()
                    .mapNotNull { settings.findModelById(it) }
                    .take(MAX_ROUND_TABLE_MEMBERS)
                if (members.size < 2) {
                    addError(
                        IllegalStateException(context.getString(R.string.round_table_error_need_two_members)),
                        conversationId,
                        title = context.getString(R.string.round_table_error_title),
                    )
                    return@launch
                }

                val assistant = settings.getAssistantById(session.state.value.assistantId)
                    ?: settings.getCurrentAssistant()
                val mainModel = roundTable.mainModelId?.let { settings.findModelById(it) }
                    ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                if (mainModel == null) {
                    addError(
                        IllegalStateException(context.getString(R.string.round_table_error_no_main_model)),
                        conversationId,
                        title = context.getString(R.string.round_table_error_title),
                    )
                    return@launch
                }

                // v209 兜底：既没写任务、上文也是空的，圆桌不知道该干什么，直接停下不花钱
                // v229 收紧：**预设内容不算「用户说过的话」**。
                // 真机事故：助手配了预设内容时，新建对话一打开就被当成「已经有上文」，
                // 于是空任务也能开跑，圆桌整轮跑完每个模型都没拿到用户的要求（只能凭空编），
                // 而界面随后把输入框清空了，用户打的字彻底消失。
                val presetTexts = assistant.presetMessages.map { it.toText() }
                val existingUserTexts = getConversationFlow(conversationId).value.currentMessages
                    .filter { it.role == MessageRole.USER }
                    .map { it.toText() }
                if (
                    content.isEmptyInputMessage() &&
                    !RoundTableTaskGuard.hasRealUserTask(existingUserTexts, presetTexts)
                ) {
                    addError(
                        IllegalStateException(context.getString(R.string.round_table_error_no_task)),
                        conversationId,
                        title = context.getString(R.string.round_table_error_title),
                    )
                    return@launch
                }

                // v1079: do not run the destructive invalid-message sweep on round-table history.
                // A group question can be followed by user interjections and share an answer with
                // completed tools. Settle it in place; the seat filters the request copy only.
                changeReplyHistory(conversationId) { it.settleTableQuestions() }
                finishInterruptedPendingTools(conversationId)

                // 用户消息先落地（与普通发送一致）
                // v229：改成**原子**读改写，并且写完立刻回读校验：
                // 发现没写进去就当场补一次，补不上直接报错停下，
                // 绝不允许「圆桌跑了一整轮，却没人知道用户要什么」。
                var taskText = ""
                if (!content.isEmptyInputMessage()) {
                    val processedContent = preprocessUserInputParts(content, assistant)
                    taskText = processedContent.filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .trim()
                    val taskNode = UIMessage(
                        role = MessageRole.USER,
                        parts = processedContent,
                    ).toMessageNode()
                    mutateAndSaveConversation(conversationId) { current ->
                        current.copy(
                            messageNodes = current.messageNodes + taskNode,
                            chatSuggestions = emptyList(),
                        )
                    }
                    if (getConversationFlow(conversationId).value.messageNodes.none { it.id == taskNode.id }) {
                        Log.w(TAG, "runRoundTable: task message missing after save, repairing once")
                        mutateAndSaveConversation(conversationId) { current ->
                            current.copy(messageNodes = current.messageNodes + taskNode)
                        }
                    }
                    if (getConversationFlow(conversationId).value.messageNodes.none { it.id == taskNode.id }) {
                        addError(
                            IllegalStateException(context.getString(R.string.round_table_error_task_lost)),
                            conversationId,
                            title = context.getString(R.string.round_table_error_title),
                        )
                        return@launch
                    }
                }

                val conversation = getConversationFlow(conversationId).value
                val allowReadOnly = roundTable.allowReadOnlyTools
                val roleAssistant = asProposalOnlyAssistant(assistant, allowReadOnly)
                val nodeId = Uuid.random()
                markRoundTableNode(conversationId, nodeId)
                val ctx = RoundTableContext(
                    conversationId = conversationId,
                    nodeId = nodeId,
                    settings = settings,
                    assistant = roleAssistant,
                    conversation = conversation,
                    baseMessages = conversation.currentMessages.let { messages ->
                        if (roundTable.keepOnlySpeechBody) {
                            messages.withoutRoundTableToolParts()
                        } else {
                            messages
                        }
                    },
                    tools = buildRoundTableTools(settings, roleAssistant, conversation, allowReadOnly),
                    mainModel = mainModel,
                    writeMutex = Mutex(),
                    slots = mutableMapOf(),
                )

                // ---- v213：每一步都是一个"座位"，模型只是坐在上面的人 ----
                // 好处：某个位置卡住时可以只停它、只换它，其它位置的结果一律保留。
                val contractModel = roundTable.contractModelId
                    ?.let { settings.findModelById(it) } ?: mainModel
                val rebuttalModel = roundTable.rebuttalModelId
                    ?.let { settings.findModelById(it) } ?: mainModel
                val seats = buildRoundTableSeats(
                    enableContract = roundTable.enableContractStage,
                    enableMainDraft = roundTable.enableMainDraft,
                    enableRebuttal = roundTable.enableRebuttalStage,
                    autoSummarize = autoSummarize,
                    members = members,
                    mainModel = mainModel,
                    contractModel = contractModel,
                    rebuttalModel = rebuttalModel,
                )
                val run = RoundTableRun(
                    runId = Uuid.random(),
                    conversationId = conversationId,
                    nodeId = nodeId,
                    autoSummarize = autoSummarize,
                    seats = seats,
                    nowMillis = ::roundTableNow,
                )
                activeRun = run
                ctx.owner = run
                roundTableRuns[conversationId] = run

                val sharedMaterials = mutableListOf<RoundTableMaterial>()
                // v229 兜底：把「本轮任务原文」固定成一份材料。
                // 这样即使消息层面再出任何意外（被覆盖、被清空、上文被截断），
                // 每一个座位也一定拿得到用户的要求，不会再出现「模型只能凭空编任务」。
                val taskMaterialText = taskText.ifBlank {
                    conversation.currentMessages
                        .lastOrNull { it.role == MessageRole.USER }
                        ?.toText()
                        ?.trim()
                        .orEmpty()
                }
                if (taskMaterialText.isNotBlank()) {
                    sharedMaterials += RoundTableMaterial(
                        label = context.getString(R.string.round_table_material_task),
                        text = taskMaterialText,
                    )
                }
                val executor = RoundTableSeatExecutor(
                    ctx = ctx,
                    run = run,
                    session = session,
                    summaryPrompt = roundTable.summaryPrompt,
                    sharedMaterials = { sharedMaterials.toList() },
                )
                val coordinator = RoundTableCoordinator(
                    run = run,
                    callbacks = executor,
                    nowMillis = ::roundTableNow,
                    maxEffort = assistant.reasoningLevel == ReasoningLevel.MAX,
                )
                executor.coordinator = coordinator
                activeExecutor = executor
                roundTableContinuationContexts[conversationId] = RoundTableContinuationContext(
                    history = ctx,
                    coordinator = coordinator,
                    freezeReceipts = executor::freezeReceipts,
                    materialsFor = { seat ->
                        when (seat.role) {
                            RoundTableRole.REBUTTAL -> sharedMaterials.toList() + executor.proposalMaterials()
                            RoundTableRole.FINAL -> emptyList()
                            else -> sharedMaterials.toList()
                        }
                    },
                )
                publishRoundTableState(run)

                // ---- 阶段 1：任务合同与共享事实 ----
                if (roundTable.enableContractStage) {
                    run.setPhase(RoundTableRunPhase.CONTRACT)
                    publishRoundTableState(run)
                    coordinator.runGroup(listOf(RoundTableSeatIds.CONTRACT)) { sharedMaterials.toList() }
                    // v229：出现「疑似无效（太短 / 复述角色说明 / 只说要去做什么）」时整场停下来等用户。
                    // 用户明确要求：这种情况不要自动续写硬编，先让他看过再决定算不算进方案，
                    // 而且后面的阶段必须一起停住，不许当前阶段停着、后面先开跑。
                    val contractReview = awaitRoundTableReview(
                        ctx = ctx,
                        run = run,
                        coordinator = coordinator,
                        session = session,
                        seatIds = listOf(RoundTableSeatIds.CONTRACT),
                        stage = RoundTableGapStage.REVIEW,
                        remainingCalls = members.size + (if (autoSummarize) 2 else 0),
                    )
                    if (contractReview == RoundTableGapDecision.END_RUN) return@launch
                    coordinator.usableResults(listOf(RoundTableSeatIds.CONTRACT))
                        .firstOrNull()?.second?.toText()?.trim()?.takeIf { it.isNotBlank() }?.let {
                            sharedMaterials += RoundTableMaterial(
                                label = context.getString(R.string.round_table_material_contract),
                                text = it,
                            )
                        }
                }

                // ---- 阶段 2：并发出方案（成员独立探索 + 主模型独立初案）----
                val proposalSeatIds = buildList {
                    members.indices.forEach { add(RoundTableSeatIds.explorer(it)) }
                    if (roundTable.enableMainDraft) add(RoundTableSeatIds.MAIN_DRAFT)
                }
                executor.proposalSeatIds = proposalSeatIds
                run.setPhase(RoundTableRunPhase.PROPOSALS)
                publishRoundTableState(run)

                var gapDecision = RoundTableGapDecision.CONTINUE_WITH_CURRENT
                while (true) {
                    coordinator.runGroup(proposalSeatIds) { sharedMaterials.toList() }
                    // 只出方案模式：到这里就停，由用户自己看过再决定要不要综合
                    if (!autoSummarize) break

                    val groupSeats = run.snapshot().seats.filter { it.seatId in proposalSeatIds }
                    // v215：能不能继续，看的是"实际拿到多少可用材料"，与调度器口径保持一致；
                    // 被用户主动跳过的位置不再算作缺席（那是明确放弃，不该反复追问）。
                    val usableCount = coordinator.usableResults(proposalSeatIds).size
                    val missingCount = groupSeats.count { it.status.countsAsGap }
                    if (missingCount == 0 && usableCount >= MIN_ROUND_TABLE_SUMMARY_PROPOSALS) break

                    // v213 缺席检查点：有位置没拿到结果就先停下问用户，不自动往下花钱。
                    val remainingCalls = (if (roundTable.enableRebuttalStage) 1 else 0) + 1
                    writeRoundTableGapPage(ctx, run, usableCount, missingCount, remainingCalls)
                    val gapAnswer = run.openGap(
                        RoundTableGapPrompt(
                            usableCount = usableCount,
                            missingCount = missingCount,
                            remainingCalls = remainingCalls,
                            // v313：方案检查点同样交给界面实时重算
                            seatIds = proposalSeatIds.toSet(),
                            seatsWithResults = coordinator.seatIdsWithResults(proposalSeatIds),
                        )
                    )
                    publishRoundTableState(run)
                    session.processingStatus.value =
                        context.getString(R.string.round_table_status_gap_waiting)
                    gapDecision = gapAnswer.await()
                    publishRoundTableState(run)

                    // 结束本轮：保留检查点说明页，作为"为什么停在这里"的记录
                    if (gapDecision == RoundTableGapDecision.END_RUN) break

                    removeRoundTablePages(ctx, RoundTableSlot.GAP)
                    if (gapDecision == RoundTableGapDecision.CONTINUE_WITH_CURRENT) {
                        // 一份可用材料都没有时，拍板只会重复空话，直接结束
                        if (usableCount == 0) gapDecision = RoundTableGapDecision.END_RUN
                        break
                    }

                    // 补齐缺席位置：等用户把某个位置换人或重试，之后自动接着跑
                    run.setPhase(RoundTableRunPhase.PROPOSALS)
                    publishRoundTableState(run)
                    run.state.first { state ->
                        state.seats.any { it.seatId in proposalSeatIds && !it.status.isTerminal }
                    }
                }

                if (autoSummarize && gapDecision != RoundTableGapDecision.END_RUN) {
                    // ---- 阶段 3：针对性反驳 ----
                    if (roundTable.enableRebuttalStage) {
                        run.setPhase(RoundTableRunPhase.REBUTTAL)
                        publishRoundTableState(run)
                        coordinator.runGroup(listOf(RoundTableSeatIds.REBUTTAL)) {
                            sharedMaterials + executor.proposalMaterials()
                        }
                        // v229：反驳阶段也一样，疑似无效就整场停下等用户
                        val rebuttalReview = awaitRoundTableReview(
                            ctx = ctx,
                            run = run,
                            coordinator = coordinator,
                            session = session,
                            seatIds = listOf(RoundTableSeatIds.REBUTTAL),
                            stage = RoundTableGapStage.REVIEW,
                            remainingCalls = 1,
                        )
                        if (rebuttalReview == RoundTableGapDecision.END_RUN) return@launch
                        executor.rebuttalText = coordinator
                            .usableResults(listOf(RoundTableSeatIds.REBUTTAL))
                            .firstOrNull()?.second?.toText()?.trim().orEmpty()
                    }

                    // ---- 阶段 4：主模型最终拍板 ----
                    run.setPhase(RoundTableRunPhase.SUMMARY)
                    publishRoundTableState(run)
                    coordinator.runGroup(listOf(RoundTableSeatIds.SUMMARY)) { emptyList() }
                    // v229：最终综合没拿到可用结果时**绝不许直接收工**。
                    // 用户原话：不能跳过最后一步，不然前功尽弃。
                    // 这里停下来等他重试 / 换模型 / 续跑，或明确选择结束。
                    awaitRoundTableReview(
                        ctx = ctx,
                        run = run,
                        coordinator = coordinator,
                        session = session,
                        seatIds = listOf(RoundTableSeatIds.SUMMARY),
                        stage = RoundTableGapStage.SUMMARY,
                        remainingCalls = 1,
                    )
                }

                launchWithConversationReference(conversationId) {
                    generateTitle(conversationId, getConversationFlow(conversationId).value)
                }
                _generationDoneFlow.emit(conversationId)
            } catch (e: CancellationException) {
                endReason = GenerationEndReason.CANCELLED
                throw e
            } catch (e: Exception) {
                endReason = GenerationEndReason.FAILED
                Log.e(TAG, "roundTable failed", e)
                addError(
                    e,
                    conversationId,
                    title = context.getString(R.string.round_table_error_title),
                )
            } finally {
                // v213 收尾：已完成的页一律保留；还在跑的位置标成"意外中断"，不自动重新调用模型
                activeRun?.let { finishedRun ->
                    finishedRun.markAllActiveInterrupted()
                    if (endReason != GenerationEndReason.COMPLETED ||
                        finishedRun.snapshot().seats.any { it.status == RoundTableSeatStatus.INTERRUPTED }
                    ) activeExecutor?.freezeReceipts()
                    finishedRun.setPhase(RoundTableRunPhase.FINISHED)
                    publishRoundTableState(finishedRun)
                    // v223：不再移除最近一轮的 run/协调器；可续跑座位仍需要它。
                    // 下一次 runRoundTable 创建新 run 时会覆盖同一 conversationId 的句柄。
                    finishedRun.cleanup()
                }
                session.processingStatus.value = null
                appEventBus.tryEmit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        reason = endReason,
                        contentPreview = getConversationFlow(conversationId).value
                            .currentMessages.lastOrNull()?.toText()?.take(80)?.trim()
                            ?.takeIf { it.isNotBlank() },
                    )
                )
            }
        }
        session.setJob(job)
    }

    /**
     * 手动综合：把指定 node 里已有的各页当作材料，用主模型综合出新的一页。
     * 用于「只出方案，不综合」之后，用户看过再决定综合的场景（此时不再单独跑反驳阶段）。
     */
    fun summarizeRoundTableNode(conversationId: Uuid, nodeId: Uuid) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()

        val job = appScope.launch {
            val senderName = context.getString(R.string.round_table_sender_name)
            var endReason = GenerationEndReason.COMPLETED
            try {
                runCatching { previousJob?.join() }

                val settings = settingsStore.settingsFlow.first()
                val roundTable = settings.roundTableSetting
                val conversation = getConversationFlow(conversationId).value
                val nodeIndex = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (nodeIndex < 0) return@launch
                val node = conversation.messageNodes[nodeIndex]

                val assistant = settings.getAssistantById(conversation.assistantId)
                    ?: settings.getCurrentAssistant()
                val mainModel = roundTable.mainModelId?.let { settings.findModelById(it) }
                    ?: settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                if (mainModel == null) {
                    addError(
                        IllegalStateException(context.getString(R.string.round_table_error_no_main_model)),
                        conversationId,
                        title = context.getString(R.string.round_table_error_title),
                    )
                    return@launch
                }

                // v213：只把真正的"方案页"当材料。
                // 带 v213 标记的页按角色与有效性过滤（合同页、失败页、跳过页、反驳页、旧结论页一律排除）；
                // v212 及更早的老数据没有标记，保持原有行为，避免升级后功能突然失灵。
                /** 读回这一页的角色标记；v212 及更早的老数据没有标记，返回 null */
                val proposals = node.messages.mapNotNull { message ->
                    if (!message.isTableProposal()) return@mapNotNull null
                    val role = message.tableRole()
                    message.toText().trim().takeIf { it.isNotBlank() }?.let { text ->
                        RoundTableProposal(
                            modelName = message.modelId
                                ?.let { settings.findModelById(it)?.displayName }
                                ?: context.getString(R.string.round_table_unknown_model),
                            text = text,
                            isMainModelDraft = if (role != null) {
                                role == RoundTableRole.MAIN_DRAFT.name
                            } else {
                                message.modelId == mainModel.id
                            },
                        )
                    }
                }
                if (proposals.isEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.round_table_error_no_proposals)),
                        conversationId,
                        title = context.getString(R.string.round_table_error_title),
                    )
                    return@launch
                }

                val allowReadOnly = roundTable.allowReadOnlyTools
                val roleAssistant = asProposalOnlyAssistant(assistant, allowReadOnly)
                markRoundTableNode(conversationId, nodeId)
                // 已有页保持原顺序：按当前下标预填槽位，综合结果排在最后
                val slots = mutableMapOf<Uuid, Int>()
                node.messages.forEachIndexed { index, message -> slots[message.id] = index }
                val ctx = RoundTableContext(
                    conversationId = conversationId,
                    nodeId = nodeId,
                    settings = settings,
                    assistant = roleAssistant,
                    conversation = conversation,
                    baseMessages = conversation.messageNodes.take(nodeIndex).map { it.currentMessage }.let { messages ->
                        if (roundTable.keepOnlySpeechBody) {
                            messages.withoutRoundTableToolParts()
                        } else {
                            messages
                        }
                    },
                    tools = buildRoundTableTools(settings, roleAssistant, conversation, allowReadOnly),
                    mainModel = mainModel,
                    writeMutex = Mutex(),
                    slots = slots,
                )

                session.processingStatus.value =
                    context.getString(R.string.round_table_status_summarizing)
                summarizeRoundTable(
                    ctx = ctx,
                    proposals = proposals,
                    rebuttal = "",
                    sharedMaterials = emptyList(),
                    summaryPrompt = roundTable.summaryPrompt,
                )
                _generationDoneFlow.emit(conversationId)
            } catch (e: CancellationException) {
                endReason = GenerationEndReason.CANCELLED
                throw e
            } catch (e: Exception) {
                endReason = GenerationEndReason.FAILED
                Log.e(TAG, "roundTable summarize failed", e)
                addError(
                    e,
                    conversationId,
                    title = context.getString(R.string.round_table_error_title),
                )
            } finally {
                session.processingStatus.value = null
                appEventBus.tryEmit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        reason = endReason,
                        contentPreview = null,
                    )
                )
            }
        }
        session.setJob(job)
    }


    // ---- v313：AI 讨论群组 ----
    //
    // 刻意做成「新增一片、不改既有路径」：普通对话、圆桌、子代理都不看这里任何东西。
    // 群引擎（GroupChatEngine）只负责决策，调模型与写库留在下面这个 Host 里 ——
    // 只有 ChatService 才有 generationLoop、工具装配和带锁的原子写库。

    private val groupRuns = ConcurrentHashMap<Uuid, GroupChatRun>()
    private val groupRunFlows = ConcurrentHashMap<Uuid, MutableStateFlow<GroupRunState?>>()
    // v318：每个 run 一条「状态 → 面板」的订阅。
    private val groupRunSubs = ConcurrentHashMap<Uuid, Job>()
    // v320：每个对话**当前正在开口的那位**的把手（点名换人时靠它当场撤掉还没出声的发言）
    private val groupSpeaking = ConcurrentHashMap<Uuid, GroupSpeakingHandle>()

    /**
     * v320：正在开口成员的「可撤销把手」。
     *
     * 为什么要它：用户点名换人时，界面线程必须能
     * ① 看到这位**到目前为止写了什么**（判断能不能撤），
     * ② 只撤掉他这一位的生成（不是整批讨论）。
     * 发言协程每收到一次流式刷新就把最新内容放进 [lastUtterance]；
     * [abortRequestedFor] 由点名那条路**先记下目标 job、再 cancel**，用来把「用户点名换人」
     * 与「用户点停止」分开 —— 两者都以 CancellationException 的形式冒出来，
     * 认错就会把整批讨论误判成用户主动停止。
     *
     * 三个字段全是跨线程读写（界面线程写、发言协程读），一律 @Volatile。
     */
    private class GroupSpeakingHandle(val modelId: Uuid) {
        @Volatile
        var job: Job? = null

        @Volatile
        var lastUtterance: UIMessage? = null

        /**
         * v320：记下「用户撤的是**哪一个** job」。
         *
         * 原本是个布尔旗，判断时要靠「读旗子」+「读本协程还活着吗」两个瞬时值凑结论；
         * 换成 job 引用后目标是唯一确定的（`===` 一比就知道是不是自己那一次），
         * 不再依赖两次读的一致性。审查位 v320 的建议，已核实为改进。
         */
        @Volatile
        var abortRequestedFor: Job? = null
    }

    /** 界面订阅它显示「谁在说话 / 这批跑了几条 / 在等你回答」 */
    internal fun getGroupRunFlow(conversationId: Uuid): StateFlow<GroupRunState?> =
        groupRunFlows.getOrPut(conversationId) { MutableStateFlow(null) }.asStateFlow()

    /**
     * v318：把 run 的真实状态**持续**转发给面板。
     *
     * 修的是真机 bug：旧做法是在若干固定点手工 `publishGroupState`，而引擎在「成员开始说话 /
     * 说完换人 / 答完提问继续」这些关键变化上**一个都没推**。结果是用户答完提问后，面板整批
     * 跑完之前一直挂着「🙋 有成员在等你回答」，而成员其实早就在说话了；「🗣 xxx 正在发言」
     * 那一行更是几乎从来没出现过。
     *
     * 为什么不改成「在每个改状态的地方补一行推送」：GroupChatRun 有 12 处状态变更点，
     * 漏一处就静默退回旧毛病，而且以后新增状态还会再漏。订阅状态源是单一来源，不会漏。
     *
     * ⚠️ chars（当前发言已产出的字数）**刻意不参与去重判定**：流式输出时它每个分片都在变，
     * 直通会让整页跟着高频重组。面板本来也不显示字数，所以这里只按「语义状态」变化推送。
     */
    private fun subscribeGroupRun(run: GroupChatRun) {
        val conversationId = run.snapshot().conversationId
        if (groupRunSubs[conversationId]?.isActive == true) return
        groupRunSubs[conversationId] = appScope.launch {
            run.state
                .map { it.copy(chars = 0) }
                .distinctUntilChanged()
                .collect { publishGroupState(run) }
        }
    }

    private fun publishGroupState(run: GroupChatRun) {
        val snapshot = run.snapshot()
        // v314：归属校验。解散（clearGroupRunState）会把这条 run 从 map 里摘掉，而被取消的
        // 那个 job 收尾时仍会走到这里 —— 不加这道闸就会把刚清空的面板状态又写回去，
        // 面板复活成一个「按钮还在、点了没反应」的空壳（审查位 v314 抓的竞态）。
        if (groupRuns[snapshot.conversationId] !== run) return
        groupRunFlows.getOrPut(snapshot.conversationId) { MutableStateFlow(null) }.value = snapshot
    }

    private fun groupEngine(conversationId: Uuid): Pair<GroupChatRun, GroupChatEngine> {
        val run = groupRuns.getOrPut(conversationId) {
            GroupChatRun(
                conversationId = conversationId,
                turnsBudget = me.rerere.rikkahub.data.model.GroupChatConfig.DEFAULT_TURNS_PER_RUN,
            )
        }
        // v318：建 run 的同时挂上「状态 → 面板」的转发，重复调用安全（内部有 isActive 判重）
        subscribeGroupRun(run)
        val engine = GroupChatEngine(
            run = run,
            host = object : GroupChatEngine.Host {
                override suspend fun settings(): Settings = settingsStore.settingsFlow.first()

                override suspend fun conversation(): Conversation =
                    getConversationFlow(conversationId).value

                override suspend fun assistantFor(conversation: Conversation): Assistant {
                    val settings = settingsStore.settingsFlow.first()
                    return settings.getAssistantById(conversation.assistantId)
                        ?: settings.getCurrentAssistant()
                }

                override suspend fun toolsFor(
                    model: Model,
                    assistant: Assistant,
                    conversation: Conversation,
                ): List<Tool> = chatToolFactory.createTools(
                    settings = settingsStore.settingsFlow.first(),
                    assistant = assistant,
                    model = model,
                    conversationId = conversation.id,
                    workspaceCwd = conversation.workspaceCwd,
                )

                override suspend fun speak(
                    model: Model,
                    assistant: Assistant,
                    messages: List<UIMessage>,
                    tools: List<Tool>,
                    overwriteMessageId: Uuid?,
                    persist: Boolean,
                    onActivity: (Int) -> Unit,
                ): UIMessage? = speakGroupTurn(
                    conversationId = conversationId,
                    model = model,
                    assistant = assistant,
                    messages = messages,
                    tools = tools,
                    overwriteMessageId = overwriteMessageId,
                    persist = persist,
                    onActivity = onActivity,
                )

                override fun displayName(modelId: Uuid?): String? =
                    modelId?.let { settingsStore.settingsFlow.value.findModelById(it)?.displayName }

                override fun reportError(error: Throwable, speakerName: String) {
                    addError(
                        error = error,
                        conversationId = conversationId,
                        title = "「$speakerName」这一轮失败",
                    )
                }

                override fun setStatus(text: String?) {
                    sessionManager.get(conversationId)?.processingStatus?.value = text
                }
            },
        )
        return run to engine
    }

    /**
     * 让一个成员说一次话，并把这条发言写进对话。
     *
     * ⚠️ 刻意**不用** updateCurrentMessages：引擎给的上文里多了一条「不入库的临时指令」，
     * 那个函数按下标整表对齐，会把指令一起写进对话，之后每个成员都会收到重复的会议规则。
     * 这里只认「最后那条助手消息」，用 upsertGroupUtterance 原地覆盖或追加。
     */
    private suspend fun speakGroupTurn(
        conversationId: Uuid,
        model: Model,
        assistant: Assistant,
        messages: List<UIMessage>,
        tools: List<Tool>,
        overwriteMessageId: Uuid?,
        /** false = 只取回内容、一个字都不写进对话（主持人挑人用，见 GroupChatEngine.Host.speak） */
        persist: Boolean = true,
        onActivity: (Int) -> Unit,
    ): UIMessage? {
        val settings = settingsStore.settingsFlow.first()
        val conversation = getConversationFlow(conversationId).value
        val session = getOrCreateSession(conversationId)
        // v314：群成员「说一半被掐断」的续写预算 —— 用**群自己的设置**，不借主对话那个开关。
        // 主持人那次调用（persist = false）不续写：它只要一个名字，续写没有意义、还多花钱。
        val groupResumeMax = if (persist) {
            clampResumeMax(
                settings.groupChatConfigs[conversationId]?.resumeMax
                    ?: GroupChatConfig.DEFAULT_RESUME_MAX
            )
        } else {
            0
        }
        var utteranceId = overwriteMessageId
        var lastAssistant: UIMessage? = null
        var lastCheckpointAt = 0L

        // v320：这一次成员发言放进**可以单独取消的子协程**里跑，并把「把手」登记下来。
        //
        // 修的是用户真机反馈：「下一个模型只是准备开始说话，思考都没开始思考，就被锁在
        // 这个模型了，还得强制等待这个模型说完话才能换到我选择的模型」。
        // 旧口径是「只要有人正在说话就不许打断」，而状态从**选中他那一刻**就置成 SPEAKING
        // （还没发请求、一个字都没吐也算正在说话），所以用户几乎永远撞在锁里。
        // 现在：还没出声的发言可以当场撤掉（判据说 groupUtteranceHasKeptContent）。
        //
        // ⚠️ 只给「新发言、且要写进对话」的这一路交把手：
        //   - 主持人挑人（persist = false）此刻状态还不是 SPEAKING，撤它没有意义；
        //   - 答完提问的续写（overwriteMessageId != null）那条消息里带着**用户写下的答案**，
        //     撤掉会连答案一起没掉 —— 绝不交把手（手册 v318「丢用户数据」同一族事故）。
        val abortable = persist && overwriteMessageId == null
        var speakerAbort: GroupSpeakerAbortedException? = null

        coroutineScope {
            val handle = if (abortable) GroupSpeakingHandle(model.id) else null
            val speakerJob = async {
            generationLoop.generateText(
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                messages = messages,
                assistant = assistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                // v323：3.1 的记忆改成文件库，这里按助手读取并把内容映射成生成层用的轻量结构。
                memories = memoryRepository.getFiles(
                    if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID
                    else assistant.id.toString()
                )
                    .mapIndexed { index, file -> AssistantMemory(id = index, content = file.content) },
                inputTransformers = buildList {
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                },
                outputTransformers = outputTransformers,
                tools = tools,
                // v314：群成员发言接上「异常掐断自动接着说」——
                // 次数来自**群自己的设置**（GroupChatConfig.resumeMax），
                // 接口方式跟随用户全局选的那个（发「继续」/ 重新生成最后一次输出）。
                // 仍然刻意不传「重点标色」与「工具输出上限」那两个参数（它们只在主对话与子代理
                // 各自的路径上生效），隔离规矩不变（PROJECT-MANUAL §4 禁区 #13）。
                // ⚠️ 注释里刻意不写那两个参数的字面量：ChatService 有一条钉了多年的反向断言
                // （AgentV247ReadSliceTest「主对话与圆桌绝对不许被这个设置牵连」）要求整份文件
                // 里不许出现「工具输出上限」那个参数名，注释也算 —— v314 为此真红过一次。
                truncationAutoResumeMax = groupResumeMax,
                resumeStrategy = settings.resumeStrategy,
            ).collect { chunk ->
                if (chunk !is GenerationChunk.Messages) return@collect
                val last = chunk.messages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return@collect
                val id = utteranceId ?: last.id.also { utteranceId = it }
                // v319：打上「群组发言」标记。解散/暂停群之后，主对话拼上文时会据此把群里
                // 为讨论做的搜索与工具调用剥掉（只留方案与对话内容），但**记录本身留在对话里不删**。
                // 用户口径：「解散群聊后也是不把群聊里的搜索/调用工具上文带出去，只带方案和聊天记录」。
                // 为什么在这里（写库前）打，而不是界面层现算：成员模型可能和主对话当前模型是同一个、
                // 时间戳也连续，只有落库的标记能在重启后仍然认得出来。
                val utterance = last.copy(id = id, modelId = model.id, fromGroupChat = true)
                lastAssistant = utterance
                // v320：同步给把手，点名那条路要用它判断「这位出声了没」
                handle?.lastUtterance = utterance
                onActivity(utterance.toText().length)
                // 主持人挑人这类「只要内容、不进对话」的调用走 else 分支：
                // 一个字都不写库。审查位抓的 P0 —— 把「乙模型」当正式发言存进讨论记录，
                // 后面每个成员都会在上文里读到它。
                if (!persist) return@collect
                // 内存刷新（界面逐字看得到）
                updateConversation(
                    conversationId,
                    upsertGroupUtterance(
                        conversation = getConversationFlow(conversationId).value,
                        utterance = utterance,
                        targetMessageId = id,
                    ),
                )
                // 低频落库
                val now = SystemClock.elapsedRealtime()
                if (now - lastCheckpointAt >= GENERATION_CHECKPOINT_INTERVAL_MS) {
                    lastCheckpointAt = now
                    runCatching {
                        saveConversation(conversationId, getConversationFlow(conversationId).value)
                    }.onFailure {
                        Log.e(TAG, "group checkpoint failed: $conversationId", it)
                    }
                }
                }
            }
            handle?.job = speakerJob
            // 登记把手：点名那条路靠它读「这位到目前为止写了什么」，并只撤掉他这一位
            if (handle != null) groupSpeaking[conversationId] = handle
            try {
                speakerJob.await()
            } catch (e: CancellationException) {
                // 两种取消必须分开，认错会把整批讨论当成用户主动停止：
                // ① 用户点名换人 → 只有这个子 job 被 cancel，本协程还活着 → 走「插队换人」
                // ② 用户点停止 / 整场被取消 → 本协程也在取消中 → 原样上抛（不许吞取消异常）
                // v320：判据改成「旗子里记的就是我这个 job」的引用比对（原来是布尔旗，
                // 要靠两次瞬时读凑结论；引用比对不需要那个运气）。
                if (handle?.abortRequestedFor === speakerJob && coroutineContext[Job]?.isActive == true) {
                    speakerAbort = GroupSpeakerAbortedException(model.id, model.displayName)
                } else {
                    throw e
                }
            } finally {
                if (handle != null) groupSpeaking.remove(conversationId, handle)
            }
        }

        val pendingAbort = speakerAbort
        if (pendingAbort != null) {
            // 撤场清理：这条发言什么都没留下（正文 / 已执行工具 / 图片文件全无）就把它删掉，
            // 别在用户的讨论记录里留一个空白气泡；有任何值得留下的东西时
            // removeEmptyGroupUtterance 自己会拒绝删除（宁可留半截也不丢内容）。
            //
            // ⚠️ 必须走 mutateAndSaveConversation（每个对话一把写锁），**不许**退回
            // 「读快照 → 改 → 整份写回」：那是 v229 真机事故的写法，本仓库在它的 KDoc 里
            // 明文禁止，而本轮新代码差一点成为唯一绕开护栏的写路径（v320 审查位抓的 P2，已核实为真）。
            // 顺带一条已核实的安全事实：这个删除不碰 conversation.files，
            // 所以 mutateAndSaveConversation 里的 checkFilesDelete 不会误删用户附件。
            withContext(NonCancellable) {
                runCatching {
                    mutateAndSaveConversation(conversationId) { current ->
                        removeEmptyGroupUtterance(current, utteranceId)
                    }
                }.onFailure { Log.e(TAG, "group abort cleanup failed: $conversationId", it) }
            }
            throw pendingAbort
        }

        // 收尾：无论正常、异常还是取消，都把已收到的内容落库，别让用户白等
        val finished = lastAssistant?.finishReasoning()
        if (finished != null && persist) {
            withContext(NonCancellable) {
                runCatching {
                    saveConversation(
                        conversationId,
                        upsertGroupUtterance(
                            conversation = getConversationFlow(conversationId).value,
                            utterance = finished,
                            targetMessageId = finished.id,
                        ),
                    )
                }.onFailure {
                    Log.e(TAG, "group final save failed: $conversationId", it)
                }
            }
        }
        return finished
    }

    /**
     * v314：群讨论插话。
     *
     * 用户口径（v314 拍板 A）：我说的话**成为讨论的一部分** —— 当前这位说完后轮到成员
     * 接着讨论，大家都能看到并回应我这句话；而不是由助手单独回我一条。
     *
     * 实现要点（别改歪）：
     * - 判据只有一条：`groupChatConfigs` 里有这个对话。没有 → 立刻返回 false，
     *   `sendMessage` 原样走官方路径（**普通对话一字不变**，禁区 #13）。
     * - 消息**立即入库**，这样下一位开口的成员在上文里就能看到
     *   （`buildGroupTranscript` 对 USER 消息是原样保留的）。刻意不走消息队列：
     *   排队要等这一批整批跑完才有反应，用户会以为自己的话根本没发出去。
     * - 讨论没在跑时顺手开一批（`shouldAutoContinueAfterInterjection`），
     *   把「我插一句 → 大家接着说」变成自动的；正在说话 / 正在等你回答时不插手。
     * - **绝不触发助手的普通回复**：那条路会把群讨论悄悄变回一对一聊天。
     *
     * @return true 表示这条消息已按群插话处理，调用方必须直接返回
     */
    private fun tryGroupInterjection(conversationId: Uuid, content: List<UIMessagePart>): Boolean {
        val settings = settingsStore.settingsFlow.value
        // v315：暂停状态（enabled = false）的群不再拦截用户输入 —— 这个对话回到普通聊天
        val config = settings.groupChatConfigs[conversationId]?.takeIf { it.enabled } ?: return false
        val assistant = settings.getAssistantById(
            getConversationFlow(conversationId).value.assistantId
        ) ?: settings.getCurrentAssistant()
        appScope.launch {
            val parts = preprocessUserInputParts(content, assistant)
            mutateAndSaveConversation(conversationId) { current ->
                current.copy(
                    messageNodes = current.messageNodes + UIMessage(
                        role = MessageRole.USER,
                        parts = parts,
                    ).toMessageNode(),
                    // v314：顺手清掉「猜你想问」—— 插话是进讨论，不该留着上一轮的助手建议
                    // （审查位 v314 抓的 P3：旧建议点一下会塞进输入框，语境不符）
                    chatSuggestions = emptyList(),
                )
            }
            val status = groupRuns[conversationId]?.snapshot()?.status
            // v314：用与面板同一个口径判断「成员还够不够」—— `hasEnoughMembers` 只数 id，
            // 模型被删掉时它会说够、面板却说不够，于是插话开出一批必然空转（审查位 v314 抓的
            // 口径不一致）。这里按「模型是否真的还在」过滤。
            val existingModelIds = settings.providers
                .flatMap { provider -> provider.models }
                .map { it.id }
                .toSet()
            val aliveMembers = sanitizeGroupMembers(config.memberModelIds, existingModelIds)
            if (shouldAutoContinueAfterInterjection(status) &&
                aliveMembers.size >= GroupChatConfig.MIN_MEMBERS
            ) {
                startGroupDiscussion(conversationId)
            }
        }
        return true
    }

    /**
     * v315：把用户在「开始讨论」弹框里写下的题目，作为**他自己的一条发言**入库。
     *
     * 为什么必须入库：成员的上文来自对话本身，题目只有真的进了对话，成员才能围绕它讨论
     * （用户口径：「第一次使用容易不知道怎么先发表最想说的话」）。
     */
    private suspend fun saveGroupTopic(conversationId: Uuid, topic: String, settings: Settings) {
        val assistant = settings.getAssistantById(
            getConversationFlow(conversationId).value.assistantId
        ) ?: settings.getCurrentAssistant()
        mutateAndSaveConversation(conversationId) { current ->
            current.copy(
                messageNodes = current.messageNodes + UIMessage(
                    role = MessageRole.USER,
                    parts = preprocessUserInputParts(listOf(UIMessagePart.Text(topic)), assistant),
                ).toMessageNode(),
                chatSuggestions = emptyList(),
            )
        }
    }

    /**
     * v315：开始一批讨论 —— 先把用户写下的题目作为他的发言入库，再开一批。
     *
     * @param topic 用户在「开始讨论」弹框里写的、这次想问什么。为空表示直接开跑（不强制填表）；
     *   插话那条路径不传（插话内容本身就是发言）。
     */
    fun startGroupDiscussion(
        conversationId: Uuid,
        topic: String? = null,
        /**
         * v1009：这一批的**第一位**指定由来说（用户在开跑前点的那个名字）。
         *
         * 为什么不只靠 [GroupChatRun.requestSpeaker]：那条路在「上一场已经停/已结束」时
         * 返回 false（调用方据此决定开新一批），名字有可能在开批途中被别的分支带掉。
         * 这里在 beginRun **之后**再落一次，保证「开跑的第一位」一定是用户点的那个。
         */
        firstSpeaker: Uuid? = null,
    ) {
        val settings = settingsStore.settingsFlow.value
        // v315：只有「启用」状态的群才开跑（暂停 = 配置留着但不用）
        val config = settings.groupChatConfigs[conversationId]?.takeIf { it.enabled } ?: return
        val session = getOrCreateSession(conversationId)
        val (run, engine) = groupEngine(conversationId)
        val budget = me.rerere.rikkahub.data.model.clampGroupTurns(config.turnsPerRun)
        val trimmedTopic = topic?.trim().orEmpty()
        if (!run.beginRun(budget)) {
            // 正在说话 / 正在等用户回答时不该重复开跑（会双份花钱、会互相插话）。
            // v315：这种时候**先把用户写的题目落下来**，别让它无声消失 ——
            // 弹框已经关掉了，丢了他就白写一遍（复审位 v315 抓的窄口）。
            if (trimmedTopic.isNotEmpty()) {
                appScope.launch { runCatching { saveGroupTopic(conversationId, trimmedTopic, settings) } }
            }
            // v1009：这一批开不起来（正在跑），点名也要记下 —— 否则用户点了人却毫无下落
            if (firstSpeaker != null) run.requestSpeaker(firstSpeaker)
            publishGroupState(run)
            return
        }
        // v1009：开批成功后立刻把「第一位」落进 run，再发车（advanceTurns 第一轮就会取走）
        if (firstSpeaker != null) run.requestSpeaker(firstSpeaker)
        publishGroupState(run)

        val previousJob = session.getJob()
        previousJob?.cancel()
        // v320：beginRun 已经把场次编号 +1 了，这里记下它。
        // 被下一批顶掉的旧协程收尾时不许再把状态写成 STOPPED（否则新一批一睁眼就是「已停止」，
        // 用户得到的现象是「点了『你来说』，全场安静」）。
        val epoch = run.runEpoch
        val job = launchGenerationJob(conversationId) {
            try {
                runCatching { previousJob?.join() }
                if (trimmedTopic.isNotEmpty()) {
                    saveGroupTopic(conversationId, trimmedTopic, settings)
                }
                engine.advanceTurns()
            } catch (e: CancellationException) {
                run.markStoppedIfCurrent(epoch)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "group discussion failed", e)
                addError(e, conversationId, title = "群讨论出错")
                run.markStoppedIfCurrent(epoch)
            } finally {
                withContext(NonCancellable) {
                    runCatching { saveConversation(conversationId, getConversationFlow(conversationId).value) }
                    session.processingStatus.value = null
                    publishGroupState(run)
                    // v320：这一批确实停下来了才通知（每批最多一次，见 notifyGroupAwaitingUser）
                    notifyGroupAwaitingUser(run.snapshot())
                }
            }
        }
        session.setJob(job)
    }

    /**
     * v319：用户点名 —— 让指定成员下一个说话（跳过中间排队的其他成员）。
     *
     * 用户口径：「新增一个途中切换成员模型和直接跳过中间 ai 指定某个 ai 来回答的功能」。
     * 两种情况都要照顾到，且都不许静默：
     * ① **正有人在说话**：只把名字交给引擎，绝不打断当前那位 —— 打断会丢他半截内容，
     *    也会让「重新生成最后一次输出」那套账错乱。他说完的下一轮就轮到被点名的人。
     * ② **讨论停着**（IDLE / PAUSED）：光记个名字界面毫无反应，用户会以为按钮坏了，
     *    所以顺手开一批，让点名当场有回应。
     */
    fun requestGroupSpeakerNow(conversationId: Uuid, modelId: Uuid): GroupPickOutcome {
        val settings = settingsStore.settingsFlow.value
        val config = settings.groupChatConfigs[conversationId]
        if (config == null || !config.enabled) {
            addError(
                IllegalStateException("这个对话当前没有启用中的讨论群，先在「群设置」里启用或重建。"),
                conversationId,
                title = "点名没生效",
            )
            return GroupPickOutcome.NO_GROUP
        }
        val (run, _) = groupEngine(conversationId)

        // v320：正有人在说话、但**他到现在一个字都还没出声** → 当场撤掉他，点名的这位立刻接话。
        // 用户口径（原话）：「下一个模型只是准备开始说话，思考都没开始思考，就被锁在这个模型了，
        // 还得强制等待这个模型说完话才能换到我选择的模型」。
        // 旧写法只看「状态是不是 SPEAKING」，而这个状态从**选中他那一刻**就置起来了
        //（还没发请求、连思考都没开始也算 SPEAKING），所以用户几乎永远撞在锁里。
        //
        // 已经出声（有正文 / 有执行完带回结果的工具 / 有图片文件）时仍然只记名、不打断：
        // 撤掉会丢他写下的内容，还会留下「有工具调用却没有结果」的形状，下一句可能被服务商拒收。
        val before = run.snapshot()
        if (before.status == GroupRunStatus.SPEAKING
            && before.currentSpeakerModelId != null
            && before.currentSpeakerModelId != modelId
        ) {
            val handle = groupSpeaking[conversationId]
            val speakerJob = handle?.job
            if (handle != null && speakerJob != null && speakerJob.isActive
                && handle.modelId == before.currentSpeakerModelId
                && !groupUtteranceHasKeptContent(handle.lastUtterance)
            ) {
                // 顺序是命门：**先记名 → 再记下要撤的是哪一个 job → 最后取消**。
                // 旗子必须在 cancel 之前立好，否则发言协程收到的取消会被当成「用户点了停止」，
                // 整批讨论直接结束（GroupSpeakerAbortedException 与 CancellationException 的分工）。
                //
                // ⚠️ 这里对「刚读到的状态」再核一次（v320 审查位抓的 P2）：
                // 从界面按钮被按下到这一步之间可能已经换了人（那位的发言刚好收尾），
                // 拿着旧把手去 cancel 一个不属于本场的 job，就会给用户一个假的「已换人」提示。
                // 判据不确定时**宁可退回 QUEUED**（等他说完），也不要给假提示。
                val now = run.snapshot()
                if (now.status == GroupRunStatus.SPEAKING
                    && now.currentSpeakerModelId == handle.modelId
                    && run.requestSpeaker(modelId)
                ) {
                    handle.abortRequestedFor = speakerJob
                    speakerJob.cancel()
                    publishGroupState(run)
                    // ⚠️ 极端情况：上游卡在一个不可取消的读取上时，cancel 只能等它自己返回
                    //（与用户点「停止」遇到的是同一件事，不是本功能新引入的）。那种时候
                    // 被点名的这位仍然会在它一吐完就接上，不会轮到别人。
                    return GroupPickOutcome.INTERRUPTED
                }
            }
        }

        val accepted = run.requestSpeaker(modelId)
        publishGroupState(run)
        if (!accepted) {
            // 场次已停 / 已结束：直接开一批，并把点名作为**这一批的第一位**显式带进去
            // （v1009：只靠 run 里记的名字不够稳，真机上出现过「点 C 却从 B 开始」）
            startGroupDiscussion(conversationId, firstSpeaker = modelId)
            return GroupPickOutcome.STARTED
        }
        if (run.snapshot().status.canAdvance) {
            // 停着等用户：顺手开一批，用户当场就能看到「谁在说话」
            startGroupDiscussion(conversationId, firstSpeaker = modelId)
            return GroupPickOutcome.STARTED
        }
        // 正有人在说话（**他已经出声了**）/ 正等用户回答提问：只记下名字，不打断。
        // 必须把这件事告诉用户，否则他只会以为按钮坏了（审查位 v319 抓的 P1）。
        return GroupPickOutcome.QUEUED
    }

    /**
     * v320：这一批停下来等用户时，往事件总线发一条通知信号。
     *
     * 症状（用户原话）：「弹出提问工具时，已经没有在继续生成了，但我处于后台不会弹出通知」。
     * 根因：系统通知由 [ChatNotificationManager] 订阅事件总线产生，而群讨论这条路
     * **从来不往总线上发任何信号** —— 主对话能收到通知、群里收不到，差的就是这一段。
     *
     * 调用点刻意放在「批次协程的收尾」而不是状态变更点：轮流推进时 markTurnDone 会短暂
     * 落到 PAUSED 再立刻换下一个人，若在状态变化点通知，每说一句话都响一次，比不发还糟。
     * 「该不该通知、通知说成什么」收在纯函数 [groupWaitReasonOf] 里（可真单测）。
     */
    private fun notifyGroupAwaitingUser(snapshot: GroupRunState) {
        val reason = groupWaitReasonOf(snapshot.status, snapshot.error) ?: return
        val settings = settingsStore.settingsFlow.value
        // 谁在等：优先用状态里现成的署名，取不到再按 id 查一次（面板与通知口径一致）
        val speaker = snapshot.currentSpeakerName.ifBlank {
            snapshot.askedByModelId?.let { id -> settings.findModelById(id)?.displayName }
        }.orEmpty()
        // tryEmit 不挂起：事件丢失只影响一次通知，绝不能反压生成链（与主对话同一口径）
        appEventBus.tryEmit(
            AppEvent.GroupChatWaitingForUser(
                conversationId = snapshot.conversationId,
                senderName = speaker,
                reason = reason,
                errorText = snapshot.error?.take(120),
            )
        )
    }

    /**
     * 用户不想回答这次提问：照 v300「跳过」的既有做法把「未作答」如实回传给提问的成员，
     * 由 TA 基于现有信息接着说下去。
     *
     * 为什么不直接清掉等待状态就完事：那样会留下一条**永远没执行**的提问工具调用。
     * 带着它发下一轮请求，服务商可能因为「有工具调用没有对应结果」直接拒收
     * （商汤网关对表外字段是拒收不是忽略，手册里记过）。
     *
     * 审查位抓的 P0 场景（提问后点停止 → 工具被标成已取消 → 判据永远不再成立 →
     * 群卡在「等你回答」）由 answerGroupQuestion 里的兜底分支处理。
     */
    fun skipGroupQuestion(conversationId: Uuid) {
        val run = groupRuns[conversationId] ?: return
        // v314：同样要倒着找 —— 用户插话之后，最后一条已经不是那位成员的提问消息了
        val pending = findPendingGroupAsk(getConversationFlow(conversationId).value)
        if (pending == null) {
            // 提问已经被作废（例如用户点了停止，工具被标成已取消）：
            // 判据永远不会再成立，只能就地落回可继续状态，否则整场焊死
            run.markQuestionAbandoned()
            publishGroupState(run)
            sessionManager.get(conversationId)?.processingStatus?.value = null
            return
        }
        val wasAnswered = answerGroupQuestion(
            conversationId = conversationId,
            toolCallId = pending.second.toolCallId,
            answer = GROUP_SKIP_ANSWER,
        )
        // v314：兜底。answerGroupQuestion 在「那条提问已经不是 Pending」（例如被拒/已作废）
        // 时会诚实返回 false —— 但用户点了「跳过」就必须看到效果，否则面板会一直挂着
        // 「有成员在等你回答」。这里落回可继续状态，与上面那条兜底同一个道理。
        if (!wasAnswered) {
            run.markQuestionAbandoned()
            publishGroupState(run)
            sessionManager.get(conversationId)?.processingStatus?.value = null
        }
    }

    /** 停止这场讨论（保留已经说过的内容） */
    suspend fun stopGroupDiscussion(conversationId: Uuid) {
        groupRuns[conversationId]?.markStopped()
        groupRuns[conversationId]?.let { publishGroupState(it) }
        val session = sessionManager.get(conversationId) ?: return
        session.setJob(null)
        session.processingStatus.value = null
    }

    /**
     * v314：从后往前找「那条还挂着未执行提问工具的助手消息」。
     *
     * ⚠️ 不能只看 `currentMessages.lastOrNull()`（v313 的写法）—— 用户在成员提问期间插话之后，
     * 最后一条会变成用户消息，这个判据就再也匹配不上：回答会掉回主对话路径（变成 A 提问、
     * B 回答），面板还会一直卡在「有成员在等你回答」。审查位 v314 抓的 P1。
     *
     * @param toolCallId 指定时只认这一个工具调用；为空时取最近的一条提问
     */
    private fun findPendingGroupAsk(
        conversation: Conversation,
        toolCallId: String? = null,
    ): Pair<UIMessage, UIMessagePart.Tool>? {
        for (message in conversation.currentMessages.asReversed()) {
            val tool = message.getTools().firstOrNull { candidate ->
                candidate.toolName == GROUP_ASK_USER_TOOL_NAME &&
                    !candidate.isExecuted &&
                    (toolCallId == null || candidate.toolCallId == toolCallId)
            }
            if (tool != null) return message to tool
        }
        return null
    }

    /**
     * 成员向用户提问后，用户给出回答。
     *
     * 返回 true 表示「这是群里的提问，我已经接手」；false 表示不是群对话，
     * 调用方（ChatVM）应当照原路走主对话的 handleToolApproval。
     *
     * 这个分岔是**必须**的：主对话那条路会把续跑交给助手默认模型，
     * 群里会变成「A 提问、B 回答」。判据用群引擎自己的状态，
     * 不用「消息里有 pending 工具」—— 后者在普通对话也成立，会把主对话一起改掉。
     */
    fun answerGroupQuestion(
        conversationId: Uuid,
        toolCallId: String,
        answer: String,
    ): Boolean {
        val run = groupRuns[conversationId] ?: return false
        if (!run.isWaitingForUserAnswer()) return false
        // v314：从后往前找那条挂着提问的助手消息（用户中途插话会让「最后一条」变成
        // 用户消息，只认最后一条的话这里会失配 → 掉回主对话路径，A 提问 B 回答）。
        val (lastMessage, pendingAsk) = findPendingGroupAsk(
            getConversationFlow(conversationId).value,
            toolCallId,
        )?.takeIf { (_, tool) -> tool.approvalState is ToolApprovalState.Pending }
            ?: return false

        val session = getOrCreateSession(conversationId)
        val (_, engine) = groupEngine(conversationId)
        val previousJob = session.getJob()
        previousJob?.cancel()
        // v320：记下场次，被新一批顶掉时收尾不许把状态写成 STOPPED（与 startGroupDiscussion 同一口径）
        val epoch = run.runEpoch
        // 写答案与续跑都放进同一个协程：这里**不能**用 runBlocking —— 本函数由界面线程调用，
        // 阻塞等待落库会卡住界面（手册 §7.1 那类「界面卡在…」事故的同一个根因）。
        val job = launchGenerationJob(conversationId) {
            try {
                runCatching { previousJob?.join() }
                // 1) 先把答案写进那条工具调用（成员续写时靠它认出自己的问题已被回答）
                mutateAndSaveConversation(conversationId) { current ->
                    current.copy(
                        messageNodes = current.messageNodes.map { node ->
                            if (node.messages.none { msg -> msg.id == lastMessage.id }) node
                            else node.copy(
                                messages = node.messages.map { msg ->
                                    if (msg.id != lastMessage.id) msg
                                    else msg.copy(
                                        parts = msg.parts.map { part ->
                                            if (part is UIMessagePart.Tool &&
                                                part.toolCallId == pendingAsk.toolCallId
                                            ) {
                                                part.copy(approvalState = ToolApprovalState.Answered(answer))
                                            } else {
                                                part
                                            }
                                        },
                                    )
                                },
                            )
                        },
                    )
                }
                // 2) 再由**提问的那位成员**接着说
                engine.resumeAfterUserAnswer()
            } catch (e: CancellationException) {
                // v320：用户点停止 → 落 STOPPED 并原样上抛（这条 throw 是命门，见手册 §8 续跑铁律）
                run.markStoppedIfCurrent(epoch)
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "group resume failed", e)
                addError(e, conversationId, title = "群讨论出错")
                run.markStoppedIfCurrent(epoch)
            } finally {
                withContext(NonCancellable) {
                    runCatching { saveConversation(conversationId, getConversationFlow(conversationId).value) }
                    session.processingStatus.value = null
                    publishGroupState(run)
                    // v320：这一批停下来等用户了（答完又问 / 说完 / 出错）→ 发一条通知信号
                    notifyGroupAwaitingUser(run.snapshot())
                }
            }
        }
        session.setJob(job)
        return true
    }

    /** 建群 / 改群设置后调用，让界面立刻反映新的批次与成员 */
    internal fun refreshGroupState(conversationId: Uuid) {
        groupRuns[conversationId]?.let { publishGroupState(it) }
    }

    /**
     * v314：解散群之后把面板状态一并清掉。
     *
     * 只删配置不清状态的话，面板会残留成一个空壳：主按钮写着「继续讨论」，点下去因为
     * 配置没了直接 return（点了没反应）—— 正是这一版要消灭的那类体验（审查位 v314 抓的 P1）。
     *
     * ⚠️ 只把值置空、**不要** remove 这条 flow：界面订阅的是同一个 flow 对象，
     * remove 掉的话订阅方永远收不到「变成 null」这件事，面板就下不去了。
     */
    internal fun clearGroupRunState(conversationId: Uuid) {
        groupRuns.remove(conversationId)
        // v318：解除状态转发订阅。run.state 是无限流，不取消的话这个协程会一直挂着（泄漏），
        // 而且下次给同一对话建群时会被 isActive 判成「还活着」而拒绝重新订阅。
        groupRunSubs.remove(conversationId)?.cancel()
        // v320：把手一并摘掉。解散之后不该再有「能撤掉某位成员发言」的入口存在，
        // 留着的话下一次点名会去 cancel 一个已经不属于本群的协程（真正的取消由 session 负责）。
        groupSpeaking.remove(conversationId)
        groupRunFlows[conversationId]?.value = null
    }

    /**
     * v318：对话被删除时释放群相关的内存态。
     *
     * 审查位 v318 抓的 P2：删除对话原本不碰 clearGroupRunState。在 v317 之前那只是
     * 两张表里留个无用条目；但 v318 加了「状态 → 面板」的转发订阅之后，不取消就是
     * **一个永远挂着的协程**（run.state 是无限流），所以这条从"洁癖"升级成必修。
     *
     * 顺序照 v314 的解散口径：先停（可能正在说话）→ 再清状态与订阅。
     *
     * ⚠️ 只清内存态，**不动 DataStore 里的群配置条目** —— 那是既有行为，
     * 用户没有要求本轮改，且删设置属于不可逆动作（见手册 §9 第 2 条）。
     */
    suspend fun releaseGroupStateOnDelete(conversationId: Uuid) {
        // v1024：其余删除入口复用此清理钩子时也必须取消原对话压缩。
        cancelManualCompression(conversationId)
        stopGroupDiscussion(conversationId)
        clearGroupRunState(conversationId)
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        selected: MessageNode? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        val previousJob = session.getJob()

        val clicked = selected?.let { ApprovalReply(it.id, it.currentMessage.id) }
        val atTap = session.state.value
        val approvalOwner = atTap.pendingApproval(toolCallId, clicked) ?: return@synchronized
        val tapSettings = settingsStore.settingsFlow.value
        val tapAssistant = tapSettings.getAssistantOf(atTap)
        val hasOtherPendingTools = session.state.value.messageNodes.any { node ->
            node.id == approvalOwner.node && node.currentMessage.parts.any { part ->
                part is UIMessagePart.Tool && part.isPending && part.toolCallId != toolCallId
            }
        }

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = !hasOtherPendingTools,
        ) {
            try {
                afterPreviousGeneration(previousJob) {
                    val conversation = session.state.value
                    // Ignore double taps and stale approvals for completed or inactive tools.
                    if (conversation.pendingApproval(toolCallId, approvalOwner) != approvalOwner) return@afterPreviousGeneration
                    val running = checkNotNull(currentCoroutineContext()[Job])
                    synchronized(session) {
                        if (!running.isActive) return@afterPreviousGeneration
                        session.approvalJob = running to approvalOwner
                    }
                    val newApprovalState = when {
                        answer != null -> ToolApprovalState.Answered(answer)
                        approved -> ToolApprovalState.Approved
                        else -> ToolApprovalState.Denied(reason)
                    }

                    // Update the tool approval state only on this selected answer. All
                    // remaining approvals for the same answer must settle before continuing.
                    val bound = ToolMonitor(
                        route = workspaceBatchOrigin(
                            tapAssistant.workspaceId?.let { workspaceRepository.getById(it.toString()) }, atTap.workspaceCwd,
                            workspaceRepository.readyWorkspacesOf(tapAssistant, atTap.workspaceCwd)),
                        pluginTargets = primaryPluginTargets(tapSettings.mcpServers, tapAssistant.mcpServers),
                    ) {}
                    val accepted = withContext(bound) { session.acceptApproval(approvalOwner, toolCallId, newApprovalState) }
                    if (!accepted) return@afterPreviousGeneration
                    if (!session.state.value.waitsForApproval(approvalOwner)) {
                        handleMessageComplete(conversationId, approval = approvalOwner)
                    }

                    _generationDoneFlow.emit(conversationId)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.inbox.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job, cancelPrevious = false)
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        approval: ApprovalReply? = null,
    ) {
        // v1035：挂起读取设置或准备工具失败时，小窗也不能继续冒充上一轮回复。
        val session = getOrCreateSession(conversationId)
        session.trackFloatingReply(emptyList())
        val settings = settingsStore.settingsFlow.first()
        val initialConversation = getConversationFlow(conversationId).value
        // v323：必须用「会话视角」的助手与模型（官方 3.1 的 ChatRequestFactory.createContext 口径）。
        // 旧写法 getAssistantById(assistantId).chatModelId 只读助手全局设置：会话一旦 bind 过
        // config（发过消息或切过搜索就会 bind），界面上换的模型/思考档/MCP/技能全部不生效 ——
        // 用户看到新模型、请求仍发到旧模型，还按旧模型计费。
        val assistant = settings.getAssistantOf(initialConversation)
        val model = settings.getChatModelOf(initialConversation)
            ?: throw IllegalStateException("No chat model selected")

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)

        var generationEndReported = false
        // v1075: pin the reply destination by identity without changing the original model input.
        val requestedNode = messageRange?.let { initialConversation.messageNodes.getOrNull(it.endInclusive + 1)?.id }
        val retryRequested = messageRange != null
        runCatching {
            if (approval != null) {
                session.update { latest ->
                    latest.approvalRange(approval)
                    latest.copy(chatSuggestions = emptyList())
                }
            } else updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL) &&
                (model.findProvider(settings.providers) as? me.rerere.ai.provider.ProviderSetting.GeminiWeb)?.enableWebTools != true) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools(assistant).isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            if (retryRequested) {
                session.update { it.prepareRetryHistory(checkNotNull(requestedNode) { "原回答已不存在。" }) }
            } else if (approval == null) checkInvalidMessages(conversationId)
            val conversation = getConversationFlow(conversationId).value
            val messageRange = if (approval != null) conversation.approvalRange(approval) else requestedNode?.let { target ->
                val index = conversation.messageNodes.indexOfFirst { it.id == target }
                check(index >= 0) { "原回答已不存在。" }
                0 until index
            }

            // v1082: the primary list below already checks MCP names before sending. Do not build and
            // discard a second complete set of tools (skills, workspace, memory, MCP) for this one check.
            // start generating
            // v1034：官方 3.2.0 的「中途压缩」需要在一轮回复内部续写，而不是重开一轮
            // （重开会把「生成完成通知 / 语音朗读 / 标题 / 建议」重复触发一遍，
            //   半截回复也会被当成一条完整回复收尾）。
            // ⚠️ 用户没打开「自动压缩」时，钩子恒为 false → midTurnPaused 永远是 false
            // → 这个 while 只跑一次，行为与 v1033 逐字节等价。
            val targetNode = requestedNode?.takeIf { id -> conversation.messageNodes.any { it.id == id } }
            var generationMessages: List<UIMessage> = conversation.currentMessages.let {
                if (messageRange != null) {
                    it.subList(messageRange.start, messageRange.endInclusive + 1)
                } else {
                    it
                }
            }
            var batchPressure: ToolPressure? = null
            var returnedBatch: List<UIMessagePart.Tool> = emptyList()
            // v1077: pin only the chat and the generating model. Capture the compression choice
            // at the end of each tool batch, not at the beginning of a potentially long reply.
            val originalWindow = settings.replyWindow(conversation)
            val originalGeneration = session.generationRevision
            val originalIncarnation = session.incarnation
            var batchPolicy: ToolPolicy? = null
            var batchReply: Uuid? = null
            var savedPolicy: ToolPolicy? = null
            fun sameToolPolicy(live: Settings = settingsStore.settingsFlow.value): Boolean {
                val current = session.state.value
                return session.generationRevision == originalGeneration && session.incarnation == originalIncarnation &&
                    current.id == conversationId && batchReply?.let { current.ownsToolBranch(generationMessages, it) } == true &&
                    batchPolicy != null && live.toolPolicy(current, conversation.assistantId, model, originalWindow) == batchPolicy
            }
            var midTurnPaused = false
            var afterMidTurnCompression = false
            var midTurnCompressionUseless = false
            // v1087: only the ordinary chat has an executable, per-answer export image reader.
            val exportImages = ChatExportImages.create(model, model.findProvider(settings.providers), generationMessages)
            // v1067: same short-lived reader for the request copy and calls in this answer only.
            val videoSession = if (generationMessages.any { msg -> msg.parts.any { it is UIMessagePart.Video } }) {
                CodexVideoSession.create(model, model.findProvider(settings.providers), generationMessages,
                    AndroidVideoReader(context.filesDir.resolve(me.rerere.rikkahub.data.files.FileFolders.UPLOAD)))
            } else null
            while (true) {
                midTurnPaused = false
                // v1035：续写时预览实际输入的末条助手；中途压缩后的检查点则清空等待新回复。
                val segmentTarget = segmentReplyTarget(targetNode, batchReply != null)
                val separateAnswer = needsSeparateAnswer(segmentTarget, generationMessages)
                if (separateAnswer) session.trackFloatingReply(emptyList()) else session.trackFloatingReply(generationMessages)
                val progress = StreamingReply(
                    session, generationMessages, segmentTarget,
                    canSave = { canPersistReply(session) },
                    onSaveError = { Log.e(TAG, "Could not store reply progress: $conversationId", it) },
                )
            val checkApproval: (() -> Unit)? = if (approval != null && batchReply == null) ({
                check(session.incarnation == originalIncarnation &&
                    session.state.value.mayExecuteApproval(conversation, approval, messageRange)) {
                    "提问所属回答已变化，未继续执行。"
                }
            }) else null
            val currentWorkspace = assistant.workspaceId?.toString()?.let { workspaceRepository.getById(it) }
            val workspaces = workspaceRepository.readyWorkspacesOf(assistant, conversation.workspaceCwd)
            val monitor = ToolMonitor(
                pluginTargets = primaryPluginTargets(settings.mcpServers,assistant.mcpServers),
                route = workspaceBatchOrigin(currentWorkspace, conversation.workspaceCwd, workspaces),
                autoApprovalEnabled = { settingsStore.settingsFlow.value.enableToolAutoApproval },
                review = if (!settingsStore.settingsFlow.value.enableToolAutoApproval) null else review@{ history, definitions, pending ->
                    val live = settingsStore.settingsFlow.value
                    if (!live.enableToolAutoApproval) return@review emptyMap()
                    val turn = ChatTurnContext(live, assistant, model, model.findProvider(settings.providers)
                        ?: return@review emptyMap(), conversationId, conversation.customSystemPrompt,
                        conversation.workspaceCwd, emptyList(), definitions)
                    session.processingStatus.value = context.getString(R.string.chat_page_auto_approval_reviewing)
                    try {
                        val results = toolApprovalReviewer.review(turn, history, pending) {
                            settingsStore.settingsFlow.value.enableToolAutoApproval &&
                                session.incarnation == originalIncarnation && session.generationRevision == originalGeneration
                        }
                        if (settingsStore.settingsFlow.value.enableToolAutoApproval && session.incarnation == originalIncarnation &&
                            session.generationRevision == originalGeneration) results else emptyMap()
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        addError(e, conversationId, title = context.getString(R.string.error_title_auto_approval), solution = ChatErrorSolution.CheckFastModelSettings)
                        emptyMap()
                    } finally { session.processingStatus.value = null }
                },
                heavyRead = { path -> workspaceRepository.largeLocalRead(currentWorkspace, path) },
                show = progress::previewTools,
            )
            val updates = generationLoop.generateText(
                settings = settings,
                model = model,
                processingStatus = session.processingStatus,
                messages = generationMessages,
                assistant = assistant,
                conversationId = conversationId,
                conversationSystemPrompt = conversation.customSystemPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                // v1017：主对话显式传「超长工具输出能否被读回来」，按工作区真实能力判断
                // （只有本机 Rootfs 工作区挂载了 /tool_outputs；远程 SSH 与没绑工作区都是 false）。
                // 旧写法靠「这轮工具里有没有 workspace_shell」猜，在 SSH 工作区里会给出一条
                // 远端根本不存在的文件路径。判据为 false 时不写文件、不给死链。
                // ⚠️ 这条与上面那组隔离规矩一致：只主对话显式传值，其余路径不传 = 行为不变。
                toolOutputsReadable = assistant.workspaceId?.toString()?.let { wsId ->
                    // ⚠️ 必须两个条件同时成立：① 工作区是本地 Rootfs（/tool_outputs 挂在里面）；
                    // ② shell 状态是 READY —— 因为 createWorkspaceToolsIfReady 在状态不是 READY 时
                    // 会把工作区工具整批不装配，那时给了路径模型也没有终端去读（审查位抓到的死链回归）。
                    val ws = currentWorkspace?.takeIf { it.id == wsId }
                    ws?.capabilities()?.rootfs == true &&
                        ws.shellStatus == WorkspaceShellStatus.READY.name
                } == true,
                // v263：主对话显式打开「异常截断自动续跑」；圆桌/子代理/压缩/翻译不传，
                // 默认 0 = 行为与改前一致（隔离规矩与 v248 那个工具输出上限参数同套）
                truncationAutoResumeMax = settings.truncationAutoResumeMax,
                // v267：续跑思考模式也只在主对话生效
                resumeStrategy = settings.resumeStrategy,
                // v270：重点标色插件也只在主对话生效（默认关；打开才在系统提示词末尾
                // 注入一段中性说明，关闭时零注入、模型不知道该功能存在）
                highlightKeyPoints = settings.displaySetting.highlightKeyPoints,
                // v1011：主对话「一个字都没有却正常收尾」不再静默定格 —— 抛一条分类清楚、
                // 带上游 stop_reason 原文的说明（判据与界面渲染用同一把尺子，不会误伤
                // 「只回工具调用」「只回图片」）。圆桌/子代理/群组/压缩/翻译不传，行为不变。
                reportEmptyReplyAsError = true,
                // v1034：官方 3.2.0「一轮回复中途压缩上下文」的判断函数。
                // ⚠️ 用户没打开「自动压缩」开关时，第一行就 return false —— 与 v1033 完全一致。
                // v1077: retain the just-returned batch even if local-first was off at the start.
                freshRetryAnswer = separateAnswer,
                validateApproval = checkApproval,
                abandonApproval = if (approval != null && checkApproval != null) ({ done ->
                    if (session.incarnation == originalIncarnation && session.streamingReply === progress) {
                        session.retainInterruptedApproval(approval, conversation, done)
                    }
                }) else null,
                onExecutedBatch = { batch -> returnedBatch = batch },
                pauseAfterTools = pause@{ message ->
                    val live = settingsStore.settingsFlow.value
                    val current = session.state.value
                    if (live.getAssistantById(current.assistantId) == null) return@pause false
                    val plan = live.autoPlanFor(current)
                    if (!plan.during) return@pause false
                    if (manualCompressionTasks.jobs.value[conversationId.toString()] != null) return@pause false
                    // v1067: deliver freshly requested frames before any type of mid-turn compaction.
                    if (videoSession?.awaitingDelivery() == true) return@pause false
                    if (exportImages?.waiting() == true) return@pause false
                    // v1078: re-answering the last AI message still has a request range.
                    if (!conversation.allowsToolCompression(messageRange, targetNode)) return@pause false
                    if (!afterMidTurnCompression && targetNode != null && current.messageNodes.lastOrNull()?.id != targetNode) return@pause false
                    if (message.id == session.autoCompressedReplyId) return@pause false
                    val policy = live.toolPolicy(current, conversation.assistantId, model, originalWindow, plan) ?: return@pause false
                    if (!session.compressionFailures.permits(message, policy.route, live.networkSetting.enableAutoRetry)) return@pause false
                    if (savedPolicy != policy) midTurnCompressionUseless = false
                    if (midTurnCompressionUseless) return@pause false
                    val phase = plan.briefPhase(model)
                    batchPressure = if (plan.localFirst) {
                        current.retryPressureView(segmentReplyTarget(targetNode, afterMidTurnCompression))
                            .afterToolPressure(message, originalWindow, phase.threshold, returnedBatch)
                    } else null
                    val pressure = batchPressure
                    if (pressure != null) {
                        if (!pressure.local && !pressure.paid) return@pause false
                    } else if (!reachesAutoCompressThreshold(plan, model, message.freshToolTokens())) return@pause false
                    if (savedPolicy == policy && afterMidTurnCompression && (message.stepCount ?: 0) <= 1) {
                        midTurnCompressionUseless = true
                        return@pause false
                    }
                    batchPolicy = policy
                    batchReply = message.id
                    midTurnPaused = true
                    // v1034：这里只请求暂停，不在带 flowOn 的流生产端修改会话。
                    // 下方 collect 把这一批工具结果完整写回以后，再执行选中的压缩模式。
                    true
                },
                // v319：主对话拼上下文时剥掉「群组期间发言」的工具与搜索结果，只留方案与对话文字。
                // 用户口径：解散群之后「不把群聊里的搜索/调用工具上文带出去」。
                // 只影响这次发给模型的请求，对话记录本身一个字都不删（群里查过什么仍可回看）。
                // 群成员自己那条路（speakGroupTurn）刻意不传，保持 false —— 它要看得见自己搜到的东西。
                stripGroupToolParts = true,
                useReplyBriefs = true,
                // v321：用户打开「群讨论只保留发言正文」时，连群成员发言里的**思考过程**
                // 一起剥掉再发请求。关掉时传 false = 与 v320 逐字节一致。
                // 只改这次发出去的请求；库里的记录一个字都不动（用户仍可回看）。
                stripGroupReasoningParts = settings.groupChatCleanContext,
                // v1029：圆桌「讨论只保留发言正文」——只裁请求视图，对话记录不删。
                // 与群聊同一套隔离规矩：默认关，主对话显式传用户设置。
                stripRoundTableToolParts = settings.roundTableSetting.keepOnlySpeechBody,
                memories = memoryRepository.getFiles(
                    if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID
                    else assistant.id.toString()
                ).mapIndexed { index, file -> AssistantMemory(id = index, content = file.content) },
                inputTransformers = buildList {
                    for (transformer in inputTransformers) {
                        add(if (transformer === DocumentAsPromptTransformer)
                            DocumentAsPromptTransformer.withReader(documentReader, exportImages) else transformer)
                    }
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                    if (videoSession != null) add(videoSession)
                },
                outputTransformers = outputTransformers,
                tools = buildList {
                    if (videoSession != null && ModelAbility.TOOL in model.abilities) add(videoSession.tool)
                    if (exportImages != null) add(exportImages.tool)
                    // v310：搜索装配统一走共享决策（谷歌账号通道 → 独立搜索工具；其它通道 → Exa），
                    // 与 ChatToolFactory 同一口径，避免两处漂移。
                    addAll(createSearchToolsForGeneration(settings, assistant, model, geminiSearchClient))
                    // v300：商汤 + kimi 不提供 ask_user（选项会被网关吃掉）
                    addAll(
                        localTools.getTools(
                            assistant.localTools,
                            providerHostOf(model, settings),
                            model.modelId,
                        )
                    )
                    if (assistant.enableRecentChatsReference) {
                        addAll(createConversationTools(conversationRepo, assistant.id))
                    }
                    if (ModelAbility.TOOL in model.abilities ||
                        (model.findProvider(settings.providers) as? me.rerere.ai.provider.ProviderSetting.GeminiWeb)?.enableWebTools == true) {
                        addAll(createDocumentTools(generationMessages.attachedDocuments(), documentReader::read))
                    }
                    if (assistant.extraWorkspaceIds.isEmpty()) {
                        currentWorkspace?.let { row ->
                            addAll(createPrimaryWorkspaceTools(row.id, workspaceRepository, conversation.workspaceCwd,
                                settingsStore.settingsFlow.value.workspaceCommandTimeoutSeconds, row))
                        }
                    } else addAll(createWorkspaceTools(workspaces, workspaceRepository,
                        defaultTimeoutSeconds = settingsStore.settingsFlow.value.workspaceCommandTimeoutSeconds, primaryChat = true))
                    if (settings.enableAgentTools && assistant.enableAgentTools) {
                        addAll(
                            createAgentControlTools(
                                conversationId = conversationId.toString(),
                                manager = agentThreadManager,
                                // v220 修复：透传助手绑定的工作区，子代理才拿得到只读文件工具
                                workspaceId = assistant.workspaceId?.toString(),
                                // v1029：把「默认 + 备用 1~3」交给主模型；它用 model_ref 点名，
                                // 不需要知道 UUID，也不会再出现「看不到模型名」。
                                agentModelCatalog = buildAgentModelCatalog(settings),
                                pictures = agentPictures(conversationId),
                                // v239：主对话原文只有主会话这一侧拿得到，在这里组装好交给工具层。
                                // 主模型可以选择带不带（spawn_agent 的 include_full_context），
                                // 但「想给却给不了」这种情况从此不存在。
                                fullContextProvider = { maxChars ->
                                    buildAgentFullContext(
                                        conversationId = conversationId,
                                        maxChars = maxChars,
                                    )
                                },
                            )
                        )
                    }
                    val remoteSkills = mcpManager.getAvailableSkills(assistant)
                    if (assistant.enabledSkills.isNotEmpty() || remoteSkills.isNotEmpty()) {
                        addAll(
                            createSkillTools(
                                enabledSkills = assistant.enabledSkills,
                                allSkills = if (assistant.enabledSkills.isEmpty()) emptyList() else skillManager.listSkills(),
                                mcpSkills = remoteSkills,
                                readMcpSkill = mcpManager::readSkill,
                                forceReview = settings.displaySetting.forceSkillReview,
                            )
                        )
                    }
                    mcpManager.getAllAvailableTools(assistant).also { allTools ->
                        val invalidNames = allTools
                            .map { it.second }
                            .distinct()
                            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
                        if (invalidNames.isNotEmpty()) {
                            session.inbox.pause()
                            addError(
                                error = IllegalStateException(
                                    context.getString(
                                        R.string.error_mcp_invalid_server_name,
                                        invalidNames.joinToString(", ")
                                    )
                                ),
                                conversationId = conversationId,
                            )
                            return
                        }
                    }.forEach { (serverId, serverName, tool) ->
                        add(
                            Tool(
                                name = "mcp__${serverName}__${tool.name}",
                                description = tool.description ?: "",
                                parameters = { tool.inputSchema },
                                needsApproval = { tool.needsApproval },
                                execute = {
                                    val input = it.jsonObject
                                    val actualName = "mcp__${serverName}__${tool.name}"
                                    val intended = monitor.target(actualName)
                                    // During resumed calls check the actual connected target after a reconnect.
                                    // No agent permission, model, timeout or tool whitelist is involved.
                                    val permit = me.rerere.rikkahub.data.ai.mcp.McpDispatchPermit { connected ->
                                        val latest = settingsStore.settingsFlow.value
                                        val selected = serverId in latest.getAssistantOf(session.state.value).mcpServers
                                        val current = latest.mcpServers.firstOrNull { s -> s.id == serverId }
                                        me.rerere.rikkahub.data.ai.validPrimaryDispatch(intended,current,connected,tool,selected)
                                    }
                                    withContext(permit) { mcpManager.callTool(serverId, tool.name, input) }
                                },
                            )
                        )
                    }
                },
            ).flowOn(monitor)
            // v1078: querying memory and assembling tools above can suspend.
            checkApproval?.invoke()
            progress.bind(updates).onCompletion { cause ->
                // 可能被取消或异常结束，仍然收束推理状态并只发送一次结束事件。
                // 无论正常、异常或取消，都在不可取消上下文中保存最后已收到的内容。
                // v1075: bind has joined its writer and finalized this branch before returning here.
                val updatedConversation = session.state.value
                val reason = when (cause) {
                    null -> GenerationEndReason.COMPLETED
                    is CancellationException -> GenerationEndReason.CANCELLED
                    else -> GenerationEndReason.FAILED
                }
                // v1034：中途压缩造成的"这一趟先停下"不算本轮结束 —— 不发结束事件，
                // 否则通知栏误报完成、语音抢先朗读半截内容、标题与建议也会提前生成一遍。
                if (!midTurnPaused) {
                    generationEndReported = true
                    appEventBus.tryEmit(
                        AppEvent.ChatGenerationEnded(
                            conversationId = conversationId,
                            senderName = senderName,
                            reason = reason,
                            contentPreview = updatedConversation.currentMessages.lastOrNull()
                                ?.toText()?.take(80)?.trim()?.takeIf { it.isNotBlank() },
                        )
                    )
                }
            }.collect { chunk ->
                when (chunk) {
                    is GenerationChunk.Messages -> {
                        val waitingOnRetry = targetNode != null && !afterMidTurnCompression &&
                            session.inbox.state.value.paused && chunk.messages.lastOrNull()?.parts?.any {
                                it is UIMessagePart.Tool && it.isPending
                            } == true
                        if (waitingOnRetry) synchronized(session) {
                            if (!progress.publish(chunk.messages, ::checkFilesDelete)) return@collect
                            session.trackFloatingReply(chunk.messages)
                            session.observeRetryQuestion(originalGeneration, originalIncarnation, checkNotNull(targetNode),
                                conversation.messageNodes.last().currentMessage.id)
                        } else {
                            if (!progress.publish(chunk.messages, ::checkFilesDelete)) return@collect
                            // v1035：先让消息可读，再立即同步小窗回复 ID；不能等落库、通知或整轮结束。
                            session.trackFloatingReply(chunk.messages)
                        }

                        // 低频检查点：避免切换页面、进程被杀或上游中断时丢掉整段输出。
                        progress.requestSave()

                        // 通知等边缘副作用由 ChatNotificationManager 消费；
                        // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                        chunk.messages.lastOrNull()?.let { lastMessage ->
                            appEventBus.tryEmit(
                                AppEvent.ChatGenerationUpdate(conversationId, lastMessage, senderName)
                            )
                        }
                    }
                }
            }
                if (!midTurnPaused) break
                // v1034：到这里 collect 已收完，工具结果不再滞留在跨线程缓冲区。
                // 两个模式都只插检查点，原半截回复/已执行工具/历史节点不替换。
                session.setActivity(SessionActivity.Compressing)
                session.processingStatus.value = context.getString(R.string.chat_page_compressing)
                val compressed = try {
                    // The active tail has just been persisted. Only older, finished replies are eligible.
                    val view = session.state.value
                    val active = view.currentMessages.lastOrNull()
                    val pressure = batchPressure
                    val phase = checkNotNull(batchPolicy).plan.briefPhase(model)
                    var expected = view
                    val decision = if (pressure?.local == true && active?.role == MessageRole.ASSISTANT && sameToolPolicy()) {
                        tryLocalFirst(session, view, phase.threshold.toDouble(), pressure.tokens, active.id,
                            phase = phase, model = model) { expected = it }
                    } else BriefDecision.OVER
                    // Read once at the point of use: validate and execute the same live policy.
                    val settings = settingsStore.settingsFlow.value
                    if (!sameToolPolicy(settings) || !session.state.value.sameBriefSelection(expected) ||
                        (pressure != null && (!pressure.paid || decision != BriefDecision.OVER))) {
                        false // local projection is not a checkpoint; continue with all current tool results
                    } else compressDuringActiveReply(conversationId, settings, expected)
                        .onFailure { error ->
                            Log.w(TAG, "Mid-turn compression failed", error)
                            compressionError(error, conversationId, context.getString(R.string.error_title_auto_compress))
                        }.isSuccess
                } finally {
                    session.processingStatus.value = null
                    if (currentCoroutineContext().isActive) session.setActivity(SessionActivity.Generating)
                }
                // 失败时没有新检查点，沿现有工具结果继续下一步；不重做已执行工具，
                // 不把失败冒充压缩成功，也不偷偷追加“压缩失败就停主模型”的新限制。
                if (compressed) {
                    afterMidTurnCompression = true
                    savedPolicy = batchPolicy
                    compressionSaved(conversationId)
                }
                // 压完了：以压缩后的最新历史为输入继续这一轮。检查点已经插在末尾，
                // 所以下一次请求的末尾是检查点卡片，模型会新开一条回复写在检查点之后
                // （与官方 3.2.0「之后的步骤写进检查点后面新的一条回复」一致）。
                val current = getConversationFlow(conversationId).value
                currentCoroutineContext().ensureActive()
                check(session.incarnation == originalIncarnation && session.generationRevision == originalGeneration &&
                    current.assistantId == conversation.assistantId) { "原对话已变化，未将工具结果发往其他对话。" }
                generationMessages = current.resumeToolHistory(generationMessages, checkNotNull(batchReply), compressed)
                    ?: error("原回复已删除或替换，未用其他回答继续。")
            }
            if (!afterMidTurnCompression && messageRange == null) {
                session.finishApprovalRetry(originalGeneration, originalIncarnation)
            }
            // Only a successfully completed explicit tail retry can bypass an earlier queue pause.
            if (messageRange != null && targetNode != null && !afterMidTurnCompression &&
                conversation.allowsToolCompression(messageRange, targetNode)) {
                session.noteSuccessfulRetry(originalGeneration, originalIncarnation, targetNode,
                    conversation.messageNodes.last().currentMessage.id)
            }
        }.onFailure {
            // 生成流建立前失败时 onCompletion 不会执行，这里补发一次结束事件。
            if (!generationEndReported) {
                appEventBus.tryEmit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        reason = if (it is CancellationException) {
                            GenerationEndReason.CANCELLED
                        } else {
                            GenerationEndReason.FAILED
                        },
                        contentPreview = null,
                    )
                )
            }
            if (it is CancellationException) throw it
            sessionManager.get(conversationId)?.inbox?.pause()

            it.printStackTrace()
            val displayError = if (it is OutOfMemoryError) IllegalStateException(
                context.getString(R.string.generation_request_memory_shortage), it,
            ) else it
            addError(displayError, conversationId, title = context.getString(R.string.error_title_generation))
            Logging.log(TAG, "handleMessageComplete: $it")
            Logging.log(TAG, it.stackTraceToString())
        }.onSuccess {
            // v1075: the segment already persisted the latest state. Do not replay an old full copy.
            val finalConversation = session.state.value
            dispatchInbox(conversationId)

            launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
        }
    }

    private suspend fun createWorkspaceToolsIfReady(workspaceId: String?, cwd: String? = null): List<Tool> {
        if (workspaceId.isNullOrBlank()) return emptyList()
        val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            Log.d(
                TAG,
                "createWorkspaceToolsIfReady: skip workspace tools, workspace=$workspaceId, status=${workspace.shellStatus}"
            )
            return emptyList()
        }
        val defaultTimeoutSeconds = settingsStore.settingsFlow.value.workspaceCommandTimeoutSeconds
        // v1095: same bound, approval-checked direct local reader as ordinary chat. Keep the
        // existing remote reader, never enable shell, writing or publishing on a round table.
        if (workspace.capabilities().localFiles) return createPrimaryWorkspaceTools(
            workspaceId, workspaceRepository, cwd, defaultTimeoutSeconds, workspace,
        ).filter { it.name == ROUND_TABLE_READ_FILE_TOOL || it.name == "workspace_read_lines" }
        return createWorkspaceTools(workspaceId, workspaceRepository, cwd, defaultTimeoutSeconds)
    }

    // ---- 检查无效消息 ----

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private fun cancelToolByUser(tool: UIMessagePart.Tool): UIMessagePart.Tool {
        return tool.copy(
            output = listOf(
                UIMessagePart.Text(
                    """{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}"""
                )
            )
        )
    }

    private suspend fun finishInterruptedPendingTools(conversationId: Uuid) {
        changeReplyHistory(conversationId) { latest ->
            val lastNode = latest.messageNodes.lastOrNull() ?: return@changeReplyHistory null
            val lastMessage = lastNode.currentMessage
            val updatedMessage = lastMessage.finishPendingTools(::cancelToolByUser)
            if (updatedMessage == lastMessage) null else latest.upsertMessage(lastNode.id, updatedMessage)
        }
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false,
        fromHome: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        runCatching {
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.fastModelId)
                ?: throw IllegalStateException(context.getString(R.string.error_fast_model_not_found))
            val provider = model.findProvider(settings.providers)
                ?: throw IllegalStateException(context.getString(R.string.error_fast_model_provider_not_found))

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages.forSmartRequest()
                                .takeLast(4).joinToString("\n\n") { it.summaryAsText(maxLength = 500) })
                    ),
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )

            // v1061: IM list entries are summaries. Never persist one over a live conversation.
            if (fromHome) {
                val title = result.message.toText().trim()
                updateConversationMetadata(conversationId, { it.copy(title = title) }) {
                    conversationRepo.updateTitle(conversationId, title)
                }
                return@runCatching
            }
            // v1064: a delayed title must never write back an older copy of message nodes.
            if (conversationRepo.existsConversationById(conversationId)) {
                val title = result.message.toText().trim()
                updateConversationMetadata(conversationId, { it.copy(title = title) }) {
                    conversationRepo.updateTitle(conversationId, title)
                }
            }
        }.onFailure {
            it.printStackTrace()
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckFastModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO) {
        runCatching {
            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.update { it.copy(chatSuggestions = emptyList()) }

            val providerHandler = providerManager.getProviderByType(provider)
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        settings.suggestionPrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to conversation.currentMessages.forSmartRequest()
                                .takeLast(8).joinToString("\n\n") { it.summaryAsText(maxLength = 500) }),
                    )
                ),
                params = backgroundTextGenerationParams(model, conversationId, settings.fastModelReasoningLevel),
            )
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }

            if (conversationRepo.existsConversationById(conversationId)) {
                val recent = suggestions.take(10)
                updateConversationMetadata(conversationId, { it.copy(chatSuggestions = recent) }) {
                    conversationRepo.updateChatSuggestions(conversationId, recent)
                }
            }
        }.onFailure {
            it.printStackTrace()
        }
    }

    /**
     * v1034：中途压缩也尊重智能/经典二选一；只复用检查点提交，不替换历史。
     * 智能分支的请求、提示词、保留原话预算仍完全由既有算法计算，结果回调不落原写回路径。
     */
    private suspend fun compressDuringActiveReply(conversationId: Uuid, settings: Settings, original: Conversation): Result<Unit> = try {
        check(settings.getAssistantById(original.assistantId) != null) { "原助手不可用" }
        val plan = settings.autoPlanFor(original)
        check(plan.during) { "自动压缩设置已变更" }
        val active = getOrCreateSession(conversationId)
        val model = settings.getChatModelOf(original) ?: error("对话模型已变化")
        val window = settings.replyWindow(original)
        val policy = settings.toolPolicy(original, original.assistantId, model, window, plan)
            ?: error("自动压缩设置已变更")
        val reply = original.messageNodes.last().currentMessage
        val revision = active.generationRevision
        val incarnation = active.incarnation
        val valid = {
            val live = settingsStore.settingsFlow.value
            val current = active.state.value
            sessionManager.get(conversationId) === active && active.isGenerating && active.generationRevision == revision &&
                active.incarnation == incarnation && current.assistantId == original.assistantId && current.config == original.config &&
                live.toolPolicy(current, original.assistantId, model, window) == policy &&
                active.compressionFailures.permits(reply, policy.route, live.networkSetting.enableAutoRetry)
        }
        val observation = SummaryObservation()
        val result = try {
            active.oneSummary {
                check(valid() && active.state.value.sameBriefSelection(original)) { "对话或压缩设置已经变化" }
                if (plan.classic) {
                    compressConversationClassic(
                        conversationId = conversationId,
                        additionalPrompt = "",
                        keepRecentMessages = 0,
                        protectUserMessages = plan.protect,
                        autoCheck = { valid() && active.state.value.acceptsSummarySource(original) },
                        allowWhileGenerating = true,
                        manualSettingsOverride = settings,
                        onSummaryResult = observation::returned,
                    ).getOrThrow()
                } else {
                    sessionManager.withSession(conversationId) { session ->
                        // 这里只借用“原节点不删、校验源未变、插卡片并保存”的公共提交过程，
                        // 不使用经典模式的摘要提示词，也不把经典的原话保护开关强加给智能模式。
                        var ready: UIMessage? = null
                        compressConversation(
                            conversationId = conversationId,
                            conversation = original,
                            modelSource = plan.summaryModel(),
                            confirmBeforeRequest = { valid() && active.state.value.acceptsSummarySource(original) },
                            manualSettingsOverride = settings,
                            onSummaryResult = observation::returned,
                            checkpointResult = { nodes -> ready = nodes.last().currentMessage },
                        ).getOrThrow()
                        session.commitSmartCard(original, checkNotNull(ready), incarnation, during = true) {
                            valid() && conversationRepo.existsConversationById(conversationId)
                        }
                    }
                }
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        currentCoroutineContext().ensureActive()
        synchronized(active) {
            if (active.generationRevision == revision && active.incarnation == incarnation) {
                if (result.isSuccess) {
                    active.autoCompressedReplyId = reply.id
                    active.midTurnSummaryRevision = revision
                    active.compressionFailures.clear()
                } else {
                    observation.finish(active.compressionFailures, reply, policy.route)
                    active.midTurnSummaryRevision = null
                }
            }
        }
        result
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    // ---- 压缩对话历史 (照抄 Codex codex-rs/core/src/compact.rs 的本地 compaction) ----

    /**
     * Codex 本地 compaction 流程:
     * 1. 把完整历史 + compaction 提示词作为最后一条 user message 发给模型;
     * 2. 继承当前助手思考档位，并且不限制摘要长度(不设 maxTokens, 提示词里也没有 target token);
     * 3. 若命中上下文超限, 从最旧的一条历史开始丢弃后重试;
     * 4. 摘要取本轮最后一条 assistant 消息, 加上 Codex 的 summary 前缀;
     * 5. 新历史 = 保留的真实用户消息(20k token 预算, 从最新往前取) + 摘要(user message)。
     * v1099：自动智能另开只取这里生成的摘要，原话从校验过的原会话全量重建。
     */
    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String = "",
        modelSource: CompressionModelSource = CompressionModelSource.FIXED,
        // v1024：仅手动后台压缩传入；自动压缩原算法和写回路线保持原样。
        expectedManualSource: Conversation? = null,
        expectedManualIncarnation: Int? = null,
        manualPromptOverride: String? = null,
        manualSettingsOverride: Settings? = null,
        // v1034：中途压缩只取既有算法的结果去插检查点；null 时原写回路径一字不变。
        confirmBeforeRequest: (() -> Boolean)? = null,
        onSummaryResult: ((Throwable?) -> Unit)? = null,
        checkpointResult: ((List<MessageNode>) -> Unit)? = null,
    ): Result<Unit> = runCatching {
        val settings = manualSettingsOverride ?: settingsStore.settingsFlow.first()
        // v323：会话视角模型（官方 3.1 口径）。旧写法读助手全局 chatModelId，
        // 会话换过模型时「压缩用当前对话模型」会拿错模型。
        // v1098: use the source chat's pinned level, including automatic and fixed-model runs.
        val target = settings.smartRequestTarget(conversation, modelSource)
        val model = target.model
        val provider = target.provider
        val providerHandler = providerManager.getProviderByType(provider)

        val history = smartCompressionHistory(conversation)
        if (history.isEmpty()) {
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        }

        val compactionPrompt = buildCompactionPrompt(
            basePrompt = (manualPromptOverride ?: settings.compressPrompt).ifBlank { DEFAULT_COMPRESS_PROMPT },
            additionalPrompt = additionalPrompt,
        )

        var attemptHistory = history
        var summaryText: String? = null
        // 压缩必须使用流式请求：长自定义提示词可能让模型生成较久，持续返回增量内容可避免网关把连接视为无响应。
        while (summaryText == null) {
            var sending = false
            try {
                check(confirmBeforeRequest?.invoke() != false) { "原对话或压缩设置已变化，未发出摘要请求。" }
                val request = withContext(Dispatchers.IO) {
                    requestFactory.smartStep(target, attemptHistory, compactionPrompt) {
                        requestFactory.createContext(settings, conversation, history = attemptHistory)
                    }
                }
                currentCoroutineContext().ensureActive()
                check(confirmBeforeRequest?.invoke() != false) { "原对话或压缩设置已变化，未发出摘要请求。" }
                if (expectedManualSource != null || conversation.id == conversationId && sessionManager.get(conversationId) != null) {
                    val active = sessionManager.get(conversationId)
                    check(active != null && active.isInitialized && active.state.value.acceptsSummarySource(conversation) &&
                        (expectedManualIncarnation == null || active.incarnation == expectedManualIncarnation) &&
                        conversationId !in homeDeleting && !conversationRepo.wasRemovedFromHome(conversationId)) {
                        "原发言已修改或删除，未重新发送旧内容。"
                    }
                }
                val live = settingsStore.settingsFlow.value
                check(target.matches(live.smartRequestTarget(conversation, modelSource))) {
                    "压缩模型或对话设置已变化，请重新确认。"
                }
                sending = true
                // 2.4.8 起流式事件改为 StreamChunk 密封类；摘要只关心正文增量。
                // v1020：只兼容网页版全文快照；压缩算法/提示词/模型来源不变。
                // v1098: consume both forms with the same handler as classic and validate completion.
                summaryText = providerHandler.streamText(provider, request.messages, request.params).readSmartSummary(model)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (sending && e.canShortenSmartInput(attemptHistory.size)) {
                    Log.w(TAG, "compressConversation: context window exceeded, dropping oldest message")
                    attemptHistory = attemptHistory.drop(1)
                    continue
                }
                val issue = if (sending) target.summaryIssue(e, modelSource) else e
                if (sending) onSummaryResult?.invoke(issue)
                throw issue
            }

            onSummaryResult?.invoke(null)
        }
        currentCoroutineContext().ensureActive()

        val newMessageNodes = buildList {
            addAll(
                history.smartUserWords()
                    .map { UIMessage.user(it).toMessageNode() }
            )
            add(UIMessage.user(CodexCompaction.withSummaryPrefix(summaryText))
                .copy(isSmartCompressionSummary = true).toMessageNode())
        }
        if (checkpointResult != null) {
            checkpointResult(newMessageNodes)
        } else if (expectedManualSource != null) {
            // v1024：只保护手动后台提交；摘要期间有新发言/编辑则不拿旧摘要覆盖。
            val session = getOrCreateSession(conversationId)
            session.commitSmartCard(expectedManualSource, newMessageNodes.last().currentMessage,
                expectedManualIncarnation ?: session.incarnation) {
                conversationRepo.existsConversationById(conversationId) && confirmBeforeRequest?.invoke() != false
            }
        } else {
            val latest = conversationRepo.getConversationById(conversationId) ?: conversation
            saveConversation(
                conversationId,
                latest.copy(
                    messageNodes = newMessageNodes,
                    chatSuggestions = emptyList(),
                ),
            )
        }
    }

    /**
     * 自动压缩触发判定：autoCompressTriggerTokens 是直接触发值，不再额外乘 90%。
     * 当前聊天模型如果在「特殊模型」表里，则用该模型自己的触发值。
     */
    fun shouldAutoCompressConversation(assistant: Assistant, conversation: Conversation): Boolean {
        val settings = settingsStore.settingsFlow.value
        val model = settings.getChatModelOf(conversation) ?: return false
        val plan = settings.autoPlanFor(conversation)
        if (!plan.forSend || settings.getStoredAssistantOf(conversation).id != assistant.id) return false
        val count = if (conversation.usesReplyWindow(plan.localFirst)) {
            conversation.beforeReplyTokens(settings.replyWindow(conversation))
        } else estimateConversationTokens(conversation)
        // v1007：按模型单独设的触发值必须按**会话当前模型**取。
        // 官方 3.1 把模型固定到会话上（conversation.config.chatModelId），
        // 旧写法读 assistant.chatModelId 会在会话换过模型时取错，
        // 用户给某个模型单独设的触发值就等于不生效。
        return plan.limit(model).let { it > 0 && count >= it }
    }

    /**
     * 估算当前对话占用的 token 数。
     * 优先使用服务端返回的真实用量; 否则按 Codex 的 approx_token_count: UTF-8 字节数 / 4 (向上取整)。
     * 实际计算见顶层纯函数 [estimateConversationTokensOf]，界面常显的上下文占用与此共用同一口径。
     */
    fun estimateConversationTokens(conversation: Conversation): Long =
        estimateConversationTokensOf(conversation)

    /**
     * v268：「经典压缩」—— 官方旧版压缩流程（用户要求加回，与智能压缩并存，不是替换）。
     * 用户自选目标 token 数与保留最近消息条数；超长对话分块并发压缩，
     * 摘要作为 user 消息保存、保留的消息跟在后面。
     * 提示词用 [LEGACY_COMPRESS_PROMPT]（官方原文带占位符），**故意不读**
     * settings.compressPrompt —— 设置里存的是 Codex 提示词（v219 起迁移），混用会产生乱码。
     */
    // v1019：上方 v268 注释记录旧实现；现在经典模式独立对齐官方3.1.1的检查点流程，
    // 不再拼接2000字符短文、不再替换原历史，也不读取智能压缩的自定义提示词。
    suspend fun compressConversationClassic(
        conversationId: Uuid,
        additionalPrompt: String,
        keepRecentMessages: Int = 0,
        // v1032：「用户发言保护」。默认 false —— 关掉时摘要正文与 v1031 完全一致。
        // v1033：开启时附上「从对话第一条到本次压缩终点」的全部用户原话（逐字、不设长度上限），
        // 连续多次压缩也都重新带全量；算法/提示词/模型来源都不换。
        protectUserMessages: Boolean = false,
        // v1034：仅「一轮中途压缩」传 true（默认 false = 「正在生成不许压」这条守卫原样生效）。
        allowWhileGenerating: Boolean = false,
        // v1024：仅手动后台入口捕获；其他调用默认null，经典算法与提示词不变。
        manualSettingsOverride: Settings? = null,
        boundary: ClassicBoundary? = null,
        onSummaryResult: ((Throwable?) -> Unit)? = null,
        autoCheck: (() -> Boolean)? = null,
    ): Result<Unit> = try {
        sessionManager.withSession(conversationId) { session ->
            session.initialize(
                load = { conversationRepo.getConversationById(conversationId) },
                create = { session.state.value },
            )
            session.compressClassicHistory(
                keepRecentMessages = keepRecentMessages,
                protectUserMessages = protectUserMessages,
                allowWhileGenerating = allowWhileGenerating,
                boundary = boundary,
            ) { conversation, messages ->
                val turn = requestFactory.createContext(manualSettingsOverride ?: settingsStore.awaitLoaded(), conversation, history = messages)
                boundary?.checkedEnd(session.state.value)
                fun validate() {
                    // Recheck the exact source even for automatic runs, which have no user-picked boundary.
                    session.state.value.requireCurrentCompressionSource(conversation)
                    boundary?.checkedEnd(session.state.value)
                    check(autoCheck?.invoke() != false) { "自动压缩条件已变化，未覆盖原内容。" }
                }
                validate()
                val summary = requestFactory.generateCompressionSummary(
                    turn = turn,
                    exactPosition = boundary?.byPosition == true,
                    validateSelection = ::validate,
                    onSummaryResult = onSummaryResult,
                    messages = messages,
                    compressPrompt = buildCompressPrompt(
                        additionalPrompt = additionalPrompt,
                        locale = Locale.getDefault().displayName,
                    ),
                )
                validate()
                summary
            }
        }
        Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ClassicCompressionException) {
        val resource = when (e.issue) {
            ClassicCompressionIssue.GENERATING -> R.string.chat_page_compress_blocked_generating
            ClassicCompressionIssue.NOTHING_TO_COMPRESS -> R.string.chat_page_compress_nothing_to_compress
            ClassicCompressionIssue.NOT_ENOUGH_MESSAGES -> R.string.chat_page_compress_not_enough_messages
            ClassicCompressionIssue.PENDING_TOOLS -> R.string.chat_page_compress_handle_pending_tools
            ClassicCompressionIssue.EMPTY_SUMMARY -> R.string.chat_page_compress_empty_summary
            ClassicCompressionIssue.CONVERSATION_CHANGED -> R.string.chat_page_compress_conversation_changed
        }
        Result.failure(IllegalStateException(context.getString(resource), e))
    } catch (e: Exception) {
        Result.failure(e)
    }

    // v1064: capture the node, selected version and conversation. Reject a stale dialog, never an active chat.
    internal suspend fun summarizeReply(
        id: Uuid, node: MessageNode, fixed: Boolean, target: ReplySummaryTarget, includeBody: Boolean, instructions: String,
    ): ReplySummaryDraft = withContext(Dispatchers.IO) {
        sessionManager.withSession(id) { session ->
            val current = session.state.value
            val settings = settingsStore.awaitLoaded()
            check(target.matches(settings.replySummaryTarget(current, fixed, includeBody))) { "模型或精简提示词已变化，请重新确认。" }
            check(session.canStartNextTurn && current.containsBriefSource(node) && session.state.value === current) {
                "原回复已变化或对话正在进行中，请稍后重新打开。"
            }
            val source = node.currentMessage.replySummarySource(includeBody)
            currentCoroutineContext().ensureActive()
            val latest = session.state.value
            if (!latest.containsBriefSource(node) || !session.canStartNextTurn ||
                !target.matches(settingsStore.settingsFlow.value.replySummaryTarget(latest, fixed, includeBody))) {
                throw me.rerere.rikkahub.data.ai.ReplySummaryIssue("原回复、模型或精简提示词已变化，未发送，请重新确认。")
            }
            requestFactory.summarizeOneReply(current, target, source, instructions)
        }
    }

    internal suspend fun setReplyBrief(id: Uuid, node: MessageNode, brief: ReplyBrief) = withContext(Dispatchers.IO) {
        sessionManager.withSession(id) { session ->
            val source = session.state.value
            check(session.isInitialized && source.containsBriefSource(node)) { "这条回复已变化或已被整体压缩，未作修改。" }
            val changed = source.replaceReplyBrief(node.id, node.currentMessage, brief)
                ?: error("原回复已变化，请重新打开。")
            conversationWriteLock(id).withLock {
                check(manualCompressionTasks.jobs.value[id.toString()] == null &&
                    session.commitManualBrief(source, changed)) { "对话已变化或正在处理，请稍后再试。" }
            }
        }
    }

    private fun AutoPlan.briefPhase(model: Model) = BriefPhase(inPlace, localFirst, limit(model).toLong())

    private suspend fun tryLocalFirst(
        session: ConversationSession, source: Conversation, threshold: Double, current: Long?, working: Uuid? = null,
        phase: BriefPhase? = null, model: Model? = null, expected: (Conversation) -> Unit,
    ): BriefDecision {
        val settings = settingsStore.settingsFlow.value
        if (settings.getAssistantById(source.assistantId) == null) return BriefDecision.HOLD
        val plan = settings.autoPlanFor(source)
        if (!plan.enabled || !plan.localFirst || settings.groupChatConfigs[source.id]?.enabled == true ||
            current == null || threshold <= 0 || current < threshold) return BriefDecision.HOLD
        if (!session.isInitialized || manualCompressionTasks.jobs.value[source.id.toString()] != null) return BriefDecision.HOLD
        val target = kotlin.math.ceil(threshold).toLong()
        val window = settings.replyWindow(source)
        return try {
            withContext(Dispatchers.Default) {
                val changed = source.planReplyTrims(target, true, working, current, window)
                val under = changed !== source && changed.effectiveReplyTokens(window) < target
                conversationWriteLock(source.id).withLock {
                    val now = settingsStore.settingsFlow.value
                    if (now.getAssistantById(source.assistantId) == null) return@withLock BriefDecision.HOLD
                    if (phase != null) {
                        val activeModel = now.getChatModelOf(session.state.value) ?: return@withLock BriefDecision.HOLD
                        if (model == null || activeModel.id != model.id || model.contextLength != activeModel.contextLength ||
                            !phase.accepts(now.autoPlanFor(session.state.value).briefPhase(activeModel))) return@withLock BriefDecision.HOLD
                    }
                    if (now.autoPlanFor(session.state.value) != plan || now.replyWindow(session.state.value) != window ||
                        now.groupChatConfigs[source.id]?.enabled == true || session.state.value.messageNodes != source.messageNodes ||
                        manualCompressionTasks.jobs.value[source.id.toString()] != null) return@withLock BriefDecision.HOLD
                    expected(changed)
                    if (changed === source) return@withLock BriefDecision.OVER
                    briefDecision(session.commitBriefChanges(source, changed, working), under)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            compressionError(e, source.id, "本地精简未保存")
            BriefDecision.HOLD
        }
    }

    private suspend fun trimAfterReplyIfNeeded(session: ConversationSession): BriefFallback? {
        val settings = settingsStore.settingsFlow.value
        if (settings.getAssistantById(session.state.value.assistantId) == null) return null
        val plan = settings.autoPlanFor(session.state.value)
        if (!plan.localFirst || !plan.inPlace || !session.isInitialized ||
            !session.canCheckFinishedCompression()) return null
        if (plan.during && session.midTurnSummaryRevision == session.generationRevision) return null
        val source = session.state.value
        val tail = source.messageNodes.lastOrNull()?.currentMessage ?: return null
        if (tail.id == session.autoCompressedReplyId || !tail.canBrief() ||
            session.replyMessageId.value?.let { it != tail.id } == true) return null
        val model = settings.getChatModelOf(source) ?: return null
        if (!session.compressionFailures.permits(tail, settings.summaryRoute(plan, model),
                settings.networkSetting.enableAutoRetry)) return null
        val window = settings.replyWindow(source)
        val threshold = plan.limit(model).toDouble()
        if (threshold <= 0) return null
        val paid = source.allowReplyFallback(window, kotlin.math.ceil(threshold).toLong())
        val count = withContext(Dispatchers.Default) { source.beforeReplyTokens(window) }
        if (count < threshold) return null
        var expected = source
        val decision = tryLocalFirst(session, source, threshold, count, phase = plan.briefPhase(model), model = model) { expected = it }
        if (!paid || decision != BriefDecision.OVER) return null
        // A fallback is specific to this finished reply and this pass, not any old auto mark.
        val latest = session.state.value
        if (!latest.sameBriefSelection(expected) || latest.config != source.config) return null
        val remaining = withContext(Dispatchers.Default) { latest.beforeReplyTokens(window) }
        return BriefFallback(latest, remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), window, model.id, plan)
    }

    private val checkingBriefSend = ConcurrentHashMap.newKeySet<Uuid>()
    internal val forkTransfers = CompressionForks()

    // Own the submitted content before clearing the composer. Only navigation depends on the page.
    internal fun submitWithBriefCheck(id: Uuid, content: List<UIMessagePart>, assistant: Assistant): Deferred<Conversation?>? {
        if (content.isEmptyInputMessage() || manualCompressionTasks.jobs.value[id.toString()] != null ||
            sessionManager.get(id)?.compressionSlot?.isLocked == true || !checkingBriefSend.add(id)) return null
        val parts = content.toList()
        val ticket = Uuid.random()
        return appScope.async(start = CoroutineStart.UNDISPATCHED) {
            sessionManager.withSession(id) { session ->
                val incarnation = session.incarnation
                fun stillHere() = session.isInitialized && session.incarnation == incarnation &&
                    id !in homeDeleting && !conversationRepo.wasRemovedFromHome(id)
                fun hold(cause: Throwable? = null) {
                    if (!stillHere()) return
                    synchronized(session) { session.inbox.holdAfterBriefFailure(parts) }
                    compressionError(cause ?: IllegalStateException("压缩未完成，消息已保留在待发队列。"), id,
                        if (cause == null) "发送前压缩未完成" else "发送前压缩未完成，消息已留在待发队列")
                }
                var handedOff = false
                try {
                    if (!stillHere()) return@withSession null
                    val source = session.state.value
                    val settings = settingsStore.settingsFlow.value
                    val model = settings.getChatModelOf(source)
                    val plan = settings.autoPlanFor(source)
                    val threshold = plan.limit(model)
                    forkTransfers.begin(source, ticket, checking = true)
                    var expected = source
                    val outcome = if (!plan.forSend || threshold <= 0 || !session.canStartNextTurn ||
                        settings.groupChatConfigs[id]?.enabled == true || settings.getStoredAssistantOf(source).id != assistant.id
                    ) BriefDecision.READY else if (!plan.localFirst) {
                        if (shouldAutoCompressConversation(assistant, source)) BriefDecision.OVER else BriefDecision.READY
                    } else {
                        val count = withContext(Dispatchers.Default) { source.beforeReplyTokens(settings.replyWindow(source)) }
                        if (count < threshold) BriefDecision.READY
                        else tryLocalFirst(session, source, threshold.toDouble(), count) { expected = it }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!stillHere()) return@withSession null
                    if (outcome == BriefDecision.HOLD || !session.state.value.sameBriefSelection(expected)) {
                        hold(); return@withSession null
                    }
                    val fork = if (outcome == BriefDecision.OVER) {
                        val current = session.state.value
                        fun stillApproved(): Boolean {
                            val live = settingsStore.settingsFlow.value
                            val activeAssistant = live.getAssistantById(current.assistantId) ?: live.getCurrentAssistant()
                            val selected = live.getChatModelOf(session.state.value)
                            return stillHere() && forkTransfers.owns(id, ticket) &&
                                session.canStartNextTurn && current.config == source.config &&
                                session.state.value.config == source.config && session.state.value.sameBriefSelection(expected) &&
                                live.autoPlanFor(activeAssistant) == plan && plan.forSend &&
                                model != null && selected?.id == model.id && selected.contextLength == model.contextLength &&
                                live.groupChatConfigs[id]?.enabled != true && live.replyWindow(current) == settings.replyWindow(source) &&
                                activeAssistant.id == assistant.id &&
                                live.compressModelId == settings.compressModelId &&
                                live.autoPlanFor(activeAssistant).limit(selected) == threshold
                        }
                        if (!stillApproved()) { hold(); return@withSession null }
                        forkTransfers.summarizing(id, ticket)
                        // v1078: stage the first message with the summary, never as an unobserved
                        // second write. A transient list item is not a database conversation.
                        val input = preprocessUserInputParts(parts, settings.getStoredAssistantOf(current))
                        createAutoFork(id, current, plan.modelSource, ::stillApproved) { completed ->
                            check(forkTransfers.stage(id, ticket, completed.id)) { "另开任务已变化" }
                            forkTransfers.placement.withLock {
                                currentCoroutineContext().ensureActive()
                                check(stillApproved() && forkTransfers.owns(id, ticket)) { "原对话已变化。" }
                                val withInput = completed.copy(folderId = session.state.value.folderId).withFirstForkInput(input)
                                withContext(NonCancellable) {
                                    // No registered conversation may own a user's file until insert succeeds.
                                    persistForkInput(withInput, { value -> conversationRepo.insertConversation(value) },
                                        { conversationRepo.getConversationById(completed.id) })
                                    handedOff = true
                                }
                                withInput
                            }
                        }
                    } else null
                    currentCoroutineContext().ensureActive()
                    if (!stillHere() || !forkTransfers.owns(id, ticket)) return@withSession null
                    if (fork == null) {
                        sendMessage(id, parts)
                        handedOff = true
                    } else {
                        check(conversationRepo.existsConversationById(fork.id)) { "新对话已不存在。" }
                        sessionManager.withSession(fork.id) { target ->
                            forkTransfers.initializeStored(target) { conversationRepo.getConversationById(fork.id) }
                            synchronized(target) {
                                check(forkTransfers.owns(id, ticket) && fork.id !in homeDeleting &&
                                    !conversationRepo.wasRemovedFromHome(fork.id) &&
                                    target.isInitialized && target.state.value.sameBriefSelection(fork) &&
                                    target.state.value.config == fork.config && target.canStartNextTurn &&
                                    !target.inbox.state.value.paused && !homeDeleting.contains(id)) {
                                    "新对话已变化，未重复发送。"
                                }
                                startStoredFork(target, fork)
                                forkTransfers.delivered(id, ticket, fork.id, fork.previousForkAnchor())
                            }
                        }
                    }
                    fork
                } catch (cancel: CancellationException) {
                    if (!handedOff) hold()
                    throw cancel
                } catch (error: Exception) {
                    if (!handedOff) hold(error) else compressionError(error, id, "新对话首条消息已保存，请从列表查看")
                    null
                }
            }
        }.also { job -> job.invokeOnCompletion {
            forkTransfers.finished(id, ticket)
            checkingBriefSend.remove(id)
        } }
    }

    suspend fun autoCompressForkConversation(
        conversationId: Uuid,
        conversation: Conversation,
        modelSource: AutoCompressModelSource,
        validatedSource: (() -> Boolean)? = null,
    ): Conversation = createAutoFork(conversationId, conversation, modelSource, validatedSource) { completed ->
        saveConversation(completed.id, completed)
        completed
    }

    private suspend fun createAutoFork(
        conversationId: Uuid, conversation: Conversation, modelSource: AutoCompressModelSource,
        validatedSource: (() -> Boolean)?, persist: suspend (Conversation) -> Conversation,
    ): Conversation {
        val sourceConversation = verifiedForkSource(conversation, validatedSource) {
            sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.state?.value
                ?: conversationRepo.getConversationById(conversationId)
        }
        val settings = settingsStore.awaitLoaded()
        val plan = settings.autoPlanFor(sourceConversation)
        val session = sessionManager.get(conversationId) ?: error("原对话已关闭")
        val revision = session.incarnation
        val originalModel = settings.getChatModelOf(sourceConversation)?.id
        fun valid(): Boolean {
            val live = settingsStore.settingsFlow.value
            val now = session.state.value
            return plan.forSend && session.isInitialized && session.canStartNextTurn && session.incarnation == revision &&
                sessionManager.get(conversationId) === session && conversationId !in homeDeleting &&
                !conversationRepo.wasRemovedFromHome(conversationId) && now.sameSummaryContext(sourceConversation) &&
                now.sameBriefSelection(sourceConversation) && live.autoPlanFor(now) == plan &&
                live.getChatModelOf(now)?.id == originalModel && live.compressModelId == settings.compressModelId &&
                live.compressPrompt == settings.compressPrompt && validatedSource?.invoke() != false
        }
        check(valid() && plan.modelSource == modelSource && shouldAutoCompressConversation(
            settings.getStoredAssistantOf(sourceConversation), sourceConversation)) { "原对话或压缩设置已变化" }
        val forkConversation = sourceConversation.copy(
            id = Uuid.random(),
            // v207: 标题只在原标题后加一个"新"字, 旧写法 "· Auto compact" 在列表里太长
            title = sourceConversation.title.trim().let { if (it.isBlank()) "新对话" else "${it}新" },
            // The draft is never persisted; only the successfully assembled summary enters the new chat.
            messageNodes = sourceConversation.messageNodes,
            isPinned = false,
            chatSuggestions = emptyList(),
            createAt = Instant.now(),
            updateAt = Instant.now(),
        )
        var committed: Conversation? = null
        session.oneSummary {
            stageReplyFork(forkConversation, ::valid, summarize = { confirm ->
                if (plan.classic) {
                    forkClassicNodes(forkConversation, settings, plan, confirm)
                } else {
                    // v1099: same-model Codex summarizes the source conversation. The new ID
                    // belongs to the first message in the new chat, not to the summary request.
                    // A separate fixed destination still gets only its usual isolated inputs.
                    val choice = plan.summaryModel()
                    val source = if (settings.smartRequestTarget(sourceConversation, choice).shareChatRequest)
                        sourceConversation else forkConversation
                    var ready: UIMessage? = null
                    compressConversation(
                        conversationId = source.id,
                        conversation = source,
                        modelSource = choice,
                        manualSettingsOverride = settings,
                        confirmBeforeRequest = confirm,
                        checkpointResult = { ready = it.last().currentMessage },
                    ).getOrThrow()
                    withContext(Dispatchers.Default) {
                        sourceConversation.autoSmartForkResult(checkNotNull(ready))
                    }
                }
            }) { completed ->
                // A deletion already saving in the original chat must settle before the fork can commit.
                session.smartCommit {
                    currentCoroutineContext().ensureActive()
                    check(valid()) { "原对话已变化，未另开对话。" }
                    committed = persist(completed)
                }
            }
        }
        // v1007：自动压缩建出来的分支同样要搬「按对话 id 存」的设置（群组配置 / 对话级模型记忆）。
        // 之前只有手动「在此处创建分支」走了搬运，自动压缩这条漏了 —— 表现就是
        // 压缩出来的新对话里讨论群组面板凭空消失、模型记忆对不上（与 v318 同一类问题）。
        // 放在压缩成功之后：压缩失败会直接抛错、这条分支要作废，没必要给它留设置条目。
        carryOverForkSettings(conversationId, forkConversation.id)
        compressionSaved(conversationId)

        return checkNotNull(committed)
    }

    // The user input is already stored. Never enqueue it again, even if generation fails.
    private fun startStoredFork(session: ConversationSession, submitted: Conversation) {
        val id = submitted.id
        val revision = session.incarnation
        session.trackFloatingReply(emptyList())
        val job = launchGenerationJob(id) {
            try {
                val settings = settingsStore.settingsFlow.value
                check(session.incarnation == revision && sessionManager.get(id) === session &&
                    id !in homeDeleting && !conversationRepo.wasRemovedFromHome(id) &&
                    session.state.value.sameBriefSelection(submitted) && session.state.value.config == submitted.config &&
                    settings.getAssistantById(submitted.assistantId) != null && settings.groupChatConfigs[id]?.enabled != true) {
                    "新对话已变化，未重发首条消息。"
                }
                if (submitted.currentMessages.last().parts.any { it is UIMessagePart.Video }) {
                    val chosen = settings.getChatModelOf(submitted)
                    check(me.rerere.rikkahub.data.codex.codexVideoDestinationMatches(submitted.currentMessages.last().parts,
                        chosen, chosen?.findProvider(settings.providers))) {
                        "视频已保留，未转发到其他渠道。请切回选择视频时使用的模型后重新生成。"
                    }
                }
                handleMessageComplete(id)
                _generationDoneFlow.emit(id)
            } catch (cancel: CancellationException) { throw cancel }
            catch (issue: Exception) {
                session.inbox.pause()
                addError(issue, id, title = context.getString(R.string.error_title_send_message))
            }
        }
        session.setJob(job)
    }

    private suspend fun forkClassicNodes(
        draft: Conversation, settings: Settings, plan: AutoPlan, approved: () -> Boolean,
    ): List<MessageNode> {
        val input = draft.currentMessages.replyRequestView()
        val messages = if (plan.protect) input.strippingClassicVerbatimLedger() else input
        val turn = requestFactory.createContext(settings, draft)
        val text = requestFactory.generateCompressionSummary(
            turn, messages, buildCompressPrompt(additionalPrompt = "", locale = Locale.getDefault().displayName),
            validateSelection = { check(approved()) { "原对话或压缩设置已变化" } },
        )
        return classicForkResult(text, input, plan.protect)
    }

    // ---- 对话状态更新 ----

    private fun updateConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        // v306：改用官方 session.updateConversation —— 会设置 initialized 标志，
        // 官方 initialize 的双重检查才不会在加载窗口内用旧快照覆盖新写入的消息。
        session.update { conversation }
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val current = getConversationFlow(conversationId).value
        updateConversation(conversationId, update(current))
    }

    // v306 合并上游 2.5.3：官方新增的元数据更新通道（置顶 / 移动会话到其它助手）。
    // 先经 session.updateMetadata 把改动应用到最新内存态、只更新对应列，
    // 避免用旧消息快照整对象覆盖正在流式输出的会话。
    private suspend fun updateConversationMetadata(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
    ) {
        sessionManager.withSession(conversationId) { session ->
            session.initialize(
                load = { conversationRepo.getConversationById(conversationId) },
                // v323：草稿会话（还没落库）用内存态兜底，但**不能**把内存态塞进 load ——
                // 那会让 existsInDatabase 误判为 true，草稿保护与空闲回收逻辑失效。
                create = { session.state.value },
            )
            session.updateMetadata(update, persist)
        }
    }

    suspend fun toggleConversationPinned(conversationId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            update = { it.copy(isPinned = !it.isPinned) },
            persist = { conversationRepo.updatePinStatus(conversationId, it.isPinned) },
        )
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        updateConversationMetadata(
            conversationId = conversationId,
            // 文件夹属于助手，移动后清除原助手的文件夹归属。
            update = { it.copy(assistantId = assistantId, folderId = null) },
            persist = { conversationRepo.updateConversationAssistant(conversationId, it.assistantId) },
        )
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        forkTransfers.placement.withLock {
            if (sessionManager.get(conversationId)?.isInitialized == true) {
                updateConversationState(conversationId) { it.copy(folderId = folderId) }
            }
            conversationRepo.updateConversationFolderId(conversationId, folderId)
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessionManager.snapshot().any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        forkTransfers.placement.withLock {
            sessionManager.snapshot()
                .filter { it.isInitialized && it.state.value.folderId == folderId }
                .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
            folderRepository.deleteFolder(folderId)
        }
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        val session = sessionManager.get(newConversation.id)
        val queuedFiles = (session?.inbox?.state?.value?.messages.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val newFiles = newConversation.files + queuedFiles
        val oldFiles = oldConversation.files
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            filesManager.deleteChatFiles(deletedFiles)
            Log.w(TAG, "checkFilesDelete: $deletedFiles")
        }
    }

    private suspend fun canPersistReply(session: ConversationSession): Boolean =
        sessionManager.get(session.id) === session && !conversationRepo.wasRemovedFromHome(session.id) &&
            conversationRepo.existsConversationById(session.id)

    private suspend fun ensurePresetRow(session: ConversationSession) {
        session.preparePresetReply {
            sessionManager.get(session.id) === session && session.id !in homeDeleting &&
                !conversationRepo.wasRemovedFromHome(session.id) && !conversationRepo.existsConversationById(session.id)
        }
    }

    private suspend fun changeReplyHistory(
        id: Uuid,
        change: (Conversation) -> Conversation?,
    ) {
        val target = sessionManager.get(id) ?: return
        if (!target.isInitialized || conversationRepo.wasRemovedFromHome(id)) return
        if (target.changeReplyHistory({ canPersistReply(target) }, ::checkFilesDelete, change)) {
            ensurePresetRow(target)
            dispatchInbox(id)
        }
    }

    // v1075: an arrow or option from an earlier frame expresses one edit, not a replacement.
    internal fun applyReplyPageEdit(id: Uuid, edit: (Conversation) -> Conversation) {
        val session = sessionManager.get(id) ?: return
        if (!session.isInitialized || id in homeDeleting || conversationRepo.wasRemovedFromHome(id)) return
        val revision = session.incarnation
        val updated = session.tryUpdate { latest ->
            if (session.incarnation != revision) null else edit(latest).takeUnless { it === latest }
        } ?: return
        // No attachment can disappear via selection/options: all versions remain in the node.
        if (updated.id != id) return
        session.acquire()
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensurePresetRow(session)
                session.persistReply(revision) { canPersistReply(session) }
                if (session.incarnation == revision) dispatchInbox(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addError(e, id)
            } finally {
                session.release()
            }
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversationRepo.wasRemovedFromHome(conversationId)) return
        val live = sessionManager.get(conversationId)
        if (live != null && live.streamingReply != null && conversation.id == conversationId) {
            // A stopped turn can still be draining while a new send arrives. Publish synchronously;
            // serialize with that final write, always saving the latest value from the same session.
            changeReplyHistory(conversationId) { conversation }
            return
        }
        val exists = conversationRepo.existsConversationById(conversation.id)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }

        val updatedConversation = conversation.copy()
        // v323：3.1 的 ConversationSession.update 会 check(isInitialized)，而自动压缩分支
        // 这类「刚 insert 的新会话」还没被加载 —— 旧写法在这里必抛 "is not loaded yet"，
        // 用户看到的就是「自动压缩失败，已在原对话中继续」。未加载时只落库即可，
        // 下次打开对话 initialize 会从库里读到。
        val session = getOrCreateSession(conversationId)
        if (session.isInitialized) {
            updateConversation(conversationId, updatedConversation)
        } else if (updatedConversation.id == conversationId) {
            // v323：新会话（自动压缩分支等）还没加载时，必须把**内存态**也设成这份内容。
            // 只写库不更新内存，紧接着 sendMessage 会在一份空会话上生成 ——
            // 用户看到的就是「新对话里 AI 看不到任何上文」。
            session.initialize(load = { updatedConversation })
        }

        if (!exists) {
            conversationRepo.insertConversation(updatedConversation)
        } else {
            conversationRepo.updateConversation(updatedConversation)
        }

        session.markReplyStored()
        // 删除消息或切换分支也可能解除工具审批阻塞，保存成功后重新检查队列。
        // 调度器仍会检查当前生成任务、待审批工具、暂停状态及编辑占位。
        dispatchInbox(conversationId)
    }

    /**
     * v229：**原子**读改写会话内存态并落库。
     *
     * 旧写法是「先取一份快照 → 在快照上改 → 整份写回」，同一瞬间只要有别的地方也在写
     * 这份对话（初始化、生成标题、生成建议、圆桌写页），后写的那次就会把先写的整份盖掉，
     * 用户刚发出的消息就这么丢了（真机事故：圆桌页在、用户那句话没了）。
     *
     * 这里改成在 [MutableStateFlow.update] 里完成读改写，中间不给别人插手的机会。
     *
     * v306 合并上游 2.5.3：官方 ConversationSession 的 state 变成只读 StateFlow，
     * 不能再直接用 [MutableStateFlow.update]。改为用 [conversationWriteLock] 把
     * 「读 state.value → 应用 update → session.updateConversation」整段锁住，
     * 把同一会话的**本函数**并发调用串行化 —— 覆盖范围与 v229 的原子读改写相同
     *（v229 的 [MutableStateFlow.update] 也只保护本函数内的读改写，其它写路径
     *  如 saveConversation / 流式 updateConversation 同样不参与，这一点没变）。
     * ⚠️ 不许退回「读快照 → 改 → 整份写回」的无锁写法（v229 真机事故就是它造成的）。
     */
    private suspend fun mutateAndSaveConversation(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ): Conversation = conversationWriteLock(conversationId).withLock {
        val session = getOrCreateSession(conversationId)
        val before = session.state.value
        val updated = update(before)
        val after = if (updated.id != conversationId) before else updated
        if (updated.id == conversationId) {
            session.update { updated }
            checkFilesDelete(after, before)
        }

        val exists = conversationRepo.existsConversationById(after.id)
        if (!exists && after.title.isBlank() && after.messageNodes.isEmpty()) return@withLock after
        if (!exists) {
            conversationRepo.insertConversation(after)
        } else {
            conversationRepo.updateConversation(after)
        }
        after
    }

    // ---- 翻译消息 ----

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message.id, loadingText)

                translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ) { translatedText ->
                    // Update translation field in real-time
                    updateTranslationField(conversationId, message.id, translatedText)
                }.collect { /* Final translation already handled in onStreamUpdate */ }

                // v1064: never hand the store a pre-compression snapshot after a slow translation.
                sessionManager.get(conversationId)?.flush()
            } catch (e: Exception) {
                // Clear translation field on error
                clearTranslationField(conversationId, message.id)
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private fun updateTranslationField(conversationId: Uuid, messageId: Uuid, translationText: String?) {
        sessionManager.get(conversationId)?.takeIf { it.isInitialized }?.update { latest ->
            latest.withReplyTranslation(messageId, translationText)
        }
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val currentConversation = getConversationFlow(conversationId).value
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(currentConversation.assistantId)
            ?: settings.getCurrentAssistant()
        val processedParts = preprocessUserInputParts(parts, assistant).let { edited ->
            if (edited.none { it is UIMessagePart.Video }) edited else {
                val original = currentConversation.messageNodes.asSequence().flatMap { it.messages.asSequence() }
                    .firstOrNull { it.id == messageId } ?: return
                val selected = settings.getChatModelOf(currentConversation)
                val route = selected?.findProvider(settings.providers)
                val newVideos = edited.filterIsInstance<UIMessagePart.Video>().filter { video ->
                    original.parts.filterIsInstance<UIMessagePart.Video>().none { it.url == video.url }
                }
                if (!me.rerere.rikkahub.data.codex.codexVideoDestinationMatches(newVideos, selected, route)) {
                    addError(IllegalStateException("编辑期间模型已切换，原消息未修改。请切回原模型后重新选择视频。"), conversationId)
                    return
                }
                tagCodexEdit(original, edited, selected, route)
            }
        }
        // v1019：节点写法搬进 editMessageNodes（行为不变），摘要消息在下面这条判据里原地改写。
        changeReplyHistory(conversationId) { latest ->
            val nodes = editMessageNodes(latest.messageNodes, messageId, processedParts) ?: return@changeReplyHistory null
            latest.copy(messageNodes = nodes)
        }
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid,
        fromLastCheckpoint: Boolean = false,
        onMissing: (Int) -> Unit = {},
    ): Conversation {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNodeIndex = currentConversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            throw NotFoundException("Message not found")
        }

        val originals = withContext(Dispatchers.Default) { currentConversation.forkSlice(targetNodeIndex, fromLastCheckpoint) }
        var missing = 0
        val existingTitles = conversationRepo.getConversationsOfAssistant(currentConversation.assistantId)
            .first().mapTo(mutableSetOf()) { it.title }
        var staged: Map<String,String>? = null
        var startedSave = false
        val forkConversation = try {
            val fork = withContext(Dispatchers.IO) {
                val urls = originals.flatMap { node -> node.messages.flatMap { it.parts.localFileUrls() } }.toSet()
                val copies = stageForkCopies(urls, { filesManager.copyForFork(it.toUri()) }, filesManager::discardForkCopies)
                staged = copies
                missing = urls.size - copies.size
                val copiedNodes = originals.map { node ->
                    node.copy(id = Uuid.random(), messages = node.messages.map { it.copyForBranch(copies) })
                }
                createForkConversation(currentConversation, copiedNodes, existingTitles)
            }
            currentCoroutineContext().ensureActive()
            startedSave = true
            persistForkInput(fork, { saveConversation(it.id, it) }, { conversationRepo.getConversationById(fork.id) })
            fork
        } catch (failure: Throwable) {
            // A failed return from persistence is not evidence that no row was committed.
            if (!startedSave) staged?.let { filesManager.discardForkCopies(it.values) }
            else if (failure is Exception && failure !is CancellationException) throw ForkSaveFailure(failure)
            throw failure
        }
        // v318：把挂在原对话 id 上的设置带一份过来（讨论群组配置 + 对话级模型记忆）。
        // 不带的话新分支上查不到条目，群面板会按「没建过群就不渲染」直接隐藏 ——
        // 用户看到的就是「创建分支后讨论群组凭空消失/解散」（真机报告）。
        // 源对话的设置一律不动：分支是复制，不是搬家。
        carryOverForkSettings(conversationId, forkConversation.id)
        if (missing > 0) onMissing(missing)
        return forkConversation
    }

    /**
     * v318：分支创建后搬运「按对话 id 存」的设置。
     *
     * 只在真有东西要搬时落盘（纯函数没变化时会返回同一个 Settings 对象），
     * 避免每次分支都触发一次全量写盘。搬失败不影响分支本身 —— 对话已经建好了，
     * 顶多是群面板这次不出现，所以这里 catch 住并如实写日志，绝不上抛。
     */
    private suspend fun carryOverForkSettings(sourceConversationId: Uuid, newConversationId: Uuid) {
        // 刻意用显式 try/catch 而不是那个「一把兜住所有异常」的写法：它会连 CancellationException
        // 一起吞掉，用户点停止时就不能立刻生效（手册 §7.1 记过这条）。
        try {
            // v1007：改成 update(transform) 在 DataStore 内部读改写。
            // 旧写法是「先 first() 拿一份，再 update(整份 Settings)」——两步之间若有别的设置写入，
            // 这次整份回写会把别人刚改的设置盖回去（审查位指出的竞争窗口）。
            // 纯函数没变化时返回同一实例，persist 只写变化字段，不会多写盘。
            settingsStore.update { latest ->
                settingsAfterFork(latest, sourceConversationId, newConversationId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 搬失败不影响分支本身 —— 对话已经建好了，顶多是群面板这次不出现。
            // 但必须如实留痕，不能静默。
            Log.e(TAG, "fork: 搬运对话级设置失败 $sourceConversationId -> $newConversationId", e)
        }
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val currentConversation = getConversationFlow(conversationId).value
        val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
            ?: throw NotFoundException("Message node not found")

        if (selectIndex !in targetNode.messages.indices) {
            throw BadRequestException("Invalid selectIndex")
        }

        if (targetNode.selectIndex == selectIndex) {
            return
        }

        val selectedId = targetNode.messages[selectIndex].id
        changeReplyHistory(conversationId) { latest -> latest.selectReplyBranch(nodeId, selectedId) }
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        var found = false
        changeReplyHistory(conversationId) { latest ->
            val pending = latest.smartDeletePlan(messageId)
            if (pending?.confirm == true) {
                throw BadRequestException("这条消息已被智能压缩，请在手机对话中确认删除并撤销相关摘要。")
            }
            buildConversationAfterMessageDelete(latest, messageId)?.also { found = true }
        }
        if (!found && failIfMissing) throw NotFoundException("Message not found")
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    internal suspend fun applySmartAction(conversationId: Uuid, action: SmartDeletePlan) {
        val session = sessionManager.get(conversationId) ?: return
        try {
            check(session.isInitialized && !session.isGenerating)
            conversationWriteLock(conversationId).withLock {
                session.commitSmartDelete(action, { canPersistReply(session) }, ::checkFilesDelete)
            }
            dispatchInbox(conversationId)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            addError(error, conversationId, title = "对话已变化或保存失败，请重新检查。")
        }
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        updateTranslationField(conversationId, messageId, null)
    }

    // 停止当前会话生成任务（不清理会话缓存）
    /**
     * 停止生成。
     *
     * v215 修正：原来的做法是 `job.cancel()` 之后用 `job.join()` 一直等，
     * 等到 job 真正结束才会通过 invokeOnCompletion 把界面的"正在生成"清掉。
     * 但圆桌里只要有一个模型的连接卡住不响应取消，job 就会长时间停在 Cancelling，
     * 于是用户点右下角的停止按钮"完全没反应"。
     *
     * 现在改成：立刻让界面恢复（结束圆桌面板、清空 job 引用与状态文字），
     * 剩下的收尾放到后台等，僵尸连接自己超时死掉，不再堵住界面。
     */
    suspend fun stopGeneration(conversationId: Uuid) {
        val session = sessionManager.get(conversationId) ?: return
        val job = session.getJob() ?: return

        // 圆桌：立刻把还在跑的位置标成中断并推给界面，不等卡住的连接
        roundTableRuns[conversationId]?.let { run ->
            val wasRunning = run.snapshot().seats.any { !it.status.isTerminal }
            run.markAllActiveInterrupted()
            if (wasRunning) roundTableContinuationContexts[conversationId]
                ?.takeIf { it.coordinator.run === run }?.freezeReceipts?.invoke()
            run.setPhase(RoundTableRunPhase.FINISHED)
            publishRoundTableState(run)
        }

        // v1075: delayed cleanup of a stopped turn must never cancel another turn's tools.
        val stoppedRevision: Long
        val stoppedIncarnation: Int
        val stoppedAnswer: ApprovalReply?
        synchronized(session) {
            if (session.getJob() !== job) return
            stoppedRevision = session.generationRevision
            stoppedIncarnation = session.incarnation
            stoppedAnswer = session.runningToolAnswer()
            session.streamingReply?.settleStopped()
            // setJob(null) 会先 cancel 当前 job，再立刻清空引用，界面随即恢复可输入
            session.setJob(null)
            // v2.5.0 合并：官方语义 —— 停止时暂停消息队列，排队的消息不再派发
            session.inbox.pause()
            session.processingStatus.value = null
        }

        appScope.launch {
            // 30 秒够正常连接收尾；超过就不再等，避免这里也被僵尸连接拖住
            withTimeoutOrNull(30_000L) { runCatching { job.join() } }
            if (sessionManager.get(conversationId) === session && session.incarnation == stoppedIncarnation &&
                session.generationRevision == stoppedRevision && session.getJob() == null) {
                if (stoppedAnswer != null) changeReplyHistory(conversationId) { latest ->
                    if (session.generationRevision == stoppedRevision && session.incarnation == stoppedIncarnation &&
                        session.getJob() == null) latest.finishStoppedTools(stoppedAnswer, ::cancelToolByUser) else null
                }
            }
        }
    }
    // ---- v323 合并 3.1.0：官方新增的会话单列更新入口（适配到现有实现） ----

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        updateConversationState(conversationId) { it.copy(title = title) }
        conversationRepo.updateTitle(conversationId, title)
    }

    suspend fun updateConversationSystemPrompt(conversationId: Uuid, systemPrompt: String?) {
        updateConversationState(conversationId) { it.copy(customSystemPrompt = systemPrompt) }
        conversationRepo.updateCustomSystemPrompt(conversationId, systemPrompt)
    }

    suspend fun updateWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        updateConversationState(conversationId) { it.copy(workspaceCwd = workspaceCwd) }
    }

    suspend fun updateDraftConversationFolder(conversationId: Uuid, folderId: Uuid?) {
        updateConversationState(conversationId) { it.copy(folderId = folderId) }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    suspend fun updateChatSearch(
        conversationId: Uuid,
        enableWebSearch: Boolean? = null,
        builtInSearch: Boolean? = null,
    ) {
        val conversation = getConversationFlow(conversationId).value
        val config = conversation.config
        if (config != null) {
            // v323：会话已固定配置 —— 只写 config 四列，下次打开还生效（官方 3.1 语义）。
            val updated = conversation.copy(
                config = config.copy(
                    enableWebSearch = enableWebSearch ?: config.enableWebSearch,
                    builtInSearch = builtInSearch ?: config.builtInSearch,
                )
            )
            updateConversation(conversationId, updated)
            conversationRepo.updateConversationConfig(updated)
            return
        }
        // 会话还没固定配置：改助手/模型本身，不要提前 bind config。
        // 旧实现在这里无条件 bindConfig，导致「新建对话点一下搜索」就把配置固定死，
        // 之后换模型只写 config、生成路径却读助手 —— 两套口径打架。
        val settings = settingsStore.awaitLoaded()
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
        settingsStore.update { latest ->
            latest.copy(
                assistants = if (enableWebSearch == null) {
                    latest.assistants
                } else {
                    latest.assistants.map {
                        if (it.id == assistant.id) it.copy(enableWebSearch = enableWebSearch) else it
                    }
                },
                providers = if (builtInSearch == null || model == null) {
                    latest.providers
                } else {
                    latest.providers.map { provider ->
                        provider.copyProvider(
                            models = provider.models.map { candidate ->
                                if (candidate.id == model.id) {
                                    candidate.copy(
                                        tools = if (builtInSearch) {
                                            candidate.tools + BuiltInTools.Search
                                        } else {
                                            candidate.tools - BuiltInTools.Search
                                        }
                                    )
                                } else {
                                    candidate
                                }
                            }
                        )
                    }
                },
            )
        }
    }

    suspend fun updateChatAssistant(conversationId: Uuid, update: (Assistant) -> Assistant) {
        // v323：官方 3.1 的语义 —— 聊天页对助手的修改，会话持有的字段只改当前会话，
        // 其余写回助手设置。旧实现只写 settings.assistants、从不写 conversation.config，
        // 而 3.1 的 getChatModelOf/getAssistantOf 优先读 config：一旦该会话 bind 过
        // （在对话里切一次联网搜索就会 bind），换模型/换思考档/换 MCP/技能就不会反映到界面。
        val settings = settingsStore.awaitLoaded()
        var storedAssistant: Assistant? = null
        var mergedAssistant: Assistant? = null
        updateConversationMetadata(
            conversationId = conversationId,
            update = { conversation ->
                val stored = settings.getStoredAssistantOf(conversation)
                val updated = update(settings.getAssistantOf(conversation))
                storedAssistant = stored
                mergedAssistant = updated.withoutConversationFields(conversation, stored)
                conversation.withAssistantUpdate(updated, settings)
            },
            persist = conversationRepo::updateConversationConfig,
        )
        val stored = storedAssistant
        val merged = mergedAssistant
        if (stored != null && merged != null && merged != stored) {
            settingsStore.update { latest ->
                latest.copy(assistants = latest.assistants.map { current ->
                    if (current.id == merged.id) merged.keepingCompressionFrom(current) else current
                })
            }
        }
    }

    suspend fun setNodeFavorite(conversationId: Uuid, nodeId: Uuid, favorite: Boolean) {
        val session = sessionManager.get(conversationId)?.takeIf { it.isInitialized } ?: return
        session.update { conversation ->
            conversation.copy(
                messageNodes = conversation.messageNodes.map { node ->
                    if (node.id == nodeId) node.copy(isFavorite = favorite) else node
                }
            )
        }
    }

    // v1061: Home can delete an open detail pane. Stop only its jobs and reset the live session.
    internal suspend fun deleteFromHome(id: Uuid) = withContext(NonCancellable) {
        check(homeDeleting.add(id)) { "Deletion is already in progress" }
        try {
            sessionManager.withSession(id) { session ->
                val stopped = withTimeoutOrNull(30_000L) {
                    releaseGroupStateOnDelete(id)
                    session.cancelJobs().forEach { it.join() }
                    true
                } ?: false
                check(stopped) { "Conversation is still stopping; nothing deleted" }
                val blank = Conversation.ofId(id, session.state.value.assistantId, newConversation = true)
                session.replace(blank, existsInDatabase = false, stopTimeoutMillis = 30_000L) {
                    deleteWithDraftBoundary(id) {
                        conversationRepo.getConversationById(id)?.let { conversationRepo.deleteFromHome(it) }
                    }
                }
                session.inbox.failReplyWaiters(context.getString(R.string.chat_page_delete))
                session.inbox.state.value.items.forEach { session.inbox.remove(it.id) }
                session.submittingMessage = null
                killBackgroundTasks(id)
            }
        } finally {
            homeDeleting.remove(id)
        }
    }

    suspend fun deleteConversation(conversationId: Uuid) {
        // v1024：所有公开删除入口在删库前先取消并等待对应手动压缩 + 释放讨论群运行态。
        releaseGroupStateOnDelete(conversationId)
        deleteWithDraftBoundary(conversationId) {
            conversationRepo.getConversationById(conversationId)?.let { conversationRepo.deleteConversation(it) }
        }
        // 官方 3.1.2：后台命令随会话一起终止；撤销删除不会恢复它们，终止等宽限期，不阻塞删除
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    suspend fun restoreConversation(conversation: Conversation) {
        check(conversation.id !in homeDeleting) { "Conversation deletion is still in progress" }
        replyDrafts.dismiss(conversation.id)
        if (conversationRepo.wasRemovedFromHome(conversation.id)) {
            sessionManager.withSession(conversation.id) { session ->
                session.replace(conversation, existsInDatabase = true) { conversationRepo.importConversation(conversation) }
            }
        } else {
            conversationRepo.insertConversation(conversation)
        }
    }

    /** 官方 3.1.2：删除入口共用——后台命令随会话终止，撤销删除也不恢复。 */
    fun killBackgroundTasks(conversationId: Uuid) {
        appScope.launch { backgroundShellManager.killConversation(conversationId) }
    }

    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        conversationRepo.getConversationsOfAssistant(assistantId).first().forEach {
            // v1024：按各自对话取消，不能误停其他助手或未删除的对话。
            releaseGroupStateOnDelete(it.id)
            deleteWithDraftBoundary(it.id) { conversationRepo.deleteConversation(it) }
            killBackgroundTasks(it.id)
        }
    }

    // v1070: no transcript or file access at tool registration time. Use only the selected messages
    // of the dispatch conversation, even if the user has since switched to another chat.
    internal fun agentPictures(id: Uuid): AgentPictures = AgentPictures(
        listOf(context.filesDir.resolve("upload"), context.filesDir.resolve("images")),
    ) {
        fun live() = sessionManager.get(id)?.takeIf { it.isInitialized }?.state?.value
        val current = live() ?: conversationRepo.getConversationById(id)
        if (conversationRepo.wasRemovedFromHome(id)) null
        else (live() ?: current)?.takeIf { it.id == id }?.currentMessages
    }

    internal fun peekAgentConversationMetadata(id: Uuid): Conversation? = sessionManager.get(id)
        ?.takeIf { it.isInitialized }?.state?.value?.copy(messageNodes = emptyList())

    /** v323：官方 Web 路由需要的只读取会话入口。 */
    suspend fun getConversation(conversationId: Uuid): Conversation? =
        getConversationFlow(conversationId).value

}
