package me.rerere.rikkahub.data.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.account.GoogleUsage
import me.rerere.rikkahub.data.ai.account.QuotaLine
import me.rerere.rikkahub.data.ai.account.parseQuotaJson
import me.rerere.rikkahub.data.ai.account.quotaAmount
import me.rerere.rikkahub.data.ai.account.quotaFraction
import java.time.OffsetDateTime

// v1090: agy usage --json 按组报告剩余量，不从 token 计数推算额度。
internal fun parseAcpQuota(raw: String, now: Long): GoogleUsage {
    val root = parseQuotaJson(raw) as? JsonObject ?: error("Invalid usage response")
    require(root["status"] == JsonPrimitive("SUCCESS")) { "Usage request failed" }
    val command = root["command"] as? JsonObject ?: error("Missing usage command")
    require(command["name"] == JsonPrimitive("usage")) { "Unexpected usage command" }
    val data = command["data"] as? JsonObject ?: error("Missing usage data")
    for (part in listOf(root, command, data)) {
        val error = part["error"]
        require(error == null || error == JsonNull) { "Usage request failed" }
    }
    val groups = data["groups"] as? JsonArray ?: error("Missing usage groups")
    val lines = buildList {
        for (group in groups) {
            if (group !is JsonObject) continue
            val name = group.text("name") ?: continue
            val buckets = group["buckets"] as? JsonArray ?: continue
            for (bucket in buckets) {
                if (bucket is JsonObject) bucket.toQuotaLine(name)?.let { add(it) }
            }
        }
    }
    require(lines.isNotEmpty()) { "No usable usage buckets" }
    return GoogleUsage(now, lines)
}

private fun JsonObject.text(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.ifEmpty { null }

private fun JsonObject.toQuotaLine(group: String): QuotaLine? {
    val label = text("window")
    val amount = get("remaining_amount").quotaAmount()
    val remaining = get("remaining_fraction").quotaFraction()
    if (remaining == null && amount == null) return null
    val window = when (label?.lowercase()?.replace('-', '_')) {
        "5h", "5_hour", "five_hour" -> "5 小时"
        "weekly", "1w", "7d", "seven_day" -> "每周"
        else -> label ?: text("name") ?: if (amount!=null) "余额" else "额度"
    }
    val resetAt = text("reset_time")?.let {
        runCatching {
            OffsetDateTime.parse(it).takeIf { time -> time.year > 1970 }?.toInstant()?.toEpochMilli()
        }.getOrNull()
    }
    return QuotaLine(group, window, remaining, resetAt, amount)
}
