package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class CompressionHandoffTest {
    private val question = UIMessage.user("question")
    private val old = UIMessage.assistant("previous")
    private val node = old.toMessageNode()
    private val seed = Conversation.ofId(Uuid.random(), Uuid.random(), listOf(question.toMessageNode(), node))
        .copy(title = "source", folderId = Uuid.random())
    private val later = seed.copy(messageNodes = seed.messageNodes + UIMessage.user("later").toMessageNode())
    private val answer = UIMessage.assistant("new version")
    private val selected = seed.upsertMessage(node.id, answer)
    private val next = Uuid.random()
    private val ticket = Uuid.random()
    private val routes = CompressionForks()
    private val store = FakeConversationStore(selected)
    private suspend fun TestScope.open(c: Conversation = selected) =
        ConversationSession(c.id, c, backgroundScope, store, {}).also { it.initialize({ c }) }

    @Test fun ordinaryReplyStillChecksThreshold() {
        assertTrue(seed.allowsToolCompression(null, null))
    }
    @Test fun lastAnswerCanPauseEvenWithAnOlderVersion() {
        assertTrue(selected.allowsToolCompression(0..0, node.id))
    }
    @Test fun neverPauseWhenOtherMessagesFollowTarget() {
        assertFalse(later.allowsToolCompression(0..0, node.id))
    }
    @Test fun deletedTargetIsNotANewSend() {
        assertFalse(seed.allowsToolCompression(0..0, null))
        assertFalse(seed.allowsToolCompression(0..0, next))
    }
    @Test fun staleRangeCannotAuthorizeAChangedTail() {
        assertFalse(seed.allowsToolCompression(0..1, node.id))
        assertFalse(seed.allowsToolCompression(1..1, node.id))
    }
    @Test fun singleAssistantPresetCanRegenerateAtStart() {
        assertTrue(seed.copy(messageNodes=listOf(node)).allowsToolCompression(0 until 0, node.id))
    }
    @Test fun firstSegmentAndFailedSummaryKeepSelectedVersion() = runTest {
        val session = open(seed)
        val first = StreamingReply(session, listOf(question), segmentReplyTarget(node.id, false),
            { true }, { throw it }, StandardTestDispatcher(testScheduler))
        first.bind(flowOf(listOf(question, answer))).collect { assertTrue(first.publish(it)) }
        val resumed = session.state.value.resumeToolHistory(listOf(question), answer.id, false)!!
        val retry = StreamingReply(session, resumed, segmentReplyTarget(node.id, false),
            { true }, { throw it }, StandardTestDispatcher(testScheduler))
        val continued = answer.copy(parts = listOf(UIMessagePart.Text("continued")))
        retry.bind(flowOf(listOf(question, continued))).collect { assertTrue(retry.publish(it)) }
        val saved = store.persisted!!.messageNodes
        assertEquals(2, saved.size)
        assertEquals(listOf(old, continued), saved.last().messages)
        assertEquals(1, saved.last().selectIndex)
    }
    @Test fun continuationBelongsAfterSummaryNotInOldAnswers() = runTest {
        val summarized = selected.withSmartCard(UIMessage.user("summary"))
        val session = open(summarized)
        val resumed = summarized.resumeToolHistory(listOf(question), answer.id, true)!!
        val stream = StreamingReply(session, resumed, segmentReplyTarget(node.id, true),
            { true }, { throw it }, StandardTestDispatcher(testScheduler))
        val tail = UIMessage.assistant("after")
        stream.bind(flowOf(resumed + tail)).collect { assertTrue(stream.publish(it)) }
        val saved = store.persisted!!
        assertEquals(4, saved.messageNodes.size)
        assertEquals(listOf(old, answer), saved.messageNodes[1].messages)
        assertTrue(saved.currentMessages[2].isSmartCard())
        assertEquals(tail, saved.currentMessages.last())
        assertTrue(saved.ownsToolBranch(resumed, tail.id))
    }
    @Test fun checkpointAlsoReleasesClassicTarget() {
        val completed = selected.copy(messageNodes = selected.messageNodes +
            UIMessage.user("classic").copy(isContextCheckpoint = true).toMessageNode())
        assertNotNull(completed.resumeToolHistory(listOf(question), answer.id, true))
        assertNull(segmentReplyTarget(node.id, true))
        assertEquals(node.id, segmentReplyTarget(node.id, false))
    }
    @Test fun unfinishedRetryCannotBypassPausedState() = runTest {
        val s = open(); s.inbox.pause(); s.trackFloatingReply(selected.currentMessages)
        assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun successfullyRetriedTailIgnoresStalePauseButDoesNotUnpause() = runTest {
        val s = open(); s.inbox.pause(); val job = Job(); s.setJob(job); s.trackFloatingReply(selected.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision, s.incarnation, node.id, old.id)
        assertFalse(s.canCheckFinishedCompression())
        job.complete(); assertTrue(s.canCheckFinishedCompression()); assertTrue(s.inbox.state.value.paused)
    }
    @Test fun pendingTextIsNeverSentByRetryCompression() = runTest {
        val s = open(); val job = Job(); s.setJob(job); s.inbox.pause()
        val input = listOf(UIMessagePart.Text("wait for me")); s.inbox.enqueue(input)
        s.trackFloatingReply(selected.currentMessages); s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id)
        job.complete(); assertTrue(s.canCheckFinishedCompression()); assertNull(s.inbox.takeNext())
        assertEquals(input, s.inbox.state.value.messages.single().parts)
    }
    @Test fun switchingAwayFromRetriedAnswerInvalidatesException() = runTest {
        val s = open(); val job=Job(); s.setJob(job); s.inbox.pause(); s.trackFloatingReply(selected.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id);job.complete()
        s.update { it.selectReplyBranch(node.id,old.id) }; assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun laterGenerationCannotUsePreviousApproval() = runTest {
        val s = open(); val job=Job(); s.setJob(job); s.inbox.pause(); s.trackFloatingReply(selected.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id);job.complete()
        val nextJob=Job();s.setJob(nextJob);nextJob.complete();assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun noNewOutputCannotCompressOldReply() = runTest {
        val s=open();val job=Job();s.setJob(job);s.inbox.pause();s.trackFloatingReply(selected.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,answer.id);job.complete()
        assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun stoppedOrReplacedRetryCannotApproveCompression() = runTest {
        val s=open();s.inbox.pause();val job=Job();s.setJob(job);s.trackFloatingReply(selected.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision,s.incarnation+1,node.id,old.id)
        s.noteSuccessfulRetry(s.generationRevision-1,s.incarnation,node.id,old.id)
        s.setJob(null);s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id)
        assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun idleWithoutPauseKeepsNormalCheck() = runTest {
        val s=open();assertTrue(s.canCheckFinishedCompression())
        val job=Job();s.setJob(job);assertFalse(s.canCheckFinishedCompression());job.complete()
    }
    private fun begin() = routes.begin(seed, ticket, checking=true)
    private fun ready(): ForkNotice {
        begin();routes.summarizing(seed.id,ticket);assertTrue(routes.stage(seed.id,ticket,next));routes.delivered(seed.id,ticket,next,node.id)
        return routes.items.value.getValue(seed.id)
    }
    @Test fun immediateVisibleProgressThenPendingListItem() {
        begin();val first = routes.items.value.getValue(seed.id)
        assertTrue(first.checking);assertNull(first.target)
        routes.summarizing(seed.id,ticket);val now = routes.items.value.getValue(seed.id)
        assertTrue(now.creating);assertNull(now.target);assertEquals(seed.id,now.source)
        assertTrue(now.inDrawer(seed.assistantId,seed.folderId))
    }
    @Test fun assistantAndFolderSeparation() {
        begin();routes.summarizing(seed.id,ticket);val item=routes.items.value.getValue(seed.id)
        assertFalse(item.inDrawer(next,seed.folderId));assertFalse(item.inDrawer(seed.assistantId,null))
    }
    @Test fun successfulForkOnlyBelongsToSourcePage() {
        val item=ready();assertFalse(item.creating);assertFalse(item.inDrawer(seed.assistantId,seed.folderId))
        assertNull(routes.take(next, item));assertEquals(next,routes.take(seed.id,item)?.target)
        assertNull(routes.take(seed.id,item))
    }
    @Test fun resultSurvivesUntilReturnWithoutReplayingSend() {
        val item=ready();routes.finished(seed.id,ticket)
        assertEquals(node.id,routes.items.value.getValue(seed.id).previousUser)
        assertEquals(item,routes.take(seed.id,item));assertTrue(routes.items.value.isEmpty())
    }
    @Test fun failureOrNoForkClearsOnlyItsOwnNotice() {
        begin();routes.begin(seed.copy(id=next),Uuid.random(),false)
        routes.finished(seed.id,ticket);assertEquals(setOf(next),routes.items.value.keys)
    }
    @Test fun openingNewConversationManuallyConsumesReturn() {
        val item=ready();routes.opened(next);assertNull(routes.take(seed.id,item))
    }
    @Test fun oldCompletionCannotConsumeAnotherAttempt() {
        val previous=ready();val replacement=Uuid.random();routes.begin(seed,replacement,false)
        routes.delivered(seed.id,ticket,next,node.id);routes.finished(seed.id,ticket)
        assertNull(routes.take(seed.id,previous));assertEquals(replacement,routes.items.value.getValue(seed.id).ticket)
    }
    @Test fun noJumpBeforeSaveAndSend() {
        begin();routes.summarizing(seed.id,ticket);assertNull(routes.take(seed.id,routes.items.value.getValue(seed.id)))
        assertTrue(routes.owns(seed.id,ticket))
    }
    @Test fun removingSourceDoesNotResurrectIt() {
        begin();routes.forget(seed.id);routes.delivered(seed.id,ticket,next,node.id)
        assertFalse(routes.owns(seed.id,ticket));assertTrue(routes.items.value.isEmpty())
    }
    @Test fun removingDestinationAlsoInvalidatesNavigation() {
        val item=ready();routes.forget(next);assertNull(routes.take(seed.id,item))
    }
    @Test fun sourceAndDestinationAreNotInterchangeable() {
        val item=ready();routes.opened(seed.id);assertEquals(item, routes.take(seed.id,item))
    }
    @Test fun stoppedToolInTargetMustNotDeleteTheOriginalAnswer() {
        val tool=UIMessagePart.Tool(toolCallId="search",toolName="search_web",input="{}")
        val original=old.copy(parts=old.parts+tool)
        val source=seed.copy(messageNodes=listOf(question.toMessageNode(),node.copy(messages=listOf(original))))
        val clean=source.prepareRetryHistory(node.id)
        val kept = clean.messageNodes.last().currentMessage
        assertEquals(original.id,kept.id);assertEquals(original.parts.first(),kept.parts.first())
        assertTrue(kept.getTools().single().isExecuted);assertTrue(kept.getTools().single().output.toString().contains("cancelled"))
    }
    @Test fun unresumablePrefixDoesNotChangeRetryDestination() {
        val invalid=UIMessage.assistant("unresolved").copy(parts=listOf(UIMessagePart.Tool(toolCallId="x",toolName="x",input="{}")))
        val input=seed.copy(messageNodes=listOf(invalid.toMessageNode())+later.messageNodes)
        val clean=input.prepareRetryHistory(node.id)
        assertEquals(input.messageNodes.size,clean.messageNodes.size)
        assertEquals(invalid.id,clean.currentMessages.first().id)
        assertTrue(clean.currentMessages.first().getTools().single().isExecuted)
        assertEquals(later.messageNodes,clean.messageNodes.drop(1));assertFalse(clean.allowsToolCompression(0..1,node.id))
    }
    @Test fun removedRetryTargetIsNotSilentlyRetargeted() {
        assertTrue(runCatching { seed.prepareRetryHistory(next) }.isFailure)
    }
    @Test fun slowUiCannotMakeAnOldVersionCountAgainstANewToolRequest() {
        val view=seed.retryPressureView(node.id)
        val msg=answer.copy(usage=TokenUsage(592916,648),briefReceiptKey=listOf(question).boundReplyKey(BriefWindow()))
        assertTrue(view.afterToolPressure(msg,BriefWindow(),272000L).paid)
        assertTrue(selected.retryPressureView(node.id).afterToolPressure(msg,BriefWindow(),272000L).paid)
        assertSame(later,later.retryPressureView(node.id))
        assertSame(selected,selected.retryPressureView(null))
    }
    @Test fun pausedRetryAcrossApprovalPreservesBothCompressionAndPendingInput() = runTest {
        val tool=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val pending=answer.copy(parts=listOf(tool));val source=seed.upsertMessage(node.id,pending);val s=open(source)
        val first=Job();s.setJob(first);s.inbox.pause();s.inbox.enqueue(listOf(UIMessagePart.Text("not yet")))
        s.trackFloatingReply(source.currentMessages);s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id);first.complete()
        assertFalse(s.canCheckFinishedCompression());val second=Job();s.setJob(second,cancelPrevious=false)
        s.update { it.upsertMessage(node.id,answer) };s.finishApprovalRetry(s.generationRevision,s.incarnation);second.complete()
        assertTrue(s.canCheckFinishedCompression());assertNull(s.inbox.takeNext());assertEquals(1,s.inbox.state.value.messages.size)
    }
    @Test fun immediateApprovalAndAdditionalQuestionKeepOwnerNotAnotherBranch() = runTest {
        val tool=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val source=seed.upsertMessage(node.id,answer.copy(parts=listOf(tool)));val s=open(source)
        val first=Job();s.setJob(first);s.inbox.pause();s.trackFloatingReply(source.currentMessages)
        s.observeRetryQuestion(s.generationRevision,s.incarnation,node.id,old.id)
        val second=Job();s.setJob(second,cancelPrevious=false);first.complete();second.complete()
        assertFalse(s.canCheckFinishedCompression());val third=Job();s.setJob(third,cancelPrevious=false)
        s.update {it.selectReplyBranch(node.id,old.id)};s.finishApprovalRetry(s.generationRevision,s.incarnation);third.complete()
        assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun failedApprovalContinuationCannotUseOldPauseExemption() = runTest {
        val tool=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val source=seed.upsertMessage(node.id,answer.copy(parts=listOf(tool)));val s=open(source)
        val first=Job();s.setJob(first);s.inbox.pause();s.trackFloatingReply(source.currentMessages)
        s.noteSuccessfulRetry(s.generationRevision,s.incarnation,node.id,old.id);first.complete()
        val second=Job();s.setJob(second,cancelPrevious=false);s.update{it.upsertMessage(node.id,answer)};second.complete()
        assertFalse(s.canCheckFinishedCompression())
    }
    @Test fun destinationDeletedBeforeCallbackCannotBeRecreated() {
        begin();routes.summarizing(seed.id,ticket);assertTrue(routes.stage(seed.id,ticket,next))
        routes.forget(next);routes.delivered(seed.id,ticket,next,node.id);assertTrue(routes.items.value.isEmpty())
    }
    @Test fun explicitSearchOrSharedInputDoesNotTriggerRedirect() {
        assertTrue(allowForkRedirect(null,null,false,false))
        assertFalse(allowForkRedirect("anchor",null,false,false))
        assertFalse(allowForkRedirect(null,"incoming",false,false))
        assertFalse(allowForkRedirect(null,null,true,false))
        assertFalse(allowForkRedirect(null,null,false,true))
    }
    @Test fun inputAndSummaryAreOneSaveAndOriginalInputIsNotDuplicated() {
        val input=listOf(UIMessagePart.Text("first"),UIMessagePart.Image("file:///test.png"))
        val recipient=seed.copy(id=next).withFirstForkInput(input)
        assertEquals(3,recipient.messageNodes.size);assertEquals(input,recipient.currentMessages.last().parts)
        assertEquals(seed.messageNodes,recipient.messageNodes.dropLast(1))
    }
    @Test fun committedWriteWithLateIndexErrorIsNotRetried()=runTest {
        var writes=0
        val completed=seed.withFirstForkInput(listOf(UIMessagePart.Text("first")))
        persistForkInput(completed,{ writes++; throw java.io.IOException("late") },{completed})
        assertEquals(1,writes)
    }
    @Test fun missingWriteCannotReportSuccess()=runTest {
        val completed=seed.withFirstForkInput(listOf(UIMessagePart.Text("lost")))
        assertTrue(runCatching { persistForkInput(completed,{ error("not saved") },{seed}) }.isFailure)
        assertTrue(runCatching { persistForkInput(completed,{ error("not saved") },{null}) }.isFailure)
    }
    @Test fun openingStagedTargetPreventsStaleReturnJump() {
        begin();routes.summarizing(seed.id,ticket);routes.stage(seed.id,ticket,next);routes.opened(next)
        assertTrue(routes.owns(seed.id,ticket));routes.delivered(seed.id,ticket,next,node.id);routes.finished(seed.id,ticket)
        assertTrue(routes.items.value.isEmpty())
    }
    @Test fun supersededQuestionCannotRestartToolsOrLoseFinishedWork() {
        val finished=UIMessagePart.Tool(toolCallId="done",toolName="search",input="{}",output=listOf(UIMessagePart.Text("result")))
        val ask=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val prior=old.copy(parts=old.parts+finished+ask,usage=TokenUsage(30,12))
        val c=seed.copy(messageNodes=listOf(question.toMessageNode(),node.copy(messages=listOf(prior))))
        assertEquals(prior.id,c.tailApprovalOwner("ask"))
        val clean=c.prepareRetryHistory(node.id)
        assertNull(clean.tailApprovalOwner("ask"));val kept=clean.currentMessages.last()
        assertEquals(prior.id,kept.id);assertEquals(prior.usage,kept.usage);assertEquals(finished,kept.getTools().first())
        assertTrue(kept.getTools().all { it.isExecuted && !it.isPending })
    }
    @Test fun staleApprovalCannotRunOnAnotherReply() {
        val ask=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val c=selected.upsertMessage(node.id,answer.copy(parts=listOf(ask)))
        assertNull(c.copy(messageNodes=c.messageNodes+question.toMessageNode()).tailApprovalOwner("ask"))
        assertNull(c.selectReplyBranch(node.id,old.id).tailApprovalOwner("ask"))
        assertNull(c.tailApprovalOwner("unrelated"))
    }
    @Test fun classicAndSmartCheckpointsKeepOlderToolResultsOnAnotherRetry() {
        val pending=UIMessagePart.Tool(toolCallId="ask",toolName="ask_user",input="{}",approvalState=ToolApprovalState.Pending())
        val first=old.copy(parts=old.parts+pending)
        for(smart in listOf(true,false)) {
            val marker=UIMessage.user("summary").copy(isContextCheckpoint=true,isSmartCompressionSummary=smart)
            val base=seed.copy(messageNodes=listOf(question.toMessageNode(),first.toMessageNode(),marker.toMessageNode(),answer.toMessageNode()))
            val cleaned=base.prepareRetryHistory(base.messageNodes.last().id)
            assertEquals(base.messageNodes.map{it.id},cleaned.messageNodes.map{it.id});assertEquals(first.id,cleaned.currentMessages[1].id)
            assertEquals(old.parts.first(),cleaned.currentMessages[1].parts.first());assertNull(cleaned.tailApprovalOwner("ask"))
        }
    }
    @Test fun afterUndoAdjacentAssistantGetsANewVersionRatherThanEditingPrefix()=runTest {
        val before=seed.withSmartCard(UIMessage.user("summary"));val tail=answer.toMessageNode()
        val both=before.copy(messageNodes=before.messageNodes+tail)
        val marker=before.currentMessages.last();val undone=both.applySmartDelete(both.smartDeletePlan(marker.id)!!)!!
        val s=open(undone);val prefix=undone.currentMessages.dropLast(1);val fresh=UIMessage.assistant("replacement")
        val stream=StreamingReply(s,prefix,tail.id,{true},{throw it},StandardTestDispatcher(testScheduler))
        stream.bind(flowOf(prefix+fresh)).collect { assertTrue(stream.publish(it)) }
        val actual=s.state.value;assertEquals(old,actual.currentMessages[1]);assertEquals(listOf(answer,fresh),actual.messageNodes.last().messages)
        assertTrue(actual.ownsToolBranch(prefix,fresh.id))
    }
    @Test fun ordinaryContinuationDoesNotAddANewVersion()=runTest {
        val s=open(seed);val more=old.copy(parts=listOf(UIMessagePart.Text("extra")))
        val stream=StreamingReply(s,seed.currentMessages,null,{true},{throw it},StandardTestDispatcher(testScheduler))
        stream.bind(flowOf(listOf(question,more))).collect {assertTrue(stream.publish(it))}
        assertEquals(listOf(more),s.state.value.messageNodes.last().messages)
    }
    @Test fun replyIdentityIsEmptyOnlyForExplicitAdjacentRegeneration() {
        assertTrue(needsSeparateAnswer(node.id, listOf(question,old)))
        assertFalse(needsSeparateAnswer(null, listOf(question,old)))
        assertFalse(needsSeparateAnswer(node.id,listOf(question)))
        assertFalse(needsSeparateAnswer(node.id,emptyList()))
    }
    @Test fun noTemporaryAttachmentOwnerOnStoreFailure()=runTest {
        val failed=seed.withFirstForkInput(listOf(UIMessagePart.Image("file:///local.jpg")))
        val sessions=ConversationSessionManager(backgroundScope,store,{Conversation.ofId(it)},{_,_->})
        val failure=runCatching { persistForkInput(failed,{ throw java.io.IOException("offline") },{null})
            sessions.getOrCreate(failed.id).initialize({failed}) }
        assertTrue(failure.isFailure);assertTrue(sessions.snapshot().isEmpty())
    }
    private fun olderPending(toolName: String): Conversation {
        val ask=UIMessagePart.Tool("q",toolName,"{}",approvalState=ToolApprovalState.Pending())
        return selected.upsertMessage(node.id,answer.copy(parts=listOf(ask))).copy(
            messageNodes=selected.upsertMessage(node.id,answer.copy(parts=listOf(ask))).messageNodes +
                UIMessage.user("later").toMessageNode() + UIMessage.assistant("keep").toMessageNode())
    }
    @Test fun earlierQuestionContinuesOnlyThroughItsAnswer() {
        val c=olderPending("ask_user");val owner=c.pendingApproval("q")!!
        assertEquals(node.id,owner.node);assertEquals(answer.id,owner.answer)
        val result=c.respondTo(owner,"q",ToolApprovalState.Answered("yes"))!!
        val range=result.approvalRange(owner)!!
        assertEquals(0..1,range);assertFalse(result.allowsToolCompression(range,null))
        assertEquals(c.messageNodes.takeLast(2),result.messageNodes.takeLast(2))
        assertTrue(result.currentMessages[1].getTools().single().canResumeExecution)
        assertNull(result.pendingApproval("q"))
    }
    @Test fun approvalDenialAndSkipReleaseTheQueueWithoutResumingPausedInput()=runTest {
        for (decision in listOf(ToolApprovalState.Approved,ToolApprovalState.Denied("no"),ToolApprovalState.Answered("skip"))) {
            val c=olderPending("tool");val owner=c.pendingApproval("q")!!;val s=open(c)
            s.inbox.pause();s.inbox.enqueue(listOf(UIMessagePart.Text("queued")));assertFalse(s.canStartNextTurn)
            val change=s.update { it.respondTo(owner,"q",decision)!! }
            assertEquals(decision,change.currentMessages[1].getTools().single().approvalState)
            assertTrue(s.canStartNextTurn);assertNull(s.inbox.takeNext());assertTrue(s.inbox.state.value.paused)
            assertNull(change.respondTo(owner,"q",decision));s.inbox.resume();assertTrue(s.inbox.takeNext() is InboxTurn.Message)
        }
    }
    @Test fun laterVersionCannotReceiveStaleToolApproval() {
        val c=olderPending("approval");val target=c.pendingApproval("q")!!
        val changed=c.selectReplyBranch(node.id,old.id)
        assertNull(changed.respondTo(target,"q",ToolApprovalState.Approved))
        assertTrue(runCatching {changed.approvalRange(target)}.isFailure)
    }
    @Test fun lastApprovalUsesFullConversationAndOtherPendingStepsWait() {
        val t=UIMessagePart.Tool("a","tool","{}",approvalState=ToolApprovalState.Pending())
        val c=selected.upsertMessage(node.id,answer.copy(parts=listOf(t,t.copy(toolCallId="b"))))
        val owner=c.pendingApproval("a")!!;val first=c.respondTo(owner,"a",ToolApprovalState.Approved)!!
        assertTrue(first.waitsForApproval(owner));val last=first.respondTo(owner,"b",ToolApprovalState.Denied())!!
        assertFalse(last.waitsForApproval(owner));assertNull(last.approvalRange(owner))
    }
    @Test fun folderMoveOrRemovalBeforeOpeningUsesLatestSavedLocation() = runTest {
        for (folder in listOf(null,Uuid.random())) {
            val updated=seed.copy(folderId=folder)
            val session=ConversationSession(seed.id,seed,backgroundScope,store,{})
            routes.initializeStored(session) { updated }
            assertEquals(folder,session.state.value.folderId)
        }
    }
    @Test fun staleLoadMustNotOverwriteActiveFolderOrTarget() = runTest {
        val open=open();routes.initializeStored(open) { seed.copy(title="outdated") }
        assertEquals(selected,open.state.value)
        val missing=ConversationSession(next,Conversation.ofId(next),backgroundScope,store,{})
        assertTrue(runCatching { routes.initializeStored(missing) { null } }.isFailure)
        assertFalse(missing.isInitialized)
    }
    private fun duplicateCalls(id: String): Conversation {
        val first=UIMessagePart.Tool(id,"tool","one",approvalState=ToolApprovalState.Pending())
        val a=answer.copy(parts=listOf(first));val b=UIMessage.assistant("other").copy(parts=listOf(first.copy(input="two")))
        return selected.upsertMessage(node.id,a).let { it.copy(messageNodes=it.messageNodes+question.copy(id=Uuid.random()).toMessageNode()+b.toMessageNode()) }
    }
    @Test fun repeatedCallIdDoesNotChooseAnotherAnswer() {
        for (key in listOf("call_0","")) {
            val chat=duplicateCalls(key);val origin=ApprovalReply(node.id,answer.id)
            assertNull(chat.pendingApproval(key));assertEquals(origin,chat.pendingApproval(key,origin))
            val next=chat.respondTo(origin,key,ToolApprovalState.Approved)!!
            assertEquals(ToolApprovalState.Approved,next.currentMessages[1].getTools().single().approvalState)
            assertEquals(chat.messageNodes.last(),next.messageNodes.last());assertTrue(next.currentMessages.last().getTools().single().isPending)
        }
    }
    @Test fun clickedAnswerIsRequiredAfterVersionChange() {
        val c=duplicateCalls("q");val orig=ApprovalReply(node.id,answer.id);val other=c.selectReplyBranch(node.id,old.id)
        assertNull(other.pendingApproval("q",orig));assertNull(other.respondTo(orig,"q",ToolApprovalState.Approved))
    }
    @Test fun stoppingEarlierToolLeavesLaterQuestionUnchanged() {
        val chat=duplicateCalls("q");val origin=ApprovalReply(node.id,answer.id)
        val before=chat.respondTo(origin,"q",ToolApprovalState.Approved)!!
        val after=before.finishStoppedTools(origin){ it.copy(output=listOf(UIMessagePart.Text("stopped"))) }!!
        assertEquals(chat.messageNodes.last(),after.messageNodes.last());assertTrue(after.currentMessages[1].getTools().single().isExecuted)
        assertNull(after.finishStoppedTools(origin){error("already done")})
    }
    @Test fun hiddenVersionIsSettledWithoutChoosingIt() {
        val c=duplicateCalls("q");val owner=ApprovalReply(node.id,answer.id)
        val switched=c.selectReplyBranch(node.id,old.id)
        val after=switched.finishStoppedTools(owner){ it.copy(output=listOf(UIMessagePart.Text("cancelled"))) }!!
        assertEquals(old.id,after.currentMessages[1].id);assertEquals(c.messageNodes.last(),after.messageNodes.last())
        assertNull(after.finishStoppedTools(owner.copy(answer=next)){error("stale")})
    }
    @Test fun switchWhileSavingDoesNotResetPageOrRunStaleTool()=runTest {
        val c=duplicateCalls("q");val s=open(c);val owner=ApprovalReply(node.id,answer.id);var entered=0
        store.beforeWrite={ entered++;s.update { it.selectReplyBranch(node.id,old.id) } }
        assertFalse(s.acceptApproval(owner,"q",ToolApprovalState.Approved))
        assertEquals(old.id,s.state.value.currentMessages[1].id);assertTrue(entered>0)
        assertEquals(c.messageNodes.last(),s.state.value.messageNodes.last())
    }
    @Test fun approvalStorageFailureDoesNotAuthorizeExecution()=runTest {
        val s=open(duplicateCalls("q"));val owner=ApprovalReply(node.id,answer.id)
        store.beforeWrite={error("save failed")};assertTrue(runCatching{s.acceptApproval(owner,"q",ToolApprovalState.Approved)}.isFailure)
        assertEquals(owner,s.state.value.pendingApproval("q",owner))
    }
    @Test fun alreadyInitializedTargetGetsLatestFolderButKeepsLiveMessages()=runTest {
        val s=open(selected);routes.initializeStored(s){seed.copy(folderId=null)}
        assertNull(s.state.value.folderId);assertEquals(selected.messageNodes,s.state.value.messageNodes)
        val moved=Uuid.random();routes.initializeStored(s){seed.copy(folderId=moved)}
        assertEquals(moved,s.state.value.folderId);assertEquals(answer.id,s.state.value.currentMessages.last().id)
    }
    @Test fun stoppingAfterCheckpointTargetsExecutingSegment()=runTest {
        for (smart in listOf(true,false)) {
            val c=selected.copy(messageNodes=selected.messageNodes+UIMessage.user("summary").copy(
                isContextCheckpoint=true,isSmartCompressionSummary=smart).toMessageNode())
            val session=open(c);val job=Job();session.setJob(job);session.approvalJob=job to ApprovalReply(node.id,answer.id)
            val nextReply=UIMessage.assistant("next")
            val stream=StreamingReply(session,c.currentMessages,null,{true},{throw it},StandardTestDispatcher(testScheduler))
            stream.bind(flowOf(c.currentMessages+nextReply)).collect {
                assertTrue(stream.publish(it));val stop=session.runningToolAnswer()!!
                assertEquals(nextReply.id,stop.answer);assertEquals(session.state.value.messageNodes.last().id,stop.node)
            };job.complete()
        }
    }
    @Test fun queuedApprovalDoesNotTakeOwnershipFromRunningOne()=runTest {
        val c=duplicateCalls("q");val s=open(c);val first=Job();val second=Job()
        val owner=ApprovalReply(node.id,answer.id);s.setJob(first);s.approvalJob=first to owner
        s.setJob(second,cancelPrevious=false)
        assertEquals(owner,s.runningToolAnswer());s.setJob(null);assertFalse(first.isActive)
    }
    @Test fun lateVersionChangeDuringPreparationInvalidatesApproval() {
        val c=olderPending("tool");val owner=c.pendingApproval("q")!!
        val ready=c.respondTo(owner,"q",ToolApprovalState.Approved)!!
        assertTrue(ready.mayExecuteApproval(ready,owner,0..1));assertFalse(ready.mayExecuteApproval(ready,owner,null))
        assertFalse(ready.selectReplyBranch(owner.node,old.id).mayExecuteApproval(ready,owner,0..1))
        assertFalse(ready.copy(messageNodes=ready.messageNodes.drop(2)).mayExecuteApproval(ready,owner,0..1))
    }
    @Test fun singleApprovalCannotRunWhenAnExtraToolHasReplacedIt() {
        val c=olderPending("tool");val owner=c.pendingApproval("q")!!
        val ready=c.respondTo(owner,"q",ToolApprovalState.Approved)!!
        val m=ready.currentMessages[1]; val changed=ready.upsertMessage(owner.node,m.copy(parts=listOf(m.getTools().single().copy(input="changed"))))
        assertFalse(changed.mayExecuteApproval(ready,owner,0..1))
    }
    @Test fun earlierFinishedToolSurvivesSwitchDuringApproval()=runTest {
        val first=UIMessagePart.Tool("first","search","{}",approvalState=ToolApprovalState.Approved)
        val second=first.copy(toolCallId="second");val start=selected.upsertMessage(node.id,answer.copy(parts=listOf(first,second)))
        val s=open(start);val owner=ApprovalReply(node.id,answer.id);val output=first.copy(output=listOf(UIMessagePart.Text("ok")))
        s.update{it.selectReplyBranch(node.id,old.id)};s.retainInterruptedApproval(owner,start,listOf(output));s.flush()
        val saved=store.persisted!!.messageNodes.last();assertEquals(old,saved.currentMessage)
        val tools=saved.messages.last().getTools();assertEquals(output,tools.first());assertFalse(tools.last().canResumeExecution)
        assertTrue(tools.last().output.toString().contains("cancelled"))
    }
    @Test fun changedOrRemovedToolsAreNotWrittenBack()=runTest {
        val first=UIMessagePart.Tool("first","search","{}",approvalState=ToolApprovalState.Approved)
        val start=selected.upsertMessage(node.id,answer.copy(parts=listOf(first)))
        val owner=ApprovalReply(node.id,answer.id);val output=first.copy(output=listOf(UIMessagePart.Text("ok")))
        val s=open(start);val changed=s.update{it.upsertMessage(node.id,answer.copy(parts=listOf(first.copy(input="edited"))))}
        s.retainInterruptedApproval(owner,start,listOf(output));assertEquals(changed,s.state.value)
        s.update{seed};s.retainInterruptedApproval(owner,start,listOf(output));assertEquals(seed,s.state.value)
    }
    @Test fun noSuccessfulToolNeverTurnsIntoACompletedAction()=runTest {
        val first=UIMessagePart.Tool("first","search","{}",approvalState=ToolApprovalState.Approved)
        val start=selected.upsertMessage(node.id,answer.copy(parts=listOf(first)));val s=open(start)
        s.retainInterruptedApproval(ApprovalReply(node.id,answer.id),start,emptyList())
        val tool=s.state.value.currentMessages.last().getTools().single()
        assertTrue(tool.output.toString().contains("cancelled"));assertFalse(tool.canResumeExecution)
    }
}
