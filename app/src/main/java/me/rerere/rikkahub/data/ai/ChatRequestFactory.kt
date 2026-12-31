package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.ApprovalReview
import me.rerere.ai.agent.RetryAttempt
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.withRetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.buildMemoryPrompt
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.READ_DOCUMENT_TOOL
import me.rerere.rikkahub.data.ai.tools.attachedDocuments
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.service.isSummaryRefusal
import me.rerere.rikkahub.service.forSmartRequest
import me.rerere.rikkahub.service.limitedWithSummary
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.memoryId
import java.io.IOException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "ChatRequestFactory"

/**
 * 一轮对话的请求上下文，按会话固定的配置解析一次。
 *
 * 正常对话和压缩用同一份上下文组装请求，系统提示词、工具定义、参数和 sessionId 都相同，
 * 压缩请求的前缀才能和上一轮对话一致，命中提示词缓存。
 */
class ChatTurnContext(
    val settings: Settings,
    val assistant: Assistant,
    val model: Model,
    val providerSetting: ProviderSetting,
    val conversationId: Uuid,
    val conversationSystemPrompt: String?,
    val workspaceCwd: String?,
    val memories: List<MemoryFile>,
    val tools: List<Tool>,
)

/** 把会话变成发给模型的请求：系统提示词、上下文裁剪、输入输出转换都在这里 */
class ChatRequestFactory(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val chatToolFactory: ChatToolFactory,
    private val memoryRepository: MemoryRepository,
    templateTransformer: TemplateTransformer,
    workspaceRepository: WorkspaceRepository,
    documentReader: DocumentReader,
) {
    // v1064: a standalone request, without buildStep, memories, assistant tools or a conversation prefix.
    internal suspend fun summarizeOneReply(
        conversation: Conversation, target: ReplySummaryTarget, source: String, instructions: String,
    ): ReplySummaryDraft {
        val request = replySummaryRequest(source, instructions, target.prompt)
        if (target.model.contextLength > 0 && CodexCompaction.approxTokenCount(request.single().toText()) >= target.model.contextLength) {
            throw ReplySummaryIssue("材料预计超过这个模型的上下文，请换大窗口模型或使用本地精简。未发送。")
        }
        val result = usageRecorder.wrap(
            providerManager.getProviderByType(target.provider),
            UsageTag(UsageSource.COMPRESSION, conversation.assistantId, conversation.id),
        ).generateText(providerSetting = target.provider, messages = request, params = replySummaryParams(target))
        val text = result.validatedReplySummary() ?: throw ReplySummaryIssue("模型没有给出完整摘要，已保留原状态。")
        return ReplySummaryDraft(text, target.label, result.usage)
    }

    private val inputTransformers: List<InputMessageTransformer> = listOf(
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        DocumentAsPromptTransformer.withReader(documentReader),
        OcrTransformer,
        templateTransformer,
        WorkspaceReminderTransformer(workspaceRepository),
    )

    private val outputTransformers: List<OutputMessageTransformer> = listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )

    /** 解析本轮的助手、模型、记忆和工具；MCP 服务名不合法时抛出 InvalidMcpServerNamesException */
    suspend fun createContext(
        settings: Settings,
        conversation: Conversation,
        // 本轮能看到的消息，尚未按检查点裁剪；重新生成时应排除之后才上传的附件。
        history: List<UIMessage> = conversation.currentMessages,
    ): ChatTurnContext {
        // 模型、思考级别、搜索、工具等以会话上固定的配置为准
        val assistant = settings.getAssistantOf(conversation)
        val model = settings.getChatModelOf(conversation)
            ?: throw IllegalStateException("No chat model selected")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        return ChatTurnContext(
            settings = settings,
            assistant = assistant,
            model = model,
            providerSetting = provider,
            conversationId = conversation.id,
            conversationSystemPrompt = conversation.customSystemPrompt,
            workspaceCwd = conversation.workspaceCwd,
            memories = if (assistant.enableMemory) memoryRepository.getFiles(assistant.memoryId) else emptyList(),
            tools = chatToolFactory.createTools(
                settings = settings,
                assistant = assistant,
                model = model,
                conversationId = conversation.id,
                workspaceCwd = conversation.workspaceCwd,
                documents = history.attachedDocuments(),
            ),
        )
    }

    // 兼容旧调用的尾随 lambda：它是 pauseAfterTools，不是新增的审批回调。
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean,
    ): Pair<AgentRequest, AgentHooks> = createAgent(
        turn, messages, processingStatus, takePendingParts, pauseAfterTools, reviewApprovals = { _, _ -> emptyMap() },
    )

    /**
     * 本轮交给 runAgent 的请求和钩子。[messages] 的最后一条是助手消息时从它继续，否则新建一条助手消息。
     * [processingStatus] 用来显示 OCR 这类输入转换的进度；[takePendingParts] 取出要在请求模型前写进助手消息的通知。
     * [pauseAfterTools] 在一批工具执行完之后调用，返回 true 时这次运行以 Paused 结束。
     * [reviewApprovals] 审核需要审批的工具调用，含义同 [AgentHooks.reviewApprovals]。
     */
    fun createAgent(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        takePendingParts: suspend () -> List<UIMessagePart> = { emptyList() },
        pauseAfterTools: (UIMessage) -> Boolean = { false },
        reviewApprovals: suspend (UIMessage, List<UIMessagePart.Tool>) -> Map<String, ApprovalReview> =
            { _, _ -> emptyMap() },
    ): Pair<AgentRequest, AgentHooks> {
        val request = AgentRequest(
            provider = usageRecorder.wrap(
                providerManager.getProviderByType(turn.providerSetting),
                UsageTag(UsageSource.CHAT, turn.assistant.id, turn.conversationId),
            ),
            providerSetting = turn.providerSetting,
            messages = messages,
            tools = turn.tools,
            stream = turn.assistant.streamOutput,
            retry = turn.settings.retryPolicy(),
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                Log.i(TAG, "prepareStep: ${turn.model.id}")
                return buildStep(turn, messages, processingStatus)
            }

            override suspend fun previewStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int) =
                message.transformNewParts(newPartsFrom) {
                    it.transforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .visualTransforms(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                        .onGenerationFinish(outputTransformers, context, turn.model, turn.assistant, turn.settings)
                }

            override suspend fun pendingParts() = takePendingParts()

            override suspend fun reviewApprovals(message: UIMessage, calls: List<UIMessagePart.Tool>) =
                reviewApprovals.invoke(message, calls)

            override suspend fun shouldPause(message: UIMessage) = pauseAfterTools(message)
        }
        return request to hooks
    }

    // 旧调用的尾随 lambda 必须仍在每次发送前验证，不能被当成收到首个分片后的 onReceiving。
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        exactPosition: Boolean = false,
        onSummaryResult: ((Throwable?) -> Unit)? = null,
        validateSelection: () -> Unit,
    ): String = generateCompressionSummary(
        turn, messages, compressPrompt, exactPosition, onSummaryResult, validateSelection, onRetry = {}, onReceiving = {},
    )

    /**
     * 生成压缩摘要。
     *
     * 请求按正常对话组装（系统提示词、工具定义、参数和 sessionId 都相同），只在末尾追加压缩指令，
     * 前缀与上一轮对话一致，可以命中提示词缓存，模型也能看到工具调用和结果。
     * 工具定义必须保留：它属于请求前缀，去掉或改动 tool_choice 都会让缓存失效。
     *
     * [onRetry] 在每次重试等待前调用；[onReceiving] 在每次请求收到第一份内容时调用。
     */
    suspend fun generateCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        exactPosition: Boolean = false,
        onSummaryResult: ((Throwable?) -> Unit)? = null,
        validateSelection: (() -> Unit)? = null,
        onRetry: (RetryAttempt) -> Unit = {},
        onReceiving: () -> Unit = {},
    ): String {
        // 组装请求要把全部历史过一遍输入转换器，长对话要算好几秒：不能放在调用方的主线程上，
        // 这段纯计算里也检查不到取消。放进独立的协程，调用方取消时 await 立刻返回、不用等它算完；
        // 没算完的那份同时被取消，在下一个挂起点停下，最迟在发出请求之前
        val work = CoroutineScope(Dispatchers.IO).async {
            requestCompressionSummary(
                turn, messages, compressPrompt, exactPosition, validateSelection, onSummaryResult, onRetry, onReceiving,
            )
        }
        return try {
            work.await()
        } finally {
            work.cancel()
        }
    }

    private suspend fun requestCompressionSummary(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        compressPrompt: String,
        exactPosition: Boolean,
        validateSelection: (() -> Unit)?,
        onSummaryResult: ((Throwable?) -> Unit)?,
        onRetry: (RetryAttempt) -> Unit,
        onReceiving: () -> Unit,
    ): String {
        val acpAccount = if (turn.providerSetting is ProviderSetting.AntigravityAcp)
            me.rerere.rikkahub.data.acp.AcpTextOnly() else null
        val step = compressionStep(turn, messages, exactPosition)
        // 压缩指令不经过输入转换器，模板转换器会把其中的花括号当成模板语法
        val requestMessages = step.messages + UIMessage.user(compressPrompt)
        // 助手的输出上限是给聊天回复定的，结构化摘要写不完会被截断；max_tokens 不属于请求前缀，改了不影响缓存
        val params = if (acpAccount == null) step.params.copy(maxTokens = null)
            else step.params.copy(maxTokens = null, tools = acpAccount)
        val provider = usageRecorder.wrap(
            providerManager.getProviderByType(turn.providerSetting),
            UsageTag(UsageSource.COMPRESSION, turn.assistant.id, turn.conversationId),
        )
        val reply = runCompressionAttempts(
            policy = turn.settings.retryPolicy(),
            validateSelection = validateSelection,
            onSummaryResult = onSummaryResult,
            onRetry = {
                Log.w(TAG, "Compression request failed, retrying in ${it.delay}", it.cause)
                onRetry(it)
            },
        ) {
            // 不看助手的流式输出开关，一律用流式：长对话的摘要要写几分钟，非流式期间连接上没有任何数据，
            // 容易被网关或运营商断开，客户端要等到读超时（10 分钟）才发现
            provider.streamText(turn.providerSetting, requestMessages, params)
                .collectCompressionReply(turn.model, onReceiving)
        }
        val summary = reply.compressionSummaryOrNull()
            ?: error(context.getString(R.string.chat_page_compress_tool_call_response))
        return summary.ifBlank { error("Failed to generate compressed summary") }
    }

    internal suspend fun compressionStep(turn: ChatTurnContext, messages: List<UIMessage>, exactPosition: Boolean): StepRequest {
        val view = messages.forSmartRequest()
        if (!exactPosition) return buildStep(turn, view)
        // Do not expose the archived prefix to a tool's prompt builder for an explicit selection.
        return assembleStep(turn, view.limitContext(0), MutableStateFlow(null), true)
    }

    /** 一步请求实际发出的消息和参数；正常对话和压缩共用，二者的请求前缀必须一致才能命中提示词缓存 */
    private suspend fun buildStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
    ): StepRequest = assembleStep(turn, messages, processingStatus, false)

    private suspend fun assembleStep(
        turn: ChatTurnContext,
        messages: List<UIMessage>,
        processingStatus: MutableStateFlow<String?>,
        exactPosition: Boolean,
    ): StepRequest {
        val assistant = turn.assistant
        val requestMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !turn.conversationSystemPrompt.isNullOrBlank()) {
                        turn.conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(turn.memories))
                }
                // 工具prompt
                turn.tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(turn.model, messages))
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            addAll(messages.stepHistory(assistant.contextMessageLimit, exactPosition))
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = turn.model,
            assistant = assistant,
            settings = turn.settings,
            processingStatus = processingStatus,
            workspaceCwd = turn.workspaceCwd,
            canReadDocuments = turn.tools.any { it.name == READ_DOCUMENT_TOOL },
        ).expandNotices()
        val params = TextGenerationParams(
            model = turn.model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = turn.tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(turn.model.customHeaders)
            },
            // v1036：经典压缩也遵守既有供应商排除规则，所属与实际覆盖供应商都要核对。
            customBody = scopedCustomBodies(
                assistantBodies = assistant.customBodies,
                modelBodies = turn.model.customBodies,
                providerIds = setOf(
                    turn.model.findProvider(turn.settings.providers, checkOverwrite = false)?.id
                        ?: error("Provider not found"),
                    turn.providerSetting.id,
                ),
            ),
            sessionId = turn.conversationId.toString(),
        )
        return StepRequest(requestMessages, params)
    }
}

// v1068: normal chat, numeric and automatic compression retain the assistant's original window.
internal fun List<UIMessage>.stepHistory(limit: Int, exactPosition: Boolean): List<UIMessage> =
    limitedWithSummary(if (exactPosition) 0 else limit).withContinuationHint()

internal suspend fun <T> runCompressionAttempts(
    policy: RetryPolicy,
    validateSelection: (() -> Unit)?,
    onRetry: suspend (RetryAttempt) -> Unit,
    onSummaryResult: ((Throwable?) -> Unit)? = null,
    send: suspend () -> T,
): T = withRetry(policy.copy(retryOn = { policy.retryOn(it) && !it.isSummaryRefusal() }), onRetry) {
    // Validate after input conversion and again on every retry, as close as possible to provider I/O.
    currentCoroutineContext().ensureActive()
    validateSelection?.invoke()
    // v1077: preparation/validation did not consume a request. Observe the provider, not the entire task.
    val value = try {
        send()
    } catch (cancel: kotlinx.coroutines.CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        onSummaryResult?.invoke(failure)
        throw failure
    }
    onSummaryResult?.invoke(null)
    value
}

private const val CONTINUATION_HINT =
    "The conversation history before this point was replaced by the summary above. " +
        "If a task was in progress, continue it from where it left off: do not reply to the summary itself, " +
        "and do not ask the user to repeat anything."

/**
 * 检查点后面不是用户消息时（一轮中途压缩，后面直接是助手的回复或什么都没有），告诉模型接着干活，
 * 否则它会把摘要当成用户发来的内容去回应。
 *
 * 按"后面不是用户消息"而不是"在末尾"判断：这一轮之后的请求里检查点仍然带着这段话，前缀不变，不影响提示词缓存。
 */
internal fun List<UIMessage>.withContinuationHint(): List<UIMessage> {
    val index = indexOfLast { it.isContextCheckpoint }
    if (index < 0 || getOrNull(index + 1)?.role == MessageRole.USER) return this
    val checkpoint = this[index]
    return toMutableList().also {
        it[index] = checkpoint.copy(parts = checkpoint.parts + UIMessagePart.Text(CONTINUATION_HINT))
    }
}

/**
 * 把压缩请求的响应流合并成一条消息，收到第一份内容时调用 [onReceiving]。
 *
 * 连接中途正常关闭时流也会正常结束，只是没有结束原因。半截摘要会让之后的请求丢掉没写到的历史，
 * 所以当成网络中断报错，可以自动重试。
 */
internal suspend fun Flow<StreamChunk>.collectCompressionReply(
    model: Model,
    onReceiving: () -> Unit = {},
): UIMessage {
    val handler = StreamChunkHandler(model)
    var reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id)
    var receiving = false
    var finishReason: String? = null
    collect { chunk ->
        if (!receiving) {
            receiving = true
            onReceiving()
        }
        if (chunk is StreamChunk.Finish) finishReason = chunk.finishReason
        reply = handler.handle(listOf(reply), chunk).single()
    }
    if (finishReason == null) throw IOException("The response ended before the summary was complete")
    return reply
}

/**
 * 取出压缩请求回复里的摘要正文。
 *
 * 指令要求不调用工具，模型仍可能发起调用。这时附带的文本只是"我先看看文件"之类的说明，
 * 当成摘要保存会让之后的请求丢掉全部历史，所以返回 null 交给调用方报错。
 * 压缩请求不经过输出转换器，正文开头的 <think> 思考内容也要在这里剥掉，否则会存进摘要。
 */
internal fun UIMessage.compressionSummaryOrNull(): String? {
    if (getTools().isNotEmpty()) return null
    return listOf(this)
        .transformThinkTags(now = Clock.System.now(), generationFinished = true)
        .single()
        .toText()
        .trim()
}

/**
 * 输出转换只处理这一步新生成的 part：之前步骤的内容已经处理过，再处理一遍会让正则这类改写叠加，
 * 也能让每一步开头的 <think> 都被识别出来。
 */
internal suspend fun UIMessage.transformNewParts(
    newPartsFrom: Int,
    transform: suspend (List<UIMessage>) -> List<UIMessage>,
): UIMessage {
    val transformed = transform(listOf(copy(parts = parts.drop(newPartsFrom)))).single()
    return transformed.copy(parts = parts.take(newPartsFrom) + transformed.parts)
}

/** 标题、建议、记忆整理这类后台请求的参数：只带模型自己的自定义请求头和请求体 */
internal fun backgroundTextGenerationParams(
    model: Model,
    sessionId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
    sessionId = sessionId.toString(),
)

internal fun Settings.retryPolicy() =
    if (networkSetting.enableAutoRetry) RetryPolicy.NETWORK else RetryPolicy.NONE
