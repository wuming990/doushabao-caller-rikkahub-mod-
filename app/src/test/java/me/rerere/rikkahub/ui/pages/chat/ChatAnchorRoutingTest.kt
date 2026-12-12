package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test

class ChatAnchorRoutingTest {
    @Test fun forkStartsAtTheNewUserMessageNotAnOlderMessageOrACompressionCard() {
        val earlier = UIMessage.user("earlier user text").toMessageNode()
        val checkpoint = UIMessage.user("compression checkpoint").copy(isContextCheckpoint = true).toMessageNode()
        val after = UIMessage.user("newly sent after compression").toMessageNode()
        val smart = UIMessage.user("smart compressed summary").copy(isSmartCompressionSummary = true).toMessageNode()
        val existing = listOf(earlier, checkpoint, smart)
        assertEquals(earlier.id, existing.lastAnchorableUser())
        assertNull(routedUserAnchor(emptyList(), earlier.id))
        assertNull(routedUserAnchor(existing, earlier.id))
        val pending = routedUserAnchor(existing + after, earlier.id)
        assertEquals(after.id, pending)
        val anchor = ChatScrollAnchorState()
        anchor.anchorTo(checkNotNull(pending))
        assertEquals(after.id, anchor.nodeId)
    }
}
