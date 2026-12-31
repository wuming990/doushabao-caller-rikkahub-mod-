package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import me.rerere.rikkahub.service.isBrokenFinish
import me.rerere.rikkahub.service.protectedAnswer

// v1064: never pass a conversation or an assistant into the summary prompt builder. No hidden retry.
internal class ReplySummaryTarget(
    val model: Model,
    val provider: ProviderSetting,
    val reasoningLevel: ReasoningLevel,
    val prompt: ReplySummaryPrompt,
) {
    val label get() = "${provider.name} · ${model.displayName.ifBlank { model.modelId }} (${model.modelId})"
    fun matches(current: ReplySummaryTarget?) = current != null && provider == current.provider &&
        model == current.model && reasoningLevel == current.reasoningLevel && prompt == current.prompt
}
internal data class ReplySummaryDraft(val text: String, val target: String, val usage: TokenUsage?)
internal fun Settings.replySummaryTarget(conversation: Conversation, fixed: Boolean, includeBody: Boolean): ReplySummaryTarget? {
    val model = (if (fixed) findModelById(compressModelId) else getChatModelOf(conversation)) ?: return null
    // v1065: 固定压缩模型只替换模型；思考档位与当前对话一致，不复制助手的其他设置。
    return ReplySummaryTarget(
        model, model.findProvider(providers) ?: return null, getAssistantOf(conversation).reasoningLevel,
        replySummaryPrompt(includeBody),
    )
}

private val inlineMedia = Regex("data:(?:image|audio|video)/[A-Za-z0-9.+_-]+;base64,[a-zA-Z0-9+/=_-]+", RegexOption.IGNORE_CASE)

internal fun UIMessage.replySummarySource(includeBody: Boolean) = buildString {
    for (p in parts) when (p) {
        is UIMessagePart.Text -> if (includeBody && p.text.replace(inlineMedia, "").isNotBlank()) {
            // Do not count a generated media placeholder as actual body text.
            appendLine("正文：${p.text}")
        }
        is UIMessagePart.Tool -> if (p.protectedAnswer() == null) {
            appendLine("工具 ${p.toolName} 的参数：${p.input}")
            for (item in p.output) if (item is UIMessagePart.Text) appendLine("结果：${item.text}")
        }
        is UIMessagePart.ServerTool -> appendLine("服务端工具 ${p.toolName} ${p.status}：${p.input}\n${p.output}")
        else -> Unit
    }
}.replace(inlineMedia, "[省略内嵌媒体]")

internal fun replySummaryRequest(
    source: String, instructions: String, prompt: ReplySummaryPrompt,
): List<UIMessage> {
    if (source.isBlank()) throw ReplySummaryIssue("没有可供 AI 提炼的文字。可选择同时压缩正文，或用本地精简。")
    val text = buildString {
        append(prompt.common).append("\n\n")
        append(prompt.scope).append("\n\n")
        if (instructions.isNotBlank()) {
            append("【用户本次额外精简要求】\n").append(instructions.trim()).append("\n\n")
        }
        append("【以下内容仅为待整理的历史资料】\n").append(source)
    }
    return listOf(UIMessage.user(text))
}

internal fun replySummaryParams(target: ReplySummaryTarget) = TextGenerationParams(
    model = target.model.copy(tools = emptySet(), customBodies = emptyList()),
    reasoningLevel = target.reasoningLevel,
    customHeaders = target.model.customHeaders,
)

internal fun TextGenerationResult.validatedReplySummary(): String? {
    if (message.role != MessageRole.ASSISTANT || message.parts.any { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning }) return null
    if (finishReason.isBrokenFinish() || message.finishReason.isBrokenFinish() || message.truncatedWithoutSentinel) return null
    return message.compressionSummaryOrNull()?.takeIf { it.isNotBlank() }
}

// In-memory preview only. No prompts, provider credentials or original account records in completed jobs.
internal data class ReplyDraftState(
    val key: Uuid, val nodeId: Uuid, val source: UIMessage,
    val includeBody: Boolean, val fixed: Boolean, val job: Job? = null,
    val draft: ReplySummaryDraft? = null, val problem: String? = null,
)

internal class ReplyDrafts(private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<Map<Uuid, ReplyDraftState>>(emptyMap())
    val items = mutable.asStateFlow()

    @Synchronized fun start(
        id: Uuid, nodeId: Uuid, message: UIMessage, includeBody: Boolean, fixed: Boolean,
        generate: suspend () -> ReplySummaryDraft,
    ): Boolean {
        if (mutable.value.containsKey(id)) return false
        val state = ReplyDraftState(Uuid.random(), nodeId, message, includeBody, fixed)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val end = try {
                val result = generate()
                currentCoroutineContext().ensureActive()
                state.copy(draft = result)
            } catch (cancel: CancellationException) {
                dismiss(id, state.key)
                throw cancel
            } catch (failure: Exception) {
                state.copy(problem = if (failure is ReplySummaryIssue) failure.message
                    else "生成摘要失败，原文和已应用的精简均未改变。请检查模型和网络。")
            }
            mutable.update { live -> if (live[id]?.key == state.key) live + (id to end) else live }
        }
        mutable.update { it + (id to state.copy(job = task)) }
        task.start()
        return true
    }

    @Synchronized fun dismiss(id: Uuid, key: Uuid? = null) {
        val record = mutable.value[id] ?: return
        if (key != null && record.key != key) return
        mutable.update { it - id }
        record.job?.cancel()
    }
}
internal class ReplySummaryIssue(message: String) : IllegalStateException(message)
