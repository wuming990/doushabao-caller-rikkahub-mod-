package me.rerere.rikkahub.ui.floating

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.InboxState
import org.junit.Assert.*
import org.junit.Test

class PhoneHistoryTest {
    private val action = UIMessagePart.Tool("call", "phone_use", "{}", output = listOf(UIMessagePart.Text("tool-private")))
    private fun state(vararg parts: UIMessagePart): FloatingChatUiState {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
        val c = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(reply.toMessageNode()))
        return buildFloatingChatUiState(c, reply.id, true, null, InboxState(), null)
    }
    @Test fun retainsTextBeforeToolAndMoreThan1200Characters() {
        val long = "正文".repeat(9000)
        val v = state(UIMessagePart.Text("从这里开始"), action, UIMessagePart.Text(long))
        assertEquals("从这里开始\n\n$long", v.phoneText)
        assertEquals(long, v.preview)
    }
    @Test fun toolOutputAndReasoningAreNotPartOfTranscript() {
        val v = state(UIMessagePart.Reasoning("private"), UIMessagePart.Text("第一段"), action, UIMessagePart.Text("  "), UIMessagePart.Text("第二段"))
        assertEquals("第一段\n\n第二段", v.phoneText)
    }
    @Test fun ordinaryConversationStillUsesLastPart() {
        val v = state(UIMessagePart.Text("a"),UIMessagePart.Text("b"))
        assertNull(v.phoneText);assertEquals("b",v.preview)
    }
    @Test fun noToolPayloadWithoutAssistantText() { assertTrue(state(action).phoneText.isNullOrEmpty()) }
    @Test fun noEarlierMessageFromAnotherChat() {
        state(UIMessagePart.Text("other"),action)
        assertEquals("now",state(action,UIMessagePart.Text("now")).phoneText)
    }
}
