package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.ai.core.IncrementalUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficLedgerRegressionTest {
    @Test
    fun threeInterruptionsSealOnlyTheLastRawSnapshotOfEachAttempt() {
        val ledger = RoundTablePageLedger()
        val page = UIMessage.assistant("draft")
        fun checkDisplay(raw: UIMessage, expected: IncrementalUsage) {
            repeat(2) {
                assertEquals(expected, ledger.display(raw).incrementalUsage)
            }
        }

        ledger.begin(page.id, 1, null)
        val first = page.copy(incrementalUsage = IncrementalUsage(2, 1, 100L))
        checkDisplay(first, IncrementalUsage(2, 1, 100L))

        // Pass the interrupted attempt's raw frame, not the displayed page total.
        ledger.begin(page.id, 2, first)
        checkDisplay(page.copy(incrementalUsage = IncrementalUsage(1, 1, 20L)), IncrementalUsage(3, 2, 120L))
        val second = page.copy(incrementalUsage = IncrementalUsage(3, 2, 70L))
        checkDisplay(second, IncrementalUsage(5, 3, 170L))

        ledger.begin(page.id, 3, second)
        val third = page.copy(incrementalUsage = IncrementalUsage(1, 0, 0L))
        checkDisplay(third, IncrementalUsage(6, 3, 170L))

        ledger.begin(page.id, 4, third)
        checkDisplay(page, IncrementalUsage(6, 3, 170L))
        val fourth = page.copy(incrementalUsage = IncrementalUsage(2, 1, 40L))
        checkDisplay(fourth, IncrementalUsage(8, 4, 210L))
    }

    @Test
    fun trafficAloneCanChangeAReceiptWithoutTokenOrBillingData() {
        val traffic = IncrementalUsage(2, 1, 80L)
        val saved = UIMessage.assistant("draft").copy(incrementalUsage = traffic)

        assertTrue(roundTableReceiptChanged(null, saved))
        assertFalse(roundTableReceiptChanged(saved, saved.copy()))
        assertTrue(roundTableReceiptChanged(saved, saved.copy(incrementalUsage = traffic.copy(requests = 3))))
        assertTrue(roundTableReceiptChanged(saved, saved.copy(incrementalUsage = traffic.copy(hits = 2))))
        assertTrue(roundTableReceiptChanged(saved, saved.copy(incrementalUsage = traffic.copy(savedBytes = 90L))))
    }

    @Test
    fun trafficReceiptReplacesTheAbsoluteSnapshotWithoutOverwritingEditedText() {
        val saved = UIMessage.assistant("edited answer").copy(incrementalUsage = IncrementalUsage(1, 0, 0L))
        val node = MessageNode.of(saved)
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val raw = saved.copy(
            parts = listOf(UIMessagePart.Text("stale stream text")),
            incrementalUsage = IncrementalUsage(3, 2, 150L),
        )

        val updated = checkNotNull(conversation.withRoundTableReceipt(node.id, raw))
        assertEquals(saved.copy(incrementalUsage = raw.incrementalUsage), updated.messageNodes.single().currentMessage)
        assertNull(updated.withRoundTableReceipt(node.id, raw))
    }
}
