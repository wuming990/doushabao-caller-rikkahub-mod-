package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.accumulate
import me.rerere.ai.ui.UIMessage

/** v1061: preview the latest absolute provider report, preserving IDs, parts, tools, timing and retry state. */
internal fun List<UIMessage>.withReportedBill(
    baseline: TokenUsage?, completed: TokenUsage?, completedCount: Int,
    confirmed: List<BillingRequest>, reported: TokenUsage?, model: String,
    transfers: List<String> = emptyList(),
): List<UIMessage> {
    val visible = lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return this
    val count = completedCount + if (reported != null) 1 else 0
    if (reported == null && (completed == null || count <= (visible.cumulativeRequestCount ?: 0))) return this
    val rows = if (reported != null) confirmed + BillingRequest.from(reported, model).copy(transfers = transfers) else confirmed.toList()
    return dropLast(1) + visible.copy(
        cumulativeUsage = baseline.accumulate(completed).accumulate(reported),
        cumulativeRequestCount = count,
        billingRequests = rows,
    )
}
