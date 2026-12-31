package me.rerere.ai.core

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.metadataAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// v1098: comparable full input size before wire delta/compression. No transcript,
// account, arbitrary server messages, request hashes or response/item ids in storage.
@Serializable
data class CodexInputSize(
    val items: Int, val tools: Int, val reasoning: Int, val bytes: Long,
    val removed: Map<String, Int> = emptyMap(),
)

class CodexInputTrace(val summary: Boolean = false) {
    // Transient delivery evidence for whole-message mode only. Never part of snapshot().
    @Volatile var completedCalls: List<UIMessagePart> = emptyList()
        internal set
    @Volatile var submitted: Boolean = false
        internal set
    @Volatile var failureUsage: TokenUsage? = null
        internal set
    @Volatile private var result: CodexInputSize? = null
    fun snapshot() = result
    // Never serialized: repair a matching already-seen item on failure without inventing a
    // successful Finish, which could authorize other incomplete calls in this batch.
    @Volatile internal var finalCipher: Pair<String,Map<String,String>>? = null
    fun reconcile(parts: List<UIMessagePart>): List<UIMessagePart> {
        val (batch, confirmed) = finalCipher ?: return parts
        return parts.map { part ->
            if (part !is UIMessagePart.Reasoning || part.metadata?.get("_codexBatch") != JsonPrimitive(batch)) return@map part
            val record = part.metadataAs<OpenAIReasoningMetadata>() ?: return@map part
            val value = confirmed[record.reasoningId ?: return@map part] ?: return@map part
            if (!record.encryptedContent.isNullOrBlank() && record.encryptedContent != value) return@map part
            part.copy(metadata = JsonObject(part.metadata.orEmpty() + ("encrypted_content" to JsonPrimitive(value))),
                finishedAt = part.finishedAt ?: kotlin.time.Clock.System.now())
        }
    }

    fun completedWork(parts: List<UIMessagePart>): List<UIMessagePart> {
        val confirmed = parts.filter {
            when (it) {
                is UIMessagePart.Tool -> it.isExecuted
                is UIMessagePart.ServerTool -> it.isFinished
                is UIMessagePart.Reasoning -> it.finishedAt != null &&
                    !it.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent.isNullOrBlank()
                else -> false
            }
        }
        return if (confirmed.any { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }) confirmed else emptyList()
    }
    private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    internal fun prepared(body: JsonObject, bytes: Long) {
        val input = body["input"] as? JsonArray ?: return
        var tools = 0
        var reasoning = 0
        for (item in input) when ((item as? JsonObject)?.field("type")) {
            "function_call_output" -> tools++
            "reasoning" -> reasoning++
        }
        result = CodexInputSize(input.size, tools, reasoning, bytes)
    }
    internal fun observe(response: JsonObject?) {
        val size = result ?: return
        val changes = response?.get("input_transformations") as? JsonArray ?: return
        val seen = HashSet<String>()
        val counts = linkedMapOf<String, Int>()
        for (item in changes) {
            if (item !is JsonObject || item.field("type") != "reasoning" || item.field("action") != "removed") continue
            val id = item.field("id")?.takeIf { it.isNotBlank() } ?: continue
            if (!seen.add(id)) continue
            val reason = when (val key = item.field("reason")) {
                "prefix_mismatch", "organization_mismatch", "end_user_mismatch", "model_mismatch", "turn_boundary" -> key
                else -> "other"
            }
            counts[reason] = (counts[reason] ?: 0) + 1
        }
        if (counts.isNotEmpty()) result = size.copy(removed = counts)
    }
}
