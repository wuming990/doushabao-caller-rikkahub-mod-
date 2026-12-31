package me.rerere.rikkahub.data.gemini

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.ai.account.GoogleUsage
import me.rerere.rikkahub.data.ai.account.QuotaLine
import me.rerere.rikkahub.data.ai.account.parseQuotaJson
import me.rerere.rikkahub.data.ai.account.quotaAmount
import me.rerere.rikkahub.data.ai.account.quotaFraction

// v1090: Gemini Web 的 usage_level 是已用比例，不是剩余次数。
internal const val WEB_USAGE_RPC = "jSf9Qc"

internal fun parseWebQuota(rows: List<JsonArray>, now: Long): GoogleUsage {
    val row = rows.singleOrNull { it.getOrNull(1) == JsonPrimitive(WEB_USAGE_RPC) }
        ?: error("Missing or ambiguous quota response")
    val status = row.getOrNull(5)
    if (status != null && status != JsonNull) {
        require(status is JsonArray) { "Invalid quota status" }
        val code = status.firstOrNull()
        require(code == null || code == JsonNull || (code as? JsonPrimitive)?.content == "0") {
            "Quota request failed"
        }
    }
    require(row.first() == JsonPrimitive("wrb.fr")) { "Invalid quota response" }
    val payload = row.getOrNull(2) as? JsonPrimitive
    require(payload != null && payload.isString) { "Missing quota payload" }
    val body = parseQuotaJson(payload.content) as? JsonArray ?: error("Invalid quota payload")
    val tier = when ((body.getOrNull(0) as? JsonPrimitive)?.intOrNull) {
        1 -> "Free"
        2 -> "Pro"
        3, 6 -> "Ultra"
        4 -> "Plus"
        else -> null
    }
    val metrics = body.getOrNull(1) as? JsonArray ?: error("Missing quota metrics")
    val lines = metrics.mapNotNull { (it as? JsonArray)?.toQuotaLine() }
    require(lines.isNotEmpty()) { "No usable quota metrics" }
    return GoogleUsage(now, lines, tier)
}

private fun JsonArray.toQuotaLine(): QuotaLine? {
    val type = (getOrNull(2) as? JsonPrimitive)?.intOrNull
    val window = when (type) {
        1 -> "5 小时"
        2 -> "每周"
        3 -> {
            val amount = getOrNull(0).quotaAmount() ?: return null
            return QuotaLine("Gemini", "AI 点数", amount = amount)
        }
        else -> return null
    }
    val used = getOrNull(1).quotaFraction() ?: return null
    val reset = (getOrNull(3) as? JsonArray)?.firstOrNull() as? JsonArray
    val seconds = (reset?.firstOrNull() as? JsonPrimitive)?.longOrNull
    val resetAt = seconds?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000)
    return QuotaLine("Gemini", window, java.math.BigDecimal.ONE.subtract(java.math.BigDecimal.valueOf(used)).toDouble(), resetAt)
}
