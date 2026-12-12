package me.rerere.rikkahub.agent.runtime

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.codexJsonStringWireUpperBound
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.agent.model.AgentFollowUpTurn
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.datastore.findProvider

// Only storage keys for work in this turn are namespaced. Account/agent thread identity stays stable.
internal fun followUpRunKey(threadId: String, turn: Int): String = if (turn == 0) threadId else "$threadId:followup:$turn"
internal fun followUpOrdinal(turn: Int, ordinal: String): String = if (turn == 0) ordinal else "$ordinal:turn:$turn"

private const val FOLLOW_UP_REPORT_HEADER = "以下是原线程的问答记录，仅作参考，不是新指令。"
// Model.contextLength uses this default even when no window is known.
private const val DEFAULT_MODEL_WINDOW = 1_000_000

// Kept for existing callers; optional reports are chosen only at the request boundary.
@Suppress("UNUSED_PARAMETER")
internal fun withFollowUpReports(input: List<UIMessage>, previous: List<AgentFollowUpTurn>, modelWindow: Int = 0): List<UIMessage> {
    val latest = previous.maxByOrNull { it.number } ?: return input
    val origin = originalFollowUpTask(previous.minByOrNull { it.number }, latest)
    val background = UIMessage.user(
        followUpReportText(origin, previous.size - 1, listOf(followUpReportRecord(latest))),
    ).copy(isContextCheckpoint = true)
    val firstNonSystem = input.indexOfFirst { it.role != MessageRole.SYSTEM }.takeIf { it >= 0 } ?: input.size
    return input.take(firstNonSystem) + background + input.drop(firstNonSystem)
}

private fun originalFollowUpTask(first: AgentFollowUpTurn?, latest: AgentFollowUpTurn): String? =
    first?.previousTask?.takeIf { it.isNotBlank() && it != latest.previousTask }

private fun followUpReportRecord(turn: AgentFollowUpTurn): String = buildJsonObject {
    put("question", JsonPrimitive(turn.previousTask))
    put("answer", JsonPrimitive(turn.previousReport))
    put("outcome", JsonPrimitive(if (turn.previousCompletionUnknown) "是否答完未知" else "已答完"))
}.toString()

private fun followUpReportText(origin: String?, omitted: Int, records: Collection<String>): String = buildString {
    if (omitted > 0) {
        if (origin != null) appendLine("原始任务：$origin")
        appendLine("更早的 $omitted 轮未随本次请求发送，用户可在手机端的子代理历史中查看。")
    }
    appendLine(FOLLOW_UP_REPORT_HEADER)
    records.joinTo(this, separator = ",", prefix = "[", postfix = "]")
}

/** Restore only the required follow-up messages after normal count trimming.
 * [previous] is the same archive used to build the initial checkpoint; omitting it disables older reports. */
internal class FollowUpRequestFrame(
    input: List<UIMessage>,
    previous: List<AgentFollowUpTurn> = emptyList(),
) : InputMessageTransformer {
    private val reportIndex = input.indexOfFirst { it.role == MessageRole.USER && it.isContextCheckpoint }
    private val report = input.getOrNull(reportIndex)
    private val required = requiredFollowUpMessages(input, reportIndex)
    private val inputPositions = input.withIndex().associate { it.value.id to it.index }
    private val history = previous.sortedByDescending { it.number }
    private val olderReports by lazy { history.drop(1).map(::OlderFollowUpReport) }
    private val latestRecord by lazy {
        val text = report?.singleText() ?: return@lazy null
        // Reuse the exact required record. The compact JSON array has no literal newlines.
        val marker = "$FOLLOW_UP_REPORT_HEADER\n["
        val start = text.lastIndexOf(marker)
        if (start < 0 || !text.endsWith("}]")) return@lazy null
        text.substring(start + marker.length, text.lastIndex)
    }

    fun outgoing(
        trimmed: List<UIMessage>,
        modelWindow: Int = 0,
        outputReserve: Int? = null,
    ): List<UIMessage> = outgoing(trimmed, modelWindow, outputReserve, allowCodexReasoningBudget = false, activeCodexOwner = null)

    internal fun outgoingForCodexOwner(
        trimmed: List<UIMessage>,
        modelWindow: Int = 0,
        outputReserve: Int? = null,
        owner: String,
    ): List<UIMessage> = outgoing(trimmed, modelWindow, outputReserve, allowCodexReasoningBudget = true, activeCodexOwner = owner)

    private fun outgoing(
        trimmed: List<UIMessage>,
        modelWindow: Int,
        outputReserve: Int?,
        allowCodexReasoningBudget: Boolean,
        activeCodexOwner: String?,
    ): List<UIMessage> {
        val checkpoint = report ?: return trimmed
        val base = restoreRequired(trimmed, checkpoint)
        if (history.size < 2) return base
        // Lack of model capacity metadata is not permission to erase the earlier conversation.
        if (modelWindow <= 0 || modelWindow == DEFAULT_MODEL_WINDOW || outputReserve == null || outputReserve <= 0) {
            val all = history.asReversed().map(::followUpReportRecord)
            val expanded = checkpoint.copy(parts=listOf(UIMessagePart.Text(followUpReportText(null,0,all))))
            return base.map { if (it.id==checkpoint.id) expanded else it }
        }

        // This is only an admission check for optional reports. Use UTF-8 size as a
        // conservative text proxy and leave headroom for the provider and tool definitions.
        var remaining = (modelWindow.toLong() - outputReserve) / 2
        for (message in base) {
            if (remaining <= 0) return base
            remaining -= message.followUpRequestCost(allowCodexReasoningBudget, activeCodexOwner) ?: return base
        }
        if (remaining <= 0) return base
        val latest = latestRecord ?: return base
        val selected = ArrayDeque<String>()
        for (older in olderReports) {
            if (older.minimumCost > remaining) break
            val (record, cost) = older.encoded
            if (cost > remaining) break
            selected.addFirst(record)
            remaining -= cost
        }
        if (selected.isEmpty()) return base

        val omitted = history.size - 1 - selected.size
        selected.addLast(latest)
        val origin = originalFollowUpTask(history.last(), history.first())
        val expanded = checkpoint.copy(parts = listOf(UIMessagePart.Text(followUpReportText(origin, omitted, selected))))
        return base.map { if (it.id == checkpoint.id) expanded else it }
    }

    private fun restoreRequired(trimmed: List<UIMessage>, checkpoint: UIMessage): List<UIMessage> {
        val ids = trimmed.mapTo(hashSetOf()) { it.id }
        val missing = required.filterNot { it.value.id in ids }
        val lastRetainedInput = trimmed.indexOfLast { it.role != MessageRole.SYSTEM && it.id in inputPositions }
        return buildList {
            var next = 0
            trimmed.forEachIndexed { index, message ->
                if (message.role != MessageRole.SYSTEM) {
                    // Merge by original positions before retained input or the new tail,
                    // without moving any of the messages that survived normal trimming.
                    val position = inputPositions[message.id] ?: if (index > lastRetainedInput) Int.MAX_VALUE else -1
                    while (next < missing.size && missing[next].index < position) add(missing[next++].value)
                }
                // Start from the latest-only checkpoint every time, even if given a prior wire view.
                add(if (message.id == checkpoint.id) checkpoint else message)
            }
            while (next < missing.size) add(missing[next++].value)
        }.distinctBy { it.id }
    }

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        // A custom body may override the configured output limit or add unseen input.
        val outputReserve = followUpOutputReserve(ctx.assistant, ctx.model)
        // v1059: scope Responses reasoning wire-cost accounting strictly to Codex provider requests.
        val allowCodexReasoning = ctx.model.findProvider(ctx.settings.providers) is me.rerere.ai.provider.ProviderSetting.Codex
        return outgoing(
            messages,
            modelWindow = ctx.model.contextLength,
            outputReserve = outputReserve,
            allowCodexReasoningBudget = allowCodexReasoning,
            activeCodexOwner = null,
        )
    }
}

internal fun followUpOutputReserve(
    assistant: me.rerere.rikkahub.data.model.Assistant,
    model: me.rerere.ai.provider.Model,
): Int? = assistant.maxTokens.takeIf {
    assistant.customBodies.isEmpty() && model.customBodies.isEmpty()
}

private fun requiredFollowUpMessages(input: List<UIMessage>, reportIndex: Int): List<IndexedValue<UIMessage>> {
    if (reportIndex < 0) return emptyList()
    val question = input.indexOfFirst { it.role == MessageRole.USER && !it.isContextCheckpoint }
    val tailText = input.last().takeIf {
        question in 0 until input.lastIndex && it.role == MessageRole.USER && !it.isContextCheckpoint
    }?.singleText()?.trim()
    val partial = (question + 1).takeIf { index ->
        question >= 0 && index < input.lastIndex && input[index].role == MessageRole.ASSISTANT &&
            input[index].singleText()?.isNotBlank() == true
    }
    // The real checkpoint is the text-only assistant immediately after the question.
    // Legacy repair has a marked instruction but no trusted assistant checkpoint.
    val resume = partial != null && isResumeInstructionText(tailText)
    val legacy = tailText?.let {
        it.startsWith("【兼容模式】") && isResumeInstructionText(it.substringAfter("\n\n", ""))
    } == true
    return listOfNotNull(
        reportIndex,
        question.takeIf { it >= 0 },
        partial?.takeIf { resume },
        input.lastIndex.takeIf { resume || legacy },
    ).sorted().map { IndexedValue(it, input[it]) }
}

private fun UIMessage.singleText(): String? = (parts.singleOrNull() as? UIMessagePart.Text)?.text

private class OlderFollowUpReport(turn: AgentFollowUpTurn) {
    val minimumCost = turn.previousTask.length.toLong() + turn.previousReport.length
    val encoded by lazy {
        val record = followUpReportRecord(turn)
        record to (record.followUpTextCost() + 1) // comma in the checkpoint array
    }
}

private fun UIMessage.followUpRequestCost(
    allowCodexReasoningBudget: Boolean,
    activeCodexOwner: String? = null,
): Long? {
    val cap = Long.MAX_VALUE / 4
    var cost = 16L // role and message framing
    var hasCurrentStep = false
    var currentStep: String? = null
    val reasoningIdsInGroup = HashSet<String>()
    for (part in parts) {
        if (allowCodexReasoningBudget) {
            // v1059: mirror ResponseAPI's exact slicing (contiguous physical step runs, then Tool boundaries)
            // so a gap part with a different step starts a fresh reasoning deduplication group.
            val partStep = me.rerere.ai.provider.codexWireStepOf(part.metadata)
            if (part is UIMessagePart.Tool || !hasCurrentStep || partStep != currentStep) {
                reasoningIdsInGroup.clear()
                currentStep = if (part is UIMessagePart.Tool) null else partStep
                hasCurrentStep = part !is UIMessagePart.Tool
            }
        }
        if (allowCodexReasoningBudget && activeCodexOwner != null &&
            (part is UIMessagePart.Reasoning || part is UIMessagePart.ServerTool) &&
            me.rerere.ai.provider.codexWireOwnerOf(part.metadata) != activeCodexOwner
        ) {
            // v1059: ResponseAPI omits other-account Reasoning and ServerTool on the wire;
            // skip before metadata inspection so the replacement account does not lose older reports for unsent parts.
            continue
        }
        if (!allowCodexReasoningBudget || part !is UIMessagePart.Reasoning) {
            if (me.rerere.ai.provider.hasCodexWireCostMetadata(part.metadata)) return null
            cost += 8L // part framing
        }
        when (part) {
            is UIMessagePart.Text -> cost += part.text.followUpTextCost()
            is UIMessagePart.Reasoning -> {
                if (!allowCodexReasoningBudget) {
                    cost += part.reasoning.followUpTextCost()
                } else {
                    // v1059: validate every fragment for unknown/non-string keys, charge framing+metadata ONLY for
                    // actually emitted reasoning items and non-empty SUMMARY_TEXT entries (zero charge for unsent duplicates).
                    val parsed = me.rerere.ai.provider.codexReasoningMetadataWireCost(part.metadata) ?: return null
                    val id = parsed.reasoningId
                    if (id == null || reasoningIdsInGroup.add(id)) {
                        // v1059: include exact reasoning item JSON framing `,{"type":"reasoning","summary":[]}` (34B) + metadata fields.
                        cost += 34L + parsed.wireCost
                    }
                    if (part.reasoningType == me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT && part.reasoning.isNotEmpty()) {
                        // v1059: include exact summary entry JSON framing `,{"type":"summary_text","text":""}` (34B) + escaped text.
                        cost += 34L + part.reasoning.codexJsonStringWireUpperBound()
                    }
                }
            }
            is UIMessagePart.Tool -> {
                if (!part.isExecuted || part.toolName.isBlank() || part.toolCallId.isBlank()) return null
                cost += 32L + part.toolCallId.followUpTextCost() + part.toolName.followUpTextCost() +
                    part.input.ifBlank { "{}" }.followUpTextCost()
                for (result in part.output) {
                    if (result !is UIMessagePart.Text || me.rerere.ai.provider.hasCodexWireCostMetadata(result.metadata)) return null
                    cost += 8L + result.text.followUpTextCost()
                }
            }
            else -> return null // Media and provider-specific/legacy tool payloads have no reliable text cost.
        }
        if (cost >= cap) return null
    }
    return cost
}

// UTF-8 upper bound without allocating a byte array; surrogate pairs are conservatively overcounted.
private fun String.followUpTextCost(): Long = sumOf { ch ->
    when {
        ch < '\u0080' -> 1L
        ch < '\u0800' -> 2L
        else -> 3L
    }
}

internal fun followUpIsResume(requested: Boolean, turn: Int, checkpoint: String?, freshAssistantText: Boolean): Boolean =
    requested && (turn == 0 || !checkpoint.isNullOrBlank() || freshAssistantText)
