package me.rerere.rikkahub.ui.pages.setting.components

import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DraftFileLifeTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = Uuid.parse("11111111-1111-4111-8111-111111111111")
    @Test fun homeDraftSurvivesReopenWithOwnerAndIsNotDuplicatedInHistory() = runBlocking {
        val dir = temp.newFolder("home-drafts")
        val store = ChatDraftStore(dir)
        val assistant = Uuid.random()
        val writer = store.open(id).apply { assistantId = assistant }
        val value = ChatDraft("draft", listOf(UIMessagePart.Image("file:///test.png")))
        store.persist(store.stage(writer, value)!!, closing = true)
        val other = Uuid.random()
        val second = store.open(other)
        store.persist(store.stage(second, ChatDraft("next draft"))!!, closing = true)
        val fresh = ChatDraftStore(dir)
        val drafts = fresh.unsentDrafts { it == other }
        assertEquals(id, drafts.single().id)
        assertEquals(assistant, drafts.single().assistantId)
        assertEquals(value, fresh.load(fresh.open(id)) { null })
        fresh.markDeleting(id)
        assertTrue(fresh.unsentDrafts { it == other }.isEmpty())
    }

    @Test fun discardingRecordNeverDeletesAttachmentsAndLateFlushCannotReviveIt() = runBlocking {
        val photo = temp.newFile("shared.png").apply { writeText("example") }; val dir = temp.newFolder("drafts")
        val store = ChatDraftStore(dir); val w=store.open(id)
        val value=ChatDraft("typed", listOf(UIMessagePart.Image(photo.toURI().toString())))
        val first=store.stage(w,value)!!;store.persist(first);assertTrue(File(dir,"$id.json").isFile)
        val stale=store.stage(w,value.copy(text="late"))!!;store.discard(id);store.persist(stale,closing=true)
        assertFalse(File(dir,"$id.json").exists()); assertEquals("example",photo.readText());assertNull(store.stage(w,value))
    }
    @Test fun openingSameConversationCanReadClosingViewBeforeItsWriteCompletes()=runBlocking {
        val dir=temp.newFolder("drafts");val store=ChatDraftStore(dir);val old=store.open(id);val pending=store.stage(old,ChatDraft("not yet on disk"))!!
        val now=store.open(id);assertEquals("not yet on disk",store.load(now){null}!!.text);val last=store.stage(now,ChatDraft("newer text"))!!
        store.persist(last,closing=true);store.persist(pending,closing=true);val reopen=ChatDraftStore(dir);assertEquals("newer text",reopen.load(reopen.open(id)){null}!!.text)
    }
    @Test fun pruneOnlyOldUnreachableUnopenedRecordAndLeavesOtherFilesAlone()=runBlocking {
        val dir=temp.newFolder("drafts"); val store=ChatDraftStore(dir);val reachable=Uuid.random();val recent=Uuid.random();val open=Uuid.random();val target=dir.resolve("user.png").apply{writeText("image")}
        for (key in listOf(id,reachable,recent,open)) {val w=store.open(key);store.persist(store.stage(w,ChatDraft("d"))!!,closing=true);if(key!=recent) assertTrue(dir.resolve("$key.json").setLastModified(1))}
        store.open(open);store.pruneUnsaved{it==reachable};assertFalse(dir.resolve("$id.json").exists());for(key in listOf(reachable,recent,open))assertTrue(dir.resolve("$key.json").isFile);assertEquals("image",target.readText())
    }
}
