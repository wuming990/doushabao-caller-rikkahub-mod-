package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.IncrementalUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IncrementalReadoutTest {
    @Test
    fun absentOrDisabledDoesNotProvideDetails() {
        assertNull(IncrementalReadout.of(null))
        assertNull(IncrementalReadout.of(IncrementalUsage(requests = 0, hits = 0, savedBytes = 0L)))
    }

    @Test
    fun showsEffectiveRequestsAndEstimatedBodySavingsWithoutTokenData() {
        val readout = requireNotNull(IncrementalReadout.of(
            IncrementalUsage(requests = 4, hits = 3, savedBytes = 1536L)
        ))
        assertEquals("3/4 次（75%）", readout.frequency)
        assertEquals("1.5 KB", readout.estimatedSavings)
    }

    @Test
    fun keepsRequestsWhenNoneUsedIncrementalTransfer() {
        val readout = requireNotNull(IncrementalReadout.of(
            IncrementalUsage(requests = 2, hits = 0, savedBytes = 0L)
        ))
        assertEquals("0/2 次（0%）", readout.frequency)
        assertEquals("0 KB", readout.estimatedSavings)
    }

    @Test
    fun roundsFractionalPercentageAndKeepsSmallSavingsVisible() {
        val readout = requireNotNull(IncrementalReadout.of(
            IncrementalUsage(requests = 3, hits = 2, savedBytes = 1L)
        ))
        assertEquals("2/3 次（66.7%）", readout.frequency)
        assertEquals("<1 KB", readout.estimatedSavings)
    }
}
