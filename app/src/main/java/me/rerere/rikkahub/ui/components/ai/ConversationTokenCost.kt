package me.rerere.rikkahub.ui.components.ai

import java.util.Locale
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.provider.LongContextRates
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.datastore.Settings

/**
 * v301：按用户自己填的单价，把「本对话 token 明细」里的花费估出来。
 *
 * 为什么是「估算」而不是「结算」：
 * - 单价由用户在中转站/官网看到的价格自己填（每 100 万 token 多少钱），各家不同、还会变；
 * - 服务商报的 token 数本身可能有偏差（缓存口径、思考是否计入等各家不一样）；
 * - 这里**只算这个对话里 AI 回答的消耗**，不含起标题/生成建议/压缩/翻译等后台调用，
 *   也不含子代理的消耗 —— 界面必须如实标注，不能让用户拿这个数去跟账单对质。
 *
 * 所以这里全部是纯函数：输入「按模型分组的用量」+「单价查询」，输出一个数。
 * 真单测见 ConversationTokenCostTest（不读源码字符串，直接喂数据）。
 */

/**
 * v1032：「模型 id 字符串 → 用户填的单价」这条查表，全项目只留这一份。
 *
 * 为什么要抽出来：本对话明细与子代理明细必须按同一套单价算钱。两处各写一遍的话，
 * 任何一处漏了缓存价或按次价，同一个模型在两个界面会算出两个不同的金额，
 * 用户拿哪个都对不上账单 —— 这类「同一件事两个数」是最难自查的毛病。
 */
fun modelPriceLookup(settings: Settings): (String?) -> ModelPrice? {
    val modelsById = settings.providers.flatMap { provider -> provider.models }.associateBy { model -> model.id }
    return { rawModelId ->
        rawModelId
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?.let { modelsById[it] }
            ?.let { model ->
                ModelPrice(
                    inputPerMillion = model.inputPricePerMillion,
                    outputPerMillion = model.outputPricePerMillion,
                    cachedPerMillion = model.cachedPricePerMillion,
                    perRequest = model.requestPrice,
                    longContextRates = model.longContextRates,
                )
            }
    }
}

/** 一个模型的单价（每 100 万 token）。null = 用户没填这一项。 */
data class ModelPrice(
    val inputPerMillion: Double? = null,
    val outputPerMillion: Double? = null,
    val cachedPerMillion: Double? = null,
    /** v304：按次价格 —— 每一次模型请求多少钱。 */
    val perRequest: Double? = null,
    val longContextRates: LongContextRates? = null,
) {
    /** 三档单价全都没填 = 这个模型没法定价（只有缓存价没有意义）。 */
    val isUsable: Boolean get() =
        inputPerMillion != null || outputPerMillion != null || perRequest != null
}

/** 按「生成这条回答的模型」分组后的一段用量。 */
data class ModelUsageSlice(
    val modelId: String? = null,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val messageCount: Int = 0,
    /** v304：这一组消息一共发出去多少次模型请求。 */
    val requestCount: Int = 0,
    val billingRequests: List<BillingRequest> = emptyList(),
)

/**
 * 算钱结果。
 *
 * @param cost 估算花费（货币单位由用户填单价时决定，界面不追加符号）
 * @param pricedMessages 计入价格的消息条数
 * @param unpricedMessages 有用量、但模型没填价格（或模型已删）而**没被计入**的消息条数
 * @param pricedModels 参与计算的模型个数
 */
data class ConversationCost(
    val cost: Double = 0.0,
    val pricedMessages: Int = 0,
    val unpricedMessages: Int = 0,
    val pricedModels: Int = 0,
    val higherRateRequests: Int = 0,
    val incompleteRates: Boolean = false,
) {
    /** 一条有用量的消息都没定上价 —— 界面不该显示「≈ 0」骗人。 */
    val hasAnyPrice: Boolean get() = pricedMessages > 0
}

/**
 * 按模型单价算总花费。
 *
 * 公式（每个模型分别算再相加）：
 * ```
 * (输入token − 缓存token) × 输入价 + 缓存token × 缓存价 + 输出token × 输出价
 * ───────────────────────────────────────────────────────────────  （单价按每百万 token）
 *                          1,000,000
 *                  + 请求次数 × 按次价格（这一项是单价 × 次数，不除 1,000,000）
 * ```
 * 几条刻意定下的口径（都是为了不把数算得比真实更小或更大）：
 * - **缓存价留空 → 按输入价算**。缓存那部分 token 现实里不是免费的；按 0 算会明显少报。
 *   想按 0 算就自己填 0。
 * - 只填了其中一项价（比如只填输出价）时，另一项按 0 算 —— 这是用户的显式选择，不替他猜。
 * - 按次价格与 token 单价可以同时填，两边各自算再相加；只填按次价也算定过价（按次计费的中转站就是这种）。
 * - 缓存 token 数超过输入 token 数时按输入数封顶（服务商口径不一致时不至于算出负数）。
 * - 模型没填价 / 模型已删 → 这一段**完全不计入**，只累加「未计入条数」，不用 0 冒充。
 */
fun computeConversationCost(
    slices: List<ModelUsageSlice>,
    priceOf: (String?) -> ModelPrice?,
): ConversationCost {
    var cost = 0.0
    var pricedMessages = 0
    var unpricedMessages = 0
    val pricedModels = mutableSetOf<String?>()
    var higherRateRequests = 0
    var incompleteRates = false

    // v1061: a single message can have multiple prices, but is counted only once per category.
    val pricedRows = mutableSetOf<Int>()
    val unpricedRows = mutableSetOf<Int>()
    slices.flatMapIndexed { index, original -> original.byReceiptOwner().map { index to it } }.forEach { (index, slice) ->
        // v304：只报了请求次数、没报 token 的消息（按次计费的中转站可能整趟都不报用量）
        // 也要算成「这条消息有消耗」—— 否则整行花费会被「一条都没定价」的判据藏起来，
        // 明明按次算出了钱却看不到（审查位指出的连带问题）。
        val countedMessages = slice.messageCount.coerceAtLeast(0)
            .coerceAtLeast(if (slice.requestCount > 0) 1 else 0)
        val price = priceOf(slice.modelId)
        if (price == null || !price.isUsable) {
            if (unpricedRows.add(index)) unpricedMessages += countedMessages
            return@forEach
        }
        val prompt = slice.promptTokens.coerceAtLeast(0L)
        val completion = slice.completionTokens.coerceAtLeast(0L)
        val cached = slice.cachedTokens.coerceIn(0L, prompt)
        val plainInput = prompt - cached

        val inputPrice = price.inputPerMillion ?: 0.0
        val outputPrice = price.outputPerMillion ?: 0.0
        val cachedPrice = price.cachedPerMillion ?: inputPrice

        // v1061: only individual input counts can qualify. Keep any unclassified remainder at base rates.
        val rates = price.longContextRates
        if (prompt == 0L && completion == 0L && slice.requestCount > 0 &&
            (price.perRequest == null) && (inputPrice > 0.0 || outputPrice > 0.0 || cachedPrice > 0.0)) {
            if (unpricedRows.add(index)) unpricedMessages += countedMessages
            return@forEach
        }
        val threshold = rates?.threshold
        var tierInput = 0L
        var tierCached = 0L
        var tierOutput = 0L
        if (rates != null && threshold != null && threshold > 0 && countedMessages > 0 &&
            (inputPrice > 0.0 || cachedPrice > 0.0 || outputPrice > 0.0)
        ) {
            val rows = slice.billingRequests
            var knownInput = 0L
            var knownCached = 0L
            var knownOutput = 0L
            var hits = 0
            var missing = rows.isEmpty() || rows.size < slice.requestCount
            for (row in rows) {
                if (row.input <= 0 || row.output < 0 || row.cached !in 0..row.input) {
                    missing = true
                    continue
                }
                knownInput += row.input
                knownCached += row.cached
                knownOutput += row.output
                if (row.input > threshold) {
                    hits++
                    tierInput += row.input - row.cached
                    tierCached += row.cached
                    tierOutput += row.output
                }
            }
            // Inconsistent imported data must not produce negative balances or double-price the same tokens.
            if (knownInput - knownCached > plainInput || knownCached > cached || knownOutput > completion ||
                (slice.requestCount > 0 && rows.size > slice.requestCount)
            ) {
                missing = true
                tierInput = 0L
                tierCached = 0L
                tierOutput = 0L
            } else {
                higherRateRequests += hits
            }
            if (missing || knownInput != prompt || knownCached != cached || knownOutput != completion) {
                incompleteRates = true
            }
        }
        cost += (plainInput - tierInput) / 1_000_000.0 * inputPrice
        cost += (cached - tierCached) / 1_000_000.0 * cachedPrice
        cost += (completion - tierOutput) / 1_000_000.0 * outputPrice
        if (rates != null && tierInput + tierCached > 0) {
            fun safe(value: Double) = value.takeIf { it.isFinite() && it >= 0.0 } ?: 2.0
            cost += tierInput / 1_000_000.0 * inputPrice * safe(rates.input)
            cost += tierCached / 1_000_000.0 * cachedPrice * safe(rates.cached)
            cost += tierOutput / 1_000_000.0 * outputPrice * safe(rates.output)
        }
        // v304：按次计费 —— 单价是「每一次请求多少钱」，不除以 1,000,000。
        cost += (price.perRequest ?: 0.0) * slice.requestCount.coerceAtLeast(0)
        if (pricedRows.add(index)) pricedMessages += countedMessages
        pricedModels += slice.modelId
    }

    return ConversationCost(
        cost = cost,
        pricedMessages = pricedMessages,
        unpricedMessages = unpricedMessages,
        pricedModels = pricedModels.size,
        higherRateRequests = higherRateRequests,
        incompleteRates = incompleteRates,
    )
}

/**
 * 花费显示：金额一般很小（一次对话几分钱），所以按量级决定小数位，并去掉无意义的尾零。
 * 用 [Locale.US] 固定小数点 —— 否则在「逗号当小数点」的语言下会显示成 1,23，测试也会飘。
 */
fun formatCost(value: Double): String {
    if (value.isNaN() || value <= 0.0) return "0"
    val text = when {
        value < 0.0001 -> String.format(Locale.US, "%.6f", value)
        value < 1.0 -> String.format(Locale.US, "%.4f", value)
        else -> String.format(Locale.US, "%.2f", value)
    }
    val trimmed = text.trimEnd('0').trimEnd('.')
    return trimmed.ifEmpty { "0" }
}


/** v1061: a tool approval can continue the same reply on a different model.
 * Account the known calls under their own tariffs and leave only the legacy remainder on the message.
 */
internal fun ModelUsageSlice.byReceiptOwner(): List<ModelUsageSlice> {
    if (billingRequests.none { it.modelId != null && it.modelId != modelId }) return listOf(this)
    val rows = billingRequests
    val knownInput = rows.sumOf { it.input.toLong() }
    val knownOutput = rows.sumOf { it.output.toLong() }
    val knownCached = rows.sumOf { it.cached.toLong() }
    if (rows.any { it.input < 0 || it.output < 0 || it.cached !in 0..it.input } ||
        knownInput > promptTokens || knownOutput > completionTokens || knownCached > cachedTokens ||
        knownInput - knownCached > promptTokens - cachedTokens || rows.size > requestCount
    ) return listOf(copy(billingRequests = emptyList()))
    return buildList {
        rows.groupBy { it.modelId ?: modelId }.forEach { (owner, group) ->
            add(ModelUsageSlice(owner, group.sumOf { it.input.toLong() }, group.sumOf { it.output.toLong() },
                group.sumOf { it.cached.toLong() }, 1, group.size, group))
        }
        if (knownInput < promptTokens || knownOutput < completionTokens || requestCount > rows.size) {
            add(ModelUsageSlice(modelId, promptTokens - knownInput, completionTokens - knownOutput,
                cachedTokens - knownCached, 1, requestCount - rows.size))
        }
    }
}
