package me.rerere.rikkahub.ui.pages.setting.components

import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScopeAndSettingsIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = Uuid.parse("11111111-1111-4111-8111-111111111111")
    @Test fun unreadableDraftCanRecoverAndSaveWithoutTouchingFilesOutsideDraftDirectory() = runBlocking {
        val dir = temp.newFolder("drafts")
        val photo = temp.newFile("chat-photo").apply { writeText("do not touch") }
        val broken = File(dir, "$id.json").apply { writeText("{broken") }
        val store = ChatDraftStore(dir)
        val writer = store.open(id)
        // A malformed record should allow a new draft, but must not be lost or repeatedly surface as an I/O failure.
        val restored = try { store.load(writer) { null } } catch (_: IllegalArgumentException) {
            throw AssertionError("Malformed draft disabled this editor instead of allowing new drafts")
        }
        assertNull(restored)
        assertEquals("{broken", File(dir, "$id.corrupt").readText())
        store.persist(store.stage(writer, ChatDraft("new text"))!!)
        assertTrue(broken.isFile)
        assertEquals("new text", store.load(writer) { null }?.text)
        store.discard(id)
        assertFalse(broken.exists()); assertFalse(File(dir, "$id.corrupt").exists()); assertEquals("do not touch", photo.readText())
    }

    @Test fun draftDiscardAndStartupCleanupRemoveOnlyUncommittedDraftRecords() = runBlocking {
        val dir = temp.newFolder("drafts")
        val store = ChatDraftStore(dir)
        val other = Uuid.random()
        val partialA = dir.resolve("$id.tmp").apply { writeText("aborted private content") }
        val partialB = dir.resolve("$other.tmp").apply { writeText("also interrupted") }
        val unrelated = dir.resolve("photo.tmp").apply { writeText("unrelated") }
        store.discard(id)
        assertFalse("explicit discard must erase its own interrupted write", partialA.exists()); assertTrue(partialB.exists())
        store.pruneUnsaved { true }
        assertFalse(partialB.exists()); assertEquals("unrelated", unrelated.readText())
    }

    @Test fun sameAccountIdsWithChangedCardDataCannotCommitAnInFlightDrag() {
        val source = CardDrag("B", "before", listOf("A", "B"), listOf("A", "B")).over("B", "A")
        val commit: Method = try {
            CardDrag::class.java.getDeclaredMethod("finish", String::class.java, List::class.java, Boolean::class.javaPrimitiveType)
        } catch (_: NoSuchMethodException) { throw AssertionError("Finish does not verify rendered card data") }
        assertNull(commit.invoke(source, "before", listOf("A", "B"), false))
        assertEquals("B\nA", commit.invoke(source, "before", listOf("A", "B"), true))
    }
}
