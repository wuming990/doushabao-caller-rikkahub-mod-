package me.rerere.ai.ui

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.util.json
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.uuid.Uuid

// 公共消息抽象, 具体的Provider实现会转换为API接口需要的DTO
@Serializable
data class UIMessage(
    val id: Uuid = Uuid.random(),
    val role: MessageRole,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: LocalDateTime = Clock.System.now()
        .toLocalDateTime(TimeZone.currentSystemDefault()),
    val finishedAt: LocalDateTime? = null,
    val modelId: Uuid? = null,
    // 模型名称的快照：modelId 指向的模型被删除后，靠它继续显示这条消息由谁生成
    val modelSnapshot: ModelSnapshot? = null,
    val usage: TokenUsage? = null,
    /**
     * v297：这条回答**真实花掉**的 token 累计（同一趟生成里每一次请求相加）。
     *
     * 与上面的 [usage] 是两个口径，都必须留着：
     * - `usage` 是「上下文水位」—— 最后一次请求的输入量，自动压缩和输入框那条进度条靠它；
     * - `cumulativeUsage` 是「真实消耗」—— 每调用一次工具、每自动续跑一次，都会把全量上下文
     *   重新发一遍并重新计费。旧实现只有覆盖语义的 usage，于是「一条回答调了 5 次工具」
     *   在统计里只算最后那次，用户看到的数字比实际花费小好几倍。
     *
     * 累加逻辑见 GenerationLoop 的 foldRoundUsage；「重新生成最后一次输出」丢掉的半截
     * 也算在内 —— 那一次请求确实发出去了、也计费了，不算就是少报。
     * 新字段带默认值，旧聊天 JSON/数据库记录仍可正常反序列化，无需迁移。
     */
    val cumulativeUsage: TokenUsage? = null,
    /**
     * v303：本条回答各轮「从请求发出到本轮写完」的时间之和（毫秒，含首字等待）。
     *
     * 与 [cumulativeUsage] 同一套记账方式（基线 + 本次累计的绝对值覆盖），两者配套才能算
     * 「响应速度 = 累计输出 token ÷ 累计响应时间」。旧聊天记录没有这个字段，读出来是 null
     * （界面退回官方原算法），新字段带默认值，无需数据库迁移。
     */
    val cumulativeResponseMs: Long? = null,
    /**
     * v303：本条回答各轮「从吐出第一个字到本轮写完」的时间之和（毫秒，不含首字等待），
     * 用于算「生成速度」（与 LM Studio / Cherry Studio 同口径）。
     * 整趟都没量到生成时间（例如非流式输出）时为 null，界面据此不显示这一格。
     */
    val cumulativeGenerationMs: Long? = null,
    /**
     * v304：这条回答一共发出去多少次模型请求（工具轮、续跑轮各算一次）。
     *
     * 只给「按次计价」用：按次收费的中转站是按请求次数扣钱的。老消息没有这个字段，
     * 统计时按「至少 1 次」兜底。null 不落库（配置了 explicitNulls=false）。
     */
    val cumulativeRequestCount: Int? = null,

    // 模型实际生成耗时（各步从首个 chunk 到响应结束的累计），不含首 token 延迟、工具执行和审批等待
    val generationTimeMs: Long? = null,
    // 最后一次请求自己的 usage；usage 是多步累计值，看上下文占用和缓存命中要用这个
    val lastUsage: TokenUsage? = null,
    // 这条消息累计请求了多少次模型（多轮工具调用共用同一条消息）
    val stepCount: Int? = null,    val translation: String? = null,
    // 压缩检查点：此消息是它之前全部历史的摘要，组装请求时从最后一个检查点开始取
    val isContextCheckpoint: Boolean = false,
    // 请求期间生成的内部消息；该标记仅在内存中使用
    @Transient
    val isSynthetic: Boolean = false,
    /**
     * Provider 返回的结束原因（例如 stop/end_turn/length/max_tokens/incomplete:max_output_tokens）。
     *
     * v221：此前该值在 StreamChunkHandler 中被丢弃，导致上层无法区分「完整结束」与
     * 「达到输出上限被截断」，子代理/圆桌只能把半截结果误判成成功。
     * 新字段带默认值，旧聊天 JSON/数据库记录仍可正常反序列化，无需迁移。
     */
    val finishReason: String? = null,
    /**
     * v269：本次响应流是否在「从未收到协议终止信号」的情况下结束
     * （OpenAI 的 [DONE] / Claude 的 message_stop / Response API 的 response.completed）。
     *
     * 这是识别「上游无声掐断」的一半依据，单独这一条不足以判定截断 ——
     * Google Gemini 的 SSE 本身不发终止信号，正常收尾时该值也为 true。
     * 必须与 finishReason 为空同时成立，判定逻辑见 GenerationLoop 的续跑分支。
     * 新字段带默认值，旧聊天 JSON/数据库记录仍可正常反序列化，无需迁移。
     */
    val truncatedWithoutSentinel: Boolean = false,
    /**
     * v269：这条回答累计被自动续跑了几次（长度上限截断 + 异常中断共用同一计数）。
     *
     * 0 = 没续跑过。随消息一起落库，重开 App 后界面仍能显示「续跑 N 次」；
     * 显示由 DisplaySetting.showResumeCount 控制，且仅在本值 > 0 时才渲染。
     * 新字段带默认值，旧聊天 JSON/数据库记录仍可正常反序列化，无需迁移。
     */
    val resumeCount: Int = 0,
    /**
     * v319：这条发言是「AI 讨论群组」里产生的成员发言。
     *
     * 为什么必须有：群成员为了讨论去搜资料、调工具，这些记录留在对话里（用户能回看），
     * 但**不该在解散群之后被当成主对话的上下文带出去** —— 那是「为讨论做的临时调查」，
     * 不是主对话经历过的东西，硬塞给主对话模型只会让它以为「我调过一个我没调的工具」。
     * 用户口径（v319 原话）：解散后「只带方案和聊天记录，不带群里的搜索/工具上文」。
     *
     * 为什么不能靠 modelId 区分：成员模型完全可能和主对话当前模型是同一个，
     * 那样两条路径产生的消息在数据上一模一样，只能显式标记。
     * 新字段带默认值，旧聊天 JSON / 数据库记录仍可正常反序列化，无需迁移。
     */
    val fromGroupChat: Boolean = false,
    /**
     * v1029：这条消息是圆桌讨论写进主对话的一页。
     *
     * 与 [fromGroupChat] 同一用途：圆桌页在对话里保留搜索、工具与思考记录（用户能回看），
     * 但打开「讨论只保留发言正文」后，拼**下一次请求**时只带正文与附件。
     * 新字段带默认值，旧聊天 JSON / 数据库记录仍可正常反序列化，无需迁移。
     */
    val fromRoundTable: Boolean = false,
    // v1042：只供消息概览标出智能摘要，不参与请求的历史截取。
    val isSmartCompressionSummary: Boolean = false,
    // v1061: receipts stay separate from the context gauge, the cumulative counters and the prompt.
    val billingRequests: List<BillingRequest> = emptyList(),
    // v1064: optional request-view metadata. The original parts and all billing receipts stay intact.
    val replyBrief: ReplyBrief? = null,
    val briefReceiptKey: String? = null,
    // v1094: local reply details, not billing, cache identity or prompt data.
    val incrementalUsage: me.rerere.ai.core.IncrementalUsage? = null,
) {
    /** A legacy aggregate is a single request only if the actual request counter confirms it. */
    fun knownBillingRequests(): List<BillingRequest> {
        if (billingRequests.isNotEmpty()) return billingRequests
        if (cumulativeRequestCount != 1 || (stepCount ?: 1) > 1) return emptyList()
        return listOf(BillingRequest.from(cumulativeUsage ?: usage))
    }

    fun summaryAsText(maxLength: Int = Int.MAX_VALUE): String {
        val text = "[${role.name}]: " + parts.joinToString(separator = "\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                else -> ""
            }
        }
        return if (text.length > maxLength) text.take(maxLength) + "..." else text
    }

    fun toText() = parts.joinToString(separator = "\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            else -> ""
        }
    }

    /**
     * 只有 [UIMessagePart.Notice]，没有用户或模型说的话。
     * user 消息这样是运行时事件单独开了一轮，助手消息这样是取走通知后回复还没出来或失败了。
     */
    val isNoticeOnly: Boolean
        get() = parts.isNotEmpty() && parts.all { it is UIMessagePart.Notice }

    fun getTools() = parts.filterIsInstance<UIMessagePart.Tool>()

    fun isValidToUpload() = parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            else -> true
        }
    }

    inline fun <reified P : UIMessagePart> hasPart(): Boolean {
        return parts.any {
            it is P
        }
    }

    fun hasBase64Part(): Boolean = parts.any {
        it is UIMessagePart.Image && it.url.startsWith("data:")
    }

    /**
     * 最后一次请求的 usage
     *
     * 没有 [lastUsage] 的旧消息退回用 [usage]：多步消息的 usage 是累计值，会比实际偏大。
     */
    fun lastRequestUsage(): TokenUsage? = lastUsage ?: usage

    /** 最后一次请求结束时的上下文占用（prompt + completion） */
    fun contextTokens(): Int? = lastRequestUsage()?.let { it.promptTokens + it.completionTokens }

    /**
     * 用快照还原出一个只用于展示名称和图标的 [Model]
     *
     * 仅在按 [modelId] 查不到模型时使用；其余字段都是默认值，不能拿它发起请求。
     */
    fun snapshotModel(): Model? {
        val id = modelId ?: return null
        val snapshot = modelSnapshot ?: return null
        return Model(modelId = snapshot.modelId, displayName = snapshot.displayName, id = id)
    }

    companion object {
        fun system(prompt: String) = UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun user(prompt: String) = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun assistant(prompt: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(prompt))
        )
    }
}

/**
 * 消息上保存的模型名称快照, 对应 [Model.modelId] 与 [Model.displayName]
 */
@Serializable
data class ModelSnapshot(
    val modelId: String,
    val displayName: String,
)

/**
 * 判断这个消息是否有有任何用户**可输入内容**
 *
 * 例如: 文本，图片, 文档
 */
fun List<UIMessagePart>.isEmptyInputMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            else -> true
        }
    }
}

/**
 * 判断这个消息在UI上是否显示任何内容
 */
fun List<UIMessagePart>.isEmptyUIMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Reasoning -> message.reasoning.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            is UIMessagePart.Tool,
            is UIMessagePart.ServerTool,
            is UIMessagePart.Notice,
            -> false
            else -> true
        }
    }
}

/**
 * 截断后保留的消息条数占上限的比例
 *
 * 越小则截断点前进的步幅越大, 连续命中缓存的轮数越多, 但一次丢弃的上下文也越多
 */
private const val CONTEXT_KEEP_RATIO = 0.5f

/**
 * 截取实际发送给模型的上下文
 *
 * 先丢弃最后一个压缩检查点之前的消息(它们只保留给用户查看), 再按 [limit] 限制条数。
 * 检查点本身是被压缩历史的唯一来源, 始终保留, 条数限制只作用于它之后的消息。
 *
 * @param limit 触发截断的消息条数上限, 小于等于 0 表示不限制
 */
fun List<UIMessage>.limitContext(limit: Int): List<UIMessage> {
    val checkpointIndex = indexOfLast { it.isContextCheckpoint }
    if (checkpointIndex < 0) return limitMessageCount(limit)
    return listOf(this[checkpointIndex]) + subList(checkpointIndex + 1, size).limitMessageCount(limit)
}

/**
 * 按阶梯式(滞回)策略限制上下文消息数量
 *
 * 与每轮平移一条的滑动窗口不同, 截断点只在消息数越过 [limit] 时才前进一大步,
 * 在此之后的连续多轮里保持不动, 使请求前缀保持稳定, 从而命中提示词缓存。
 * 截断点仅由消息条数推导, 不需要额外持久化状态, 且对追加消息天然稳定。
 *
 * 保留的条数始终落在 `[limit * CONTEXT_KEEP_RATIO, limit)` 区间内。
 *
 * @param limit 触发截断的消息条数上限, 小于等于 0 表示不限制
 */
private fun List<UIMessage>.limitMessageCount(limit: Int): List<UIMessage> {
    if (limit <= 0 || this.size <= limit) return this

    // 截断后回落到的目标条数, 以及两次截断之间截断点前进的步幅
    // limit 为 1 时无法构造滞回(步幅至少为 1), 此时退化为逐条平移的滑动窗口
    val target = (limit * CONTEXT_KEEP_RATIO).roundToInt().coerceIn(1, limit)
    val stride = (limit - target).coerceAtLeast(1)

    // 每越过一级台阶, 截断点前进 stride 条; 台阶之内截断点不动
    // 上界兜底保证至少保留一条消息, 正常路径(limit >= 2)不会触发
    val startIndex = (((this.size - limit) / stride + 1) * stride).coerceAtMost(this.size - 1)

    return this.subList(alignContextStart(startIndex), this.size)
}

/**
 * 将截断起点回退到安全边界, 避免把 tool call 与其结果拆散, 或让上下文从半截的工具调用开始
 *
 * 只会向前(下标减小)调整, 因此不会破坏 [limitMessageCount] 保留条数的下界。
 * 调整只依赖 `[0, startIndex]` 区间内的消息, 这部分在追加新消息时不会变化, 结果因此保持稳定。
 */
private fun List<UIMessage>.alignContextStart(startIndex: Int): Int {
    var adjustedStartIndex = startIndex

    // 循环往前查找, 直到满足所有依赖条件
    var needsAdjustment = true
    val visitedIndices = mutableSetOf<Int>()

    while (needsAdjustment && adjustedStartIndex > 0) {
        needsAdjustment = false

        // 防止无限循环
        if (adjustedStartIndex in visitedIndices) break
        visitedIndices.add(adjustedStartIndex)

        val currentMessage = this[adjustedStartIndex]

        // 如果当前消息包含已执行的tool（有output），往前查找对应的tool call
        if (currentMessage.getTools().any { it.isExecuted }) {
            for (i in adjustedStartIndex - 1 downTo 0) {
                if (this[i].getTools().any { !it.isExecuted }) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
            }
        }

        // 如果当前消息包含未执行的tool call，往前查找对应的用户消息
        if (currentMessage.getTools().any { !it.isExecuted }) {
            for (i in adjustedStartIndex - 1 downTo 0) {
                if (this[i].role == MessageRole.USER) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
            }
        }
    }

    return adjustedStartIndex
}

/**
 * Sort message parts by type priority:
 * - Reasoning (-1): shown first
 * - Text, Tool, ServerTool, ToolCall, ToolResult, Search (0): middle
 * - Image, Video, Audio, Document (1): shown last
 *
 * WARNING: This function is intended for migration only.
 * Do not use for new messages as it may break the semantic order
 * when a message contains multiple Reasoning/Text parts.
 */
@Deprecated(
    message = "Only use for migration. May break semantic order for messages with multiple Reasoning/Text parts.",
    level = DeprecationLevel.WARNING
)
fun List<UIMessagePart>.toSortedMessageParts(): List<UIMessagePart> {
    // Skip sorting if multiple Reasoning or Text parts exist to preserve semantic order
    val reasoningCount = count { it is UIMessagePart.Reasoning }
    val textCount = count { it is UIMessagePart.Text }
    // Notice 的位置决定它在请求里插在哪, 排序会把它挪到推理之后
    if (reasoningCount > 1 || textCount > 1 || any { it is UIMessagePart.Notice }) {
        return this
    }
    return sortedBy { part ->
        when (part) {
            is UIMessagePart.Reasoning -> -1
            is UIMessagePart.Text -> 0
            is UIMessagePart.Tool -> 0
            is UIMessagePart.ServerTool -> 0
            is UIMessagePart.ToolCall -> 0
            is UIMessagePart.ToolResult -> 0
            is UIMessagePart.Search -> 0
            is UIMessagePart.Notice -> 0
            is UIMessagePart.Image -> 1
            is UIMessagePart.Video -> 1
            is UIMessagePart.Audio -> 1
            is UIMessagePart.Document -> 1
        }
    }
}

fun UIMessage.finishReasoning(): UIMessage {
    return copy(
        parts = parts.map { part ->
            when (part) {
                is UIMessagePart.Reasoning -> {
                    if (part.finishedAt == null) {
                        part.copy(
                            finishedAt = Clock.System.now()
                        )
                    } else {
                        part
                    }
                }

                else -> part
            }
        }
    )
}

fun UIMessage.finishPendingTools(
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool
): UIMessage {
    val updatedParts = parts.map { part ->
        if (part is UIMessagePart.Tool && !part.isExecuted) {
            transform(part)
        } else {
            part
        }
    }

    if (updatedParts == parts) {
        return this
    }

    return copy(
        parts = updatedParts,
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    ).finishReasoning()
}

/**
 * Migrate legacy ToolCall parts to new Tool type within a single message.
 * This converts ToolCall parts to Tool parts with empty output.
 */
@Suppress("DEPRECATION")
private fun UIMessage.migrateToolParts(): UIMessage {
    val toolCalls = parts.filterIsInstance<UIMessagePart.ToolCall>()
    if (toolCalls.isEmpty()) {
        // Even if no ToolCall migration needed, ensure parts are sorted
        val sortedParts = parts.toSortedMessageParts()
        return if (sortedParts != parts) copy(parts = sortedParts) else this
    }

    val migratedParts = parts.map { part ->
        if (part is UIMessagePart.ToolCall) {
            UIMessagePart.Tool(
                toolCallId = part.toolCallId,
                toolName = part.toolName,
                input = part.arguments,
                output = emptyList(),
                approvalState = part.approvalState,
                metadata = part.metadata
            )
        } else {
            part
        }
    }
    return copy(parts = migratedParts.toSortedMessageParts())
}

/**
 * Migrate TOOL role messages into previous ASSISTANT messages by
 * merging ToolResult parts into corresponding Tool parts.
 * Returns the migrated list with TOOL messages removed.
 */
@Suppress("DEPRECATION")
fun List<UIMessage>.migrateToolMessages(): List<UIMessage> {
    val result = mutableListOf<UIMessage>()
    var i = 0

    while (i < size) {
        val message = this[i]

        // If this is a TOOL role message, merge its results into previous ASSISTANT message
        if (message.role == MessageRole.TOOL) {
            val toolResults = message.parts.filterIsInstance<UIMessagePart.ToolResult>()
            if (result.isNotEmpty() && result.last().role == MessageRole.ASSISTANT) {
                // Find the last ASSISTANT message and update its Tool parts with results
                val lastAssistant = result.removeAt(result.lastIndex)
                val updatedParts = lastAssistant.parts.map { part ->
                    if (part is UIMessagePart.Tool && !part.isExecuted) {
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            part.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                )
                            )
                        } else {
                            part
                        }
                    } else if (part is UIMessagePart.ToolCall) {
                        // Also handle legacy ToolCall parts
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                ),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        } else {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = emptyList(),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        }
                    } else {
                        part
                    }
                }
                result.add(lastAssistant.copy(parts = updatedParts.toSortedMessageParts()))
            }
            // Skip the TOOL message (don't add it to result)
            i++
            continue
        }

        // For other messages, migrate their tool parts first
        result.add(message.migrateToolParts())
        i++
    }

    return result
}

/**
 * Migrate legacy TOOL role messages at the MessageNode level.
 * This handles the case where TOOL messages are stored in separate MessageNodes
 * by merging ToolResult parts into the previous ASSISTANT node's Tool parts.
 *
 * @param MessageNode A container holding one or more UIMessages for branching.
 * @return Migrated list with TOOL nodes removed and their results merged into ASSISTANT nodes.
 */
@Suppress("DEPRECATION")
fun <T> List<T>.migrateToolNodes(
    getMessages: (T) -> List<UIMessage>,
    setMessages: (T, List<UIMessage>) -> T
): List<T> {
    val result = mutableListOf<T>()
    var i = 0

    while (i < size) {
        val node = this[i]
        val messages = getMessages(node)

        // Check if this node contains TOOL role messages
        val isToolNode = messages.any { it.role == MessageRole.TOOL }

        if (isToolNode && result.isNotEmpty()) {
            // Find the previous ASSISTANT node
            val lastIndex = result.lastIndex
            val lastNode = result[lastIndex]
            val lastMessages = getMessages(lastNode)
            val isAssistantNode = lastMessages.any { it.role == MessageRole.ASSISTANT }

            if (isAssistantNode) {
                // Collect all ToolResults from the TOOL node
                val toolResults = messages.flatMap { msg ->
                    msg.parts.filterIsInstance<UIMessagePart.ToolResult>()
                }

                // Update the ASSISTANT node's messages by merging ToolResults
                val updatedMessages = lastMessages.map { assistantMsg ->
                    if (assistantMsg.role != MessageRole.ASSISTANT) return@map assistantMsg

                    val updatedParts = assistantMsg.parts.map { part ->
                        when (part) {
                            is UIMessagePart.Tool -> {
                                if (!part.isExecuted) {
                                    val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                    if (matchingResult != null) {
                                        part.copy(
                                            output = listOf(
                                                UIMessagePart.Text(
                                                    json.encodeToString(matchingResult.content)
                                                )
                                            )
                                        )
                                    } else {
                                        part
                                    }
                                } else {
                                    part
                                }
                            }

                            is UIMessagePart.ToolCall -> {
                                val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                if (matchingResult != null) {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = listOf(
                                            UIMessagePart.Text(
                                                json.encodeToString(matchingResult.content)
                                            )
                                        ),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                } else {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = emptyList(),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                }
                            }

                            else -> part
                        }
                    }
                    assistantMsg.copy(parts = updatedParts.toSortedMessageParts())
                }

                result[lastIndex] = setMessages(lastNode, updatedMessages)
                // Skip the TOOL node (don't add it to result)
                i++
                continue
            }
        }

        // For non-TOOL nodes, migrate their internal tool parts
        val migratedMessages = messages.migrateToolMessages()
        result.add(setMessages(node, migratedMessages))
        i++
    }

    return result
}

/**
 * v274：Gemini 官方账号（Cloud Code Assist 通道）专用的单事件块形状。
 *
 * 这是「遗留 chunk 形状」，仅为 [me.rerere.ai.provider.providers.google.GoogleProvider.parseStreamCandidates]
 * 保留 —— Gemini OAuth 通道（app 模块的 GeminiProvider）跨模块消费它。新的流式代码应使用
 * [StreamChunk]；不要为这两个类型新建生产者或消费者。
 * （照搬自 ExTV rikkahub-agent，原注释同义）
 */
@Serializable
data class MessageChunk(
    val id: String,
    val model: String,
    val choices: List<UIMessageChoice>,
    val usage: TokenUsage? = null,
)

@Serializable
data class UIMessageChoice(
    val index: Int,
    val delta: UIMessage?,
    val message: UIMessage?,
    val finishReason: String?
)

// v1064: disabled records remember an explicit restore, not a second copy of the conversation.
@Serializable
data class ReplyBrief(
    val origin: String,
    val revision: String,
    val note: String = "",
    val replaceBody: Boolean = false,
    val enabled: Boolean = true,
    val automatic: Boolean = false,
    val modelName: String? = null,
    val summaryUsage: TokenUsage? = null,
    val unmeasuredTokens: Long = 0L,
    val estimateScope: String? = null,
)
