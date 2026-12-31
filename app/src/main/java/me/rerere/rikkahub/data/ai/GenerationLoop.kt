package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.agent.isAdmissionTimeout
import me.rerere.rikkahub.service.RoundTableProgress
import me.rerere.rikkahub.service.hasTableOutput
import me.rerere.rikkahub.service.replyRequestView
import me.rerere.rikkahub.service.forSmartRequest
import me.rerere.rikkahub.service.isSmartCard
import me.rerere.rikkahub.service.isForkSummary
import me.rerere.rikkahub.service.limitedWithSummary
import me.rerere.rikkahub.service.boundReplyKey
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.CodexInputTrace
import me.rerere.ai.core.Tool
import me.rerere.ai.core.accumulate
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.provider.CodexChildInterrupted
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.withCodexAgentCache
import me.rerere.rikkahub.data.acp.AcpGrant
import me.rerere.rikkahub.data.acp.AcpPaused
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.RoundTiming
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.ChatExportImages
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.gemini.geminiWebRetryMessage
import me.rerere.rikkahub.data.gemini.webOrigin
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.prompts.withoutGroupChatToolParts
import me.rerere.rikkahub.data.ai.prompts.withoutRoundTableToolParts
import me.rerere.rikkahub.agent.model.AgentFinishReason
import me.rerere.rikkahub.data.datastore.ResumeStrategy
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.autoPlanFor
import me.rerere.rikkahub.data.model.AssistantMemory
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"
internal const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
private const val MAX_PROVIDER_NETWORK_RETRIES = 3
private const val INITIAL_PROVIDER_RETRY_DELAY_MS = 1_000L

// v305：单次重试等待的封顶。官方是 1s/2s/4s… 指数翻倍，续跑次数被放宽到 99 后
// 不封顶会等到以「年」计，用户看到的就是一直转圈。30 秒是官方同类实现的常见上限。
private const val MAX_PROVIDER_NETWORK_RETRY_DELAY_MS = 30_000L

/**
 * v305：网络重试上限跟随「回复异常中断时自动续写」的次数（用户拍板）。
 *
 * 只有主对话会传非 0 的 truncationAutoResumeMax（隔离规矩见 generateText 的 KDoc），
 * 因此圆桌 / 子代理 / 压缩 / 翻译一律落回 else 分支、保持官方固定 3 次，一个字节没变。
 * 滑条为 0 的语义是「关掉自动续写」，不等于「关掉断网重连」，所以此时仍用官方 3 次。
 */
internal fun providerNetworkRetryLimit(truncationAutoResumeMax: Int): Int =
    if (truncationAutoResumeMax > 0) truncationAutoResumeMax else MAX_PROVIDER_NETWORK_RETRIES

/**
 * v305：指数退避 + 封顶。coerceIn(0, 16) 是必须的 —— Long 的 shl 对移位量取模 64，
 * 例如移位量 64 会当成移位 0（等待退化为 1 秒、变成瞬间狂发），100 会当成移位 36
 * （退化为两千多年）。先把指数夹在 0..16 再封顶，两头都堵死；顺带防住负数入参。
 */
internal fun providerNetworkRetryDelayMs(retryCount: Int): Long =
    (INITIAL_PROVIDER_RETRY_DELAY_MS shl retryCount.coerceIn(0, 16))
        .coerceAtMost(MAX_PROVIDER_NETWORK_RETRY_DELAY_MS)

/** v289：续跑状态要同时显示实际错误，避免用户只能看到「回复中断」而无法判断原因。 */
private fun formatResumeError(error: Throwable): String {
    val message = generateSequence(error) { it.cause }
        .mapNotNull { it.message?.takeIf(String::isNotBlank) }
        .firstOrNull()
    return message?.let { "${error.javaClass.simpleName}: $it" } ?: error.javaClass.simpleName
}

/**
 * v263：主对话「异常截断自动续跑」的接尾指令。
 * 与圆桌 v223 续跑、子代理 AGENT_RESUME_SUFFIX_INSTRUCTION 同一套思路：
 * 把半截回答原样回灌，明确要求只补缺失的后半段，不重新开头、不重复已写内容。
 * 只进请求、不进展示列表，因此不会落库。
 *
 * v265：开头加「系统自我声明」。真机实锤（本对话亲测）：模型会把这条指令误当成
 * 用户发言（回了一句「你把指令贴回来了」，用户根本没有发过任何东西）。声明用户
 * 未发送新消息、禁止提及本条，堵住误判；「不要重新开头」升级为严禁级——实测模型
 * 在续跑时重新输出了开头段落，造成重复文字。
 *
 * v268：指令换成「继续」。真机实测证明长指令的两条核心职责都失败了——
 * 「严禁重新开头」被无视（v265 开头整段重复两遍）；「系统自我声明」反而制造了
 * 新问题（模型没见过这种像正式文档的东西，把它误当成用户发言，v265 实锤）。
 * 「继续」是模型见得最多的对话模式，无从误读；模型万一还是重写一遍，
 * 由程序级去重（[stripResumeDuplication]）兜底剪掉逐字重复段。
 *
 * v288：v266 的「思考回灌」整体废弃 —— 思考被当普通文本塞进 user 消息，做不到真正
 * 续接思维链（原生思考模型需要原样回传带签名的 reasoning 块），实测只造成多段思考
 * 堆叠与重复打转。现在改成让用户在两种续跑方式里选（见 [ResumeStrategy]）。
 */
private const val TRUNCATION_RESUME_INSTRUCTION: String = "继续"

/**
 * v1011：主对话「零产出定格」的分类结果。
 *
 * 六种情形的含义、措辞与「该调哪里」全部写在 [classifyEmptyReply] 上（二审时发现这里也抄了
 * 一份、还漏了两个新 kind，注释重复就会各说各话，故只保留一份权威说明）。
 */
internal enum class EmptyReplyKind {
    OutputBudgetExhausted,
    StreamCutWithoutSignal,
    RefusedByPolicy,
    ThinkingOnlyWithoutAnswer,
    ContextWindowExceeded,
    UpstreamReturnedNothing,
}

/** 上下文窗口被占满这一类结束原因（Claude 的 model_context_window_exceeded 等）。 */
private val CONTEXT_WINDOW_KEYWORDS = listOf("context_window", "context-window", "contextwindow")

/**
 * 这条回答里有没有「给读者看的东西」：正文 / 工具调用 / 服务端工具 / 图片等媒体。
 *
 * ⚠️ **思考不算答复** —— 用户这次报的原话就是「开启思考了，没有显示思考框，直接回复被截断了」：
 * 只有思考、没有正文，对他来说就等于没回答。审查位也抓到同一件事：如果只按
 * `isEmptyUIMessage()` 判，「有思考、零正文」这种形态永远判成「非空」，第④项就白做了。
 *
 * 与渲染同源但不完全同一条尺子：`isEmptyUIMessage()` 把非空思考也算「有内容」（气泡该不该
 * 渲染的问题），这里只问「有没有答复」。legacy 的 ToolCall/Search 部件在这里算「没有答复」，
 * 与界面不渲染它们一致。
 */
internal fun List<UIMessagePart>.hasVisibleAnswer(): Boolean = any { part ->
    when (part) {
        is UIMessagePart.Text -> part.text.isNotBlank()
        is UIMessagePart.Image -> part.url.isNotBlank()
        is UIMessagePart.Document -> part.url.isNotBlank()
        is UIMessagePart.Video -> part.url.isNotBlank()
        is UIMessagePart.Audio -> part.url.isNotBlank()
        is UIMessagePart.Tool, is UIMessagePart.ServerTool -> true
        else -> false
    }
}

/**
 * v1011：主对话「零产出定格」的分类 —— 抽成纯函数以便真单测（照 `shouldRetryWithNextGrokAccount`
 * 那条先例：判定逻辑必须能不依赖 Android 就测得动）。
 *
 * 返回 null 表示**这轮有产出，绝对不该报错**（正常回答、只回工具、只回图片、等审批、等用户
 * 回答「询问用户」全都走这里返回 null）。
 *
 * 四种情形的**措辞不能混**，因为该调的地方完全不同（判据取自上游官方文档与社区共识）：
 * - [OutputBudgetExhausted]：上游明确说了到输出上限（Claude `max_tokens` / OpenAI `length`）。
 *   思考与正文共用同一份输出预算（Anthropic 官方文档），预算被思考吃光就是「有思考、零正文」。
 *   → 该动的是「输出上限」或思考档位。
 * - [ThinkingOnlyWithoutAnswer]：上游自称正常说完（end_turn / stop），却只给了思考、没有正文。
 *   同上，该动的是输出上限或思考档位，但措辞要如实说「只想不答」。
 * - [StreamCutWithoutSignal]：连协议终止信号（`[DONE]` / `message_stop` / `response.completed`）
 *   都没等到，也没给任何结束原因 —— 上游偷偷掐线。→ 该动的是重试/换线路，不是设置。
 * - [RefusedByPolicy]：被安全策略拦下（Claude `refusal`、OpenAI `content_filter`、
 *   Google `SAFETY`/`RECITATION`）。→ 续跑也没用，必须原话告诉用户。
 * - [ContextWindowExceeded]：上下文窗口被占满（Claude `model_context_window_exceeded`）。
 *   → 该开新对话或压缩，绝不是「报文形态不对」，也不是调输出上限能解决的。
 *   （审查位 P2 抓到：以前它会被归到 [UpstreamReturnedNothing]，文案把用户指向错误的方向。）
 * - [UpstreamReturnedNothing]：上游说「我说完了」却一个字产出都没有。
 *   典型来源就是解析器对不认识的帧整段跳过（兼容网关形态）。→ 该查的是协议兼容。
 */
internal fun classifyEmptyReply(
    parts: List<UIMessagePart>,
    finishReason: String?,
    truncatedWithoutSentinel: Boolean,
): EmptyReplyKind? {
    if (parts.hasVisibleAnswer()) return null
    val normalized = finishReason?.trim()?.lowercase().orEmpty()
    return when {
        AgentFinishReason.isBlockedByPolicy(normalized) -> EmptyReplyKind.RefusedByPolicy
        CONTEXT_WINDOW_KEYWORDS.any { it in normalized } -> EmptyReplyKind.ContextWindowExceeded
        AgentFinishReason.isTruncated(normalized) -> EmptyReplyKind.OutputBudgetExhausted
        parts.any { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() } ->
            EmptyReplyKind.ThinkingOnlyWithoutAnswer
        truncatedWithoutSentinel && normalized.isEmpty() -> EmptyReplyKind.StreamCutWithoutSignal
        else -> EmptyReplyKind.UpstreamReturnedNothing
    }
}


/**
 * v1011：零产出说明。**专门的类型**，好让下面的「异常中断自动续跑」和「网络重试」都能一眼
 * 认出它、原样上抛 —— 它不是异常中断，再发一次请求必然还是零产出，白烧一次钱。
 */
internal class EmptyReplyException(
    val kind: EmptyReplyKind,
    message: String,
) : Exception(message)

/**
 * v1012：这类零产出，**重发一次**到底有没有意义。
 *
 * v1011 一刀切地「直接上抛、绝不重发」，把用户长期口径要的「只要是报错就续跑」也一起挡了
 * （真机表现：弹一句看不懂的 refusal 就死，一次都不试）。现在按两个客观事实分开判：
 *
 * - [EmptyReplyKind.UpstreamReturnedNothing] / [EmptyReplyKind.StreamCutWithoutSignal]：
 *   一个字都没吐。官方对「产出前就被拒/就断掉」的请求不计费（refusal 文档原话：
 *   *When a refusal arrives before Claude generates any output, you are not billed*），
 *   而且这两类多半是临时故障 —— **重发免费且可能救回来**，交给整请求重试通道。
 * - 其余四类：[EmptyReplyKind.ThinkingOnlyWithoutAnswer] 与
 *   [EmptyReplyKind.OutputBudgetExhausted] 意味着**已经吐过思考 token，那是要计费的**，
 *   重发一次就是再花一次钱还是同样结果；[EmptyReplyKind.ContextWindowExceeded] 与
 *   [EmptyReplyKind.RefusedByPolicy] 改的是设置或措辞，重发必然同样被拒。
 *   这四类继续直接上抛，把「该改哪里」讲清楚，不闷头烧钱。
 *
 * （注：Claude 通道的 refusal 现在在 provider 层就变成了 [ClaudeRefusalException]，
 * 走的是换密钥 + 续跑那条路；这里的 [EmptyReplyKind.RefusedByPolicy] 主要接住
 * OpenAI 式 content_filter 那种「HTTP 200 + 空正文」的形态。）
 */
internal val EmptyReplyKind.isWorthResending: Boolean
    get() = this == EmptyReplyKind.UpstreamReturnedNothing ||
        this == EmptyReplyKind.StreamCutWithoutSignal

/** v1011：分类 → 用户可见文案。 */
internal fun emptyReplyMessageRes(kind: EmptyReplyKind): Int = when (kind) {
    EmptyReplyKind.OutputBudgetExhausted -> R.string.chat_generation_empty_reply_budget
    EmptyReplyKind.StreamCutWithoutSignal -> R.string.chat_generation_empty_reply_cut
    EmptyReplyKind.RefusedByPolicy -> R.string.chat_generation_empty_reply_refused
    EmptyReplyKind.ThinkingOnlyWithoutAnswer -> R.string.chat_generation_empty_reply_thinking_only
    EmptyReplyKind.ContextWindowExceeded -> R.string.chat_generation_empty_reply_context_window
    EmptyReplyKind.UpstreamReturnedNothing -> R.string.chat_generation_empty_reply_none
}

/**
 * v270：重点标色插件说明（设置→显示→「重点标色」打开时才附加到系统提示词末尾）。
 *
 * 用户拍板的插件式设计（原话）：「不要对主模型参生影响，只是提供给模型一个可额外使用的
 * 插件，而不是像提示词一样注入影响 ai 自身判断」—— 关闭时不注入任何字，模型全程
 * 不知道该功能存在。文案刻意中性：只说明界面有这个能力和语法，明确「可用可不用」，
 * 不指挥模型怎么回答。
 *
 * 红黄绿三色是探测位核实的界面现成渲染能力（richtext/MarkdownNew 的 parseColor
 * 支持命名色，HTML span 会自动走 hasHtml 路径渲染），渲染层零改动。
 */
private const val HIGHLIGHT_KEY_POINTS_INJECTION: String =
    "[界面渲染能力] 本界面支持红/黄/绿重点标注，语法为 HTML 内联标签：" +
        "<span style=\"color:red\">重点</span>（黄/绿替换颜色名即可；" +
        "黄在浅色底上偏淡，建议改用 background-color:yellow 荧光笔效果）。" +
        "仅在确实有助于阅读时使用，不用完全可以。"

/**
 * v268：程序级安全去重的最小匹配长度。低于它的重合不剪（可能是正常的巧合）。
 */
private const val RESUME_DUP_MIN_CHARS = 60

/**
 * v268：程序级安全去重。
 * 模型不遵守「继续」的语义、把旧内容重新写一遍时（v265 真机实锤），
 * 检测新文本是否以「旧文本的前缀」（从头重写）或「旧文本的后缀」（复述结尾）
 * 逐字开头（≥[RESUME_DUP_MIN_CHARS] 字），是则剪掉重复段。
 * 安全边界：只剪逐字匹配的部分，正常续写的新内容不会被误伤。
 */
internal fun stripResumeDuplication(oldText: String, newText: String): String {
    if (oldText.length < RESUME_DUP_MIN_CHARS || newText.length < RESUME_DUP_MIN_CHARS) return newText
    val maxCheck = minOf(oldText.length, newText.length, 4_000)
    var best = 0
    // 情形1：模型从头重写（新文本开头 == 旧文本开头）
    for (len in maxCheck downTo RESUME_DUP_MIN_CHARS) {
        if (newText.regionMatches(0, oldText, 0, len)) {
            best = len
            break
        }
    }
    // 情形2：续写前先把旧结尾复述了一遍（旧文本后缀 == 新文本前缀）
    if (best < RESUME_DUP_MIN_CHARS) {
        for (len in maxCheck downTo RESUME_DUP_MIN_CHARS) {
            if (oldText.regionMatches(oldText.length - len, newText, 0, len)) {
                best = len
                break
            }
        }
    }
    if (best >= RESUME_DUP_MIN_CHARS) {
        Log.w(TAG, "Resume dedup: trimmed $best chars of verbatim duplication")
        return newText.drop(best)
    }
    return newText
}

/** v289：只取本次模型请求新增的文字，避免跨工具步骤把旧文字再次塞进「继续」请求。 */
internal fun UIMessage.textSincePartCount(basePartCount: Int): String =
    parts.drop(basePartCount.coerceIn(0, parts.size))
        .filterIsInstance<UIMessagePart.Text>()
        .joinToString("") { it.text }

internal fun agentStreamStepBody(messages: List<UIMessage>, startParts: Int): Boolean {
    val last = messages.lastOrNull() ?: return false
    return (startParts.coerceIn(0,last.parts.size) until last.parts.size).any { index ->
        val part = last.parts[index]; part is UIMessagePart.Text && part.text.isNotBlank()
    }
}

/** v289：续跑时只移除本次请求新增、尚未执行的工具调用；已执行工具及结果全部保留。 */
internal fun UIMessage.removeNewUnexecutedToolsAfter(basePartCount: Int): UIMessage {
    if (role != MessageRole.ASSISTANT || basePartCount >= parts.size) return this
    val start = basePartCount.coerceAtLeast(0)
    val newParts = parts.drop(start).filterNot {
        it is UIMessagePart.Tool && !it.isExecuted
    }
    if (newParts.size == parts.size - start) return this
    return copy(parts = parts.take(start) + newParts)
}

/** v268：消息里全部 Text part 的直接拼接（无分隔符），去重基线用。 */
private fun UIMessage.concatTextParts(): String =
    parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

/**
 * v268：对续跑轮新增的 parts 做去重。
 * [preText]/[prePartCount] 是续跑轮开始前的快照；本轮新增 = parts.drop(prePartCount)。
 * 命中重复时，把本轮新增的多个 Text part 折叠成一个（内容为去重后文本），
 * 非 Text part（思考等）原位保留。无重复时原样返回（保持对象同一性）。
 */
private fun UIMessage.stripResumeRoundDuplication(preText: String?, prePartCount: Int?): UIMessage {
    if (preText == null || prePartCount == null || prePartCount >= parts.size) return this
    val newParts = parts.drop(prePartCount)
    val newText = newParts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    if (newText.length < RESUME_DUP_MIN_CHARS) return this
    val deduped = stripResumeDuplication(preText, newText)
    if (deduped == newText) return this
    if (newParts.any { it.metadata?.containsKey("_codexMessage") == true }) {
        var skip = newText.length - deduped.length
        return copy(parts = parts.take(prePartCount) + newParts.mapNotNull { part ->
            if (part !is UIMessagePart.Text || skip == 0) part else {
                val remove = minOf(part.text.length, skip)
                skip -= remove
                if (remove == part.text.length) null else part.copy(text = part.text.drop(remove))
            }
        })
    }
    val rebuilt = mutableListOf<UIMessagePart>()
    var textPlaced = false
    newParts.forEach { part ->
        if (part is UIMessagePart.Text) {
            if (!textPlaced) {
                rebuilt.add(UIMessagePart.Text(deduped))
                textPlaced = true
            }
        } else {
            rebuilt.add(part)
        }
    }
    return copy(parts = parts.take(prePartCount) + rebuilt)
}

/**
 * v263：把消息里**相邻**的 Text part 合并成一个。
 * 续跑轮新增的文字由 StreamChunkHandler 作为新的 Text part 追加（它按流的 id 建 part），
 * 不合并的话接缝处会显示成两个段落。只合并 Text-Text 相邻项，不动 Reasoning/工具/图片。
 */
private fun UIMessage.mergeAdjacentTextParts(): UIMessage {
    val merged = mutableListOf<UIMessagePart>()
    parts.forEach { part ->
        val last = merged.lastOrNull()
        if (part is UIMessagePart.Text && last is UIMessagePart.Text &&
            part.metadata?.containsKey("_codexMessage") != true && last.metadata?.containsKey("_codexMessage") != true) {
            merged[merged.size - 1] = last.copy(text = last.text + part.text)
        } else {
            merged.add(part)
        }
    }
    return copy(parts = merged)
}

/**
 * v266：两条续跑路径（截断 / 中断）共用的回灌输入：原始输入 + 半截正文 + 「继续」。
 * v288：不再附带上一段思考（思考回灌已整体废弃，见 [TRUNCATION_RESUME_INSTRUCTION]）。
 */
internal fun buildResumeProviderInput(
    internalMessages: List<UIMessage>,
    partialText: String,
    model: Model,
    sourceParts: List<UIMessagePart> = emptyList(),
    trail: CodexResumeTrail? = null,
    answerId: Uuid? = null,
): List<UIMessage> {
    // v1098: only the transient request view gets a continuation boundary. The working
    // message and stored chat never receive an extra user message or plain-text reasoning.
    if (trail != null && answerId != null) {
        val parts = trail.resume(answerId, sourceParts, partialText, model)
        if (parts != null) return internalMessages + parts
    }
    return internalMessages +
    // v295：空正文催答（商汤 deepseek「思考完不给正文」实锤）时不拼空 assistant 消息 ——
    // 部分网关（含商汤）对空 content 的 assistant 消息行为不明示、可能直接拒收；
    // 此时只追加一条「继续」催答即可。
    (
        if (partialText.isNotBlank()) {
            listOf(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = sourceParts.filterIsInstance<UIMessagePart.Text>().takeIf { text ->
                        text.any { it.metadata?.containsKey("_codexMessage") == true } && text.joinToString("") { it.text } == partialText
                    } ?: listOf(UIMessagePart.Text(partialText)),
                    modelId = model.id,
                ),
            )
        } else {
            emptyList()
        }
    ) + listOf(
        UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(TRUNCATION_RESUME_INSTRUCTION)),
        ),
    )
}

// Boundaries are local decoder batch marks, not offsets in a transcript. A removed or
// edited part cannot be restored. A fresh generation starts with an empty trail.
internal class CodexResumeTrail {
    private var owner: Uuid? = null
    private val cuts = linkedSetOf<String>()
    private fun stamp(part: UIMessagePart?) = (part?.metadata?.get("_codexBatch") as? JsonPrimitive)?.content

    fun resume(id: Uuid, parts: List<UIMessagePart>, text: String, model: Model): List<UIMessage>? {
        val end = stamp(parts.lastOrNull()) ?: return null
        if (end.isBlank() || parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text } != text) return null
        if (id != owner) { cuts.clear(); owner = id }
        cuts += end
        return expand(listOf(UIMessage(id = id, role = MessageRole.ASSISTANT, parts = parts, modelId = model.id)))
    }

    fun expand(messages: List<UIMessage>): List<UIMessage> {
        if (cuts.isEmpty()) return messages
        val seen = mutableSetOf<String>()
        return buildList {
            for (m in messages) {
                if (m.id != owner || m.role != MessageRole.ASSISTANT) { add(m); continue }
                val range = mutableListOf<UIMessagePart>()
                for ((i, part) in m.parts.withIndex()) {
                    val mark = stamp(part)
                    if (mark == null || mark !in cuts) { range += part; continue }
                    // Reuse completed, opaque reasoning / results only in their wire form.
                    when (part) {
                        is UIMessagePart.Text -> range += part
                        is UIMessagePart.Reasoning -> if (part.finishedAt != null &&
                            (part.metadata?.get("encrypted_content") as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true) range += part
                        is UIMessagePart.Tool -> if (part.isExecuted) range += part
                        is UIMessagePart.ServerTool -> if (part.isFinished) range += part
                        else -> range += part
                    }
                    if (stamp(m.parts.getOrNull(i + 1)) == mark || !seen.add(mark)) continue
                    if (range.isNotEmpty()) { add(m.copy(parts = range.toList())); range.clear() }
                    add(UIMessage.user(TRUNCATION_RESUME_INSTRUCTION).copy(isSynthetic = true))
                }
                if (range.isNotEmpty()) add(m.copy(parts = range))
            }
        }
    }
}

/**
 * Assistant/model custom Body entries are legacy-compatible by default, but can be
 * explicitly excluded per provider. Most providers support a given key, so the UI
 * asks for the (few) providers that must NOT receive it.
 */
internal fun scopedCustomBodies(
    assistantBodies: List<CustomBody>,
    modelBodies: List<CustomBody>,
    providerIds: Set<Uuid>,
): List<CustomBody> = buildList {
    addAll(assistantBodies.filter { body -> body.shouldSendToProvider(providerIds) })
    addAll(modelBodies.filter { body -> body.shouldSendToProvider(providerIds) })
}

private fun CustomBody.shouldSendToProvider(requestProviderIds: Set<Uuid>): Boolean {
    // Legacy whitelist from the first mod2 build (already migrated on settings load,
    // kept as a safety net for configs that were never re-saved).
    providerIds?.let { selected ->
        return selected.any(requestProviderIds::contains)
    }
    excludedProviderIds?.let { excluded ->
        return excluded.none(requestProviderIds::contains)
    }
    return true
}

private class StreamChunkHandlingException(cause: Throwable) : RuntimeException(cause)

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>
    ) : GenerationChunk
}

class GenerationLoop(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
) {
    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 256,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        /**
         * v248：单个工具返回的字符上限。
         *
         * ⚠️ **默认值必须保持上游那个常量原样，主对话绝对不许被改动。**
         * 用户明确要求：「主模型绝对不能乱动，不能做出任何限制」。主对话不传这个参数，
         * 因此长度上限与上游逐字节一致。
         *
         * 只有**子代理**会显式传值（它没有终端、拿不回被截掉的部分，而且跑的是廉价模型、
         * 结果只回一份摘要，多读一些不污染主对话）。子代理传的是设置里那个可调档位。
         *
         * v1017 纠正此处旧说明：原文写着「被截断时完整内容会存成文件，主对话有终端可以
         * grep 取回」—— 这句话在两种场景下是假的：没绑工作区时根本没有终端，
         * 远程 SSH 工作区里 `/tool_outputs/…` 这个路径压根不存在（文件在本机）。
         * 现在由下面的 toolOutputsReadable 按**工作区真实能力**判断，读不回来就不落盘、
         * 也不给路径（见 maybeTruncateToolOutput）。
         */
        toolOutputCharLimit: Int = MAX_TOOL_OUTPUT_CHARS,
        /**
         * v1017：超长工具输出「能不能被读回来」的判据（按工作区能力，不按工具名猜）。
         *
         * null = 沿用旧判断（看这轮工具有没有 workspace_shell），
         * 因此**圆桌 / 讨论群组 / 子代理 / 压缩 / 翻译一条都不变**；
         * 只有 ChatService 的主对话路径显式传，且值是
         * `capabilities().rootfs == true && shellStatus == READY` 两个条件同时成立 ——
         * 与工作区工具的装配闸门（createWorkspaceToolsIfReady）同一口径。
         * ⚠️ 少了 READY 半句就会重新造出死链：rootfs 装了但 shell 没就绪时，
         * 工具整批不装配，给了路径模型也没有终端去读（第一轮审查位抓的 P1）。
         * 与上面那个参数同一套「默认不生效、谁要谁显式打开」的隔离规矩（§4 禁区 #13）。
         */
        toolOutputsReadable: Boolean? = null,
        /**
         * v263：主对话「异常截断自动续跑」开关。
         *
         * ⚠️ 默认 0 = 关闭，所有调用方（圆桌 / 子代理 / 压缩 / 翻译等）行为与改前完全一致，
         * 与上面 toolOutputCharLimit 同一套「默认关、谁要谁显式打开」的隔离规矩。
         * **只有 ChatService 的主对话路径**显式传 settings.truncationAutoResumeMax。
         * 子代理不传：它自己已有一套截断续跑（AgentThreadManager），两套叠加会重复花钱。
         */
        truncationAutoResumeMax: Int = 0,
        /**
         * v288：续跑方式（仅 truncationAutoResumeMax > 0 时生效）。
         * CONTINUE = 回灌半截 + 发「继续」；REGENERATE = 原样重发同一请求、重来最后那一段。
         * 撞输出上限那条路强制走 CONTINUE（重新生成必然再撞同一上限）。
         * 默认 CONTINUE（原有行为）；只有主对话路径传 settings.resumeStrategy。
         */
        resumeStrategy: ResumeStrategy = ResumeStrategy.CONTINUE,
        /**
         * v270：重点标色插件（默认 false = 零注入）。
         *
         * 打开时在系统提示词**末尾**附加一段中性说明（界面支持红/黄/绿标注，可用可不用），
         * 关闭时模型全程不知道该功能存在 —— 用户原话：「只是提供给模型一个可额外使用的
         * 插件，而不是像提示词一样注入影响 ai 自身判断」。
         * 与 truncationAutoResumeMax 同一套隔离规矩：只有 ChatService 主对话路径显式传值，
         * 圆桌/子代理/压缩/翻译等其余路径不传，行为与改前逐字节一致。
         */
        highlightKeyPoints: Boolean = false,
        /**
         * v319：拼上下文时剥掉「AI 讨论群组期间产生的发言」里的工具调用与搜索结果。
         *
         * 用户口径（v319 原话）：「解散群聊后也是不把群聊里的搜索/调用工具上文带出去，
         * 只带方案和聊天记录」。做法是**只影响发给模型的那份请求，不删任何数据** ——
         * 群里的搜索记录仍然留在对话里、用户照样能回看，只是不再被当成主对话的亲身经历。
         *
         * 与 truncationAutoResumeMax / highlightKeyPoints 同一套隔离规矩：默认 false，
         * 只有 ChatService 主对话路径显式打开。群成员自己那条路（speakGroupTurn）**必须
         * 保持 false** —— 它要看得见自己刚搜到的东西，否则会重复搜、或忘了上一句的依据。
         */
        stripGroupToolParts: Boolean = false,
        useReplyBriefs: Boolean = false,
        /**
         * v321：「群讨论只保留发言正文」打开时一并剥掉群发言里的**思考过程**。
         *
         * 与 stripGroupToolParts 同一套隔离规矩：默认 false，只有 ChatService 主对话路径
         * 按全局设置显式传 true。工具与搜索结果那一路（v319）本来就无条件剥，两者分开传参
         * 是为了让「关着」时的行为与 v320 逐字节一致 —— 不许把两个条件合成一个布尔。
         */
        stripGroupReasoningParts: Boolean = false,
        /**
         * v1029：圆桌「讨论只保留发言正文」打开时，拼请求视图时剥掉圆桌页里的
         * 搜索、工具与思考 part。
         *
         * 与 stripGroupToolParts 同一套隔离规矩：默认 false，只有 ChatService 主对话
         * 路径按设置显式传 true。**必须做在 internalMessages 请求视图上**，绝不能裁
         * 传入的 messages —— 那份同时是生成回写基线，裁了会把对话记录永久改掉。
         */
        stripRoundTableToolParts: Boolean = false,
        /**
         * v1011：主对话「一个字都没有却正常收尾」不再装死。
         *
         * 起因（用户真机口径）：「claude兼容格式好像有问题，输出会被截断导致空回」
         * 「输出上限是无限，开启思考了，没有显示思考框，直接回复被截断了」。
         * 本地复现见 `ClaudeCompatTruncationProbeTest`：解析器一帧都没认出来时，上游给的是
         * HTTP 200 且**没有任何错误**，ChatService 把 cause=null 记成 COMPLETED，界面上连
         * 头像都不渲染（ChatMessage 那条 `isEmptyUIMessage()` 判断）—— 用户看到的就是
         * 「它没回过话、也没报错、续跑也不动」。
         *
         * 打开后：这一趟结束时如果这条助手消息**没有给出任何答复**，就抛一条带分类说明的错误
         * （思考吃满输出上限 / 只想不答 / 上游没给结束信号 / 被拒答 / 上下文超窗 / 上游返回空内容），
         * 并附上上游给的 stop_reason 原文，用户一眼能看出该调哪里。流式与非流式两条路都覆盖。
         *
         * 判据是 [hasVisibleAnswer]：正文 / 工具调用 / 服务端工具 / 图片媒体里只要有一样非空，
         * 就**绝不报错** —— 所以「只回工具调用」「只回图片」「等审批」「等用户回答（询问工具）」
         * 都不受影响。它与界面渲染用的 `isEmptyUIMessage()` 同源但**故意更严一档**：
         * 后者把「非空思考」也算作有内容（决定气泡画不画），而这里认为只有思考等于没回答。
         * ⚠️ 两个函数比的都是 outputTransforms **之前**那份 parts，别据此推断「变换器清空内容」
         * 也会被抓到 —— 不会。
         *
         * 与 truncationAutoResumeMax / highlightKeyPoints 同一套隔离规矩：默认 false，
         * **只有 ChatService 主对话路径显式传 true**，圆桌/子代理/群组/压缩/翻译不传，
         * 行为与改前逐字节一致。
         */
        reportEmptyReplyAsError: Boolean = false,
        agentCodexCache: me.rerere.ai.provider.CodexAgentCache? = null,
        onAgentStepEnd: ((String?, Boolean, Boolean, Boolean?, String?) -> Unit)? = null,
        /**
         * v1034：官方 3.2.0「一轮回复中途压缩上下文」的挂载点。
         *
         * ⚠️ 默认 `{ false }` —— 每次都不压，行为与 v1033 逐字节一致。
         * **只有主对话**在用户打开「自动压缩」开关时才传真正的判断函数；
         * 圆桌 / 子代理 / 群组 / 压缩 / 翻译一律不传（与 v248 工具上限、v263 续跑、
         * v1011 空回上报同一套隔离规矩：新能力默认关闭，谁要谁显式打开）。
         *
         * 调用时机：**一批工具全部执行完并写回消息之后、下一次请求模型之前**。
         * 返回 true = "上下文要爆了，先去压缩"，本次运行就此正常结束（不是失败、不报错、
         * 不计入续跑次数），由调用方压缩完再重新发起，继续这一轮。
         */
        pauseAfterTools: suspend (UIMessage) -> Boolean = { false },
        onExecutedBatch: ((List<UIMessagePart.Tool>) -> Unit)? = null,
        freshRetryAnswer: Boolean = false,
        validateApproval: (() -> Unit)? = null,
        abandonApproval: ((List<UIMessagePart.Tool>) -> Unit)? = null,
        // v323：显式给 flow 一个类型参数。Kotlin 2.4 的 K2 在推断这个超长 lambda 的
        // 公共父类型时会崩（Expected some types），显式标注可绕开，不改任何逻辑。
    ): Flow<GenerationChunk> = flow<GenerationChunk> {
        val owningProvider = model.findProvider(settings.providers, checkOverwrite = false)
            ?: error("Provider not found")
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)
        val requestProviderIds = setOf(owningProvider.id, provider.id)
        // v1090: keep the effective Web login for later tool steps of this same answer.
        val table = inputTransformers.filterIsInstance<RoundTableProgress>().singleOrNull()
        var replyWeb = (provider as? ProviderSetting.GeminiWeb)?.let { web ->
            table?.webLogin?.takeIf { it.id == web.id } ?: web
        }
        // v1093: independent run for every discussion participant, even with identical models.
        // Cache routing stays as before. Only ordinary conversation follow-ups share an idle socket.
        val transfer = (provider as? ProviderSetting.Codex)?.takeIf { it.incrementalTransfer || (it.uploadCompression && table != null) }
            ?.copy()?.apply {
                transferLane = when {
                    agentCodexCache != null -> "child:${agentCodexCache.threadId}"
                    useReplyBriefs && conversationId != null -> "chat:$conversationId"
                    else -> "run:${Uuid.random()}"
                }
            }
        // v1098: one ordinary Codex answer, never a child, another conversation or a different provider.
        val codexTrail = if (provider is ProviderSetting.Codex && useReplyBriefs && table == null && agentCodexCache == null)
            CodexResumeTrail() else null
        val trafficBatches = if (transfer?.incrementalTransfer == true && agentCodexCache == null &&
            inputTransformers.none { it is me.rerere.rikkahub.service.RoundTableBatches })
            me.rerere.rikkahub.service.RoundTableBatches() else null

        var messages: List<UIMessage> = messages

        for (stepIndex in 0 until maxSteps) {
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            // Check if we have tool calls ready to continue after user interaction.
            val separate = freshRetryAnswer && stepIndex == 0
            val pendingTools = messages.lastOrNull()?.takeUnless { separate }?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            // v1089: a stored web approval is not a grant to a different login or transport.
            if (pendingTools.isNotEmpty()) {
                val web = replyWeb
                val origin = if (useReplyBriefs && conversationId != null && web?.enableWebTools == true &&
                    me.rerere.rikkahub.data.gemini.webPickRoute(web, true, assistant.customHeaders + model.customHeaders) ==
                    me.rerere.rikkahub.data.gemini.webVideoRoute(web))
                    me.rerere.rikkahub.data.gemini.webToolOrigin(web, conversationId.toString()) else null
                check(messages.last().getTools().none { !it.isExecuted && it.webOrigin()?.let { was -> was != origin } == true }) {
                    "原来的 Gemini 网页账号或工具开关已变化，未在其他通道继续执行。"
                }
            }
            val monitor = if (useReplyBriefs) currentCoroutineContext()[ToolMonitor] else table?.monitor
            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                var stepRawFinish: String? = null
                var missingSentinel = false
                var nonStreamBody: Boolean? = null
                var agentProtocolIssue: String? = null
                // v1071: only ordinary ACP chat or the existing restricted child-tool list is executable.
                // The summary / title / background path never authorizes tools by having a list.
                val acpGrant = if (provider is ProviderSetting.AntigravityAcp &&
                    ((useReplyBriefs && conversationId != null) || onAgentStepEnd != null)) {
                    AcpGrant(tools, normalize = { part ->
                        maybeTruncateToolOutput(part.toolCallId, part.toolName, part.output,
                            toolOutputsReadable ?: tools.any { it.name == "workspace_shell" }, toolOutputCharLimit)
                    }, after = { part, message ->
                        onExecutedBatch?.invoke(listOf(part))
                        pauseAfterTools(message)
                    }, child = onAgentStepEnd != null,
                        defaultCwd = workspaceCwd, workspaceId = assistant.workspaceId?.toString())
                } else null
                generateInternal(
                    codexTrail = codexTrail,
                    freshRetryAnswer = separate,
                    onRawFinish = if (onAgentStepEnd == null) null else { reason, missing, body, issue ->
                        stepRawFinish = reason; missingSentinel = missing; nonStreamBody = body; agentProtocolIssue = issue
                    },
                    assistant = assistant,
                    settings = settings,
                    messages = messages,
                    onUpdateMessages = {
                        messages = it.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings
                        )
                        emit(
                            GenerationChunk.Messages(
                                messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings
                                )
                            )
                        )
                    },
                    transformers = if (trafficBatches == null) inputTransformers else inputTransformers + trafficBatches,
                    model = model,
                    providerImpl = providerImpl,
                    provider = replyWeb ?: transfer ?: provider,
                    webSwitched = { replyWeb = it; table?.webLogin = it },
                    tools = acpGrant ?: tools,
                    memories = memories ?: emptyList(),
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationId = conversationId,
                    agentCodexCache = agentCodexCache.takeIf { provider is ProviderSetting.Codex },
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    workspaceCwd = workspaceCwd,
                    requestProviderIds = requestProviderIds,
                    truncationAutoResumeMax = truncationAutoResumeMax,
                    resumeStrategy = resumeStrategy,
                    highlightKeyPoints = highlightKeyPoints,
                    stripGroupToolParts = stripGroupToolParts,
                    useReplyBriefs = useReplyBriefs,
                    stripGroupReasoningParts = stripGroupReasoningParts,
                    stripRoundTableToolParts = stripRoundTableToolParts,
                    reportEmptyReplyAsError = reportEmptyReplyAsError,
                )
                if (acpGrant?.paused == true) break
                messages = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                messages = messages.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                )
                messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                    finishedAt = Clock.System.now()
                        .toLocalDateTime(TimeZone.currentSystemDefault())
                )
                emit(GenerationChunk.Messages(messages))

                val toolCalls = messages.last().getTools().filter { !it.isExecuted }
                onAgentStepEnd?.invoke(stepRawFinish, toolCalls.isNotEmpty(), missingSentinel, nonStreamBody, agentProtocolIssue)
                // Only an observing agent can receive this signal. Do not execute a tool reconstructed from a broken step.
                if (agentProtocolIssue != null) break
                if (table != null && toolCalls.isNotEmpty()) {
                    val last = messages.last()
                    if (me.rerere.rikkahub.service.RoundTableFinishReason.isTruncated(last.finishReason) ||
                        (last.truncatedWithoutSentinel && last.finishReason.isNullOrBlank())) {
                        throw IllegalStateException("圆桌工具请求在确认前中断，未执行未完成的调用。")
                    }
                }
                if (toolCalls.isEmpty()) {
                    // no tool calls, break
                    break
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val waiting = toolCalls.map { tool ->
                    val toolDef = tools.find { it.name == tool.toolName }
                    when {
                        // Tool needs approval and state is Auto -> set to Pending
                        toolDef?.needsApproval(tool.inputAsJson()) == true &&
                            tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            tool.copy(approvalState = ToolApprovalState.Pending())
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // v1094: only newly pending calls, never questions or already exempt tools.
                val reviewable = if (monitor?.review == null) emptyList() else waiting.filterIndexed { i, item ->
                    item.isPending && toolCalls[i].approvalState is ToolApprovalState.Auto &&
                        item.toolName != "ask_user" && tools.firstOrNull { it.name == item.toolName }?.requiresUserInput == false &&
                        item.toolCallId.isNotBlank() && toolCalls.count { it.toolCallId == item.toolCallId } == 1
                }
                val decisions = if (reviewable.isEmpty()) waiting else {
                    val reviews = monitor?.review?.invoke(messages, tools, reviewable).orEmpty()
                    currentCoroutineContext().ensureActive()
                    waiting.map { item ->
                        val review = reviews[item.toolCallId]?.takeIf { item in reviewable }
                        when {
                            review == null -> item
                            review.approved -> item.copy(approvalState = ToolApprovalState.AutoApproved(review.reason))
                            else -> item.copy(approvalState = ToolApprovalState.Pending(review.reason))
                        }
                    }.also { batch -> hasPendingApproval = batch.any { it.isPending } }
                }
                val updatedTools = if (monitor != null && (hasPendingApproval || decisions.any {
                        it.approvalState is ToolApprovalState.AutoApproved
                    })) decisions.map { item ->
                    item.waitingForBatch(monitor.target(item.toolName), tools.any { it.name == item.toolName })
                } else decisions
                if (updatedTools != toolCalls) {
                    messages = messages.dropLast(1) + messages.last().replaceBatch(toolCalls, updatedTools)
                    emit(GenerationChunk.Messages(messages))
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    break
                }

                toolsToProcess = updatedTools
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                if (monitor == null) {
                    toolsToProcess = messages.last().getTools().filter { it.canResumeExecution }
                } else {
                    // v1082: old records can contain Auto siblings of an approved call too. Never
                    // assume a new policy or a different workspace was covered by the original tap.
                    val waiting = messages.last().getTools().filterNot { it.isExecuted }
                    val rechecked = waiting.map { call ->
                        val def = tools.firstOrNull { it.name == call.toolName }
                        val auto = call.approvalState as? ToolApprovalState.AutoApproved
                        if (auto != null && (!monitor.autoApprovalEnabled() || def?.requiresUserInput == true)) {
                            call.copy(approvalState = ToolApprovalState.Pending(auto.reason))
                        } else if (call.approvalState == ToolApprovalState.Auto && !call.changedTarget(monitor.target(call.toolName)) &&
                            (call.unboundMutation() || def?.needsApproval(call.inputAsJson()) == true)) {
                            call.copy(approvalState = ToolApprovalState.Pending())
                        } else call
                    }
                    if (rechecked.any { it.isPending }) {
                        validateApproval?.invoke()
                        // Every outstanding slot keeps the first known route, even when a policy
                        // change causes a second approval cycle for a different member of the batch.
                        val bound = rechecked.map { item ->
                            item.waitingForBatch(monitor.target(item.toolName), tools.any { it.name == item.toolName })
                        }
                        messages = messages.dropLast(1) + messages.last().replaceBatch(waiting,bound)
                        emit(GenerationChunk.Messages(messages))
                        break
                    }
                    toolsToProcess = waiting
                }
            }

            if (pendingTools.isNotEmpty() && useReplyBriefs) {
                val reader = inputTransformers.firstOrNull { it is ChatExportImages } as? ChatExportImages
                if (reader != null && toolsToProcess.any { it.toolName == reader.tool.name }) {
                    validateApproval?.invoke()
                    val effective = messages.forSmartRequest().replyRequestView(keepWorkingTail = true)
                        .expandNotices().limitedWithSummary(assistant.contextMessageLimit)
                    reader.prepareResumedBatch(toolsToProcess, effective)
                }
            }

            // Handle tools (execute approved tools, handle denied tools)
            val approvedBatch = stepIndex == 0 && pendingTools.isNotEmpty() && validateApproval != null
            // v1082: the producer runs on IO. Recheck each pending action and check the owner again
            // after the final action, outside runCatching. A stale approval must never run a new model.
            val executedTools = runToolBatch(
                messages.last(), toolsToProcess, monitor, toolOutputsReadable == true || table?.localReads == true,
                if (approvedBatch) validateApproval else null, abandonApproval,
            ) { tool, meter ->
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        error("Cannot execute a pending tool")
                    }

                    else -> {
                        // Auto or Approved - execute the tool
                        if (monitor != null && tool.changedTarget(monitor.target(tool.toolName))) {
                            tool.copy(output=listOf(UIMessagePart.Text(
                                """{"error":"工具或工作区已变化，本次操作未执行。"}"""
                            )))
                        } else runCatching {
                            val toolDef = tools.find { toolDef -> toolDef.name == tool.toolName }
                                ?: error("Tool ${tool.toolName} not found")
                            val args = runCatching {
                                json.parseToJsonElement(tool.input.ifBlank { "{}" })
                            }.getOrElse {
                                error("Invalid tool arguments JSON for ${tool.toolName}: ${it.message}")
                            }
                            Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: $args")
                            val result = toolDef.execute(args)
                            meter?.resultArrived()
                            // v1017：判据从「工具名里有没有 shell」换成「这个工作区到底能不能把
                            // /tool_outputs 里的文件读回来」。没传值时（圆桌/群/子代理）保持旧判据。
                            val canReadBackToolOutputs = toolOutputsReadable
                                ?: tools.any { it.name == "workspace_shell" }
                            tool.copy(
                                output = maybeTruncateToolOutput(
                                    tool.toolCallId,
                                    tool.toolName,
                                    if (monitor != null && result.isEmpty()) listOf(UIMessagePart.Text("{}")) else result,
                                    canReadBackToolOutputs,
                                    toolOutputCharLimit,
                                )
                            )
                        }.getOrElse {
                            // 取消必须向上传播，否则停止生成会被误报为工具执行错误
                            if (it is CancellationException) throw it
                            it.printStackTrace()
                            tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put(
                                                    "error",
                                                    JsonPrimitive(buildString {
                                                        append("[${it.javaClass.name}] ${it.message}")
                                                        append("\n${it.stackTraceToString()}")
                                                    })
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        }
                    }
                }
            }
            if (executedTools.isEmpty()) break
            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            messages = messages.dropLast(1) + lastMessage.replaceBatch(toolsToProcess, executedTools)
            table?.record(executedTools, messages.last())
            emit(
                GenerationChunk.Messages(
                    messages.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
                    )
                )
            )

            if (executedTools.any { it.isPending }) break
            // v1034：工具批次刚全部跑完、还没拿结果去请求下一次模型 —— 这是唯一安全的压缩点：
            // 工具都有结果了（不会留下无法续跑的工具调用），模型也还没往下写。
            // 钩子默认 { false }，用户没打开「自动压缩」时这一行不产生任何影响。
            trafficBatches?.record(executedTools)
            onExecutedBatch?.invoke(executedTools)
            if (messages.lastOrNull()?.let { pauseAfterTools(it) } == true) break
            if (table != null && stepIndex + 1 == maxSteps) {
                throw IllegalStateException("本段工具步骤已用完，结果已保留。")
            }
        }

    }.let { upstream ->
        if (inputTransformers.any { it is RoundTableProgress } ||
            (useReplyBriefs && agentCodexCache == null && model.findProvider(settings.providers) is ProviderSetting.Codex)) flow {
            // v1095: flowOn cancels its buffered output on failure. Drain confirmed steps first.
            var interrupted: Exception? = null
            emitAll(upstream.catch { cause ->
                if (cause is CancellationException || cause !is Exception) throw cause
                interrupted = cause
            }.flowOn(Dispatchers.IO))
            interrupted?.let { throw it }
        } else if (agentCodexCache == null) upstream.flowOn(Dispatchers.IO) else flow {
            // An upstream failure must not cancel buffered messages before the agent can persist its
            // checkpoint. Drain successful messages normally, then deliver the same interruption.
            var interrupted: CodexChildInterrupted? = null
            emitAll(upstream.catch { if (it is CodexChildInterrupted) interrupted=it else throw it }.flowOn(Dispatchers.IO))
            interrupted?.let { throw it }
        }
    }

    private suspend fun generateInternal(
        codexTrail: CodexResumeTrail?,
        onRawFinish: ((String?, Boolean, Boolean?, String?) -> Unit)? = null,
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        webSwitched: (ProviderSetting.GeminiWeb) -> Unit,
        tools: List<Tool>,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        requestProviderIds: Set<Uuid>,
        agentCodexCache: me.rerere.ai.provider.CodexAgentCache?,
        truncationAutoResumeMax: Int = 0,
        // v288：续跑方式（CONTINUE=发「继续」/ REGENERATE=重发同一请求重来最后一段）。
        // 默认 CONTINUE = 原有行为，主对话显式传参，其余路径不受影响。
        resumeStrategy: ResumeStrategy = ResumeStrategy.CONTINUE,
        /** v270：重点标色插件（见 generateText 处 KDoc；默认 false = 零注入） */
        highlightKeyPoints: Boolean = false,
        /** v319：见 generateText 处 KDoc（剥掉群组发言的工具部分，只影响请求、不改数据） */
        stripGroupToolParts: Boolean = false,
        useReplyBriefs: Boolean = false,
        /** v321：见 generateText 处 KDoc（「只保留发言正文」时连群发言的思考过程一起剥） */
        stripGroupReasoningParts: Boolean = false,
        /** v1029：见 generateText 处 KDoc（剥掉圆桌页的搜索/工具/思考，只影响请求） */
        stripRoundTableToolParts: Boolean = false,
        /** v1011：见 generateText 处 KDoc（主对话「零产出定格」不再装死；默认关） */
        reportEmptyReplyAsError: Boolean = false,
        freshRetryAnswer: Boolean = false,
    ) {
        // v1064: working state, resume bookkeeping and emitted messages always use the originals.
        // Project before expanding notices so a multi-segment reply gets exactly one summary.
        // v1078: an adjacent assistant belongs to history, not the retry. Keep its
        // content in the request; the empty output slot below is never sent to the model.
        val fresh = if (freshRetryAnswer) UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id) else null
        // v1079: when starting a separate answer the adjacent tail is a completed historical
        // reply. Only a real working tail must keep its executable tool state unchanged.
        val requestHistory = if (useReplyBriefs) {
            messages.forSmartRequest().replyRequestView(keepWorkingTail = fresh == null)
        } else messages
        val sentBriefKey = if (useReplyBriefs && (settings.autoPlanFor(assistant).let { it.enabled && it.localFirst } ||
                messages.any { it.replyBrief != null || it.briefReceiptKey != null || it.isSmartCard() })) {
            val selected = messages.forSmartRequest().limitContext(0)
            (if (fresh == null) selected else selected + fresh).boundReplyKey(me.rerere.rikkahub.service.BriefWindow(
                assistant.contextMessageLimit, stripGroupReasoningParts, stripRoundTableToolParts,
            ))
        } else null
        // v1067: only the ordinary Codex video path supplies this exact per-answer transformer.
        val videoSession = transformers.firstOrNull { it is me.rerere.rikkahub.data.codex.CodexVideoSession }
            as? me.rerere.rikkahub.data.codex.CodexVideoSession
        videoSession?.beforeWindow(requestHistory)
        val exportImages = transformers.firstOrNull { it is ChatExportImages } as? ChatExportImages
        exportImages?.beforeWindow(requestHistory)
        val table = transformers.filterIsInstance<RoundTableProgress>().singleOrNull()
        val preparedMessages = buildList {
            val system = buildString {
                val effectiveSystemPrompt =
                    if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                        conversationSystemPrompt
                    } else {
                        assistant.systemPrompt
                    }
                if (effectiveSystemPrompt.isNotBlank()) {
                    append(effectiveSystemPrompt)
                }

                // 记忆
                if (assistant.enableMemory) {
                    appendLine()
                    append(buildMemoryPrompt(memories = memories))
                }
                // 工具prompt
                tools.forEach { tool ->
                    // Its description belongs in tools only. Never add a blank prompt to a text-only window.
                    if (videoSession != null && tool === videoSession.tool) return@forEach
                    if (exportImages != null && tool === exportImages.tool) return@forEach
                    appendLine()
                    append(tool.systemPrompt(model, requestHistory))
                }
                // v270：重点标色插件 —— 只在主对话显式打开时附加这一段中性说明（默认 false，
                // 其余路径不传，行为与改前逐字节一致）。刻意放在系统提示词最末尾、
                // 刻意一句话说完：这是「告知有此工具」的插件说明，不是行为指令。
                if (highlightKeyPoints) {
                    appendLine()
                    append(HIGHLIGHT_KEY_POINTS_INJECTION)
                }
            }
            if (system.isNotBlank()) {
                add(UIMessage.system(prompt = system).copy(isSynthetic = true))
            }
            // v319：主对话专用 —— 把「群组期间产生的发言」里的工具调用与搜索结果摘掉再发请求，
            // 只留方案与对话文字。刻意做在「发给模型的请求视图」上，而不是去改 messages 本身：
            // 对话里的原始记录一个字都不动，用户照样能回看群里当时查了什么（用户选的是不删数据）。
            addAll(
                requestHistory
                    .let {
                        // v321：dropReasoning 只在「主对话那条路」上有意义（stripGroupToolParts
                        // 本身就是主对话专用），所以两者共用同一个 if，不另开分支。
                        if (stripGroupToolParts) {
                            it.withoutGroupChatToolParts(dropReasoning = stripGroupReasoningParts)
                        } else {
                            it
                        }
                    }
                    .let {
                        // v1029：圆桌「讨论只保留发言正文」——与群聊同一位置、同一隔离规矩，
                        // 只裁这份发给模型的请求视图；传入的 messages 与对话记录一个字不动。
                        if (stripRoundTableToolParts) {
                            it.withoutRoundTableToolParts()
                        } else {
                            it
                        }
                    }
                    // 官方 3.1.2：Notice 是运行时事件，发给模型前在所在位置拆成一条 user 消息；
                    // 只改请求视图，外层 messages/对话记录一个字不裁（与 v1029 同一位置纪律）。
                    .expandNotices()
                    .let { prepared ->
                        // v1079: discussions already projected their history before attribution.
                        // A smart/fork summary and protected words are one prefix, outside the recent
                        // message window. Do not switch on main-chat tools or agent bookkeeping.
                        val discussionPrefix = conversationId != null && onRawFinish == null && !useReplyBriefs &&
                            prepared.any { it.isSmartCompressionSummary || it.isForkSummary() }
                        if (table != null) table.window(prepared, assistant.contextMessageLimit)
                        else if (useReplyBriefs || discussionPrefix) prepared.limitedWithSummary(assistant.contextMessageLimit)
                        else prepared.limitContext(assistant.contextMessageLimit)
                    }
            )
        }.transforms(
            transformers = transformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            canReadDocuments = tools.any { it.name == me.rerere.rikkahub.data.ai.tools.READ_DOCUMENT_TOOL },
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
        )

        val internalMessages = codexTrail?.expand(preparedMessages) ?: preparedMessages
        var messages: List<UIMessage> = if (fresh == null) messages else messages + fresh
        // v1095: only the round table's own read-only list, not the primary chat grant.
        val tableWeb = table != null && provider is ProviderSetting.GeminiWeb && provider.enableWebTools && tools.isNotEmpty()
        val webVideoTurn = if ((useReplyBriefs || tableWeb) && conversationId != null && provider is ProviderSetting.GeminiWeb)
            me.rerere.rikkahub.data.gemini.WebVideoTurn().apply {
                onSwitch=webSwitched
                tableTools = tableWeb
                boundLogin = tableWeb && table?.hasTools() == true
            } else null
        val transferMeter = if ((provider is ProviderSetting.Codex && provider.incrementalTransfer) || webVideoTurn != null)
            me.rerere.ai.core.IncrementalMeter(messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.incrementalUsage)
        else null
        if (provider is ProviderSetting.Codex && provider.transferLane != null) provider.transferMeter = transferMeter
        webVideoTurn?.traffic = transferMeter
        fun List<UIMessage>.withTransfer(): List<UIMessage> {
            val row = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return this
            val count = transferMeter?.snapshot() ?: return this
            return if (row.incrementalUsage == count) this else dropLast(1) + row.copy(incrementalUsage = count)
        }
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = if (exportImages != null && !exportImages.hasImages()) {
                tools.filterNot { it === exportImages.tool || (videoSession != null && !videoSession.hasAvailableVideo() && it === videoSession.tool) }
            } else if (videoSession == null || videoSession.hasAvailableVideo()) tools
                else tools.filterNot { it === videoSession.tool },
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = scopedCustomBodies(
                assistantBodies = assistant.customBodies,
                modelBodies = model.customBodies,
                providerIds = requestProviderIds,
            ),
            // v306 合并上游 2.5.3：官方把无对话 id 的场合（后台生成、压缩等）也补一个随机
            // session id。主对话仍用真实 conversationId，行为不变。
            sessionId = (conversationId ?: Uuid.random()).toString(),
        ).withCodexAgentCache(agentCodexCache)
        // v297：「真实消耗」累计。工具循环每调用一次工具就重进一次本函数，所以基线取
        // 助手消息上已有的 cumulativeUsage（已含之前几步）；本次调用内的每一轮请求都往
        // roundsUsage 上加 —— 成功收尾的轮走 foldRoundUsage，异常中断的轮走 catch 里的
        // 只加计数器那条路（Claude/Gemini 中断前就已报过用量）。
        // 写入一律用「基线 + 本次累计」的绝对值覆盖，不写增量：任何一轮重算都得到同一总数，
        // 既不会重复计数，也不会因为「重新生成」丢掉半截而漏计。
        val entryCumulativeUsage = messages.lastOrNull()
            ?.takeIf { it.role == MessageRole.ASSISTANT }?.cumulativeUsage
        var roundsUsage: TokenUsage? = null
        // v303：时间与用量同一套账 —— 也按「基线 + 本次累计」的绝对值覆盖写入，
        // 工具轮、续跑轮、异常中断轮都算得进去，且任何一轮重算都得到同一总数。
        val entryResponseMs = messages.lastOrNull()
            ?.takeIf { it.role == MessageRole.ASSISTANT }?.cumulativeResponseMs ?: 0L
        val entryGenerationMs = messages.lastOrNull()
            ?.takeIf { it.role == MessageRole.ASSISTANT }?.cumulativeGenerationMs ?: 0L
        var roundsResponseMs = 0L
        var roundsGenerationMs = 0L
        // v304：请求次数账（按次计价用），与上面两本账同一套「基线 + 本次累计」的绝对值覆盖写法。
        // 「一轮」= 一次走完的模型请求（含工具轮与续跑轮）；服务商没报用量也算 ——
        // 按次计费的中转站是按请求次数扣钱的，跟有没有报 token 无关。
        val entryCumulativeRequestCount = messages.lastOrNull()
            ?.takeIf { it.role == MessageRole.ASSISTANT }?.cumulativeRequestCount ?: 0
        var roundsRequestCount = 0
        // v1017：官方步数与按次计价分开；普通网络重试仍预览同一步，不改计费账本。
        val previousStepMessage = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
        // v1061: append once per accounted request, never per streaming frame or per database refresh.
        val billingRequests = previousStepMessage?.knownBillingRequests().orEmpty().map { row ->
            if (row.modelId == null) row.copy(modelId = previousStepMessage?.modelId?.toString()) else row
        }.toMutableList()
        val billingModel = model.id.toString()
        // v1096: match physical transfers to this one receipt, not the UI step number.
        var transferStart = 0
        fun transfers(): List<String> = when {
            provider !is ProviderSetting.Codex -> emptyList()
            !provider.incrementalTransfer -> listOf("N")
            else -> transferMeter?.since(transferStart).orEmpty()
        }
        var trace: CodexInputTrace? = null
        fun nextRequestParams(): TextGenerationParams {
            if (codexTrail == null) return params
            val next = CodexInputTrace()
            trace = next
            return params.copy().also { it.codexInputTrace = next }
        }
        fun hasSubmission(usage: TokenUsage?): Boolean = usage != null || trace?.submitted == true ||
            transferMeter?.since(transferStart)?.isNotEmpty() == true
        fun receipt(usage: TokenUsage?): BillingRequest {
            val row = BillingRequest.from(usage, billingModel)
            if (provider !is ProviderSetting.Codex) return row
            return row.copy(cacheReported = usage?.cacheReported ?: false, transfers = transfers(),
                contextEvidence = trace?.snapshot())
        }
        // Interrupted attempts must survive even if the retry budget ends here. Never
        // publish an unexecuted action or a previous attempt's cache reading as current.
        suspend fun publishFailedCodex(base: List<UIMessage>, usage: TokenUsage?) {
            val last = base.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return
            val next = last.copy(
                cumulativeRequestCount = entryCumulativeRequestCount + roundsRequestCount,
                cumulativeUsage = roundsUsage?.let { entryCumulativeUsage.accumulate(it) } ?: last.cumulativeUsage,
                billingRequests = billingRequests.toList(),
                incrementalUsage = transferMeter?.snapshot() ?: last.incrementalUsage,
                usage = usage ?: last.usage?.copy(cachedTokens = 0, cacheReported = false),
            )
            onUpdateMessages(base.dropLast(1) + next)
        }
        val stepStats = GenerationStepStats(
            previousStepMessage?.stepCount,
            previousStepMessage?.cumulativeRequestCount,
        )
        // 至少有一轮量到过「首字→写完」，才写 cumulativeGenerationMs；
        // 整趟都没量到（非流式）时保持 null，界面就只显示响应速度那一格。
        var generationMeasured = false

        /**
         * 把本轮服务商报出的用量计入这条回答的 cumulativeUsage。
         *
         * 服务商这一轮压根没报用量（round 为 null）时**什么都不做** —— 宁可不加，
         * 也不把上一轮的数重复计入。写法照 v269 续跑次数记账那套：改完立刻 onUpdateMessages，
         * 否则 break 出循环后这次写入不会落库。
         */
        suspend fun foldRoundUsage(round: TokenUsage?, timing: RoundTiming? = null) {
            val completedStepCount = stepStats.complete()
            // v304：本函数被调用 = 这一轮模型请求走完了 → 请求次数 +1（本轮没报用量也照样算）
            roundsRequestCount += 1
            billingRequests.add(receipt(round))
            if (round != null) {
                roundsUsage = roundsUsage.accumulate(round)
            }
            timing?.let { t ->
                roundsResponseMs += t.responseMs
                t.generationMs?.let { ms ->
                    generationMeasured = true
                    roundsGenerationMs += ms
                }
            }
            // v304：请求次数与 token 用量**解耦** —— 按次计费的中转站可能整趟都不报用量，
            // 那种情况下这一趟的请求次数同样必须落库，否则「按次价格 × 请求次数」会算成 0 元
            //（这正是本功能要覆盖的场景；审查位抓到的必修项）。
            val total = roundsUsage
            if (total == null && roundsRequestCount <= 0) return
            val idx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (idx < 0) return
            val totalGenerationMs = if (generationMeasured || entryGenerationMs > 0L) {
                entryGenerationMs + roundsGenerationMs
            } else {
                null
            }
            messages = messages.toMutableList().also { list ->
                list[idx] = list[idx].copy(
                    // total 为 null（这一趟服务商一直没报用量）时**保留消息上已有的值**：
                    // 绝不能写成 0 或空，那会把之前几步真实消耗的账抹掉。
                    cumulativeUsage = if (total != null) {
                        entryCumulativeUsage.accumulate(total)
                    } else {
                        list[idx].cumulativeUsage
                    },
                    cumulativeResponseMs = entryResponseMs + roundsResponseMs,
                    cumulativeGenerationMs = totalGenerationMs,
                    cumulativeRequestCount = entryCumulativeRequestCount + roundsRequestCount,
                    billingRequests = billingRequests.toList(),
                    // When the complete receipt is absent the last known context size remains useful,
                    // but the previous request's cached count must not be reported for this one.
                    usage = if (round == null && provider is ProviderSetting.Codex)
                        list[idx].usage?.copy(cachedTokens = 0, cacheReported = false) else list[idx].usage,
                    incrementalUsage = transferMeter?.snapshot() ?: list[idx].incrementalUsage,
                    stepCount = completedStepCount,
                    briefReceiptKey = if (round != null && round.promptTokens > 0) sentBriefKey else null,
                    replyBrief = if (useReplyBriefs) null else list[idx].replyBrief,
                )
            }
            onUpdateMessages(messages)
        }

        try {
            val acp = params.tools as? AcpGrant
            // v1095: Codex consumes a stream even when the user wants whole-message display.
            // Keep display mode, but own the partial right here instead of losing it in generateText.
            val collectTableCodex = !stream && table != null && provider is ProviderSetting.Codex
            if (stream || acp != null || collectTableCodex) {
                // 每次重试都从本次模型调用开始前的消息快照重新合并，避免将重试响应
                // 追加到已经展示的半截回复后面。预先创建助手消息可让所有尝试复用同一 ID，
                // ChatService 因而会覆盖当前分支，而不是创建新的候选消息。
                var responseBaseMessages =
                    if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                        messages
                    } else {
                        messages + UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = emptyList(),
                            modelId = model.id,
                        )
                    }
                // v270：续跑次数记累计账。truncatedResumeCount 每次生成从 0 起算，
                // 而同一条消息可能被「重新生成 / 掉线后重跑」再次送进生成 —— 上一轮已
                // 记进消息的次数若被本轮数字直接覆盖，界面就会出现「续跑 2 次」掉一次线
                // 后倒退成「续跑 1 次」的怪事（用户真机实锤）。开始时把消息已有次数抄作
                // 基线，之后每次写入一律用 基线 + 本轮次数，只增不减。
                val baselineResumeCount = responseBaseMessages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }?.resumeCount ?: 0
                var retryCount = 0
                // v263：主对话「异常截断自动续跑」。流正常收尾但结束原因是「输出长度上限被掐断」
                // （finishReason 含 length/max_tokens 等）时，把半截回答回灌给模型让它接着写。
                // 次数上限来自设置 truncationAutoResumeMax（0 = 关闭）。只认 isTruncated：
                // 以工具调用收尾在主对话是合法中间态（外层工具循环会接着跑），与子代理语义不同，
                // 不用 isUnfinished。非流式路径不续跑（主对话默认流式输出）。
                var truncatedResumeCount = 0
                // v268：去重保险——续跑轮开始前的正文与 parts 数量快照
                var preResumeText: String? = null
                var preResumePartCount: Int? = null
                // 本轮发给 Provider 的消息。续跑时在末尾追加「半截回答 + 接尾指令」；
                // 断网重试则复用同一份输入整请求重放（与 responseBaseMessages 的快照语义对应）。
                var providerInput = internalMessages
                // v289：记录本次请求开始时助手消息已有的 parts；续跑只回灌之后新生成的文字，
                // 跨工具步骤时不再把旧回答重复塞给模型。
                val requestStartPartCount = responseBaseMessages.lastOrNull()
                    ?.takeIf { it.role == MessageRole.ASSISTANT }?.parts?.size ?: 0

                while (true) {
                    onRawFinish?.invoke(null, false, null, null)
                    var lastAgentFinish: me.rerere.ai.ui.StreamChunk.Finish? = null
                    val attemptStartParts = responseBaseMessages.lastOrNull()?.parts?.size ?: 0
                    transferStart = transferMeter?.position() ?: 0
                    val streamChunkHandler = StreamChunkHandler(model)
                    var attemptMessages = responseBaseMessages
                    val requestCountAtStart = roundsRequestCount
                    try {
                        webVideoTurn?.apply {
                            continuing = providerInput !== internalMessages
                            resumeBase = if (continuing) internalMessages else null
                            reconcile = null
                        }
                        providerImpl.streamText(
                            providerSetting = provider,
                            // v1088: the non-serializable wrapper is only used for the web channel's own picks.
                            messages = me.rerere.rikkahub.data.gemini.webChatInput(providerInput, provider, webVideoTurn != null, webVideoTurn, responseBaseMessages.last().id),
                            params = nextRequestParams()
                        ).collect { chunk ->
                            try {
                                // v263：网络重试或截断续跑的提示，收到新内容后即消失
                                if (retryCount > 0 || truncatedResumeCount > 0) {
                                    processingStatus.value = null
                                }
                                if (onRawFinish != null && chunk is me.rerere.ai.ui.StreamChunk.Finish) lastAgentFinish = chunk
                                val completed = acp?.resultOf(chunk)
                                if (completed == null) {
                                    attemptMessages = streamChunkHandler.handle(attemptMessages, chunk)
                                } else {
                                    // The local MCP server has executed this exactly once. Do not put
                                    // its output on the wire or through the normal unexecuted-tool queue.
                                    val last = attemptMessages.last()
                                    attemptMessages = if (last.role == MessageRole.ASSISTANT) {
                                        attemptMessages.dropLast(1) + last.copy(parts = last.parts + completed)
                                    } else attemptMessages + UIMessage(role = MessageRole.ASSISTANT,
                                        modelId = model.id, parts = listOf(completed))
                                }
                                // v1017：与官方一致，生成中就显示当前步骤；分片和同一步重试不累加。
                                val previewIndex = attemptMessages.lastIndex
                                if (previewIndex >= 0 && attemptMessages[previewIndex].role == MessageRole.ASSISTANT) {
                                    attemptMessages = attemptMessages.toMutableList().also { list ->
                                        list[previewIndex] = list[previewIndex].copy(stepCount = stepStats.preview())
                                    }
                                }
                                // v1061: the already visible response carries the last reported bill even if EOF
                                // never arrives. Only the emitted copy gets this preview; fold uses the original.
                                if (collectTableCodex) table?.hiddenChunk(attemptMessages.withTransfer().last())
                                else onUpdateMessages(attemptMessages.withTransfer().withReportedBill(
                                    entryCumulativeUsage, roundsUsage, entryCumulativeRequestCount + roundsRequestCount,
                                    billingRequests, streamChunkHandler.reportedUsage, billingModel, transfers(),
                                ))
                                if (completed != null) {
                                    // A committed local effect is not part of the text that may be discarded.
                                    // Promote only the finished tool (including its file card) to the retry base.
                                    val stable = responseBaseMessages.last()
                                    if (stable.getTools().none { it.toolCallId == completed.toolCallId }) {
                                        responseBaseMessages = responseBaseMessages.dropLast(1) +
                                            stable.copy(parts = stable.parts + completed)
                                    }
                                    acp.acknowledge(completed, attemptMessages.last())
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Throwable) {
                                // 下游消息转换或 UI 更新失败不属于网络故障，不能重放模型请求。
                                throw StreamChunkHandlingException(error)
                            }
                        }
                        onRawFinish?.invoke(lastAgentFinish?.finishReason, lastAgentFinish?.terminatedWithoutSentinel ?: true,
                            agentStreamStepBody(attemptMessages, attemptStartParts), lastAgentFinish?.agentInteractionIssue)
                        messages = attemptMessages
                        // v297：本轮服务商报的用量计入「真实消耗」（本轮没报用量则不动这本账）
                        foldRoundUsage(streamChunkHandler.reportedUsage, streamChunkHandler.roundTiming)
                        // v263：续跑轮新增的文字是新的 Text part，先把相邻 Text 合并，
                        // 接缝处才不会在界面上显示成两个段落。
                        val assistantIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
                        if (assistantIndex >= 0 && truncatedResumeCount > 0) {
                            // v268：先做程序级去重——模型不遵守「继续」语义重新开头时，
                            // 剪掉本轮新增内容里逐字复述旧内容的部分
                            val dedupedMsg = messages[assistantIndex]
                                .stripResumeRoundDuplication(preResumeText, preResumePartCount)
                            if (dedupedMsg !== messages[assistantIndex]) {
                                messages = messages.toMutableList().also { it[assistantIndex] = dedupedMsg }
                            }
                            messages = messages.toMutableList().apply {
                                this[assistantIndex] = this[assistantIndex].mergeAdjacentTextParts()
                                    // v269：把累计续跑次数写进助手消息 —— 随 onUpdateMessages 落库，
                                    // 重开 App 后消息下方仍显示「续跑 N 次」。
                                    // v270：改为 基线 + 本轮 —— 同一条消息被重跑时上一轮已记的
                                    // 次数不被清零，数字只增不减（修复「2 次掉线后变回 1 次」）。
                                    .copy(resumeCount = baselineResumeCount + truncatedResumeCount)
                            }
                            onUpdateMessages(messages)
                        }
                        if (assistantIndex >= 0 && webVideoTurn?.continuing == true) {
                            webVideoTurn.reconcile?.invoke(messages[assistantIndex])
                            webVideoTurn.reconcile = null
                        }
                        // v263：本轮流正常收尾，检查是否「没写完就被掐断」。是且还有额度 → 续跑。
                        val lastAssistant = messages.getOrNull(assistantIndex)
                        val partialText = lastAssistant
                            ?.textSincePartCount(requestStartPartCount)
                            .orEmpty()
                        val maxTruncationResumes = truncationAutoResumeMax.coerceIn(0, 99)
                        // v269：无声截断 —— 上游把流关了，却既没发协议终止信号
                        // （[DONE] / message_stop / response.completed），也没给任何结束原因。
                        // Claude 的终止信号 message_stop 单独排在正文之后，正文中途断线必然漏掉它，
                        // 而此时 stop_reason 也还没到，两个条件同时成立，命中精准。
                        //
                        // 两个条件必须「同时」满足，缺一不可：
                        // · 只看 truncatedWithoutSentinel —— Gemini 的 SSE 不发终止信号、正常收尾
                        //   也是这个形态，会把它每次回答都误判成截断，白烧一次请求；
                        // · 中转站省掉 [DONE] 但给了 finish_reason=stop 时内容通常是完整的，
                        //   有结束原因就不算无声截断。
                        val silentlyTruncated = lastAssistant?.truncatedWithoutSentinel == true &&
                            lastAssistant.finishReason.isNullOrBlank()
                        // v269：策略拦截（内容审核 / 安全 / 拒答）续写也会被再次拦下，不续。
                        val blockedByPolicy =
                            AgentFinishReason.isBlockedByPolicy(lastAssistant?.finishReason)
                        // v295：本轮零输出检测 —— 正文与工具调用都没有新增（思考不算产出）。
                        // 商汤 deepseek-v4-pro 真机实锤：模型思考 250 秒后正文为空、也没再调
                        // 工具，外层「无待执行工具=说完」的判定直接收工定格，用户看到
                        // 「输出完了但一个字没有」。这里把空正文接进续跑通道：发「继续」
                        // 催模型把话说完（partialText 为空时构造器不拼空 assistant 消息）。
                        val noToolThisRound = lastAssistant?.parts
                            ?.drop(requestStartPartCount)
                            ?.none { it is UIMessagePart.Tool } ?: true
                        val emptyThisRound = partialText.isBlank() && noToolThisRound
                        if (table != null && lastAssistant != null && !blockedByPolicy &&
                            lastAssistant.parts.drop(requestStartPartCount).none { it.hasTableOutput() } &&
                            (lastAssistant.getTools().any { it.isExecuted } || table.hasTools())) {
                            throw IllegalStateException("圆桌工具已返回结果，但本步没有收到答复。")
                        }
                        if (
                            // v272：预算按「基线+本轮」累计判定 —— 同一消息跨次生成的
                            // 续跑总次数封顶在设置值，与弹窗、底部统计同口径
                            baselineResumeCount + truncatedResumeCount < maxTruncationResumes &&
                            !blockedByPolicy &&
                            (
                                AgentFinishReason.isTruncated(lastAssistant?.finishReason) ||
                                    silentlyTruncated ||
                                    emptyThisRound
                                ) &&
                            (partialText.isNotBlank() || emptyThisRound)
                        ) {
                            // v289：只有确定要续跑时才移除本次新增且未执行的工具调用；
                            // 正常完成的工具调用必须原样保留并交给外层执行。
                            if (assistantIndex >= 0) {
                                val currentAssistant = messages[assistantIndex]
                                val cleanedAssistant = currentAssistant
                                    .removeNewUnexecutedToolsAfter(requestStartPartCount)
                                if (cleanedAssistant !== currentAssistant) {
                                    messages = messages.toMutableList().also {
                                        it[assistantIndex] = cleanedAssistant
                                    }
                                    onUpdateMessages(messages)
                                }
                            }
                            val resumeAssistant = messages.getOrNull(assistantIndex)
                            val resumePartialText = resumeAssistant
                                ?.textSincePartCount(requestStartPartCount)
                                .orEmpty()
                            truncatedResumeCount++
                            // v272：续跑发生瞬间就写账。只靠「本轮最终正常收尾」那次写入的话，
                            // 最后一次续跑若以异常/停止收场，这笔账就永远丢了（真机实锤：
                            // 底部停在「续跑 2 次」不再涨）。弹窗同时改报累计值（基线+本轮），
                            // 不再出现「已续跑 2 次又弹 1/99」的观感错位。
                            if (assistantIndex >= 0) {
                                messages = messages.toMutableList().also { list ->
                                    list[assistantIndex] = list[assistantIndex].copy(
                                        resumeCount = baselineResumeCount + truncatedResumeCount
                                    )
                                }
                                onUpdateMessages(messages)
                            }
                            processingStatus.value = context.getString(
                                R.string.chat_generation_truncation_resuming,
                                baselineResumeCount + truncatedResumeCount,
                                maxTruncationResumes,
                            )
                            Log.w(
                                TAG,
                                "Response truncated (finishReason=${lastAssistant?.finishReason}, " +
                                    "silentlyTruncated=$silentlyTruncated), " +
                                    "auto continuing ($truncatedResumeCount/$maxTruncationResumes)",
                            )
                            // v263：续跑是一趟全新的模型请求，网络重试预算重新计满，
                            // 不与上一轮共享（否则连续续跑时后面几轮可能一次断网就放弃）。
                            // v305：这里重新计满的额度就是 maxRetries（跟随续写次数滑条）。
                            retryCount = 0
                            // v288：撞输出上限这条路强制走「继续」——「重新生成」必然再撞
                            // 同一个上限，是必然失败而不是取舍，所以不看用户选的 resumeStrategy。
                            // 下一轮请求输入 = 原始输入 + 截至目前的完整半截回答 + 「继续」。
                            // 每轮都从 internalMessages 重建，不累加 —— 连续多轮被掐断时，
                            // 半截内容才不会在前几轮的输入里重复出现。这两条只进请求、
                            // 不进展示列表，因此不会落库。
                            acp?.regenerateThisAttempt = false
                            providerInput = buildResumeProviderInput(
                                internalMessages = internalMessages,
                                partialText = resumePartialText,
                                sourceParts = resumeAssistant?.parts.orEmpty().drop(requestStartPartCount),
                                model = model,
                                trail = codexTrail, answerId = resumeAssistant?.id,
                            )
                            // 展示基线推进到当前半截回答：新一轮增量会追加进同一条助手消息
                            //（StreamChunkHandler 对末尾助手消息做追加），界面不会多出一页；
                            // 续跑途中若再遇断网，网络重试也从这份基线整请求重放。
                            responseBaseMessages = messages
                            // v268：去重快照（本轮已写的正文与 parts 数量）
                            preResumeText = resumeAssistant?.concatTextParts()
                            preResumePartCount = resumeAssistant?.parts?.size
                            continue
                        }
                        // v1011：走到这里说明「不再续跑了」。如果这一趟**没有给出任何答复**
                        //（正文 / 工具 / 图片全无；**只有思考、没有正文也算没答复** —— 用户原话是
                        // 「没有显示思考框，直接回复被截断了」），旧代码直接 break：ChatService
                        // 因为 cause=null 记成 COMPLETED、不弹错，界面上要么一片空白，要么只挂着
                        // 一排操作按钮（ChatMessage 对最后一条消息恒显示按钮）。
                        // 现在抛一条分类清楚的说明，并把上游给的 stop_reason 原文一并带上。
                        // 仅主对话显式打开时生效（默认关，其余路径逐字节不变）。
                        if (reportEmptyReplyAsError) {
                            // 用户点「停止」的那一瞬间不能被这条守卫变成假报错（审查位 P2）：
                            // 取消信号必须原样上抛，走 CANCELLED 而不是 FAILED。
                            currentCoroutineContext().ensureActive()
                            val silentMessage = messages.getOrNull(assistantIndex)
                            val kind = classifyEmptyReply(
                                parts = silentMessage?.parts.orEmpty(),
                                finishReason = silentMessage?.finishReason,
                                truncatedWithoutSentinel =
                                    silentMessage?.truncatedWithoutSentinel == true,
                            )
                            if (kind != null) {
                                // ⚠️ 这里**刻意不去摘掉**那条空助手消息。我本来写了 removeAt +
                                // onUpdateMessages 想避免「空气泡 + 一排按钮」，但审查位抓到那是
                                // 无效代码：Conversation.updateCurrentMessages 只按新列表的下标
                                // 覆盖前缀节点，**从不裁剪多出来的尾部节点**，摘了等于没摘。
                                // 真要治得改节点裁剪或让 ChatMessage 的 showActions 也让路给
                                // isEmptyUIMessage —— 那属于界面改造，超出本轮四项范围，
                                // 记进任务板待办。当前表现：报错卡正常显示，底下可能多一条空行。
                                throw EmptyReplyException(kind, emptyReplyMessage(kind, silentMessage?.finishReason))
                            }
                        }
                        break
                    } catch (error: Throwable) {
                        if (error is AcpPaused && acp?.paused == true) return
                        if (error is StreamChunkHandlingException) {
                            throw error.cause ?: error
                        }
                        // v1011：「零产出说明」不是异常中断，绝不能被下面的续跑机制吃掉。
                        // v1012 修正：v1011 那版是「一律直接上抛」，把用户要的「只要是报错就
                        // 续跑」也一起挡了（真机表现：弹一句看不懂的 refusal 就死）。现在按
                        // 「重发这一趟要不要再收一次钱」分档，判据与依据见 isWorthResending。
                        if (error is EmptyReplyException && !error.kind.isWorthResending) throw error
                        // v264：用户主动停止必须原样上抛，绝不能被当成「异常中断」自动续跑。
                        // 取消信号本身也原样上抛（协程未取消却收到取消信号的罕见竞态不续跑）。
                        if (error is CancellationException) throw error
                        currentCoroutineContext().ensureActive()
                        if (collectTableCodex && roundsRequestCount == requestCountAtStart &&
                            attemptMessages.last().parts.drop(requestStartPartCount).any { it.hasTableOutput() }) {
                            onUpdateMessages(attemptMessages.withTransfer().withReportedBill(
                                entryCumulativeUsage, roundsUsage, entryCumulativeRequestCount + roundsRequestCount,
                                billingRequests, streamChunkHandler.reportedUsage, billingModel, transfers(),
                            ))
                        }
                        // v297：这一轮虽然断了，但服务商可能**已经报过用量** —— Claude 在
                        // message_start 就报 input_tokens、Gemini 每个分片都带 usageMetadata。
                        // 不在中断路径上记账，注释与界面文案承诺的「中断/重跑的轮也已计入」就是假的
                        // （审查位抓到）。这里只加进本轮计数器 roundsUsage，**不在此处写消息落库**：
                        // 中断时 messages 还是上一轮的旧快照，此刻 onUpdateMessages 会把界面上
                        // 已显示的半截内容回退掉（v289 铁律区）。下一次成功收尾的轮会用
                        // 「基线 + roundsUsage」的绝对值把它一并写进去。用户主动取消在上面已上抛。
                        // v1061: a post-finish empty-reply error can enter this handler after accounting.
                        // Keep the original retry/stop decisions; never charge the same attempt twice.
                        trace?.let { receipt ->
                            val last = attemptMessages.last()
                            val reconciled = receipt.reconcile(last.parts)
                            if (reconciled !== last.parts) attemptMessages = attemptMessages.dropLast(1) + last.copy(parts = reconciled)
                        }
                        val failedUsage = streamChunkHandler.reportedUsage ?: trace?.failureUsage
                        if (roundsRequestCount == requestCountAtStart && (codexTrail == null || hasSubmission(failedUsage))) {
                            failedUsage?.let { roundsUsage = roundsUsage.accumulate(it) }
                            // v304：中断的那一轮也算发出去过一次请求（按次计费的中转站照收）
                            roundsRequestCount += 1
                            billingRequests.add(receipt(failedUsage))
                            if (codexTrail != null) {
                                val last = attemptMessages.last().removeNewUnexecutedToolsAfter(requestStartPartCount)
                                publishFailedCodex(attemptMessages.dropLast(1) + last, failedUsage)
                            }
                        }
                        // v303：中断轮的时间同样只进计数器、**不在此处写消息**（理由同上：
                        // 此刻 messages 还是上一轮的旧快照，写库会把界面上已显示的半截内容回退掉）。
                        // 下一次成功收尾的轮会用「基线 + 累计」把它一并写进去。
                        val interruptedTiming = streamChunkHandler.roundTiming
                        roundsResponseMs += interruptedTiming.responseMs
                        interruptedTiming.generationMs?.let { ms ->
                            generationMeasured = true
                            roundsGenerationMs += ms
                        }
                        // v264：异常中断自动续跑 —— 流中途断掉（连接断 / 服务商临时故障）且已经
                        // 写出一部分内容时，不丢弃已写内容，从断点接着写。与长度上限截断
                        // （v263）同一条续跑通道、共用同一个次数设置。
                        // v292（用户拍板「全拆黑名单」）：不再按错误分类过滤——除上面的取消
                        // 保护外，任何服务商报错（含密钥错/余额类）都按中断续跑处理，
                        // 烧到次数用尽为止；原始错误文案始终展示给用户。
                        // v1095: the seat coordinator owns continuations. Never silently replay an
                        // already visible partial from responseBaseMessages, losing its new text.
                        if (table != null && (table.hasTools() || table.hasPrior ||
                                attemptMessages.lastOrNull()?.parts?.any { it.hasTableOutput() } == true)) {
                            if (provider is ProviderSetting.Codex && transfers().isNotEmpty()) {
                                val attempt = attemptMessages.withTransfer()
                                val current = attempt.last()
                                val settled = current.removeNewUnexecutedToolsAfter(requestStartPartCount).copy(
                                    billingRequests = billingRequests.toList(),
                                    cumulativeRequestCount = entryCumulativeRequestCount + roundsRequestCount,
                                    cumulativeUsage = roundsUsage?.let { entryCumulativeUsage.accumulate(it) } ?: current.cumulativeUsage,
                                    usage = if (streamChunkHandler.reportedUsage == null)
                                        current.usage?.copy(cachedTokens = 0, cacheReported = false) else current.usage,
                                )
                                onUpdateMessages(attempt.dropLast(1) + settled)
                            }
                            throw error
                        }
                        val interruptedMaxResumes = truncationAutoResumeMax.coerceIn(0, 99)
                        val interruptedMessage = attemptMessages.lastOrNull {
                            it.role == MessageRole.ASSISTANT
                        }
                        val interruptedPartial = interruptedMessage
                            ?.textSincePartCount(requestStartPartCount)
                            .orEmpty()
                        // v288：本轮按哪种方式接回来，下面状态提示、日志、分支三处共用这一个判断
                        val regenerating = resumeStrategy == ResumeStrategy.REGENERATE
                        // v1098: the provider may have already executed a call even though this
                        // attempt has no prose, or regeneration discards its partial prose. Never
                        // replay that step against the pre-operation baseline. Preserve only new
                        // completed outputs. Existing retry limits and user cancellation still apply.
                        if (codexTrail != null && (interruptedPartial.isBlank() || regenerating ||
                                baselineResumeCount + truncatedResumeCount >= interruptedMaxResumes)) {
                            val completed = trace?.completedWork(interruptedMessage?.parts?.drop(attemptStartParts).orEmpty()).orEmpty()
                            if (completed.isNotEmpty()) {
                                val base = responseBaseMessages.last()
                                responseBaseMessages = responseBaseMessages.dropLast(1) + base.copy(parts = base.parts + completed)
                                providerInput = providerInput + base.copy(parts = completed)
                            }
                        }
                        if (
                            // v272：预算按「基线+本轮」累计判定（与截断路径同口径）
                            baselineResumeCount + truncatedResumeCount < interruptedMaxResumes &&
                            // v292：不再排除任何错误分类（全拆黑名单，见上方注释）
                            interruptedPartial.isNotBlank()
                        ) {
                            truncatedResumeCount++
                            acp?.regenerateThisAttempt = regenerating
                            processingStatus.value = context.getString(
                                if (regenerating) {
                                    R.string.chat_generation_interrupted_regenerating
                                } else {
                                    R.string.chat_generation_interrupted_resuming
                                },
                                baselineResumeCount + truncatedResumeCount,
                                interruptedMaxResumes,
                                formatResumeError(error),
                            )
                            Log.w(
                                TAG,
                                "Stream interrupted (${error.javaClass.simpleName}: ${error.message}), " +
                                    (
                                        if (regenerating) "regenerating last output"
                                        else "resuming from partial output"
                                        ) +
                                    " ($truncatedResumeCount/$interruptedMaxResumes)",
                                error,
                            )
                            if (regenerating) {
                                // v288 方式 2「重新生成最后一次输出」。照官方 awaitNetworkRetryOrThrow
                                // 的整请求重放语义：providerInput 一个字不改（还是产生这半截的那个
                                // 请求），展示基线也不推进 —— 循环开头 attemptMessages =
                                // responseBaseMessages 就会把写坏的半截丢掉，只重来最后那一段，
                                // 前面已完成的内容（含之前几轮「继续」的成果）不受影响。
                                //
                                // v272 的「续跑发生瞬间就记账」在这条路上必须记到**基线**那份消息上：
                                // 记到即将被丢弃的半截上等于没记（真机表现就是「续跑 N 次」不涨）。
                                // 也因此这条路只推一次界面更新 —— 直接推退回后的基线，
                                // 不先推一遍马上要丢掉的半截（那会白写一次库、界面还闪一下）。
                                val baseIdx =
                                    responseBaseMessages.indexOfLast { it.role == MessageRole.ASSISTANT }
                                if (baseIdx >= 0) {
                                    responseBaseMessages = responseBaseMessages.toMutableList().also { list ->
                                        list[baseIdx] = list[baseIdx].copy(
                                            resumeCount = baselineResumeCount + truncatedResumeCount
                                        )
                                    }
                                }
                                onUpdateMessages(responseBaseMessages.withTransfer().withReportedBill(
                                    entryCumulativeUsage, roundsUsage, entryCumulativeRequestCount + roundsRequestCount,
                                    billingRequests, null, billingModel,
                                ))
                                // 半截已丢弃 = 没有可去重的旧文本
                                preResumeText = null
                                preResumePartCount = null
                            } else {
                                // v289：只有真正选择 CONTINUE 时，才把本轮未执行的工具调用清掉并
                                // 保留文字续写；REGENERATE 直接回到 responseBaseMessages，避免多推一次半截。
                                val interruptedIdx =
                                    attemptMessages.indexOfLast { it.role == MessageRole.ASSISTANT }
                                if (interruptedIdx >= 0) {
                                    val currentAssistant = attemptMessages[interruptedIdx]
                                    val cleanedAssistant = currentAssistant
                                        .removeNewUnexecutedToolsAfter(requestStartPartCount)
                                    attemptMessages = if (cleanedAssistant !== currentAssistant) {
                                        attemptMessages.toMutableList().also {
                                            it[interruptedIdx] = cleanedAssistant
                                        }
                                    } else {
                                        attemptMessages
                                    }
                                    attemptMessages = attemptMessages.toMutableList().also { list ->
                                        list[interruptedIdx] = list[interruptedIdx].copy(
                                            resumeCount = baselineResumeCount + truncatedResumeCount
                                        )
                                    }
                                    onUpdateMessages(attemptMessages.withTransfer().withReportedBill(
                                        entryCumulativeUsage, roundsUsage, entryCumulativeRequestCount + roundsRequestCount,
                                        billingRequests, null, billingModel,
                                    ))
                                }
                                // 已写的半截内容保留为展示基线：续写增量会追加进同一条助手消息；
                                // 下一轮请求输入从 internalMessages 重建（本次新增文字 + 「继续」）。
                                // v1017：保留半截再发「继续」是下一逻辑步骤；重生成分支不推进。
                                stepStats.acceptInterruptedStep()
                                responseBaseMessages = attemptMessages
                                // v268：去重快照（含被中断那轮已写出的部分）
                                val continuedMessage = attemptMessages.lastOrNull {
                                    it.role == MessageRole.ASSISTANT
                                }
                                preResumeText = continuedMessage?.concatTextParts()
                                preResumePartCount = continuedMessage?.parts?.size
                                providerInput = buildResumeProviderInput(
                                    internalMessages = internalMessages,
                                    partialText = interruptedPartial,
                                    sourceParts = continuedMessage?.parts.orEmpty().drop(requestStartPartCount),
                                    model = model,
                                    trail = codexTrail, answerId = continuedMessage?.id,
                                )
                            }
                            retryCount = 0
                            continue
                        }
                        retryCount = awaitNetworkRetryOrThrow(
                            error = error,
                            retryCount = retryCount,
                            processingStatus = processingStatus,
                            allowUpstreamErrors = truncationAutoResumeMax > 0,
                            // v305：重试次数上限跟随「回复异常中断时自动续写」滑条
                            maxRetries = providerNetworkRetryLimit(truncationAutoResumeMax),
                            // v273 合并上游 2.4.16：官方新增「自动重试」总开关；与二改的
                            // allowUpstreamErrors（续跑开启时把 429/5xx 等服务商临时故障也纳入重试）
                            // 互补共存——enabled=false 时任何网络重试都不做（官方语义），
                            // enabled=true 时 IOException 照旧，服务商临时故障按二改规则扩展。
                            enabled = settings.networkSetting.enableAutoRetry,
                        )
                    }
                }
            } else {
                // v303：非流式整段一次性返回，量不到「首字时刻」，只能量「从发出到收完」，
                // 因此这一趟只有响应速度、没有生成速度 —— 界面照实只显示前者。
                val requestStartNanos = System.nanoTime()
                var wholeInput = internalMessages
                val result = try { executeProviderRequestWithRetry(
                    processingStatus = processingStatus,
                    allowUpstreamErrors = truncationAutoResumeMax > 0,
                    enabled = settings.networkSetting.enableAutoRetry && table?.hasTools() != true && table?.hasPrior != true,
                    // v305：重试次数上限跟随「回复异常中断时自动续写」滑条
                    maxRetries = providerNetworkRetryLimit(truncationAutoResumeMax),
                ) {
                    if (codexTrail != null) transferStart = transferMeter?.position() ?: 0
                    try {
                        providerImpl.generateText(
                            providerSetting = provider,
                            messages = me.rerere.rikkahub.data.gemini.webChatInput(wholeInput, provider, webVideoTurn != null, webVideoTurn,
                                messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.id),
                            params = nextRequestParams(),
                        )
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        currentCoroutineContext().ensureActive()
                        val reported = trace?.failureUsage
                        if (codexTrail != null && hasSubmission(reported)) {
                            if (reported != null) roundsUsage = roundsUsage.accumulate(reported)
                            roundsRequestCount++
                            billingRequests.add(receipt(reported))
                            if (messages.lastOrNull()?.role != MessageRole.ASSISTANT) {
                                messages = messages + UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model.id)
                            }
                            val completed = trace?.completedCalls.orEmpty()
                            if (completed.isNotEmpty()) {
                                val base = messages.last()
                                messages = messages.dropLast(1) + base.copy(parts = base.parts + completed)
                                wholeInput = wholeInput + base.copy(parts = completed)
                            }
                            try { publishFailedCodex(messages, reported) }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (failure: Exception) { throw StreamChunkHandlingException(failure) }
                        }
                        throw error
                    }
                }
                } catch (e: CodexChildInterrupted) {
                    // Whole-response display mode still consumes SSE. Deliver the actual partial to
                    // the private agent checkpoint once before handing the error to its resumer.
                    e.partial?.let { partial ->
                        messages = messages.withCodexPhysicalResult(partial, model)
                        onUpdateMessages(messages.withTransfer().withReportedBill(
                            entryCumulativeUsage, roundsUsage, entryCumulativeRequestCount + roundsRequestCount,
                            billingRequests, partial.usage, billingModel, transfers(),
                        ))
                    }
                    throw e
                }
                val responseMs = ((System.nanoTime() - requestStartNanos) / 1_000_000L).coerceAtLeast(0L)
                onRawFinish?.invoke(result.finishReason, false, result.message.parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }, null)
                messages = if (agentCodexCache == null) messages.handleTextGenerationResult(result = result, model = model)
                    else messages.withCodexPhysicalResult(result, model)
                if (table != null || provider is ProviderSetting.Codex) {
                    // appendMessage only appends parts. Completion belongs to this step, not the previous one.
                    messages = messages.dropLast(1) + messages.last().copy(
                        finishReason = result.finishReason ?: result.message.finishReason,
                        truncatedWithoutSentinel = result.message.truncatedWithoutSentinel,
                    )
                }
                // v297：非流式路径同样计入真实消耗（一次请求就是一轮）
                foldRoundUsage(
                    round = result.usage,
                    timing = RoundTiming(responseMs = responseMs, generationMs = null),
                )
                onUpdateMessages(messages)
                // v1011（两个审查位都抓到）：非流式路径以前没有这道守卫 —— 用户把「流式输出」
                // 关掉时，「一个字都没有却正常收尾」的旧症状会原样存在。判据复用同一个纯函数，
                // 不另写一套，免得两条路径各坏一次。
                if (table != null && result.message.parts.none { it.hasTableOutput() } &&
                    !AgentFinishReason.isBlockedByPolicy(result.finishReason) && table.hasTools()) {
                    throw IllegalStateException("圆桌工具已返回结果，但本步没有收到答复。")
                }
                if (reportEmptyReplyAsError) {
                    currentCoroutineContext().ensureActive()
                    val silentMessage = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
                    val kind = classifyEmptyReply(
                        parts = silentMessage?.parts.orEmpty(),
                        finishReason = silentMessage?.finishReason,
                        truncatedWithoutSentinel = silentMessage?.truncatedWithoutSentinel == true,
                    )
                    if (kind != null) {
                        // 与流式那条一样：刻意不摘空消息（updateCurrentMessages 摘不掉，
                        // 详见流式分支那段注释）。
                        throw EmptyReplyException(kind, emptyReplyMessage(kind, silentMessage?.finishReason))
                    }
                }
            }
        } finally {
            processingStatus.value = null
        }
    }

    /**
     * v1011：把零产出分类拼成用户可见的一句话，末尾一律带上游给的 stop_reason 原文。
     *
     * 上游没给结束原因时填「（上游没给）」而不是留空 —— 用户要能分辨「上游没给」和「我们没读到」。
     */
    private fun emptyReplyMessage(kind: EmptyReplyKind, finishReason: String?): String =
        context.getString(
            emptyReplyMessageRes(kind),
            finishReason?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.chat_generation_empty_reply_no_stop_reason),
        )

    private suspend fun <T> executeProviderRequestWithRetry(
        processingStatus: MutableStateFlow<String?>,
        allowUpstreamErrors: Boolean = false,
        enabled: Boolean,
        // v305：重试上限跟随续写次数（仅主对话传非 0，其余路径落回官方 3 次）
        maxRetries: Int = MAX_PROVIDER_NETWORK_RETRIES,
        block: suspend () -> T,
    ): T {
        var retryCount = 0
        while (true) {
            try {
                return block()
            } catch (error: Throwable) {
                if (error is CancellationException || error is StreamChunkHandlingException) throw error
                retryCount = awaitNetworkRetryOrThrow(
                    error = error,
                    retryCount = retryCount,
                    processingStatus = processingStatus,
                    allowUpstreamErrors = allowUpstreamErrors,
                    enabled = enabled,
                    maxRetries = maxRetries,
                )
            }
        }
    }

    private suspend fun awaitNetworkRetryOrThrow(
        error: Throwable,
        retryCount: Int,
        processingStatus: MutableStateFlow<String?>,
        allowUpstreamErrors: Boolean = false,
        // v273 合并上游 2.4.16：官方新增「自动重试」总开关；与二改的
        // allowUpstreamErrors（续跑开启时把服务商临时故障也纳入重试）互补共存——
        // enabled=false 时任何网络重试都不做（官方语义）。
        enabled: Boolean,
        // v305：重试上限跟随「回复异常中断时自动续写」的次数（仅主对话显式传值）。
        // 默认值 = 官方常量，保证不传参的路径（圆桌 / 子代理 / 压缩 / 翻译）行为一字不变。
        maxRetries: Int = MAX_PROVIDER_NETWORK_RETRIES,
    ): Int {
        // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
        // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
        currentCoroutineContext().ensureActive()
        // v264（二改）：主对话路径（allowUpstreamErrors=true，即续跑设置开启时）把服务商故障
        // 纳入整趟重试；圆桌/子代理/压缩走默认 false，行为与官方完全一致。
        // v292（用户拍板「全拆黑名单」）：不再看错误分类——除用户主动取消（本函数开头的
        // ensureActive 与调用方的 CancellationException 保护）外，任何服务商报错（含
        // 401/402/403/404 等「重试必无用」的错误）一律按临时故障整趟重试，重试用尽后交给
        // 外层按用户设置的续跑次数继续，直到次数耗尽才最终报错停下。
        // v305（用户拍板）：整趟重试的次数上限不再固定 3 次，改为跟随「回复异常中断时自动
        // 续写」滑条（见 providerNetworkRetryLimit）；单次等待改为封顶 30 秒
        // （见 providerNetworkRetryDelayMs），否则次数放开后翻倍退避会等到以「年」计。
        if (error is CodexChildInterrupted) throw error
        val admission = error.isAdmissionTimeout()
        val recoverable = error is IOException || allowUpstreamErrors || admission
        if (!enabled || !recoverable || retryCount >= maxRetries) {
            throw error
        }

        val nextRetryCount = retryCount + 1
        // v305：等待时间走封顶 30 秒的退避函数，避免次数放开后翻倍到以「年」计。
        val retryDelay = providerNetworkRetryDelayMs(retryCount)
        val upstreamWait = if (admission) me.rerere.ai.agent.RetryPolicy.NETWORK.delayFor(error, nextRetryCount)
            ?.inWholeMilliseconds?.coerceAtMost(MAX_PROVIDER_NETWORK_RETRY_DELAY_MS) else null
        val actualDelay = upstreamWait ?: retryDelay
        // v264：服务商临时故障（非 IOException）没有对应的分类文案，直接展示原始错误文本，
        // 用户能看见「429 Too Many Requests」这类具体原因。
        val retryReason = if (admission) {
            context.getString(R.string.chat_generation_provider_busy) + ": " + formatResumeError(error)
        } else if (error is IOException) {
            getNetworkErrorMessage(error)
        } else {
            error.message ?: error.javaClass.simpleName
        }
        processingStatus.value = context.getString(
            R.string.chat_generation_network_retrying,
            retryReason,
            nextRetryCount,
            // v305：界面提示的「总数」用真实上限，否则会一直显示成 (1/3)
            maxRetries,
        )
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${actualDelay}ms " +
                    "($nextRetryCount/$maxRetries)",
            error,
        )
        delay(actualDelay)
        return nextRetryCount
    }

    // v292（用户拍板「全拆黑名单」）：原先的 classifyUpstreamError（遍历 cause 链判定
    // FATAL/RECOVERABLE/UNKNOWN、任一层 FATAL 即拦截）随黑名单一起移除——续跑不再看
    // 错误分类。错误分类本身（AgentModels.kt 的 AgentErrorKind）仍被子代理等其他路径使用。

    private fun getNetworkErrorMessage(error: IOException): String {
        // v1060：只识别 Gemini 网页版自己构造的已知提示，不改变重试触发、次数或等待时间。
        geminiWebRetryMessage(error)?.let { return it }
        val messageRes = when (error) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(messageRes)
    }

    private fun maybeTruncateToolOutput(
        toolCallId: String,
        toolName: String,
        output: List<UIMessagePart>,
        canReadBack: Boolean,
        charLimit: Int = MAX_TOOL_OUTPUT_CHARS,
    ): List<UIMessagePart> {
        // v1017：结构化输出不参与截断。search_web 的返回是 JSON，结果列表 UI 与引用角标
        // 跳转都依赖完整结构，切碎后解析失败 = 卡片空白且一声不响（有单测钉住这条豁免）。
        if (toolName in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return output

        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }

        if (totalChars <= charLimit.coerceAtLeast(4 * 1024)) return output

        Log.i(
            TAG,
            "maybeTruncateToolOutput: truncating tool $toolCallId ($toolName) output " +
                "($totalChars chars, canReadBack=$canReadBack)",
        )

        val fullText = textParts.joinToString("\n") { it.text }
        // v1017：头 + 尾双端预览。命令的报错与最终结论通常在末尾，只留前 4K 恰好丢掉最该看的。
        val preview = headAndTailPreview(fullText, TOOL_OUTPUT_PREVIEW_CHARS)

        // v1017：只有确认模型能把原文读回来，才落盘并给出路径。
        // 旧写法是先无条件 writeText、再判断有没有终端，两个后果都是真的：
        //   ① 没绑工作区 → 手机里留下一份永远不会被读的文件；
        //   ② 远程 SSH 工作区 → 给出 /tool_outputs/xxx 这条远端不存在的路径，模型照着跑必然报错。
        // 写盘失败同样不给路径 —— 宁可少给一个提示，也不给一条死链。
        // v1082: a call id is not a unique file name across batches, providers or conversations.
        val fileName = "${Uuid.random()}.txt"
        val saved = if (canReadBack) {
            runCatching {
                val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
                check(File(outputDir, fileName).createNewFile())
                File(outputDir, fileName).writeText(fullText)
            }.onFailure {
                Log.w(TAG, "maybeTruncateToolOutput: failed to save $fileName", it)
            }.isSuccess
        } else {
            false
        }

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    if (saved) {
                        appendLine("Output saved to: /tool_outputs/$fileName")
                        appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                        appendLine("Use shell to read a range: `sed -n '1,200p' /tool_outputs/$fileName`")
                        appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
                    } else if (canReadBack) {
                        // 有终端但这次没写成功（磁盘/权限异常）：如实说，不编路径
                        appendLine("Saving the output to a file failed this time, so only the excerpt below is available.")
                    } else {
                        // v209: 圆桌等只读会话没有 shell，拿不回完整内容，
                        // 与其把整块塞进上下文（费用暴涨），不如让模型把问题问小一点。
                        // v1017: 不再留下无人读取的文件；预览同时保住开头与结尾。
                        appendLine("The full output was not kept this time (this session cannot read a saved file back).")
                        appendLine("The excerpt below keeps the beginning and the end of the output.")
                        appendLine("To get more, ask again with a narrower request (for example read a specific line range instead of the whole file).")
                        appendLine("Only re-run the command with head/tail/grep if you actually have a shell in this session.")
                    }
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

}

/** The normal non-stream merger joins adjacent text across steps. For Codex child history retain
 * its original stamped parts so a previously serialized item can never grow retrospectively. */
private fun List<UIMessage>.withCodexPhysicalResult(result: me.rerere.ai.provider.TextGenerationResult, model: Model): List<UIMessage> {
    val merged = handleTextGenerationResult(result,model)
    val prior = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return merged
    return merged.dropLast(1) + merged.last().copy(parts=prior.parts+result.message.parts)
}
