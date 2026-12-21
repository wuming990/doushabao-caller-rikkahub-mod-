package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.*
import kotlin.uuid.Uuid
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.LongContextRates
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.agent.model.agentUsageSnapshotOf
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import org.junit.Assert.*
import org.junit.Test

class BillingContinuityTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val a = Uuid.random()
    private val b = Uuid.random()
    private val usage = TokenUsage(350000, 0)
    private fun mixed(owner: Uuid): UIMessage {
        val base = UIMessage.assistant("test").copy(modelId = owner, cumulativeRequestCount = 2, cumulativeUsage = usage)
        val rows = json.parseToJsonElement("""[{"i":150000,"m":"$a"},{"i":200000,"m":"$b"}]""")
        return json.decodeFromJsonElement(JsonObject(json.encodeToJsonElement(base).jsonObject + ("billingRequests" to rows)))
    }
    private fun price(key: String?): ModelPrice = if (key == a.toString()) {
        ModelPrice(inputPerMillion = 10.0, perRequest = 0.1, longContextRates = LongContextRates(100000))
    } else {
        ModelPrice(inputPerMillion = 10.0, perRequest = 0.3, longContextRates = LongContextRates(500000))
    }
    @Test fun `stream retains A as display model but bills both owners`() {
        assertEquals("5.4", replyUsageReadout(mixed(a), usage, ::price).cost)
    }
    @Test fun `nonstream displays B without reassigning A receipts`() {
        assertEquals("5.4", replyUsageReadout(mixed(b), usage, ::price).cost)
    }
    @Test fun `after reopening the separate model tariffs can be changed`() {
        val msg = json.decodeFromString<UIMessage>(json.encodeToString(mixed(b)))
        val result = replyUsageReadout(msg, usage) { price(it).copy(longContextRates = null) }
        assertEquals("3.9", result.cost)
    }
    @Test fun `one removed model cannot reprice the missing share at the other rate`() {
        val result = replyUsageReadout(mixed(a), usage) { if (it == b.toString()) null else price(it) }
        assertEquals("3.1", result.cost)
        assertTrue(result.incompleteRates)
    }
    @Test fun `confirmed request counts are kept even without a token report`() {
        val msg = UIMessage.assistant("ok").copy(modelId = a, cumulativeRequestCount = 2)
        assertEquals(2, agentUsageSnapshotOf(a.toString(), listOf(msg))?.requests)
        assertEquals("0.5", replyUsageReadout(msg, TokenUsage()) { ModelPrice(perRequest = 0.25) }.cost)
    }
}
