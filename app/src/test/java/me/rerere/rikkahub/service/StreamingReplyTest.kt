package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class StreamingReplyTest {
    private val question = UIMessage.user("A")
    private val reply = UIMessage.assistant("partial")
    private val waiting = reply.copy(parts = listOf(
        UIMessagePart.Reasoning("working", finishedAt = null),
        UIMessagePart.Text("partial"),
        UIMessagePart.Tool(toolCallId = "tool-1", toolName = "wait", input = "{}"),
    ))
    private val base = Conversation.ofId(Uuid.random(), messages = listOf(question.toMessageNode()))
    private val store = FakeConversationStore(base)
    private val failures = mutableListOf<Exception>()
    private suspend fun TestScope.open(c: Conversation = base): ConversationSession {
        store.persisted = c
        return ConversationSession(c.id, c, backgroundScope, store, {}).also { it.initialize({ c }) }
    }
    private fun TestScope.stream(s: ConversationSession, history: List<UIMessage> = s.state.value.currentMessages,
        target: Uuid? = null, allowed: suspend () -> Boolean = { true }) = StreamingReply(
        s, history, target, io = StandardTestDispatcher(testScheduler), canSave = allowed,
        onSaveError = { failures.add(it) },
    )
    private suspend fun StreamingReply.push(s: ConversationSession, msg: UIMessage, history: List<UIMessage> = listOf(question)) {
        val frame = history + msg
        if (publish(frame)) {
            s.trackFloatingReply(frame)
            requestSave()
        }
    }
    private fun text(m: UIMessage) = m.parts.filterIsInstance<UIMessagePart.Text>().single().text
    private fun current(s: ConversationSession) = s.state.value.messageNodes.last().currentMessage
    private fun newer(i: Int) = reply.copy(parts = listOf(UIMessagePart.Text("frame $i")))

    @Test fun `blocked save does not stall a full stream or enqueue every frame`() = runTest {
        val s = open(); val p = stream(s); val gate = CompletableDeferred<Unit>(); val wait = CompletableDeferred<Unit>()
        store.beforeWrite = { gate.await() }
        val work = launch { p.bind(flow {
            emit(reply); wait.await(); repeat(300) { emit(newer(it)) }; awaitCancellation()
        }).collect { p.push(s, it) } }
        try {
            runCurrent(); assertEquals("partial", text(current(s))); assertTrue(store.writes.isEmpty())
            wait.complete(Unit); runCurrent(); assertEquals("frame 299", text(current(s)))
            assertEquals(reply.id, s.replyMessageId.value); assertTrue(store.writes.isEmpty())
            gate.complete(Unit); runCurrent(); advanceTimeBy(3000); runCurrent()
            assertEquals("frame 299", text(store.persisted!!.currentMessages.last()))
            assertEquals(2, store.writes.size)
        } finally { gate.complete(Unit); work.cancel(); work.join() }
        assertEquals(s.state.value, store.persisted)
    }

    @Test fun `first read after A B A shows waiting reply before old disk write or any next token`() = runTest {
        val manager = ConversationSessionManager(backgroundScope, store, { Conversation.ofId(it) }, { _, _ -> })
        val s = manager.acquire(base.id); s.initialize({ base }); val p = stream(s)
        val gate = CompletableDeferred<Unit>(); val send = CompletableDeferred<Unit>(); val b = Uuid.random()
        store.beforeWrite = { gate.await() }
        val work = launch(start = CoroutineStart.LAZY) {
            p.bind(flow { emit(reply); send.await(); emit(waiting); awaitCancellation() }).collect { p.push(s, it) }
        }
        s.setJob(work)
        try {
            runCurrent(); send.complete(Unit); runCurrent(); manager.release(base.id)
            val other = manager.acquire(b); other.initialize({ Conversation.ofId(b) })
            advanceTimeBy(6500); runCurrent(); assertTrue(other.state.value.currentMessages.isEmpty()); manager.release(b)
            val back = manager.acquire(base.id); assertSame(s, back)
            back.initialize({ error("must not reload stale history") })
            assertEquals(waiting, manager.getConversationFlow(base.id).first().currentMessages.last())
            assertEquals(reply.id, back.replyMessageId.value); assertEquals(base, store.persisted)
            gate.complete(Unit); runCurrent(); assertEquals(waiting, current(back))
            advanceTimeBy(1300); runCurrent(); assertEquals(waiting, store.persisted!!.currentMessages.last())
        } finally { gate.complete(Unit); work.cancel(); work.join(); manager.cleanup() }
    }

    @Test fun `stale frame does not replace edited history or rebuild all 800 old nodes`() = runTest {
        val history = List(800) { UIMessage.user("q$it").toMessageNode() }
        val s = open(base.copy(messageNodes = history)); val old = s.state.value.currentMessages; val p = stream(s)
        val edited = history.first().copy(messages = listOf(UIMessage.user("edited")))
        s.update { it.copy(messageNodes = listOf(edited) + history.drop(1), title = "changed", isPinned = true) }
        p.bind(flowOf(reply, newer(1))).collect {
            p.push(s, it, old); val now = s.state.value
            assertSame(edited, now.messageNodes.first()); assertEquals("changed", now.title); assertTrue(now.isPinned)
            for (i in 1 until 800) assertSame(history[i], now.messageNodes[i])
        }
        assertEquals(801, s.state.value.messageNodes.size); assertEquals("edited", text(store.persisted!!.currentMessages.first()))
    }

    @Test fun `regenerate in middle stays attached after insertion and preserves branch selection`() = runTest {
        val node = UIMessage.assistant("original").toMessageNode().copy(isFavorite = true)
        val tail = UIMessage.user("later").toMessageNode(); val s = open(base.copy(messageNodes = base.messageNodes + node + tail))
        val p = stream(s, listOf(question), node.id)
        p.bind(flowOf(1)).collect {
            p.push(s, reply); assertEquals(reply.id, s.state.value.messageNodes[1].currentMessage.id)
            s.update { it.copy(messageNodes = listOf(UIMessage.user("earlier").toMessageNode(), it.messageNodes[0],
                it.messageNodes[1].copy(selectIndex = 0), tail)) }
            p.push(s, newer(3))
            val updated = s.state.value.messageNodes[2]
            assertEquals(node.id, updated.id); assertEquals(0, updated.selectIndex); assertTrue(updated.isFavorite)
            assertEquals(listOf("original", "frame 3"), updated.messages.map(::text)); assertSame(tail, s.state.value.messageNodes.last())
        }
        assertEquals(4, store.persisted!!.messageNodes.size)
    }

    @Test fun `continuation uses original branch and allows a shorter retry receipt`() = runTest {
        val prior = reply.toMessageNode(); val s = open(base.copy(messageNodes = base.messageNodes + prior)); val p = stream(s)
        val retry = reply.copy(parts = emptyList(), resumeCount = 4, stepCount = 9, cumulativeUsage = TokenUsage(completionTokens = 77))
        p.bind(flowOf(waiting, retry)).collect { p.push(s, it) }
        assertEquals(2, s.state.value.messageNodes.size); assertEquals(prior.id, s.state.value.messageNodes.last().id)
        assertEquals(retry, current(s)); assertEquals(retry, store.persisted!!.currentMessages.last())
    }

    @Test fun `removed streaming node never reappears from late frames`() = runTest {
        val s = open(); val p = stream(s)
        p.bind(flowOf(1)).collect { p.push(s, reply); s.update { base }; p.push(s, newer(4)) }
        assertEquals(listOf(question),s.state.value.currentMessages); assertEquals(listOf(question),store.persisted!!.currentMessages)
    }

    @Test fun `removed streaming branch cannot be resurrected into a surviving node`() = runTest {
        val node = UIMessage.assistant("old").toMessageNode(); val original = base.copy(messageNodes = base.messageNodes + node)
        val s = open(original); val p = stream(s, listOf(question), node.id)
        p.bind(flowOf(1)).collect { p.push(s, reply); s.update { original }; p.push(s, newer(4)) }
        assertEquals(node, s.state.value.messageNodes.last())
    }

    @Test fun `background write failure is reported and final state is still saved`() = runTest {
        val s = open(); val p = stream(s); var first = true
        store.beforeWrite = { if (first) { first = false; error("slow disk failure") } }
        p.bind(flowOf(1)).collect { p.push(s, reply); runCurrent(); p.push(s, newer(2)) }
        assertEquals("slow disk failure", failures.single().message);assertEquals("frame 2", text(store.persisted!!.currentMessages.last()))
    }

    @Test fun `late error cannot hide partial answer or replace original failure`() = runTest {
        val s = open(); val p = stream(s); val error = IllegalStateException("connection lost")
        val cause = runCatching { p.bind(flow { emit(waiting); throw error }).collect { p.push(s, it) } }.exceptionOrNull()
        assertSame(error, cause); val saved = store.persisted!!.currentMessages.last()
        assertEquals("partial", text(saved)); assertNotNull((saved.parts.first() as UIMessagePart.Reasoning).finishedAt)
        assertEquals(waiting.parts.last(), saved.parts.last())
    }

    @Test fun `stop waits for newest pending progress without cancelling another conversation`() = runTest {
        val s = open(); val p = stream(s); val gate = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        store.beforeWrite = { entered.complete(Unit); gate.await() }
        val job = launch { p.bind(flow { emit(waiting); awaitCancellation() }).collect { p.push(s, it) } }
        runCurrent(); assertTrue(entered.isCompleted); job.cancel(); runCurrent(); assertFalse(job.isCompleted)
        gate.complete(Unit); job.join(); assertTrue(job.isCancelled); assertEquals("partial",text(store.persisted!!.currentMessages.last()))
        assertNotNull((store.persisted!!.currentMessages.last().parts[0] as UIMessagePart.Reasoning).finishedAt)
    }

    @Test fun `a stale writer never reinserts a removed conversation`() = runTest {
        val s = open(); var present = true; val p = stream(s, allowed = { present })
        p.bind(flowOf(1)).collect { p.push(s,reply); present = false }
        assertTrue(store.writes.isEmpty());assertEquals(base, store.persisted)
    }

    @Test fun `compression barrier sees latest completed tool without another text chunk`() = runTest {
        val s = open(); val p = stream(s); val finished = (waiting.parts.last() as UIMessagePart.Tool).copy(output = listOf(UIMessagePart.Text("ok")))
        p.bind(flowOf(waiting, waiting.copy(parts = waiting.parts.dropLast(1)+finished))).collect { p.push(s,it) }
        assertEquals(finished, store.persisted!!.currentMessages.last().parts.last()); assertEquals(s.state.value,store.persisted)
    }

    @Test fun `only disappearing file references require a whole conversation check`() = runTest {
        val s = open(); val p = stream(s); var checks = 0
        val image = UIMessagePart.Image(url = "file:///sample.png")
        p.bind(flowOf(reply, newer(2), reply.copy(parts = listOf(image)), reply.copy(parts = listOf(image,UIMessagePart.Text("hi"))), newer(3))).collect {
            p.publish(listOf(question,it)) { _, _ -> checks++ }
        }
        assertEquals(1,checks)
    }

    @Test fun `later takeover does not finish or overwrite a successor reply`() = runTest {
        val s = open(); val first = stream(s); val wait = CompletableDeferred<Unit>()
        val a = launch { first.bind(flow { emit(reply); wait.await(); emit(newer(3)) }).collect { first.push(s,it) } }
        runCurrent();val next = stream(s); val fresh = waiting.copy(id=reply.id,parts=waiting.parts.dropLast(1))
        next.bind(flowOf(1)).collect {
            next.push(s, fresh);wait.complete(Unit);a.join();assertEquals(fresh,current(s))
            assertNull((current(s).parts[0] as UIMessagePart.Reasoning).finishedAt)
        }
        assertEquals("partial",text(store.persisted!!.currentMessages.last()))
    }

    @Test fun `late writer cannot force old branch when a user selects another before first frame`() = runTest {
        val one = UIMessage.assistant("one"); val two = UIMessage.assistant("two")
        val target = MessageNode(messages=listOf(one, two),selectIndex=0)
        val s = open(base.copy(messageNodes=base.messageNodes+target)); val p = stream(s, listOf(question), target.id)
        p.bind(flowOf(1)).collect {
            s.update { it.copy(messageNodes=base.messageNodes+target.copy(selectIndex=1)) }
            p.push(s,reply); p.push(s,newer(4))
        }
        val after = s.state.value.messageNodes.last()
        assertEquals(two,after.currentMessage);assertEquals(newer(4),after.messages.last())
    }

    @Test fun `switch away and return without active stream must use newest current state after delayed flush`() = runTest {
        val s = open(); val p = stream(s); val release = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
        store.beforeWrite = { entered.complete(Unit); release.await() }
        val job = launch { p.bind(flowOf(reply)).collect { p.push(s,it) } }
        runCurrent();assertTrue(entered.isCompleted)
        s.update { it.copy(title="newest",isPinned=true) }
        release.complete(Unit);job.join();assertEquals("newest",s.state.value.title);assertTrue(s.state.value.isPinned)
        assertEquals("newest",store.persisted!!.title);assertEquals(s.state.value,store.persisted)
    }

    @Test fun `successful stream cannot silently acknowledge failed final storage`() = runTest {
        val s = open(); val p = stream(s)
        store.beforeWrite = { error("disk not writable") }
        val ex = runCatching { p.bind(flowOf(reply)).collect { p.push(s,it) } }.exceptionOrNull()
        assertEquals("disk not writable",ex?.message);assertEquals("partial",text(current(s)))
        assertEquals(base,store.persisted); assertNull(s.streamingReply)
    }

    @Test fun `replacement invalidates old writer while a tool stays quiet`() = runTest {
        val s = open(); val p = stream(s); val swapped = base.copy(title="restored")
        p.bind(flowOf(1)).collect {
            p.push(s,reply);s.replace(swapped,true) {store.persisted=swapped};p.push(s,newer(2))
        }
        assertEquals(swapped,s.state.value);assertEquals(swapped,store.persisted);assertNull(s.streamingReply)
    }

    @Test fun `same reply keeps its newer translation and selected branch on later updates`() = runTest {
        val s = open();val p = stream(s)
        p.bind(flowOf(1)).collect {
            p.push(s,reply); val id=s.state.value.messageNodes.last().id
            s.update { it.upsertMessage(id, reply.copy(translation="localized")) }
            p.push(s,newer(1))
        }
        assertEquals("localized",current(s).translation);assertEquals("frame 1",text(current(s)))
    }

    @Test fun `no tool text needed to save pending result after first checkpoint`() = runTest {
        val s = open(); val p = stream(s)
        p.bind(flowOf(1)).collect {
            p.push(s,reply);runCurrent();p.push(s,waiting);advanceTimeBy(1100);runCurrent()
            assertEquals(waiting,store.persisted!!.currentMessages.last())
        }
    }

    @Test fun `full write prepares persisted model and config rather than silently skipping them`() = runTest {
        val id = Uuid.random()
        val config = me.rerere.rikkahub.data.model.ConversationConfig(chatModelId = id)
        val wrapped = object : ConversationStore by store {
            override suspend fun prepareWrite(): (Conversation) -> Conversation = { current ->
                current.copy(config=config, messageNodes = current.messageNodes.map { node ->
                    node.copy(messages=node.messages.map { m -> if (m.modelId != id) m else m.copy(
                        modelSnapshot=me.rerere.ai.ui.ModelSnapshot("fixed", "selected")) })
                })
            }
        }
        val s = ConversationSession(base.id,base,backgroundScope,wrapped,{})
        s.initialize({ base }); val p = stream(s)
        p.bind(flowOf(reply.copy(modelId=id))).collect { p.push(s,it) }
        s.flush(); val stored = store.persisted!!
        assertEquals(config,stored.config);assertEquals(config,s.state.value.config)
        assertEquals("fixed",stored.currentMessages.last().modelSnapshot?.modelId)
    }

    @Test fun `stopping an old turn settles only its own reasoning before immediate new reply`() = runTest {
        val s = open(); val p=stream(s); val blocked=CompletableDeferred<Unit>()
        val old = launch { p.bind(flow { emit(waiting); blocked.await() }).collect { p.push(s,it) } }
        runCurrent(); s.streamingReply?.settleStopped()
        val nextUser=UIMessage.user("next"); s.update { it.copy(messageNodes=it.messageNodes+nextUser.toMessageNode()) }
        val newer=stream(s);val active=waiting.copy(id=Uuid.random());
        newer.bind(flowOf(active)).collect { newer.push(s,it, listOf(question,waiting,nextUser)); blocked.complete(Unit);old.join()
            val all=s.state.value.currentMessages
            assertNotNull((all[1].parts.first() as UIMessagePart.Reasoning).finishedAt)
            assertNull((all.last().parts.first() as UIMessagePart.Reasoning).finishedAt)
            assertEquals(active.parts.last(),all.last().parts.last())
        }
        assertEquals(s.state.value,store.persisted)
    }

    @Test fun `preset first regenerate saves a previously unpersisted conversation before its reply`() = runTest {
        val preset=reply.toMessageNode();val draft=base.copy(newConversation=true,messageNodes=base.messageNodes+preset)
        val s = open(draft);store.persisted=null
        s.preparePresetReply { store.persisted==null }
        assertEquals(draft,store.persisted);assertNull(store.writes.single().first)
        val p=stream(s,listOf(question),preset.id) { store.persisted!=null }
        val result=waiting.copy(id=Uuid.random());p.bind(flowOf(result)).collect { p.push(s,it) }
        assertEquals(result.id,store.persisted!!.currentMessages.last().id)
        assertNotNull((store.persisted!!.currentMessages.last().parts.first() as UIMessagePart.Reasoning).finishedAt)
    }

    @Test fun `a late edit only changes its own node even before the first save or next token`() = runTest {
        val s=open();val input=s.state.value; val p=stream(s);val release=CompletableDeferred<Unit>();val read=CompletableDeferred<Unit>()
        val edit=launch { s.changeReplyHistory({read.complete(Unit);release.await();true},{ _,_-> }) { live ->
            live.copy(messageNodes=editMessageNodes(live.messageNodes,input.currentMessages.first().id,listOf(UIMessagePart.Text("changed")))!!)
        } }
        runCurrent();assertTrue(read.isCompleted)
        val task=launch { p.bind(flow { emit(waiting);awaitCancellation() }).collect { p.push(s,it) } }
        runCurrent();assertEquals(waiting,current(s))
        release.complete(Unit);edit.join();assertEquals(waiting,current(s))
        assertEquals("changed",text(s.state.value.currentMessages.first()));assertEquals(waiting,store.persisted!!.currentMessages.last())
        task.cancel();task.join()
    }

    @Test fun `first draft edit can save once but no delayed repeat may insert a deleted row`() = runTest {
        val preset=base.copy(newConversation=true);val s=open(preset);store.persisted=null
        s.changeReplyHistory({store.persisted!=null},{_,_->}) { latest -> latest.copy(title="first edit") }
        s.preparePresetReply { store.persisted==null }
        assertEquals("first edit",store.persisted?.title)
        store.persisted=null
        s.preparePresetReply { store.persisted==null }
        assertNull(store.persisted); assertEquals(1,store.writes.size)
    }

    @Test fun `preset reply is retained on failure and cancellation before it has a complete body`() = runTest {
        for (cancel in listOf(false,true)) {
            val prior=reply.toMessageNode(); val draft=base.copy(newConversation=true,messageNodes=base.messageNodes+prior)
            val s=open(draft);store.persisted=null;s.preparePresetReply { store.persisted==null }
            val p=stream(s,listOf(question),prior.id) { store.persisted!=null }
            val result=waiting.copy(id=Uuid.random())
            val error: Throwable = if(cancel) CancellationException("stop") else IllegalStateException("disconnect")
            val reported = runCatching { p.bind(flow { emit(result);throw error }).collect { p.push(s,it) } }.exceptionOrNull()
            assertSame(error,reported);assertEquals(result.id,store.persisted!!.currentMessages.last().id)
            assertEquals("partial",text(store.persisted!!.currentMessages.last()))
        }
    }

    @Test fun `a removed conversation never becomes a fresh draft on replacement`() = runTest {
        val s=open(); s.replace(base.copy(newConversation=true),false) { store.persisted=null }
        s.preparePresetReply { true }
        assertNull(store.persisted)
    }

    @Test fun `stale branch arrow cannot erase the first reply or its attachments`() = runTest {
        val one=UIMessage.assistant("one");val two=UIMessage.assistant("two")
        val node=MessageNode(messages=listOf(one,two));val page=base.copy(messageNodes=listOf(node)+base.messageNodes)
        val s=open(page);val p=stream(s);val image=UIMessagePart.Image("file:///reply.png")
        val first=waiting.copy(parts=waiting.parts+image)
        p.bind(flowOf(1)).collect {
            p.push(s,first,page.currentMessages)
            s.update { it.selectReplyBranch(node.id, two.id) }
            assertEquals(two,s.state.value.messageNodes.first().currentMessage)
            assertEquals(first,s.state.first().currentMessages.last())
            val later=first.copy(parts=first.parts+UIMessagePart.Text("more"));p.push(s,later,page.currentMessages)
            assertEquals(later,current(s));assertEquals(two,s.state.value.currentMessages.first())
        }
        assertTrue(store.persisted!!.currentMessages.last().parts.contains(image))
    }

    @Test fun `stale directory and prompt callbacks cannot clear a quiet live reply`() = runTest {
        val s=open(); val p=stream(s);val old=base
        p.bind(flowOf(1)).collect {
            p.push(s,waiting);s.update { it.copy(title="kept") }
            s.update { it.mergeReplyOptions(old,old.copy(workspaceCwd="/work")) }
            s.update { it.mergeReplyOptions(old,old.copy(customSystemPrompt="test")) }
            assertEquals(waiting,s.state.first().currentMessages.last());assertEquals("kept",s.state.value.title)
            assertEquals("/work",s.state.value.workspaceCwd);assertEquals("test",s.state.value.customSystemPrompt)
            p.push(s,newer(8));assertEquals(newer(8),current(s))
        }
        assertEquals("frame 8",text(store.persisted!!.currentMessages.last()))
    }

    @Test fun `extension edits preserve unrelated concurrent selections and current history`() {
        val a=Uuid.random();val b=Uuid.random();val c=Uuid.random();val d=Uuid.random()
        val old=base.copy(lorebookIds=setOf(a),modeInjectionIds=setOf(b))
        val live=old.copy(lorebookIds=setOf(a,c),modeInjectionIds=setOf(b,d),messageNodes=old.messageNodes+reply.toMessageNode())
        val merged=live.mergeReplyOptions(old,old.copy(lorebookIds=emptySet(),modeInjectionIds=setOf(b,c)))
        assertEquals(setOf(c),merged.lorebookIds);assertEquals(setOf(b,c,d),merged.modeInjectionIds)
        assertSame(live.messageNodes,merged.messageNodes);assertSame(live,live.mergeReplyOptions(old.copy(id=Uuid.random()),old))
    }

    @Test fun `missing selected version is ignored without restoring a removed branch`() {
        val original=reply.toMessageNode();val live=base.copy(messageNodes=listOf(original))
        assertSame(live,live.selectReplyBranch(original.id,Uuid.random()))
        assertSame(live,live.selectReplyBranch(Uuid.random(),original.currentMessage.id))
    }
}
