package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class ReportedBillTest {
    private val a = TokenUsage(150000, 20, 10000)
    private val b = TokenUsage(300000, 21, 20000)
    private val m = UIMessage.assistant("visible partial").copy(cumulativeUsage = a, cumulativeRequestCount = 1)
    private val first = listOf(BillingRequest.from(a, "A"))
    @Test fun `partial before failure bills each owner once without replacing visible text`() {
        val r = listOf(m).withReportedBill(a, null, 1, first, b, "B").single()
        assertEquals(m.parts, r.parts); assertEquals(m.id, r.id)
        assertEquals(450000, r.cumulativeUsage!!.promptTokens); assertEquals(2, r.cumulativeRequestCount)
        assertEquals(listOf("A", "B"),r.billingRequests.map { it.modelId })
    }
    @Test fun `stream updates replace the same partial rather than adding per frame`() {
        val preview = listOf(m).withReportedBill(a, null, 1, first, b, "B")
        val updated = preview.withReportedBill(a, null, 1, first, b.copy(completionTokens = 300), "B").single()
        assertEquals(320,updated.cumulativeUsage!!.completionTokens); assertEquals(2,updated.billingRequests.size)
    }
    @Test fun `a retry without usage keeps prior paid attempt without fake output`() {
        val confirmed = first + BillingRequest.from(b, "B")
        val result = listOf(m).withReportedBill(a, b, 2, confirmed, null, "B").single()
        assertEquals(450000,result.cumulativeUsage!!.promptTokens);assertEquals(2,result.cumulativeRequestCount)
        assertEquals(m.parts,result.parts)
    }
    @Test fun `no phantom receipt for failure before any usage`() {
        val msg = listOf(m)
        assertSame(msg,msg.withReportedBill(a,null,1,first,null,"B"))
    }
}
