package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import me.rerere.rikkahub.ui.components.ai.ModelUsageSlice
import me.rerere.rikkahub.ui.components.ai.computeConversationCost
import me.rerere.rikkahub.ui.components.ai.formatCacheHitRate
import me.rerere.rikkahub.ui.components.ai.formatCost

internal data class ReplyUsageReadout(val cacheRate: String, val cost: String?, val noPrice: Boolean, val higherRateRequests: Int = 0, val incompleteRates: Boolean = false, val unpriced: Boolean = false)

/** v1056: total is the same single-reply ledger shown in the expanded panel, never its context bar. */
internal fun replyUsageReadout(message: UIMessage, total: TokenUsage, priceOf: (String?) -> ModelPrice?): ReplyUsageReadout {
    val hits = total.cachedTokens.toLong()
    val input = total.promptTokens.toLong()
    // This ledger cannot distinguish an omitted cache counter from an explicit zero.
    val rate = if (hits <= 0 || hits > input) "—" else when (val rounded = formatCacheHitRate(hits, input)) {
        "0%" -> "<0.1%"
        "100%" -> if (hits == input) rounded else ">99.9%"
        else -> rounded
    }
    val modelId = message.modelId?.toString()
    val receipts = message.knownBillingRequests()
    val price = modelId?.let(priceOf)?.takeIf { it.isUsable }
        ?: receipts.firstNotNullOfOrNull { it.modelId?.let(priceOf)?.takeIf { p -> p.isUsable } }
        ?: return ReplyUsageReadout(rate, null, true)
    val requests = message.cumulativeRequestCount?.takeIf { it >= 0 } ?: message.stepCount?.takeIf { it > 0 }
    val chargesByToken = listOf(price.inputPerMillion, price.cachedPerMillion, price.outputPerMillion).any { it != null && it > 0.0 }
    if ((requests == null && (price.perRequest ?: 0.0) > 0.0) ||
        (chargesByToken && input <= 0 && total.completionTokens <= 0 && (price.perRequest == null || receipts.isEmpty()))) return ReplyUsageReadout(rate, null, false)
    val slice = ModelUsageSlice(modelId, input, total.completionTokens.toLong(), hits, messageCount = 1, requestCount = requests ?: 0,
        billingRequests = receipts)
    val estimate = computeConversationCost(listOf(slice), priceOf)
    if (!estimate.hasAnyPrice) return ReplyUsageReadout(rate, null, false)
    val amount = estimate.cost
    if (!amount.isFinite() || amount < 0.0) return ReplyUsageReadout(rate, null, false)
    val formatted = formatCost(amount)
    return ReplyUsageReadout(rate, if (amount > 0.0 && formatted == "0") "<0.000001" else formatted, false,
        estimate.higherRateRequests, estimate.incompleteRates || estimate.unpricedMessages > 0, estimate.unpricedMessages > 0)
}
