package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.providerNetworkRetryDelayMs
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.AutoCompressModelSource
import me.rerere.rikkahub.data.model.AutoPlan
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.autoPlanFor
import me.rerere.rikkahub.data.model.getChatModelOf
import java.io.IOException
import kotlin.uuid.Uuid

// v1077: a threshold edit changes *when*, not the request refused by the provider.
// Keep this ephemeral: no model credentials, conversation text or errors in stored settings.
internal data class SummaryRoute(val classic: Boolean, val modelId: Uuid, val prompt: String?)

internal fun Settings.summaryRoute(plan: AutoPlan, chatModel: Model) = SummaryRoute(
    classic = plan.classic,
    modelId = if (plan.classic || plan.modelSource == AutoCompressModelSource.CURRENT_CHAT) chatModel.id else compressModelId,
    prompt = if (plan.classic) null else compressPrompt,
)

internal data class ToolPolicy(val plan: AutoPlan, val route: SummaryRoute)

/** Re-read the original conversation's assistant, not the currently visible page. Keep the
 * generating model and window fixed; only the user's compression choices may change in flight. */
internal fun Settings.toolPolicy(
    chat: Conversation, owner: Uuid, model: Model, window: BriefWindow,
    selected: AutoPlan? = null,
): ToolPolicy? {
    if (chat.assistantId != owner || assistants.none { it.id == owner }) return null
    val choice = selected ?: autoPlanFor(chat)
    if (!choice.during || groupChatConfigs[chat.id]?.enabled == true || replyWindow(chat) != window) return null
    val current = getChatModelOf(chat) ?: return null
    if (current.id != model.id || current.contextLength != model.contextLength) return null
    val limit = choice.limit(current)
    if (limit <= 0) return null
    val effective = choice.copy(tokens = limit, overrides = emptyList(), bothWereOn = false)
    return ToolPolicy(effective, summaryRoute(effective, current))
}

internal fun UIMessage.freshToolTokens(): Int? {
    if (billingRequests.lastOrNull()?.input == 0 || (lastRequestUsage()?.promptTokens ?: 0) <= 0) return null
    return contextTokens()
}

private val refusalMarkers = listOf("invalid prompt", "usage policy", "policy violation", "content policy",
    "content filter", "safety block", "prompt blocked", "blocked by policy", "blocked by safety",
    "blocked by the policy", "security policy", "policy refusal", "safety policy", "invalid api key", "unauthorized", "authentication",
    "insufficient quota", "insufficient balance", "out of credits", "billing hard limit", "permission denied",
    "余额不足", "无效密钥", "违反政策", "内容违规", "已取消", "cancelled", "canceled")
private val temporaryMarkers = listOf("temporarily unavailable", "service unavailable", "transient service failure",
    "bad gateway", "gateway timeout", "server error", "server overloaded", "network error", "timed out",
    "connection reset", "connection refused", "rate limit", "too many requests", "tpm exhausted",
    "服务暂不可用", "服务暂时不可用", "服务繁忙", "网络连接失败", "请求超时", "网络异常")
private val httpStatus = Regex("""(?:^|\bhttp(?:/\d[.\d]*)?\s+|\bstatus(?: code)?\s*[:=]?\s*|\bresponse:\s*|\berror\s*\()([45]\d\d)\b""")
private fun Throwable.summaryText() = message.orEmpty().lowercase().replace('_', ' ').replace('-', ' ')
internal fun Throwable.isSummaryRefusal(): Boolean = generateSequence(this) { it.cause }.take(12).any { error ->
    val text = error.summaryText()
    error is CancellationException || refusalMarkers.any { it in text }
}

/** Only applied to a failed summary request, never to a database write or to main chat. */
internal fun Throwable.isTemporarySummaryFailure(): Boolean {
    if (isSummaryRefusal()) return false
    var temporary = false
    for (error in generateSequence(this) { it.cause }.take(12)) {
        val text = error.summaryText()
        val status = (error as? HttpException)?.statusCode ?: httpStatus.find(text)?.groupValues?.get(1)?.toIntOrNull()
        when {
            status != null && (status == 408 || status == 429 || status in 500..599) -> temporary = true
            status != null && status in 400..499 -> return false
            error is java.io.FileNotFoundException || error is javax.net.ssl.SSLHandshakeException -> return false
            error is IOException || temporaryMarkers.any { it in text } -> temporary = true
        }
    }
    return temporary
}

/** In-memory and per conversation. Never schedules a task. Only a later real step can retry.
 * Back off repeated outages using the app's network delays, without pausing ordinary chat. */
internal class CompressionFailures {
    private data class Failure(
        val step: Int, val calls: Int,
        val retries: Int, val at: Long, val temporary: Boolean,
    )
    private var replyId: Uuid? = null
    // Different failed summary targets in one reply must not evict each other (A → B → A).
    private val routes = mutableMapOf<SummaryRoute, Failure>()

    @Synchronized fun permits(
        message: UIMessage, target: SummaryRoute, retryEnabled: Boolean, now: Long = System.nanoTime() / 1_000_000,
    ): Boolean {
        if (message.id != replyId) return true
        val f = routes[target] ?: return true
        if (!f.temporary || !retryEnabled) return false
        if ((message.stepCount ?: 0) <= f.step && (message.cumulativeRequestCount ?: 0) <= f.calls) return false
        return f.retries == 0 || now - f.at >= providerNetworkRetryDelayMs(f.retries - 1)
    }

    @Synchronized fun record(
        message: UIMessage, target: SummaryRoute, requestError: Throwable?, now: Long = System.nanoTime() / 1_000_000,
    ) {
        if (replyId != message.id) {
            routes.clear()
            replyId = message.id
        }
        val old = routes[target]
        routes[target] = Failure(message.stepCount ?: 0, message.cumulativeRequestCount ?: 0,
            (old?.retries ?: -1) + 1, now, requestError?.isTemporarySummaryFailure() == true)
    }
    @Synchronized fun clear() {
        replyId = null
        routes.clear()
    }
}


/** Distinguish an aborted preflight from a paid result whose local commit subsequently failed.
 * Never turn a database IOException into a second model request, even if a preference changed. */
internal class SummaryObservation {
    private var attempted = false
    private var failure: Throwable? = null
    fun returned(error: Throwable?) {
        attempted = true
        failure = error
    }
    fun finish(memory: CompressionFailures, reply: UIMessage, route: SummaryRoute) {
        // No model response/error observed: a preflight failure is never a refusal, even if
        // the user switched away from the executing branch and back without editing settings.
        if (attempted) memory.record(reply, route, failure)
    }
}

// The visible branch may change while a tool result is draining. Do not summarize that branch.
internal fun Conversation.ownsToolBranch(input: List<UIMessage>, executing: Uuid): Boolean {
    val prefix = if (input.lastOrNull()?.id == executing) input.lastIndex else input.size
    return messageNodes.size == prefix + 1 && messageNodes.last().currentMessage.id == executing &&
        (0 until prefix).all { i -> messageNodes[i].currentMessage.id == input[i].id }
}

// Resume the branch that executed the tools. Read each surviving version from the live nodes
// so a local trim is respected, but never restore a deleted version or change the visible selection.
internal fun Conversation.resumeToolHistory(
    input: List<UIMessage>, executing: Uuid, compressed: Boolean,
): List<UIMessage>? {
    val prefix = if (input.lastOrNull()?.id == executing) input.lastIndex else input.size
    if (messageNodes.size != prefix + (if (compressed) 2 else 1)) return null
    val result = ArrayList<UIMessage>(messageNodes.size)
    for (i in 0..prefix) {
        val id = if (i == prefix) executing else input[i].id
        val current = messageNodes[i].messages.firstOrNull { it.id == id } ?: return null
        result.add(current)
    }
    if (compressed) result.add(messageNodes.last().currentMessage.takeIf { it.isContextCheckpoint } ?: return null)
    return result
}

// Only compression errors remain until dismissed. A new failure replaces the previous one
// in the same conversation; normal transient cards keep their existing five-second timer.
internal fun ChatError.dismissAfterMillis(): Long? = if (isCompression) null else 5000L
internal fun ChatError.visibleIn(id: Uuid) = !isCompression || conversationId == id
internal fun List<ChatError>.addingCompressionError(next: ChatError) =
    filterNot { it.isCompression && it.conversationId == next.conversationId } + next
