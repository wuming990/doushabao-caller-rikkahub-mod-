package me.rerere.rikkahub.ui.components.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.LongContextRates
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentUsageSnapshot
import me.rerere.rikkahub.agent.model.agentThreadUsageOf
import me.rerere.rikkahub.agent.model.agentUsageSnapshotOf
import me.rerere.rikkahub.data.db.dao.ModelTokenStats
import org.junit.Assert.*
import org.junit.Test

class TierPricingTest {
    private val prices = ModelPrice(10.0, 20.0, 1.0, 0.25, LongContextRates(272000))
    private val below = BillingRequest(150000, 0, 0)
    private val above = BillingRequest(300000, 200000, 10000)

    private fun price(rows: List<BillingRequest>, p: ModelPrice = prices) = computeConversationCost(
        listOf(ModelUsageSlice("a", 450000, 10000, 200000, 1, 2, rows)),
    ) { p }

    @Test fun `two legitimate requests and a new tariff can be repriced independently`() {
        val data = listOf(below, above)
        val result = price(data)
        assertEquals(4.8, result.cost, 1e-10)
        assertEquals(1, result.higherRateRequests)
        assertFalse(result.incompleteRates)
        assertEquals(3.4, price(data, prices.copy(longContextRates = LongContextRates(300000))).cost, 1e-10)
    }

    @Test fun `one message continued by a second model is still one message`() {
        val split = ModelUsageSlice("a", 450000, 10000, 200000, 1, 2,
            listOf(below.copy(modelId = "a"), above.copy(modelId = "b")))
        val value = computeConversationCost(listOf(split)) { prices }
        assertEquals(4.8, value.cost, 1e-10)
        assertEquals(1, value.pricedMessages)
        assertEquals(2, value.pricedModels)
        assertEquals(1, computeConversationCost(listOf(split)) { null }.unpricedMessages)
    }

    @Test fun `legacy multi-request totals are not a request`() {
        val result = price(emptyList())
        assertTrue(result.incompleteRates)
        assertEquals(0, result.higherRateRequests)
        assertEquals(3.4, result.cost, 1e-10)
    }

    @Test fun `known part of old history gets its own rate only once`() {
        val result = price(listOf(above))
        assertTrue(result.incompleteRates)
        assertEquals(1, result.higherRateRequests)
        assertEquals(4.8, result.cost, 1e-10)
    }

    @Test fun `inconsistent rows cannot double the stored total`() {
        val result = price(listOf(above, above))
        assertTrue(result.incompleteRates)
        assertEquals(3.4, result.cost, 1e-10)
    }

    @Test fun `flat pricing remains unchanged with missing input and multiple calls`() {
        val result = price(emptyList(), ModelPrice(perRequest = 1.75, longContextRates = LongContextRates(10)))
        assertEquals(3.5, result.cost, 1e-10)
        assertFalse(result.incompleteRates)
    }

    @Test fun `cache is part of input but is priced separately even if base cached price is blank`() {
        val call = ModelUsageSlice("c", 300000, 10000, 200000, 1, 1, listOf(above))
        val total = computeConversationCost(listOf(call)) {
            ModelPrice(10.0, 20.0, null, null, LongContextRates(272000, 2.0, 0.5, 1.5))
        }
        assertEquals(3.3, total.cost, 1e-10)
    }

    @Test fun `model totals count unique model and all messages`() {
        val call = ModelUsageSlice("a", 150000, 0, 0, 1, 1, listOf(below))
        val total = computeConversationCost(listOf(call, call, call.copy(modelId = "b"))) {
            if (it == "a") prices else prices.copy(longContextRates = LongContextRates(100000))
        }
        assertEquals(6.75, total.cost, 1e-10)
        assertEquals(3, total.pricedMessages)
        assertEquals(2, total.pricedModels)
        assertEquals(1, total.higherRateRequests)
    }

    @Test fun `legacy confirmed single and unverified count are distinct`() {
        val known = ModelTokenStats("a", 300000, 10000, 200000, 1, 1, null, 1)
        assertEquals(listOf(above), known.pricingReceipts())
        assertTrue(known.copy(verifiedSingle = 0).pricingReceipts().isEmpty())
        assertTrue(known.copy(billingJson = "bad").pricingReceipts().isEmpty())
        assertEquals(listOf(above), known.copy(billingJson = Json.encodeToString(listOf(above))).pricingReceipts())
    }

    @Test fun `new message keeps only the counters for pricing and no extra reasoning text`() {
        val rows = listOf(BillingRequest.from(TokenUsage(300000, 10000, 200000, 310000, 9000)))
        assertEquals(listOf(above), rows)
        assertEquals("""[{"i":300000,"c":200000,"o":10000}]""", Json.encodeToString(rows))
        val msg = UIMessage.assistant("a").copy(billingRequests = rows)
        assertEquals(rows, Json.decodeFromString<UIMessage>(Json.encodeToString(msg)).billingRequests)
        val legacy = UIMessage.assistant("a").copy(cumulativeUsage = TokenUsage(300000, 10000, 200000))
        assertTrue(legacy.knownBillingRequests().isEmpty())
        assertEquals(rows, legacy.copy(cumulativeRequestCount = 1).knownBillingRequests())
    }

    @Test fun `agent repeat events do not charge twice or mix different models`() {
        fun event(model: String, id: String, receipt: BillingRequest): AgentEvent {
            val msg = UIMessage.assistant("test").copy(
                cumulativeUsage = TokenUsage(receipt.input, receipt.output, receipt.cached),
                cumulativeRequestCount = 1, billingRequests = listOf(receipt),
            )
            val snapshot = agentUsageSnapshotOf(model, listOf(msg))!!
            return AgentEvent(id, "thread", "TOKEN_USAGE", AgentUsageSnapshot.encode(snapshot))
        }
        val first = event("a", "one", below)
        val all = agentThreadUsageOf(listOf(first, first, event("a", "two", above), event("b", "three", above)))
        val usage = all.getValue("thread")
        assertEquals(3, usage.requests)
        assertEquals(listOf(below, above), usage.byModel.first { it.modelId == "a" }.billingRequests)
        assertEquals(listOf(above), usage.byModel.first { it.modelId == "b" }.billingRequests)
    }

    @Test fun `old model has no premium and custom decimal rates survive a settings roundtrip`() {
        val blank = Json.decodeFromString<Model>("{}")
        assertNull(blank.longContextRates)
        val rates = LongContextRates(272000, 2.0, 0.25, 1.5)
        assertEquals(rates, Json.decodeFromString<Model>(Json.encodeToString(blank.copy(longContextRates = rates))).longContextRates)
    }
}
