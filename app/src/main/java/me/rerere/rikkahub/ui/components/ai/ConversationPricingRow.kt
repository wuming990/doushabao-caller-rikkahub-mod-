package me.rerere.rikkahub.ui.components.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.core.BillingRequest
import me.rerere.rikkahub.data.db.dao.ModelTokenStats


private val receiptJson = Json { ignoreUnknownKeys = true }

internal fun ModelTokenStats.pricingReceipts(): List<BillingRequest> {
    val raw = billingJson
    if (raw != null && raw != "[]") {
        return try {
            receiptJson.decodeFromString<List<BillingRequest>>(raw)
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }
    if (verifiedSingle != 1 || requestCount != 1 || promptTokens !in 1L..Int.MAX_VALUE.toLong() ||
        completionTokens !in 0L..Int.MAX_VALUE.toLong()) return emptyList()
    return listOf(BillingRequest(promptTokens.toInt(), cachedTokens.coerceIn(0L, promptTokens).toInt(), completionTokens.toInt()))
}
