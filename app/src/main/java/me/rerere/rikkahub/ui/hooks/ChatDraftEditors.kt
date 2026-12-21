package me.rerere.rikkahub.ui.hooks

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.model.ChatDraft

/** v1057: keep the input and its in-flight attachment copies with the conversation, not a transient ViewModel.
 * All editor access is on the UI dispatcher. The store's I/O and stale-write checks are separate. */
class ChatDraftEditors internal constructor(
    private val store: ChatDraftStore,
    private val scope: CoroutineScope,
    private val ui: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    internal class Editor(val id: Uuid, var writer: ChatDraftStore.Writer) {
        val input = ChatInputState()
        val ready = MutableStateFlow(false)
        val failed = MutableStateFlow(false)
        var views by mutableIntStateOf(0)
        var job: Job? = null
        var clearing = false
    }
    private data class State(val draft: ChatDraft, val copying: Boolean, val views: Int)
    private val editors = mutableMapOf<Uuid, Editor>()
    private val deletion = Mutex()
    // Guard the bound write/open operations; the user can still navigate or type while a file write is waiting.
    private val draftIoBoundary = Mutex()
    internal suspend fun <T> withinConfirmedDeletion(perform: suspend () -> T): T = draftIoBoundary.withLock { perform() }
    internal suspend fun markDeleting(id: Uuid) = store.markDeleting(id)
    internal suspend fun unmarkDeleting(id: Uuid) = store.unmarkDeleting(id)

    internal fun acquire(id: Uuid): Editor = editors.getOrPut(id) { Editor(id, store.open(id)) }.also { it.views++ }

    internal fun prepare(
        editor: Editor,
        existsInHistory: suspend (Uuid) -> Boolean,
        findOriginal: (Uuid) -> List<UIMessagePart>?,
    ) {
        if (editors[editor.id] !== editor || editor.clearing || editor.job != null) return
        var writer = editor.writer
        editor.failed.value = false
        startTask(editor) {
            val stored = try {
                draftIoBoundary.withLock {
                    store.reconcileDeletion(editor.id, existsInHistory)
                    if (!store.isCurrent(writer)) {
                        val owner = writer.assistantId
                        writer = store.open(editor.id).also { it.assistantId = owner }
                        editor.writer = writer
                    }
                    store.load(writer, findOriginal)
                }
            }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                // Keep the disk record intact and leave the Retry affordance available, rather than pretending to load an empty draft.
                editor.failed.value = true
                Log.w("ChatDraftEditors", "Cannot read private draft: ${error.javaClass.simpleName}")
                editor.job = null
                if (editor.views == 0) forget(editor)
                return@startTask
            }
            if (editor.writer !== writer) return@startTask
            if (stored != null) editor.input.restoreDraft(stored)
            editor.ready.value = true
            observe(editor, writer, stored ?: ChatDraft(), diskAllowed = !editor.failed.value)
        }
    }

    private fun startTask(editor: Editor, block: suspend () -> Unit) {
        editor.job = scope.launch(ui, start = CoroutineStart.LAZY) { block() }
        editor.job?.start()
    }

    internal fun release(editor: Editor) {
        editor.views--
        if (editor.views == 0 && editor.job == null && !editor.clearing) forget(editor)
    }

    private fun forget(editor: Editor) {
        if (editors[editor.id] === editor) editors.remove(editor.id)
        store.close(editor.writer)
        editor.job?.cancel()
    }

    @OptIn(FlowPreview::class)
    private suspend fun observe(editor: Editor, writer: ChatDraftStore.Writer, initialDisk: ChatDraft, diskAllowed: Boolean) {
        fun current() = State(editor.input.toDraft(), editor.input.hasPendingProcessing(), editor.views)
        var written = initialDisk
        // Coalesce before touching disk. Never cancel a save after it may already have replaced the file.
        snapshotFlow { current() }.debounce { now ->
            if (now.draft.isEmpty() || now.views == 0) 0L else 300L
        }.collect { event ->
            val now = current()
            if (event != now) return@collect
            val done = now.views == 0 && !now.copying
            if (diskAllowed && written != now.draft) {
                val edit = store.stage(writer, now.draft) ?: return@collect
                try {
                    val saved = draftIoBoundary.withLock { store.persist(edit) }
                    if (!saved) return@collect
                    written = now.draft
                    editor.failed.value = false
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) {
                    editor.failed.value = true
                    Log.w("ChatDraftEditors", "Cannot write private draft: ${error.javaClass.simpleName}")
                    return@collect // Keep the input in memory until it can be recovered/retried.
                }
            }
            if (done && current() == now) forget(editor)
        }
    }

    suspend fun discard(id: Uuid) = withContext(ui) {
        deletion.withLock {
            val editor = editors.getOrPut(id) { Editor(id, store.open(id)) }
            editor.clearing = true
            editor.job?.cancel()
            editor.job = null
            editor.ready.value = false
            editor.input.clearInput()
            var cleared = false
            try { store.discard(id); cleared = true }
            finally {
                editor.clearing = false
                if (editor.views == 0) forget(editor) else {
                    editor.writer = store.open(id).also { it.assistantId = editor.writer.assistantId }
                    editor.failed.value = !cleared
                    editor.ready.value = cleared
                    if (cleared) startTask(editor) { observe(editor, editor.writer, ChatDraft(), diskAllowed = true) }
                }
            }
        }
    }
}
