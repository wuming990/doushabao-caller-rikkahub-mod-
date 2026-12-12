package me.rerere.rikkahub.ui.pages.setting.components

import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.*
import org.junit.Test

class DraftDiskBoundaryTest {
    private val original = listOf(UIMessagePart.Text("PREVIOUS_MESSAGE_PRIVATE"), UIMessagePart.Image("file:///old.png"))
    private val id = Uuid.parse("11111111-1111-4111-8111-111111111111")
    private fun codec() = try { Class.forName("me.rerere.rikkahub.data.files.DraftDiskCodecKt") }
        catch (_: ClassNotFoundException) { throw AssertionError("private draft codec not yet wired") }
    private fun pack(draft: ChatDraft) = codec().getDeclaredMethod("packChatDraft", ChatDraft::class.java).invoke(null, draft) as String
    private fun unpack(s: String, existing: (Uuid) -> List<UIMessagePart>?) = codec().getDeclaredMethod("unpackChatDraft", String::class.java, Function1::class.java).invoke(null,s,existing) as ChatDraft
    @Test fun typedTextAndLocalAttachmentRestoreWithoutEmbeddingImageBytes() {
        val s=pack(ChatDraft("what I typed", listOf(UIMessagePart.Image("file:///ready.png"),UIMessagePart.Image("data:image/png;base64,PRIVATE_INLINE"))))
        assertFalse(s.contains("PRIVATE_INLINE"));val d=unpack(s){null};assertEquals("what I typed",d.text);assertEquals(listOf(UIMessagePart.Image("file:///ready.png")), d.parts)
    }
    @Test fun validMessageEditRestoresOriginalByReferenceNotBySavingMessageHistory() {
        val d=ChatDraft("new",listOf(original[1],UIMessagePart.Document("file:///added","notes.txt")),id,original)
        val s=pack(d);assertFalse(s.contains("PREVIOUS_MESSAGE_PRIVATE"));assertEquals(d,unpack(s){if(it==id) original else null})
    }
    @Test fun changedOrDeletedOriginalBecomesOrdinaryDraftWithOnlyNewAttachment() {
        val d=ChatDraft("new",listOf(original[1],UIMessagePart.Image("file:///added.png")),id,original)
        val s=pack(d); val expected=ChatDraft("new",listOf(UIMessagePart.Image("file:///added.png")))
        assertEquals(expected,unpack(s){null});assertEquals(expected,unpack(s){listOf(UIMessagePart.Text("edited elsewhere"))})
    }
}
