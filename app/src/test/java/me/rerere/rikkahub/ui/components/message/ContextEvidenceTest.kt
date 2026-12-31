package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.*
import org.junit.Test
import me.rerere.ai.core.*

class ContextEvidenceTest {
    @Test fun noConclusionsOnLegacyRecords() { assertNull(BillingRequest(input=100).inputDetail(200)) }
    @Test fun tokenDropIsNotPresentedAsRemoval() {
        val r=BillingRequest(input=122264,contextEvidence=CodexInputSize(40,23,2,633375L))
        val detail=r.inputDetail(185787)!!
        assertTrue(detail.contains("63523")); assertTrue(detail.contains("未说明"));assertFalse(detail.contains("明确移除"))
    }
    @Test fun evidenceDoesNotEvenEchoAnUnrecognisedLabel() {
        val r=BillingRequest(input=122264,contextEvidence=CodexInputSize(40,23,2,633375L,mapOf("prefix_mismatch" to 2,"secret-id" to 4)))
        val text=r.inputDetail(185787)!!
        assertTrue(text.contains("前文变化 2 条")); assertTrue(text.contains("其他原因 4 条"));assertFalse(text.contains("secret"))
    }
}
