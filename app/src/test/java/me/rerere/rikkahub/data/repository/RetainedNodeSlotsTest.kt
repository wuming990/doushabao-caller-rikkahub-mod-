package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class RetainedNodeSlotsTest {
    @Test fun `ordinary chat stays contiguous`() {
        val slots = RetainedNodeSlots(emptySet())
        assertEquals(listOf(0, 1, 2), List(3) { slots.next() })
    }

    @Test fun `saving around unreadable rows does not replace or reorder them`() {
        val slots = RetainedNodeSlots(setOf(0, 2, 3, 6))
        assertEquals(listOf(1, 4, 5, 7, 8), List(5) { slots.next() })
    }

    @Test fun `an unreadable page is not overwritten by an appended message`() {
        val slots = RetainedNodeSlots((64 until 128).toSet())
        repeat(64) { assertEquals(it, slots.next()) }
        assertEquals(128, slots.next())
    }
}
