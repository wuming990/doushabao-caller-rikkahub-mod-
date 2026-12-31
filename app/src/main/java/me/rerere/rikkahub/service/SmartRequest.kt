package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ChatRequestFactory
import me.rerere.rikkahub.data.ai.ChatTurnContext
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.ai.collectCompressionReply
import me.rerere.rikkahub.data.ai.compressionSummaryOrNull
import me.rerere.rikkahub.data.ai.scopedCustomBodies
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.getAssistantOf
import me.rerere.rikkahub.data.model.getChatModelOf
import kotlin.uuid.Uuid

// v1098: fixed models are selected by internal identity, never by their display name.
// Only the conversation's own Codex target can receive that chat's extra request context.
internal class SmartRequestTarget(
    val model: Model, val provider: ProviderSetting, val owner: Uuid, val assistant: Assistant,
    val chat: Uuid, val shareChatRequest: Boolean,
) {
    fun matches(live: SmartRequestTarget) = model == live.model && provider == live.provider &&
        owner == live.owner && assistant.id == live.assistant.id && chat == live.chat &&
        assistant.reasoningLevel == live.assistant.reasoningLevel && shareChatRequest == live.shareChatRequest &&
        (!shareChatRequest || assistant == live.assistant)
}

internal fun Settings.smartRequestTarget(conversation: Conversation, source: CompressionModelSource): SmartRequestTarget {
    val selected = compressionModel(source, conversation)
        ?: error(if (source == CompressionModelSource.FIXED) "固定压缩模型不可用，请重新选择压缩模型。" else "找不到当前对话模型。")
    val effective = selected.findProvider(providers) ?: error("找不到压缩模型的供应商。")
    val owner = selected.findProvider(providers, checkOverwrite = false)?.id ?: error("找不到压缩模型。")
    val current = getChatModelOf(conversation)?.takeIf {
        effective is ProviderSetting.Codex && it.id == selected.id && it.findProvider(providers) == effective &&
            it.findProvider(providers, checkOverwrite = false)?.id == owner
    }
    return SmartRequestTarget(current ?: selected, effective, owner, getAssistantOf(conversation), conversation.id, current != null)
}

internal suspend fun ChatRequestFactory.smartStep(
    target: SmartRequestTarget, history: List<UIMessage>, prompt: String, context: suspend () -> ChatTurnContext,
): StepRequest {
    val step = if (target.shareChatRequest) {
        val turn = context()
        check(turn.model == target.model && turn.providerSetting == target.provider && turn.conversationId == target.chat)
        // Smart already selected the exact effective range, including protected user text.
        compressionStep(turn, history, exactPosition = true)
    } else {
        val standalone = compressionTextGenerationParams(target.model, target.assistant, target.chat)
        StepRequest(history, standalone.copy(customBody = scopedCustomBodies(
            emptyList(), target.model.customBodies, setOf(target.owner, target.provider.id),
        )))
    }
    // Keep the user's smart prompt literal and last. No executable tool loop, no extra network retry.
    val params = step.params.copy(maxTokens = null)
    if (target.provider is ProviderSetting.Codex) params.codexInputTrace = me.rerere.ai.core.CodexInputTrace(summary = true)
    return StepRequest(step.messages + UIMessage.user(prompt), params)
}

internal suspend fun Flow<StreamChunk>.readSmartSummary(model: Model): String {
    val reply = collectCompressionReply(model)
    val reason = reply.finishReason?.trim()?.lowercase()
    check(!reason.isNullOrEmpty() && !reason.isBrokenFinish() && !reason.contains("truncat") &&
        !reason.contains("max_token") && !reason.contains("max_output_token") && !reason.contains("context_window")) {
        "智能摘要被中断，原对话已保留。"
    }
    return reply.compressionSummaryOrNull()?.takeIf { it.isNotBlank() }
        ?: error("压缩模型没有返回完整的文字摘要，原对话已保留。")
}

// Distinguish a server model selection error from actual context pressure. Never
// resubmit this transcript on a different account/model as a side effect of reporting.
private fun Throwable.isCodexModelRefusal(): Boolean = generateSequence(this) { it.cause }.take(12).any {
    val text = it.message.orEmpty().lowercase().replace('_', ' ')
    "model not in accessible catalog" in text || "model not found" in text ||
        "unsupported model" in text || "model is not supported" in text
}

internal fun SmartRequestTarget.summaryIssue(error: Throwable, source: CompressionModelSource): Throwable {
    if (provider !is ProviderSetting.Codex || error is CancellationException || !error.isCodexModelRefusal()) return error
    val route = if (source == CompressionModelSource.FIXED) "固定压缩模型" else "当前对话模型"
    return IllegalStateException("Codex 拒绝了本次${route}（${model.modelId}），原对话已保留。\n${error.message.orEmpty()}", error)
}

internal fun Throwable.canShortenSmartInput(size: Int): Boolean = size > 1 && !isSummaryRefusal() && !isCodexModelRefusal() &&
    generateSequence(this) { it.cause }.take(12).none { error ->
        val msg = error.message.orEmpty().lowercase().replace('_', ' ')
        "not supported" in msg || "unsupported model" in msg || "model not found" in msg || "不支持" in msg
    } && CodexCompaction.isContextWindowExceeded(this)
