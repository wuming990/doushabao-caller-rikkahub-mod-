package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyResumeDisplayTest {
    private val reply = UIMessage.assistant("reply").copy(resumeCount = 3)

    @Test fun noReceiptStillShowsTheActualCount() {
        assertEquals(3, reply.visibleResumeCount(true))
        assertEquals(3, reply.copy(cumulativeRequestCount = 14).visibleResumeCount(true))
        assertEquals(3, reply.copy(usage = TokenUsage()).visibleResumeCount(true))
    }

    @Test fun hiddenCountDoesNotReappearInThePresenceOfTokenData() {
        assertNull(reply.visibleResumeCount(false))
        assertNull(reply.copy(usage = TokenUsage(100, 80, 50)).visibleResumeCount(false))
    }

    @Test fun stepsAndRetriesAreNotResumes() {
        val ordinary = UIMessage.assistant("answer").copy(stepCount = 4, cumulativeRequestCount = 23)
        assertNull(ordinary.visibleResumeCount(true))
        assertNull(ordinary.copy(resumeCount = -1).visibleResumeCount(true))
        assertNull(UIMessage.user("question").copy(resumeCount = 2).visibleResumeCount(true))
    }

    @Test fun messageCopiesReportTheLatestCountNotThePreviousOne() {
        assertEquals(3, reply.visibleResumeCount(true))
        assertEquals(4, reply.copy(resumeCount = 4, lastUsage = TokenUsage(10, 5)).visibleResumeCount(true))
        assertEquals(99, reply.copy(resumeCount = 99, usage = TokenUsage(1, 1)).visibleResumeCount(true))
    }
}
