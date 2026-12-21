package me.rerere.rikkahub.data.repository

/** v1061: reserve unreadable historical rows without copying or re-encoding their data. */
internal class RetainedNodeSlots(private val reserved: Set<Int>) {
    private var cursor = 0

    fun next(): Int {
        while (cursor in reserved) cursor++
        return cursor++
    }
}
