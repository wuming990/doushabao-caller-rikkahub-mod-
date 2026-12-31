package me.rerere.rikkahub.data.ai.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal

// v1090: 时间均为毫秒；余额与剩余比例独立，缺失时不补零。
@Serializable
internal data class GoogleUsage(
    val checkedAt: Long,
    val lines: List<QuotaLine>,
    val tier: String? = null,
)

@Serializable
internal data class QuotaLine(
    val group: String,
    val window: String,
    val remaining: Double? = null,
    val resetAt: Long? = null,
    val amount: String? = null,
)

internal fun parseQuotaJson(raw: String): JsonElement = try {
    Json.parseToJsonElement(raw)
} catch (_: Exception) {
    // JSON 异常可能包含原文，不透传异常链。
    throw IllegalArgumentException("Invalid quota response")
}

private val quotaNumber = Regex("""(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

private fun JsonElement?.quotaDecimal(): BigDecimal? {
    val text = (this as? JsonPrimitive)?.content ?: return null
    if (!quotaNumber.matches(text)) return null
    // 限制指数展开，避免极端输入使 toPlainString 分配巨量内存。
    return text.toBigDecimalOrNull()?.takeIf { it.scale() in -1024..1024 }
}

internal fun JsonElement?.quotaFraction(): Double? {
    val value = quotaDecimal() ?: return null
    if (value > BigDecimal.ONE) return null
    return value.toDouble().takeIf { it != 0.0 || value.signum() == 0 }
}

internal fun JsonElement?.quotaAmount(): String? = quotaDecimal()?.toPlainString()
