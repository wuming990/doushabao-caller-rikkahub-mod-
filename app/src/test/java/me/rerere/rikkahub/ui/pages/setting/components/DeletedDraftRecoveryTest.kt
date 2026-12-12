package me.rerere.rikkahub.ui.pages.setting.components

import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.selectStartupConversation
import me.rerere.rikkahub.data.model.ChatDraft
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeletedDraftRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = Uuid.parse("11111111-1111-4111-8111-111111111111")

    @Test fun roomCommittedButProcessDiedBeforeDraftCleanupNeverReopensTheDeletedDraft() = runBlocking {
        val dir = temp.newFolder()
        val first = ChatDraftStore(dir)
        val writer = first.open(id)
        first.persist(first.stage(writer, ChatDraft("old private text"))!!)
        first.callSuspending("markDeleting", Uuid::class.java, id)
        val afterRestart = ChatDraftStore(dir)
        // Represents Room having committed the user-confirmed delete, but our draft JSON still on disk.
        assertTrue(dir.resolve("$id.json").exists())
        assertNotEquals(id, selectStartupConversation(true, id.toString()) { afterRestart.hasSavedDraft(it) })
        val history: suspend (Uuid) -> Boolean = { false }
        afterRestart.callSuspending("reconcileDeletions", Function2::class.java, history)
        assertFalse(dir.resolve("$id.json").exists())
        assertFalse(dir.resolve("$id.deleting").exists())
    }

    @Test fun unfinishedDeletionWithHistoryStillPresentKeepsTheDraft() = runBlocking {
        val dir = temp.newFolder()
        val first = ChatDraftStore(dir)
        val writer = first.open(id)
        first.persist(first.stage(writer, ChatDraft("not deleted"))!!)
        first.callSuspending("markDeleting", Uuid::class.java, id)
        val afterRestart = ChatDraftStore(dir)
        val history: suspend (Uuid) -> Boolean = { it == id }
        afterRestart.callSuspending("reconcileDeletions", Function2::class.java, history)
        assertEquals("not deleted", afterRestart.load(afterRestart.open(id)){null}?.text)
        assertFalse(dir.resolve("$id.deleting").exists())
    }

    @Test fun aWriteBlockedByAnUnfinishedDeleteIsNotTreatedAsAlreadySaved() = runBlocking {
        val dir = temp.newFolder()
        val store = ChatDraftStore(dir)
        val w = store.open(id)
        store.persist(store.stage(w, ChatDraft("original"))!!)
        store.callSuspending("markDeleting", Uuid::class.java, id)
        val edit = store.stage(w, ChatDraft("typed during delete"))!!
        try {
            store.persist(edit)
            fail("A blocked commit returned success without saving anything")
        } catch (_: java.io.IOException) { /* Kept as an uncommitted revision. */ }
        store.callSuspending("unmarkDeleting", Uuid::class.java, id)
        store.persist(edit)
        val reopened = ChatDraftStore(dir)
        assertEquals("typed during delete", reopened.load(reopened.open(id)) { null }?.text)
    }

    private suspend fun ChatDraftStore.callSuspending(name: String, type: Class<*>, value: Any): Any? =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = javaClass.declaredMethods.singleOrNull { it.name.substringBefore('$').substringBefore('-') == name &&
                it.parameterCount == 2 && it.parameterTypes[0] == type && it.parameterTypes[1] == Continuation::class.java }
                ?: throw AssertionError("Private draft commit boundary missing: $name")
            try { method.isAccessible = true; method.invoke(this, value, continuation) }
            catch (e: InvocationTargetException) { throw e.targetException }
        }
}
