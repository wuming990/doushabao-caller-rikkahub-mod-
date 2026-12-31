package me.rerere.rikkahub.data.files

import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.*
import org.junit.Test

class QuotedDraftTest {
    @Test fun quotedDraftSurvivesAnotherProcess() {
        val quoted = ChatDraft(quote = "line 1\n第二行")
        val restored = unpackChatDraft(packChatDraft(quoted)) { null }
        assertEquals(quoted, restored)
        assertFalse(restored.isEmpty())
    }
    @Test fun oldDraftHasNoQuotation() {
        assertNull(unpackChatDraft("""{"v":1,"text":"hello","parts":[]}""") { null }.quote)
    }
}
