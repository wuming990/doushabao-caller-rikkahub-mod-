package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import me.rerere.rikkahub.ui.components.ai.ModelUsageSlice
import me.rerere.rikkahub.ui.components.ai.computeConversationCost
import me.rerere.rikkahub.ui.components.ai.formatCacheHitRate
import me.rerere.rikkahub.ui.components.ai.formatCost

internal data class ReplyUsageReadout(val cacheRate: String, val cost: String?, val noPrice: Boolean, val higherRateRequests: Int = 0, val incompleteRates: Boolean = false, val unpriced: Boolean = false)

private fun cachePercent(hits: Long, input: Long): String {
    if (input <= 0 || hits !in 0L..input) return "—"
    if (hits == 0L) return "0%"
    return when (val rounded = formatCacheHitRate(hits, input)) {
        "0%" -> "<0.1%"
        "100%" -> if (hits == input) rounded else ">99.9%"
        else -> rounded
    }
}

private fun UIMessage.replyCacheRate(total: TokenUsage): String {
    // v1096：只有逐笔回执能给出部分上报时的分母，不能拿累计输入稀释命中率。
    if (billingRequests.any { it.cacheReported != null }) {
        var input = 0L
        var hits = 0L
        var covered = 0
        for (request in billingRequests) {
            if (request.missingCacheLabel != null) continue
            input += request.input
            hits += request.cached
            covered++
        }
        if (covered == 0) return "未提供"
        val count = maxOf(billingRequests.size, cumulativeRequestCount ?: 0)
        val rate = cachePercent(hits, input)
        return if (covered == count) rate else "$rate（$covered/$count）"
    }
    // This ledger cannot distinguish an omitted cache counter from an explicit zero.
    // 旧账仍读累计正值；只有明确上报的零才是 0%。
    if (total.cacheReported == false) return "未提供"
    if (total.cacheReported == null && total.cachedTokens == 0) return "—"
    return cachePercent(total.cachedTokens.toLong(), total.promptTokens.toLong())
}

internal val BillingRequest.missingCacheLabel: String?
    get() = when {
        cacheReported == false -> "未提供"
        cacheReported == null && cached == 0 -> "未知"
        input <= 0 -> "未提供"
        cached !in 0..input -> "未知"
        else -> null
    }

internal fun BillingRequest.cacheRate(): String =
    missingCacheLabel ?: cachePercent(cached.toLong(), input.toLong())

// v1098: full, pre-incremental request data, not the actual number of uploaded bytes.
// Never infer server removals from a token difference. Never display raw protocol fields.
internal fun BillingRequest.inputDetail(previousInput: Int?): String? {
    val size = contextEvidence ?: return null
    val change = previousInput?.takeIf { input > 0 && it > input }?.minus(input)
    val reasons = size.removed.entries.filter { it.value > 0 }.map { (key, n) ->
        val cause = when (key) {
            "prefix_mismatch" -> "前文变化"
            "organization_mismatch" -> "所属空间不同"
            "end_user_mismatch" -> "用户标识不同"
            "turn_boundary" -> "轮次切换"
            "model_mismatch" -> "模型变化"
            else -> "其他原因"
        }
        "$cause $n 条"
    }
    return buildList {
        if (change != null) add("比上次有记录的输入少 $change")
        add("组包前文 ${size.items} 项，含工具结果 ${size.tools}、推理记录 ${size.reasoning}；完整请求 ${size.bytes} 字节")
        if (reasons.isNotEmpty()) add("服务端明确移除推理记录：${reasons.joinToString("、")}")
        else if (change != null) add("服务端未说明是否移除推理记录")
    }.joinToString("\n")
}

// 同一笔的传输尝试按顺序展示；不直接显示存档里的字符串。
internal fun BillingRequest.transferSummary(): String = transfers.joinToString(" → ") { code ->
    when (code) {
        "D" -> "增量已确认"
        "P" -> "增量未确认"
        "F" -> "新建连接，全量传输"
        "H" -> "历史变化，全量传输"
        "T" -> "工具或参数变化，全量传输"
        "S" -> "身份或连接条件变化，全量传输"
        "R" -> "上一轮已失效，全量发送"
        "B" -> "临时暂停增量，全量发送"
        "N" -> "未开启增量，全量模式"
        "O" -> "连接未建立，全量发送"
        "I" -> "请求不支持增量，全量发送"
        "W" -> "连接已断开，全量发送"
        "A" -> "需要验证登录，全量发送"
        "L" -> "连接达到上限，全量发送"
        "U" -> "连接被拒绝，全量发送"
        "X" -> "前序校验不符，全量传输"
        else -> "未知"
    }
}.ifEmpty { "未知" }

/** v1056: total is the same single-reply ledger shown in the expanded panel, never its context bar. */
internal fun replyUsageReadout(message: UIMessage, total: TokenUsage, priceOf: (String?) -> ModelPrice?): ReplyUsageReadout {
    val hits = total.cachedTokens.toLong()
    val input = total.promptTokens.toLong()
    val rate = message.replyCacheRate(total)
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
