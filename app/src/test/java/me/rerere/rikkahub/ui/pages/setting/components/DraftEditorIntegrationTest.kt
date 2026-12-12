package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.runtime.snapshots.Snapshot
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.selectStartupConversation
import me.rerere.rikkahub.ui.hooks.AttachmentPending
import me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus
import me.rerere.rikkahub.ui.hooks.ChatDraftEditors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher

class DraftEditorIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = Uuid.parse("11111111-1111-4111-8111-111111111111")

    @Test fun attachmentFinishingAfterBothViewsCloseIsSavedToItsOriginalDraft() = runBlocking {
        val directory = temp.newFolder()
        val initialFiles = ChatDraftStore(directory)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = ChatDraftEditors(initialFiles, scope, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            val a = editors.acquire(id)
            editors.prepare(a, { false }) { null }
            withTimeout(5_000) { a.ready.first { it } }
            val pending = AttachmentPending("photo", AttachmentPendingStatus.PROCESSING)
            a.input.updatePending("original", pending)
            a.input.setMessageText("typed before switching")
            editors.release(a)
            Snapshot.sendApplyNotifications()
            val b = editors.acquire(id)
            assertSame(a.input, b.input)
            assertTrue(b.input.hasPendingProcessing())
            val other = editors.acquire(Uuid.random())
            assertTrue(other.input.isEmpty())
            editors.release(other)
            editors.release(b)
            val readyPart = UIMessagePart.Image("file:///fake-photo.png")
            a.input.messageContent = listOf(readyPart)
            a.input.removePending("original")
            val reader = ChatDraftStore(directory)
            val readerWriter = reader.open(id)
            withTimeout(5_000) {
                while (reader.load(readerWriter) { null }?.parts != listOf(readyPart)) {
                    Snapshot.sendApplyNotifications()
                    delay(10)
                }
            }
            assertEquals("typed before switching", reader.load(readerWriter) { null }!!.text)
        } finally { scope.cancel() }
    }

    @Test fun clearingADraftInvalidatesAnAttachmentWhichIsStillBeingCopied() = runBlocking {
        val directory = temp.newFolder()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = ChatDraftEditors(ChatDraftStore(directory), scope, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            val editor = editors.acquire(id)
            editors.prepare(editor, { false }) { null }; withTimeout(5_000) { editor.ready.first { it } }
            editor.input.setMessageText("old")
            val first = AttachmentPending("photo", AttachmentPendingStatus.PROCESSING)
            editor.input.updatePending("same-uri", first)
            editors.discard(id)
            assertTrue(editor.input.isEmpty()); assertFalse(editor.input.hasPendingProcessing())
            val second = AttachmentPending("photo", AttachmentPendingStatus.PROCESSING)
            editor.input.updatePending("same-uri", second)
            assertNotSame(first.copyRequest, editor.input.pendingAttachments["same-uri"]?.copyRequest)
            assertEquals(second, editor.input.pendingAttachments["same-uri"])
        } finally { scope.cancel() }
    }

    @Test fun restoringAnExistingConversationWaitsForDeletionRollbackAndThenReadsItsDraft() = runBlocking {
        val dir = temp.newFolder()
        val stoppedProcess = ChatDraftStore(dir)
        val old = stoppedProcess.open(id)
        stoppedProcess.persist(stoppedProcess.stage(old, me.rerere.rikkahub.data.model.ChatDraft("keep my unsent text"))!!)
        stoppedProcess.markDeleting(id)
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val editors = ChatDraftEditors(ChatDraftStore(dir), scope, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val historyAnswer = kotlinx.coroutines.CompletableDeferred<Boolean>()
        try {
            val now = editors.acquire(id)
            editors.prepare(now, { entered.complete(Unit); historyAnswer.await() }) { null }
            withTimeout(5_000) { entered.await() }
            assertFalse(now.ready.value)
            historyAnswer.complete(true)
            withTimeout(5_000) { now.ready.first { it } }
            assertFalse(now.failed.value)
            assertEquals("keep my unsent text", now.input.toDraft().text)
        } finally { scope.cancel() }
    }

    @Test fun defaultStartupReopensOnlyAPreviousUnsentScratchpad() = runBlocking {
        assertEquals(id, selectStartupConversation(true, id.toString()) { it == id })
        assertNotEquals(id, selectStartupConversation(true, id.toString()) { false })
        assertEquals(id, selectStartupConversation(false, id.toString()) { throw AssertionError("Normal last-chat mode should not need a draft") })
        assertNotEquals(id, selectStartupConversation(true, "invalid") { throw AssertionError("Do not look up a malformed ID") })
    }
}
