package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import org.junit.Assert.*
import org.junit.Test

class RecoveredContentTest {
    private val broken = JsonInstant.encodeToString(listOf(UIMessage.assistant("valid 👜n and \"trailing\"")))
        .replace("\\\"trailing", "👜\"trailing")
    private fun read(value: String) = JsonInstant.decodeFromString<List<UIMessage>>(value.splitSqliteMergedSurrogates())

    @Test fun `price and translation edits keep the exact original body of a recovered message`() {
        val seen = read(broken).single()
        val edited = seen.copy(translation = "translated", cumulativeRequestCount = 7)
        val saved = mergeRecoveredContent(broken, listOf(edited))
        assertTrue(saved.contains("valid 👜n and 👜"))
        val next = read(saved).single()
        assertEquals("translated", next.translation)
        assertEquals(7, next.cumulativeRequestCount)
        assertEquals(seen.parts, next.parts)
    }
    @Test fun `a valid emoji in a new translation or branch is never repaired as a broken escape`() {
        val before = read(broken).single()
        val translation = "valid 👜n and 🐢, literal \\ and \"quoted\""
        val edited = before.copy(translation = translation, cumulativeRequestCount = 8)
        val branch = UIMessage.assistant("other 👜n with 🐢")
        val saved = mergeRecoveredContent(broken, listOf(edited, branch))
        assertTrue(saved.contains("valid 👜n and 👜"))
        val reopened = read(saved)
        assertEquals(translation, reopened.first().translation)
        assertEquals(8, reopened.first().cumulativeRequestCount)
        assertEquals(branch.parts, reopened.last().parts)
        val again = mergeRecoveredContent(saved, listOf(reopened.first().copy(cumulativeRequestCount = 9), branch))
        assertEquals(translation, read(again).first().translation)
        assertTrue(again.contains("valid 👜n and 👜"))
    }

    @Test fun `a new alternative does not rewrite the prior branch`() {
        val first = read(broken).single()
        val saved = mergeRecoveredContent(broken, listOf(UIMessage.assistant("second"), first))
        assertTrue(saved.contains("valid 👜n and 👜"))
        assertEquals(first.id, read(saved).last().id)
    }
    @Test fun `explicitly changed content is not reverted`() {
        val first = read(broken).single()
        val edited = first.copy(parts = UIMessage.assistant("new body").parts)
        val saved = mergeRecoveredContent(broken,listOf(edited))
        assertFalse(saved.contains("valid 👜n"))
        assertEquals(edited.parts, read(saved).single().parts)
    }
}
