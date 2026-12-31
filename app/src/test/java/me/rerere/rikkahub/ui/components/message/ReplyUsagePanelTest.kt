package me.rerere.rikkahub.ui.components.message

import java.io.File
import kotlin.uuid.Uuid
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import org.junit.Assert.*
import org.junit.Test

class ReplyUsagePanelTest {
    private val m = UIMessage.assistant("reply").copy(modelId = Uuid.random(), cumulativeRequestCount = 3, stepCount = 1)
    private val totals = TokenUsage(promptTokens = 1_000_000, cachedTokens = 750_000, completionTokens = 100_000, reasoningTokens = 60_000)
    private val prices = ModelPrice(inputPerMillion = 2.0, cachedPerMillion = 0.5, outputPerMillion = 4.0, perRequest = 0.1)

    @Test fun screenshotUsesAll53RequestsNotLastContext() {
        val t = TokenUsage(25_568_135, 45_398, 25_062_272)
        val r = replyUsageReadout(m.copy(lastUsage = TokenUsage(531_088, 687, 530_304), cumulativeRequestCount = 53), t) { ModelPrice(perRequest = 0.2) }
        assertEquals("98%", r.cacheRate); assertEquals("10.6", r.cost)
    }
    @Test fun billsUncachedCachedOutputAndActualRequestsOnceWithoutRebillingReasoning() {
        val r = replyUsageReadout(m, totals) { if (it == m.modelId.toString()) prices else null }
        assertEquals("1.58", r.cost); assertEquals("75%", r.cacheRate)
    }
    @Test fun secondReplyDoesNotInheritFirstRepliesTotalsOrModelPrice() {
        val other = m.copy(modelId = Uuid.random(), cumulativeRequestCount = 1)
        val lookup: (String?) -> ModelPrice? = { if (it == m.modelId.toString()) prices else ModelPrice(perRequest = 0.25) }
        replyUsageReadout(m, totals, lookup)
        val r = replyUsageReadout(other, TokenUsage(20, 2, 10), lookup)
        assertEquals("50%", r.cacheRate); assertEquals("0.25", r.cost)
    }
    @Test fun missingModelOrPriceDoesNotMeanFree() {
        for (price in listOf(null, ModelPrice())) {
            val r = replyUsageReadout(m, totals) { price }; assertNull(r.cost); assertTrue(r.noPrice)
        }
        assertEquals("0", replyUsageReadout(m, totals) { ModelPrice(inputPerMillion = 0.0) }.cost)
    }
    @Test fun withoutCachePriceCachedInputUsesNormalPrice() {
        assertEquals("2", replyUsageReadout(m, totals) { ModelPrice(inputPerMillion = 2.0) }.cost)
    }
    @Test fun oldRecordUsesRecordedStepsButDoesNotInventBillableRequests() {
        val old = m.copy(cumulativeRequestCount = null, stepCount = 4)
        assertEquals("0.4", replyUsageReadout(old, totals) { ModelPrice(perRequest = 0.1) }.cost)
        assertNull(replyUsageReadout(old.copy(stepCount = null), totals) { ModelPrice(perRequest = 0.1) }.cost)
        assertEquals("2", replyUsageReadout(old.copy(stepCount = null), totals) { ModelPrice(inputPerMillion = 2.0) }.cost)
    }
    @Test fun totalOnlyCannotMasqueradeAsZeroTokenCostButCanBeBilledPerRequest() {
        val t = TokenUsage(totalTokens = 200)
        val mixed = replyUsageReadout(m, t) { prices }; assertNull(mixed.cost); assertFalse(mixed.noPrice)
        assertEquals("0.3", replyUsageReadout(m, t) { ModelPrice(perRequest = 0.1) }.cost)
    }
    @Test fun unknownOrInconsistentCachedCountsAreNotPresentedAsKnownHits() {
        for (t in listOf(TokenUsage(100, 4, 0), TokenUsage(), TokenUsage(100, 1, 101)))
            assertEquals("—", replyUsageReadout(m, t) { null }.cacheRate)
    }
    @Test fun formatsTinyPositiveCostsAndExtremeHitRatesWithoutFalseZerosOrPerfectHits() {
        val r = replyUsageReadout(m, TokenUsage(1_000_000, 1, 1)) { ModelPrice(outputPerMillion = 0.01) }
        assertEquals("<0.000001", r.cost); assertEquals("<0.1%", r.cacheRate)
        assertEquals(">99.9%", replyUsageReadout(m, TokenUsage(1_000_000, 1, 999_999)) { null }.cacheRate)
        assertEquals("100%", replyUsageReadout(m, TokenUsage(10, 1, 10)) { null }.cacheRate)
    }

    // This integration guard supplements the arithmetic tests: both rows must be in the expanded
    // tooltip only. Do not widen the existing entry gate to replies with only a request count.
    @Test fun twoRowsOnlyInExistingPanel() {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val text = File(root, "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageNerdLine.kt").readText()
        val footer = text.substringBefore("private fun UsageDetails(")
        val panel = text.substringAfter("private fun UsageDetails(").substringBefore("private data class UsageSegment")
        assertTrue(footer.contains("!settings.displaySetting.showTokenUsage || usage == null"))
        assertTrue("reply billing is not wired to the panel's cumulative total", panel.contains("replyUsageReadout(message, total, priceOf)"))
        for (res in listOf("chat_conversation_token_cache_hit_rate", "chat_message_usage_reply_cost")) {
            assertTrue(panel.contains("R.string.$res")); assertFalse(footer.contains("R.string.$res"))
        }
    }
    @Test fun oldPositiveAndNewZeroBothCountInMixedLedger() {
        val rows = listOf(me.rerere.ai.core.BillingRequest(100,80),me.rerere.ai.core.BillingRequest(100,0,cacheReported=true))
        val value = m.copy(cumulativeRequestCount=2,billingRequests=rows)
        assertEquals("40%",replyUsageReadout(value,TokenUsage(200,1,80)){null}.cacheRate)
    }

}
