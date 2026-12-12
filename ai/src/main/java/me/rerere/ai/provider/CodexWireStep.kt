package me.rerere.ai.provider

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** Physical model response provenance. Local-only: neither tag is copied to Responses JSON. */
internal class CodexWireStep(
    val owner: String,
    val receipt: CodexAgentCache.Receipt,
    val useTurnState: Boolean = false,
    val turnStateOwner: String = owner,
    val isTurnStateOwnerActive: () -> Boolean = { true },
    val onTurnStateOwnerRetired: (() -> Unit) -> (() -> Unit) = { {} },
) {
    @Volatile internal var turnStateLease: CodexAgentCache.TurnStateLease? = null
    private val markers = mapOf(STEP to JsonPrimitive(Uuid.random().toString()), OWNER to JsonPrimitive(owner))
    private val plain = JsonObject(markers)
    private fun tagged(meta: JsonObject?) = if (meta == null) plain else JsonObject(meta + markers)
    fun stamp(chunk: StreamChunk): StreamChunk = when(chunk) {
        is StreamChunk.TextStart -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.TextDelta -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.TextSnapshot -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ReasoningStart -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ReasoningDelta -> if(chunk.metadata==null) chunk else chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ReasoningSnapshot -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ReasoningEnd -> if(chunk.metadata==null) chunk else chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ToolCallStart -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ToolCallDelta -> if(chunk.metadata==null) chunk else chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ServerToolStart -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ServerToolInputDelta -> if(chunk.metadata==null) chunk else chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ServerToolEnd -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ImageStart -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ImageSnapshot -> chunk.copy(metadata=tagged(chunk.metadata))
        is StreamChunk.ImageDelta -> if(chunk.metadata==null) chunk else chunk.copy(metadata=tagged(chunk.metadata))
        else -> chunk
    }
    companion object {
        internal const val STEP = "_local_codex_child_step"
        internal const val OWNER = "_local_codex_child_owner"
        fun step(part:UIMessagePart) = (part.metadata?.get(STEP) as? JsonPrimitive)?.content
        fun owner(part:UIMessagePart) = (part.metadata?.get(OWNER) as? JsonPrimitive)?.content
        fun hasProviderMetadata(meta: JsonObject?) = meta?.keys?.any { it != STEP && it != OWNER } == true
    }
}

internal fun StreamChunk.hasCodexChildOutput(): Boolean = when(this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.TextSnapshot -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningSnapshot -> text.isNotEmpty()
    is StreamChunk.ReasoningEnd -> metadata?.containsKey("encrypted_content")==true
    is StreamChunk.ToolCallStart, is StreamChunk.ToolCallOutput, is StreamChunk.ServerToolStart, is StreamChunk.ServerToolEnd -> true
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotEmpty()
    is StreamChunk.ImageDelta -> data.isNotEmpty()
    is StreamChunk.ImageSnapshot -> data.isNotEmpty()
    else -> false
}

/** Follow-up capacity counts provider data, never these two in-process routing marks. */
fun hasCodexWireCostMetadata(meta: JsonObject?): Boolean = CodexWireStep.hasProviderMetadata(meta)

/** v1059: read the local physical step tag used by ResponseAPI to slice Codex assistant items. */
fun codexWireStepOf(meta: JsonObject?): String? =
    (meta?.get(CodexWireStep.STEP) as? JsonPrimitive)?.content

/** v1059: read the local account owner tag used by ResponseAPI to filter Codex reasoning items. */
fun codexWireOwnerOf(meta: JsonObject?): String? =
    (meta?.get(CodexWireStep.OWNER) as? JsonPrimitive)?.content

/** v1059: parsed wire-cost estimate for known OpenAI Responses reasoning metadata. */
data class CodexReasoningMetaCost(val reasoningId: String?, val step: String?, val wireCost: Long)

private const val CODEX_WIRE_COST_CAP: Long = Long.MAX_VALUE / 4

/** v1059: count known OpenAI Responses reasoning metadata by JSON-escaped UTF-8 upper bound; other keys or non-strings stay opaque. */
fun codexReasoningMetadataWireCost(meta: JsonObject?): CodexReasoningMetaCost? {
    if (meta == null) return CodexReasoningMetaCost(null, null, 0L)
    var reasoningId: String? = null
    var step: String? = null
    var cost = 0L
    for ((key, value) in meta) {
        when (key) {
            CodexWireStep.STEP -> {
                step = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
            CodexWireStep.OWNER -> Unit
            "reasoning_id" -> {
                val primitive = value as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                reasoningId = primitive.content
                cost = (cost + 24L + primitive.content.codexJsonStringWireUpperBound()).coerceAtMost(CODEX_WIRE_COST_CAP)
            }
            "encrypted_content" -> {
                val primitive = value as? JsonPrimitive ?: return null
                if (!primitive.isString) return null
                cost = (cost + 24L + primitive.content.codexJsonStringWireUpperBound()).coerceAtMost(CODEX_WIRE_COST_CAP)
            }
            else -> return null
        }
    }
    return CodexReasoningMetaCost(reasoningId, step, cost)
}

/** Strict UTF-8 byte upper bound after JSON string escaping (kotlinx.serialization.json). */
fun String.codexJsonStringWireUpperBound(): Long {
    var total = 0L
    for (ch in this) {
        total += when {
            ch == '"' || ch == '\\' || ch == '\b' || ch == '\u000C' || ch == '\n' || ch == '\r' || ch == '\t' -> 2L
            ch < '\u0020' -> 6L
            ch < '\u0080' -> 1L
            ch < '\u0800' -> 2L
            else -> 3L
        }
        if (total >= CODEX_WIRE_COST_CAP) return CODEX_WIRE_COST_CAP
    }
    return total
}
