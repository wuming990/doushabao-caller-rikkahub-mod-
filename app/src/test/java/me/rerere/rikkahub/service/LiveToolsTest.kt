package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import me.rerere.rikkahub.data.ai.unboundMutation
import me.rerere.rikkahub.data.ai.changedTarget
import kotlin.time.Clock
import kotlin.uuid.Uuid

class LiveToolsTest {
    private val call = UIMessagePart.Tool("same","workspace_read_file","{}",approvalState=ToolApprovalState.Approved)
    private val answer = UIMessage.assistant("a").copy(parts=listOf(call,call.copy(input="{\"n\":2}")))
    private val node = answer.toMessageNode()
    private val initial = Conversation.ofId(Uuid.random(), messages=listOf(node))
    private val later = answer.getTools()[1].copy(startedAt=Clock.System.now(),finishedAt=Clock.System.now(),output=listOf(UIMessagePart.Text("two")))
    private val frame = answer.copy(parts=listOf(call.copy(startedAt=Clock.System.now()),later))
    private val store = FakeConversationStore(initial)
    private suspend fun TestScope.session() = ConversationSession(initial.id,initial,backgroundScope,store,{}).also { it.initialize({initial}) }
    private fun TestScope.writer(s:ConversationSession) = StreamingReply(s,initial.currentMessages,null,{true},{throw it},StandardTestDispatcher(testScheduler))
    @Test fun intermediateResultsNeverAlterTheApprovalBaseline()=runTest {
        val session=session();val writer=writer(session)
        writer.bind(flowOf(frame)).collect { update ->
            writer.previewTools(update)
            assertEquals(initial, session.state.value)
            assertTrue(session.state.value.mayExecuteApproval(initial,ApprovalReply(node.id,answer.id),null))
            val visible = LiveTools.parts(initial.id,node.id,answer)
            assertEquals(later,visible[1]); assertNotNull((visible[0] as UIMessagePart.Tool).startedAt)
            assertSame(answer.parts,LiveTools.parts(initial.id,Uuid.random(),answer))
            assertSame(answer.parts,LiveTools.parts(Uuid.random(),node.id,answer))
            assertSame(answer.parts,LiveTools.parts(initial.id,node.id,answer.copy(id=Uuid.random())))
            assertEquals(answer.parts.reversed(),LiveTools.parts(initial.id,node.id,answer.copy(parts=answer.parts.reversed())))
            writer.publish(listOf(frame))
        }
        assertSame(answer.parts,LiveTools.parts(initial.id,node.id,answer))
    }
    @Test fun stopKeepsOnlyConfirmedResultsAndRejectsLateUpdates()=runTest {
        val s=session();val w=writer(s)
        w.bind(flowOf(frame)).collect { update ->
            w.previewTools(update); w.settleStopped()
            val latest = s.state.value.currentMessages.last().getTools()
            assertEquals(later,latest[1]); assertFalse(latest[0].isExecuted); assertNull(latest[0].startedAt)
            w.previewTools(update);assertSame(answer.parts,LiveTools.parts(initial.id,node.id,answer))
        }
        assertEquals(later,store.persisted!!.currentMessages.last().getTools()[1])
    }
    @Test fun olderPreviewCannotReplaceFinalResults()=runTest {
        val s=session();val w=writer(s)
        val posted=answer.copy(parts=listOf(call.copy(output=listOf(UIMessagePart.Text("one"))),later.copy(output=listOf(UIMessagePart.Text("final")))))
        w.bind(flowOf(frame)).collect { w.previewTools(it); w.publish(listOf(posted)); assertSame(posted.parts,LiveTools.parts(initial.id,node.id,posted)) }
        assertEquals(posted.parts,s.state.value.currentMessages.last().parts)
    }
    @Test fun firstFrameHasNotReachedTheUiWhenStopArrives()=runTest {
        val history=Conversation.ofId(Uuid.random(),messages=listOf(UIMessage.user("q").toMessageNode()))
        val s=ConversationSession(history.id,history,backgroundScope,FakeConversationStore(history),{})
        s.initialize({history});val w=StreamingReply(s,history.currentMessages,null,{true},{throw it},StandardTestDispatcher(testScheduler))
        w.bind(flowOf(frame)).collect { w.previewTools(it);w.settleStopped() }
        assertEquals(answer.id,s.state.value.currentMessages.last().id)
        assertEquals(later,s.state.value.currentMessages.last().getTools().last())
    }
    @Test fun nextBatchHasNotArrivedWhenStopIsPressed()=runTest {
        val s=session();val w=writer(s)
        val next=frame.copy(parts=frame.parts+later.copy(toolCallId="third"))
        w.bind(flowOf(next)).collect {w.previewTools(it);w.settleStopped()}
        assertEquals("third",s.state.value.currentMessages.last().getTools().last().toolCallId)
    }
    @Test fun oldPendingApprovalsBindOnFirstTapAndNeverMigrate()=runTest {
        val before=answer.copy(parts=listOf("first","second").map {
            UIMessagePart.Tool(it,"workspace_shell","{}",approvalState=ToolApprovalState.Pending())
        })
        val start=initial.upsertMessage(node.id,before)
        val s=ConversationSession(start.id,start,backgroundScope,FakeConversationStore(start),{})
        s.initialize({start});val owner=ApprovalReply(node.id,answer.id)
        suspend fun tap(where:String, id:String, decision:ToolApprovalState) = kotlinx.coroutines.withContext(
            me.rerere.rikkahub.data.ai.ToolMonitor(route=where) {}
        ) {s.acceptApproval(owner,id,decision)}
        assertTrue(tap("A","first",ToolApprovalState.Approved))
        assertTrue(s.state.value.waitsForApproval(owner))
        assertTrue(tap("B","second",ToolApprovalState.Denied("no")))
        assertTrue(s.state.value.currentMessages.last().getTools().first().changedTarget("B"))
        assertFalse(s.state.value.currentMessages.last().getTools().first().changedTarget("A"))
    }
    @Test fun firstLegacyTapAlsoPinsAutomaticReadAndWriteDestinations()=runTest {
        val first=call.copy(approvalState=ToolApprovalState.Auto)
        val pending=call.copy(toolName="workspace_shell",approvalState=ToolApprovalState.Pending())
        val msg=answer.copy(parts=listOf(first,first.copy(toolName="workspace_write_file"),pending.copy(toolCallId="1"),pending.copy(toolCallId="2")))
        val c=initial.upsertMessage(node.id,msg);val s=ConversationSession(c.id,c,backgroundScope,FakeConversationStore(c),{})
        s.initialize({c});val owner=ApprovalReply(node.id,answer.id)
        kotlinx.coroutines.withContext(me.rerere.rikkahub.data.ai.ToolMonitor(route="A") {}) {
            assertTrue(s.acceptApproval(owner,"1",ToolApprovalState.Approved))
        }
        val kept=s.state.value.currentMessages.last().getTools()
        assertTrue(kept.all { it.changedTarget("B") && !it.changedTarget("A") })
        assertFalse(kept[0].unboundMutation());assertTrue(kept[1].unboundMutation())
        assertTrue(kept.take(2).all{it.approvalState==ToolApprovalState.Auto})
    }
}
