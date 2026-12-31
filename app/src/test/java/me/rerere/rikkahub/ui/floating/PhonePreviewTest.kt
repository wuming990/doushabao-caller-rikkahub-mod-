package me.rerere.rikkahub.ui.floating

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.phoneOperator
import me.rerere.rikkahub.service.ChatFloatingTracker.Action
import me.rerere.rikkahub.service.ChatFloatingTracker.TrackingState
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class PhonePreviewTest {
    private val chat = Uuid.random()
    private val phone = UIMessagePart.Tool("p", "phone_use", "{}")
    private val done = phone.copy(output = listOf(UIMessagePart.Text("private tool result")))
    private val line = UIMessagePart.Text("正在查找公交站")
    private fun view(vararg parts: UIMessagePart, generating: Boolean = true): FloatingChatUiState {
        val answer = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
        val c = Conversation.ofId(chat).copy(messageNodes = listOf(answer.toMessageNode()))
        return buildFloatingChatUiState(c, answer.id, generating, null, InboxState(), null)
    }

    @Test fun `empty first delta after gesture retains progress`() {
        assertEquals("正在查找公交站", view(line, done, UIMessagePart.Text("")).preview)
    }

    @Test fun `whitespace between actions cannot erase reply or expose old reasoning`() {
        assertEquals("正在查找公交站", view(UIMessagePart.Reasoning("old"), line, done, UIMessagePart.Text("  \n "), phone).preview)
    }

    @Test fun `latest actual text wins over pre tool text`() {
        assertEquals("站点在前方", view(line, done, UIMessagePart.Text("站点在前方")).preview)
    }

    @Test fun `tool result is not a reply`() {
        assertEquals("", view(done).preview)
    }

    @Test fun `watch follows current phone action including screenshots`() {
        val answer = view(line, phone.copy(input = """{"action":"screenshot"}"""))
        assertNotNull(answer.phoneReply)
        assertTrue(answer.useWatch(chat))
        assertEquals("screenshot", answer.phoneAction())
    }

    @Test fun `watch persists between phone actions`() {
        assertTrue(view(line, done).useWatch(chat))
    }

    @Test fun `watch follows live text after returning from phone tool`() {
        assertTrue(view(done, UIMessagePart.Text("next")).useWatch(chat))
    }

    @Test fun `another chat never gets this phone preview`() {
        assertFalse(view(line, phone).useWatch(Uuid.random()))
    }

    @Test fun `phone approval restores normal panel`() {
        assertFalse(view(phone.copy(approvalState = ToolApprovalState.Pending())).useWatch(chat))
    }

    @Test fun `waiting for a user answer after phone action restores panel`() {
        val question = phone.copy(toolCallId = "q", toolName = "ask_user", approvalState = ToolApprovalState.Pending())
        assertFalse(view(done, question).useWatch(chat))
    }

    @Test fun `finished phone turn does not use caption mode`() {
        assertFalse(view(line, done, generating = false).useWatch(chat))
    }

    @Test fun `another plugin cannot activate privileged phone window by suffix`() {
        assertFalse(view(line, phone.copy(toolName = "external__phone_use")).useWatch(chat))
    }

    @Test fun `regular conversation stays unchanged including empty last delta`() {
        val state = view(line, UIMessagePart.Text(""))
        assertEquals("", state.preview)
        assertNull(state.phoneReply)
        assertFalse(state.useWatch(chat))
    }

    @Test fun `phone call in old reply does not turn next conversation into watch`() {
        val old = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(done))
        val current = UIMessage.assistant("normal")
        val c = Conversation.ofId(chat).copy(messageNodes = listOf(old.toMessageNode(), current.toMessageNode()))
        assertFalse(buildFloatingChatUiState(c, current.id, true, null, InboxState(), null).useWatch(chat))
    }

    @Test fun `old phone generation is not reused when new message is pending`() {
        val old = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(done))
        val c = Conversation.ofId(chat).copy(messageNodes = listOf(old.toMessageNode()))
        assertFalse(buildFloatingChatUiState(c, null, true, null, InboxState(), null).useWatch(chat))
    }

    @Test fun `unknown partial action does not publish its parameters`() {
        assertNull(view(phone.copy(input = "{missing")).phoneAction())
    }

    @Test fun `changing jobs must invalidate a previous stop button`() {
        val first = view(done).copy(phoneJob = kotlinx.coroutines.Job())
        val later = first.copy(phoneJob = kotlinx.coroutines.Job())
        assertFalse(first.ownsControls(later, chat))
    }

    @Test fun `detached caption cannot stop its old chat`() {
        val state = view(done).copy(phoneJob = kotlinx.coroutines.Job())
        assertFalse(state.ownsControls(state, null))
    }

    @Test fun `late control cannot cancel another reply even if the chat is reused`() {
        val first = view(done).copy(phoneJob = kotlinx.coroutines.Job())
        assertFalse(first.ownsControls(first.copy(phoneReply = Uuid.random()), chat))
    }

    @Test fun `updating current text keeps the same stop button valid`() {
        val first = view(done).copy(phoneJob = kotlinx.coroutines.Job())
        assertTrue(first.ownsControls(first.copy(preview = "new"), chat))
    }

    @Test fun `temporary yield preserves a draft but never shares it with another chat`() {
        val drafts = FloatingDraft()
        val one = drafts.forChat(chat)
        one.value = "等等"
        assertEquals("等等", drafts.forChat(chat).value)
        assertEquals("", drafts.forChat(Uuid.random()).value)
        assertEquals("", drafts.forChat(chat).value)
    }

    @Test fun `dismissing ends the draft lifetime`() {
        val drafts = FloatingDraft()
        drafts.forChat(chat).value = "不要代发"
        drafts.forChat(null)
        assertEquals("", drafts.forChat(chat).value)
    }

    @Test fun `normal job cannot steal an ongoing phone turn`() {
        val other = Uuid.random()
        val first = TrackingState().reduce(Action.JobsChanged(setOf(chat)))
        val changed = first.reduce(Action.JobsChanged(setOf(chat, other))) { it == chat }
        assertEquals(chat, changed.window?.conversationId)
    }

    @Test fun `entering background with both jobs prioritizes phone`() {
        val other = Uuid.random()
        val state = TrackingState().reduce(Action.JobsChanged(linkedSetOf(chat, other))) { it == chat }
        assertEquals(chat, state.window?.conversationId)
    }

    @Test fun `phone use can begin later while ordinary chat is selected`() {
        val other = Uuid.random()
        val running = linkedSetOf(chat, other)
        val ordinary = TrackingState().reduce(Action.JobsChanged(running))
        assertEquals(other, ordinary.window?.conversationId)
        assertEquals(chat, ordinary.reduce(Action.JobsChanged(running)) { it == chat }.window?.conversationId)
    }

    @Test fun `dismissed phone is not revived by a background update`() {
        val other = Uuid.random()
        val prior = TrackingState().reduce(Action.JobsChanged(setOf(chat))).reduce(Action.Dismiss)
        assertNull(prior.reduce(Action.JobsChanged(setOf(chat))) { it == chat }.window)
        assertEquals(other, prior.reduce(Action.JobsChanged(setOf(chat, other))) { it == chat }.window?.conversationId)
    }

    @Test fun `actual phone lock owner outranks previous phone reply`() {
        val b = Uuid.random()
        val running = setOf(chat, b)
        val prior = TrackingState(running, target = chat)
        val updated = prior.reduce(Action.JobsChanged(running, running, b))
        assertEquals(b, updated.target)
        assertEquals(b, updated.reduce(Action.JobsChanged(running, running)).target)
        assertEquals(chat, updated.reduce(Action.JobsChanged(running, running, chat)).target)
    }

    @Test fun `inactive owner does not reclaim an older phone task`() {
        val other = Uuid.random()
        val updated = TrackingState().reduce(Action.JobsChanged(setOf(chat), setOf(chat), other))
        assertEquals(chat, updated.target)
    }

    @Test fun `owner is used before a partial tool record is published`() {
        val other = Uuid.random()
        val running = setOf(chat, other)
        assertEquals(other, TrackingState(running, chat).reduce(Action.JobsChanged(running, setOf(chat), other)).target)
    }

    @Test fun `explicit dismissal wins over an active owner's refresh`() {
        val state = TrackingState(setOf(chat), chat).reduce(Action.Dismiss)
        assertNull(state.reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)).target)
    }

    @Test fun `owner is resolved through actual nested coroutine jobs including flow dispatcher switch`() = runTest {
        val other = Uuid.random()
        val unrelated = Job()
        val owner = coroutineContext[Job]!!
        val result = async {
            flow { emit(phoneOperator(mapOf(other to unrelated, chat to owner), kotlinx.coroutines.currentCoroutineContext()[Job])) }
                .flowOn(kotlinx.coroutines.Dispatchers.Default).first()
        }.await()
        assertEquals(chat, result)
        unrelated.cancel()
    }

    @Test fun `unknown phone task is never guessed from the list of jobs`() {
        val job = Job()
        assertNull(phoneOperator(mapOf(chat to job), Job()))
        assertNull(phoneOperator(mapOf(chat to job), null))
        job.cancel()
    }

    @Test fun `restore phone task waiting for answer over earlier chat only writing text`() {
        val b = Uuid.random()
        val prior = TrackingState(setOf(chat,b), target = b)
        val waiting = prior.reduce(Action.JobsChanged(setOf(chat), setOf(chat))) { true }
        assertEquals(b, waiting.target)
        assertTrue(waiting.expanded)
        assertEquals(b, waiting.reduce(Action.JobsChanged(setOf(chat), setOf(chat))).target)
    }

    @Test fun `restore pending panel once the other phone action yields`() {
        val b = Uuid.random()
        val prior = TrackingState(setOf(chat,b), target = b)
        val active = prior.reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)) { true }
        assertEquals(chat, active.target)
        val restored = active.reduce(Action.JobsChanged(setOf(chat), setOf(chat)))
        assertEquals(b, restored.target)
        assertTrue(restored.expanded)
    }

    @Test fun `phone task can finish after temporary preemption and still show approval`() {
        val b = Uuid.random()
        val running = setOf(chat, b)
        val prior = TrackingState(running, target = b)
        val active = prior.reduce(Action.JobsChanged(running, running, chat)) { true }
        val waiting = active.reduce(Action.JobsChanged(setOf(chat), setOf(chat))) { true }
        assertEquals(b, waiting.target)
        assertTrue(waiting.expanded)
    }

    @Test fun `explicitly closed approval is not offered twice`() {
        val b = Uuid.random()
        val prior = TrackingState(setOf(chat,b), target = b)
        val closed = prior.reduce(Action.JobsChanged(setOf(chat), setOf(chat))) { true }.reduce(Action.Dismiss)
        assertEquals(chat, closed.reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)).target)
        assertNotEquals(b, closed.reduce(Action.JobsChanged(setOf(chat), setOf(chat))).target)
    }

    @Test fun `restarting a waiting task clears the deferred request`() {
        val b = Uuid.random()
        val running = setOf(chat,b)
        val prior = TrackingState(running, target = b)
        val active = prior.reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)) { true }
        val restarted = active.reduce(Action.JobsChanged(running, running, chat))
        assertEquals(chat, restarted.reduce(Action.JobsChanged(running, running)).target)
    }

    @Test fun `earlier unanswered phone panel remains accessible after last phone task finishes`() {
        val b = Uuid.random()
        val shown = TrackingState(setOf(chat,b), target = b)
        val phone = shown.reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)) { true }
        val stopped = phone.reduce(Action.JobsChanged(emptySet())) { true }
        val first = stopped.target!!
        val second = stopped.reduce(Action.Dismiss)
        assertEquals(setOf(b,chat), setOf(first,second.target))
        assertTrue(second.expanded)
        assertNull(second.reduce(Action.Dismiss).target)
    }
    @Test fun `first phone action in an existing ordinary chat yields back to waiting panel`() {
        val b = Uuid.random()
        val waiting = TrackingState(setOf(chat,b), target = b)
            .reduce(Action.JobsChanged(setOf(chat), emptySet())) { it == b }
        assertEquals(b, waiting.target)
        val active = waiting.reduce(Action.JobsChanged(setOf(chat),setOf(chat),chat))
        assertEquals(chat, active.target)
        assertEquals(b, active.reduce(Action.JobsChanged(setOf(chat),setOf(chat))).target)
    }
    @Test fun `pending phone panel survives three successive stops`() {
        val b = Uuid.random()
        val c = Uuid.random()
        val pending = TrackingState(setOf(chat,b,c), target = b)
            .reduce(Action.JobsChanged(setOf(chat,c), setOf(chat,c), c)) { true }
            .reduce(Action.JobsChanged(setOf(chat),setOf(chat),chat)) { true }
            .reduce(Action.JobsChanged(emptySet())) { true }
        val second = pending.reduce(Action.Dismiss)
        val third = second.reduce(Action.Dismiss)
        assertEquals(setOf(chat,b,c), setOf(pending.target,second.target,third.target))
        assertNull(third.reduce(Action.Dismiss).window)
    }

    @Test fun `draft survives a phone takeover but is never copied to that other chat`() {
        val b = Uuid.random()
        val drafts = FloatingDraft()
        drafts.forChat(chat).value = "留下来"
        assertEquals("", drafts.forChat(b, setOf(chat)).value)
        drafts.forChat(b, setOf(chat)).value = "另外一条"
        assertEquals("留下来", drafts.forChat(chat, setOf(b)).value)
        assertEquals("另外一条", drafts.forChat(b, setOf(chat)).value)
        drafts.forChat(null)
        assertEquals("", drafts.forChat(chat).value)
    }
    @Test fun `dismissing active panel drops only its own draft`() {
        val b = Uuid.random()
        val drafts = FloatingDraft()
        drafts.forChat(b).value = "B"
        drafts.forChat(chat, setOf(b)).value = "A"
        assertEquals("B", drafts.forChat(b).value)
        assertEquals("", drafts.forChat(chat, setOf(b)).value)
    }
    @Test fun `return list holds interrupted chats until restart without duplicating target`() {
        val b = Uuid.random()
        val active = TrackingState(setOf(chat,b), target = b)
            .reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat)) { true }
        assertEquals(setOf(b), active.window?.retained)
        assertTrue(active.reduce(Action.JobsChanged(setOf(chat,b), setOf(chat),chat)).window!!.retained.isEmpty())
    }

    @Test fun `closing the last result returns directly to the writing phone task with its draft`() {
        val b = Uuid.random()
        val drafts = FloatingDraft()
        fun displayed(state: TrackingState) = drafts.forChat(state.window?.conversationId, state.window?.retained.orEmpty())
        val a = TrackingState().reduce(Action.JobsChanged(setOf(chat), setOf(chat), chat))
        displayed(a).value = "发给A"
        val other = a.reduce(Action.JobsChanged(setOf(chat, b), setOf(chat, b), b))
        assertEquals(b, other.target)
        assertEquals("", displayed(other).value)
        val done = other.reduce(Action.JobsChanged(setOf(chat), setOf(chat))) { it == b }
        displayed(done).value = "发给B"
        val restored = done.reduce(Action.Dismiss)
        assertEquals(chat, restored.window?.conversationId)
        assertEquals("发给A", displayed(restored).value)
        assertEquals(chat, restored.reduce(Action.JobsChanged(setOf(chat),setOf(chat))).target)
        assertNull(restored.reduce(Action.Dismiss).window)
    }

    @Test fun `dismissing a running phone task must not leave its peer without controls`() {
        val b = Uuid.random()
        val running = setOf(chat,b)
        val state = TrackingState().reduce(Action.JobsChanged(running, running, b))
        val remaining = state.reduce(Action.Dismiss)
        assertEquals(chat, remaining.target)
        assertFalse(remaining.window!!.retained.contains(b))
        assertNull(remaining.reduce(Action.Dismiss).window)
    }

    @Test fun `dismiss drains all phone panels and tasks without losing or resurrecting any`() {
        val ids = List(4) { Uuid.random() }
        for (count in 0..4) {
            var state = TrackingState().reduce(Action.JobsChanged(ids.toSet(),ids.toSet(),ids.last()))
            for (n in 0 until count) {
                val still = ids.drop(n+1).toSet()
                state = state.reduce(Action.JobsChanged(still, still, still.lastOrNull())) { true }
            }
            val seen = mutableSetOf<Uuid>()
            repeat(4) {
                assertNotNull("lost a phone session after $count finishes", state.window)
                assertTrue(seen.add(state.target!!))
                assertEquals(ids.toSet() - seen, state.window!!.retained)
                state = state.reduce(Action.Dismiss)
            }
            assertNull(state.window)
            assertEquals(ids.toSet(), seen)
        }
    }
}
