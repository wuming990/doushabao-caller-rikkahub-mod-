package me.rerere.rikkahub.agent

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.data.repository.checkedAgentFileRow
import me.rerere.rikkahub.data.repository.checkFileOperation
import me.rerere.rikkahub.data.repository.fileTargetIdentity
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.UIMessage
import kotlinx.serialization.json.*
import me.rerere.rikkahub.agent.tools.createAgentControlTools
import org.junit.Assert.*
import org.junit.Test

class AgentFollowUpTaskTest {
    private val oldReport = AgentReport.encode(AgentReport(conclusion="original answer", evidence=listOf("proof at file:1")))
    private fun original(status: AgentThreadStatus = AgentThreadStatus.SUCCEEDED) = AgentThread(
        id="thread", conversationId="chat", task="initial request", role=AgentRole.EXPLORER,
        reportJson=oldReport,status=status,finishReason="stop",resumeCount=8,createdAt=Instant.ofEpochMilli(100),writablePaths=emptyList())
    private class Harness(val old:AgentThread, val failing:Boolean=false, val max:Int=2) {
        val repo=InMemoryAgentThreadRepository();val count=AtomicInteger();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val started=CompletableDeferred<Pair<AgentThread,Boolean>>();val release=CompletableDeferred<Unit>()
        var binding: String? = null
        var target:String? = null
        val backend:AgentBackend=object:AgentBackend,FollowUpWorkspaceBinding {
            override suspend fun fileTarget(id: String) = target ?: me.rerere.rikkahub.data.repository.canonicalLocalFileTarget(id)
            override suspend fun workspaceMatches(thread: AgentThread, workspace: String?, target: String?) =
                binding == workspace && (workspace == null || (target != null && fileTarget(workspace) == target))
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                count.incrementAndGet();started.complete(thread to resume);release.await();if(failing) error("synthetic failure")
                return AgentRunOutcome(AgentReport("new answer", evidence=listOf("new evidence")))
            }
        }
        val manager=AgentThreadManager(repo,backend,scope,maxConcurrent=max,autoResumeMax={0})
        suspend fun init(){repo.insertThread(old)}
        suspend fun ask(text:String="supplement",turn:Int=0)=manager.followUp("chat",old.id,text,turn)
    }
    @Test fun completedOrCollectedTaskIsFollowableWithoutBecomingAnErrorRetry() {
        assertTrue(original().canFollowUp);assertTrue(original(AgentThreadStatus.CLOSED).canFollowUp);assertFalse(original().canResume)
        assertFalse(original().copy(truncated=true).canFollowUp);assertFalse(original().copy(reportJson=null).canFollowUp);assertFalse(original(AgentThreadStatus.RUNNING).canFollowUp)
    }
    @Test fun viewingArchivedTaskNeverStartsGeneration() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED));try{h.init();assertEquals(1,h.manager.list("chat").size);assertTrue(h.repo.followUpTurnsFlow("thread").first().isEmpty());assertEquals(0,h.count.get())}finally{h.scope.cancel()}
    }
    @Test fun archivedFollowUpIsFreshWorkInSameThreadAndArchivesExactReport() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED));try {h.init();val accepted=h.ask()!!;val (run,resume)=withTimeout(3000){h.started.await()};assertEquals("thread",accepted.id);assertEquals("supplement",run.task);assertFalse(resume);assertEquals(0,run.resumeCount);assertNull(run.reportJson);assertEquals(h.old.writablePaths,run.writablePaths)
            val a=h.repo.followUpTurnsFlow("thread").first().single();assertEquals(oldReport,a.previousReport);assertEquals(h.old.task,a.previousTask);assertEquals(1,a.number);h.release.complete(Unit);val done=h.manager.awaitTerminal(listOf("thread"),3000).single();assertEquals("new answer",AgentReport.decode(done.reportJson)?.conclusion);assertEquals(1,h.repo.threadsFlow("chat").first().size)
        }finally{h.scope.cancel()}
    }
    @Test fun emptyCrossChatStaleOrDuplicateFollowUpCannotSendRequests() = runBlocking {
        val h=Harness(original());try {h.init();assertNull(h.ask("  "));assertNull(h.manager.followUp("other","thread","new",0));assertNull(h.ask(turn=4));assertTrue(h.repo.followUpTurnsFlow("thread").first().isEmpty());val answers=coroutineScope { listOf(async { h.ask() },async { h.ask() }).awaitAll() };assertEquals(1,answers.count { it!=null });withTimeout(3000){h.started.await()};assertEquals(1,h.count.get());assertEquals(1,h.repo.followUpTurnsFlow("thread").first().size)}finally{h.scope.cancel()}
    }
    @Test fun failingSupplementKeepsSuccessfulReportAndCanResumeItsOwnRound() = runBlocking {
        val h=Harness(original(),failing=true);try{h.init();assertNotNull(h.ask());h.release.complete(Unit);val done=h.manager.awaitTerminal(listOf("thread"),3000).single();assertEquals(AgentThreadStatus.FAILED,done.status);assertTrue(done.canResume);assertNull(done.reportJson);assertEquals(oldReport,h.repo.followUpTurnsFlow("thread").first().single().previousReport)}finally{h.scope.cancel()}
    }
    @Test fun oldCheckpointNeverLeaksIntoNewRoundAndBillingKeysAreDisjoint() = runBlocking {
        val h=Harness(original());try{h.init();h.repo.insertEvent(AgentEvent(id=resumeCheckpointEventId("thread"),threadId="thread",type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail="prior answer, not a partial",createdAt=Instant.now()));assertNotNull(h.ask());val round=followUpRunKey("thread",1);assertNull(h.repo.followUpCheckpoint("thread",resumeCheckpointEventId(round)));assertEquals("prior answer, not a partial",h.repo.resumeCheckpoint("thread"));assertNotEquals(agentTokenUsageEventId("thread",0,followUpOrdinal(1,"1-1")),agentTokenUsageEventId("thread",0,"1-1"))}finally{h.scope.cancel()}
    }
    @Test fun modelInputContainsPriorReportsAsBackgroundNotANewResultOrToolCommand() {
        val originalInput=listOf(UIMessage.system("system"),UIMessage.user("new question"));val turn=AgentFollowUpTurn(1,"old question",oldReport,"new question");val input=withFollowUpReports(originalInput,listOf(turn));assertEquals(listOf(MessageRole.SYSTEM,MessageRole.USER,MessageRole.USER),input.map{it.role});val data=Json.parseToJsonElement(input[1].toText().substringAfter("\n")).jsonArray.single().jsonObject;assertEquals(oldReport,data.getValue("answer").jsonPrimitive.content);assertEquals("old question",data.getValue("question").jsonPrimitive.content);assertEquals("new question",input.last().toText());assertSame(originalInput,withFollowUpReports(originalInput,emptyList()))
    }
    @Test fun originalProgrammerScopeIsNotWidened() = runBlocking {
        val h=Harness(original().copy(role=AgentRole.PROGRAMMER,workspaceId="old-workspace",writablePaths=listOf("limited/folder")))
        try {h.binding="old-workspace";h.init();val n=h.ask()!!;assertEquals(listOf("limited/folder"),n.writablePaths);assertEquals("old-workspace",n.workspaceId);assertEquals(h.old.modelId,n.modelId)}finally{h.scope.cancel()}
    }
    @Test fun pinnedWaitReturnsTheRightRoundAfterTwoFurtherQuestions() = runBlocking {
        val h=Harness(original());try{h.init();h.release.complete(Unit);assertNotNull(h.ask("second"));assertEquals(AgentThreadStatus.SUCCEEDED,h.manager.awaitTurn("chat","thread",1,3000)!!.status);assertNotNull(h.ask("third",1));val first=h.manager.awaitTurn("chat","thread",0,0)!!;val second=h.manager.awaitTurn("chat","thread",1,0)!!;assertEquals(oldReport,first.reportJson);assertEquals("initial request",first.task);assertEquals("second",second.task);assertEquals("new answer",AgentReport.decode(second.reportJson)?.conclusion);assertNull(h.manager.awaitTurn("other","thread",0,0));assertEquals(2,h.manager.followUpTurnNumber("thread"));assertEquals(0,h.manager.thread("thread")!!.resumeCount)}finally{h.scope.cancel()}
    }
    @Test fun managerDoesNotConfuseTruncatedMissingOrFailedWithCompleteReports() = runBlocking {
        for (bad in listOf(original().copy(truncated=true),original().copy(reportJson="broken"),original(AgentThreadStatus.FAILED))) {
            val h=Harness(bad);try{h.init();assertNull(h.ask());assertEquals(0,h.count.get());assertTrue(h.repo.followUpTurnsFlow("thread").first().isEmpty())}finally{h.scope.cancel()}
        }
    }
    @Test fun mainModelCanFollowTheReportAskAndCollectExactlyThatSupplement() = runBlocking {
        val h = Harness(original()); try {
            h.init()
            val tools = createAgentControlTools("chat", h.manager).associateBy { it.name }
            suspend fun call(name: String, args: JsonObject): JsonObject {
                val text = tools.getValue(name).execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text
                return Json.parseToJsonElement(text.text).jsonObject
            }
            val ids = buildJsonObject { put("thread_ids", buildJsonArray { add("thread") }); put("timeout_seconds", 2) }
            val report = call("wait_agents", ids).getValue("threads").jsonArray.single().jsonObject
            assertEquals("original answer", report.getValue("conclusion").jsonPrimitive.content)
            assertEquals("follow_up_agent", report["follow_up_tool"]?.jsonPrimitive?.content)
            val instruction = "Give evidence for point two"
            val wrong = call("send_agent_message", buildJsonObject { put("thread_id", "thread"); put("content", instruction) })
            assertTrue(wrong.getValue("error").jsonPrimitive.content.contains("follow_up_agent"))
            assertEquals(0, h.count.get()); assertTrue(h.repo.followUpTurnsFlow("thread").first().isEmpty())
            val ask = buildJsonObject { put("thread_id", report.getValue("thread_id")); put("expected_turn", report.getValue("turn_number")); put("instruction", instruction) }
            val accepted = call(report.getValue("follow_up_tool").jsonPrimitive.content, ask)
            val waitArgs = accepted.getValue("wait_arguments").jsonObject
            assertEquals(listOf("thread"), waitArgs.getValue("thread_ids").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(1, waitArgs.getValue("expected_turn").jsonPrimitive.int)
            h.release.complete(Unit)
            val collected = call("wait_agents", waitArgs).getValue("threads").jsonArray.single().jsonObject
            assertEquals(1, collected.getValue("turn_number").jsonPrimitive.int)
            assertEquals("new answer", collected.getValue("conclusion").jsonPrimitive.content)
            assertEquals(1, h.count.get()); assertEquals(1, h.manager.list("chat").size)
            assertEquals(oldReport, h.repo.followUpTurnsFlow("thread").first().single().previousReport)
            val original = call("wait_agents", JsonObject(ids + ("expected_turn" to JsonPrimitive(0)))).getValue("threads").jsonArray.single().jsonObject
            assertEquals("original answer", original.getValue("conclusion").jsonPrimitive.content)
            assertFalse(original.containsKey("follow_up_tool"))
        } finally { h.scope.cancel() }
    }
    @Test fun lateWrongToolReceiptReadsTheOriginalAnswerInsteadOfResubmittingOnANewerTurn() = runBlocking {
        val h = Harness(original()); try {
            h.init()
            val tools = createAgentControlTools("chat", h.manager).associateBy { it.name }
            suspend fun call(name: String, args: JsonObject): JsonObject {
                val text = tools.getValue(name).execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text
                return Json.parseToJsonElement(text.text).jsonObject
            }
            val question = "Clarify point two"
            val rejected = call("send_agent_message", buildJsonObject { put("thread_id", "thread"); put("content", question) })
            val originalWait = rejected["wait_arguments"]?.jsonObject
            assertNotNull("Rejected send must identify its own turn for read-only inspection", originalWait)
            assertEquals(0, originalWait!!.getValue("expected_turn").jsonPrimitive.int)
            val request = buildJsonObject { put("thread_id", "thread"); put("instruction", question); put("expected_turn", 0) }
            val acceptedElsewhere = call("follow_up_agent", request)
            h.release.complete(Unit)
            call("wait_agents", acceptedElsewhere.getValue("wait_arguments").jsonObject)
            val old = call("wait_agents", originalWait).getValue("threads").jsonArray.single().jsonObject
            assertTrue(old.getValue("historical").jsonPrimitive.boolean)
            assertFalse(old.getValue("can_follow_up").jsonPrimitive.boolean)
            assertFalse(old.containsKey("follow_up_tool"))
            assertFalse(call("follow_up_agent", request).getValue("ok").jsonPrimitive.boolean)
            assertEquals(1, h.count.get())
        } finally { h.scope.cancel() }
    }
    @Test fun explicitToolReusesOriginalAndAReplayDoesNotDoubleCharge() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED));try{h.init();val tools=createAgentControlTools("chat",h.manager);val cmd=tools.single { it.name=="follow_up_agent" };val request=buildJsonObject{put("thread_id","thread");put("expected_turn",0);put("instruction","more detail")};fun result(parts:List<me.rerere.ai.ui.UIMessagePart>)=Json.parseToJsonElement((parts.single() as me.rerere.ai.ui.UIMessagePart.Text).text).jsonObject
            assertEquals("true",result(cmd.execute(request))["ok"]?.jsonPrimitive?.content);assertEquals("false",result(cmd.execute(request))["ok"]?.jsonPrimitive?.content);withTimeout(3000){h.started.await()};assertEquals(1,h.count.get());assertEquals(1,h.manager.list("chat").size)
        }finally{h.scope.cancel()}
    }
    @Test fun fullCapacityDoesNotCreatePartialArchive()=runBlocking {
        val h=Harness(original(),max=1);try{h.init();h.repo.insertThread(h.old.copy(id="busy",status=AgentThreadStatus.RUNNING));assertTrue(runCatching{h.ask()}.exceptionOrNull() is AgentLimitReachedException);assertEquals(oldReport,h.manager.thread("thread")!!.reportJson);assertTrue(h.repo.followUpTurnsFlow("thread").first().isEmpty())}finally{h.scope.cancel()}
    }

    @Test fun zeroOutputFollowUpRunsTheCurrentInstructionNotAnOldReportRepair() {
        assertFalse(followUpIsResume(true,1,null,false));assertTrue(followUpIsResume(true,1,"current partial",false));assertTrue(followUpIsResume(true,0,null,false));assertFalse(followUpIsResume(false,1,null,true))
    }
    @Test fun staleListSnapshotCannotAdvertiseNewRoundsSubmissionNumber() = runBlocking {
        val h=Harness(original());try{h.init();assertEquals(0,h.manager.matchingTurns("chat",listOf(h.old))["thread"]);h.ask();assertTrue(h.manager.matchingTurns("chat",listOf(h.old)).isEmpty());assertFalse(h.manager.matchingTurns("outside", listOf(h.old)).containsKey("thread"))}finally{h.scope.cancel()}
    }

    @Test fun stoppedLegacyDraftCannotBecomeSuccessfulByCollectingIt() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED).copy(finishReason=null));try{h.init();h.repo.insertEvent(AgentEvent(threadId="thread",type="STOPPED",detail="stopped during retry"));assertEquals(0,h.count.get());assertNotNull(h.ask());assertEquals(AgentThreadStatus.CLOSED,h.manager.awaitTurn("chat","thread",0,0)!!.status);assertTrue(h.repo.followUpTurnsFlow("thread").first().single().previousCompletionUnknown)}finally{h.scope.cancel()}
    }
    @Test fun trueLegacyNullFinishIsRecoverableFromMatchingCheckpoint() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED).copy(finishReason=null));try{h.init();h.repo.insertEvent(AgentEvent(id=resumeCheckpointEventId("thread"),threadId="thread",type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail=oldReport));assertTrue(h.old.canFollowUp);assertNotNull(h.ask());assertEquals(8,h.manager.awaitTurn("chat","thread",0,0)!!.resumeCount)}finally{h.scope.cancel()}
    }
    @Test fun otherConversationCannotFetchOrOperateOnTheReopenedAgent() = runBlocking {
        val h=Harness(original());try{h.init();assertNotNull(h.ask());val tools=createAgentControlTools("wrong",h.manager);val req=buildJsonObject{ put("thread_id","thread");put("content","bad");put("thread_ids",buildJsonArray { add("thread") });put("timeout_seconds",1) }
            for (name in listOf("wait_agents","send_agent_message","stop_agent","close_agent")) {val text=(tools.single{it.name==name}.execute(req).single() as me.rerere.ai.ui.UIMessagePart.Text).text;assertFalse(text.contains("initial request"));if(name=="wait_agents")assertTrue(Json.parseToJsonElement(text).jsonObject.getValue("threads").jsonArray.isEmpty()) else assertTrue(text.contains("error"))}
            assertFalse(h.manager.thread("thread")!!.status.isTerminal)
        }finally{h.scope.cancel()}
    }
    @Test fun staleModelPickerNeverStopsANewTurn()=runBlocking {
        val h=Harness(original());try{h.init();assertNotNull(h.ask());withTimeout(3000){h.started.await()};assertNull(h.manager.switchModelAndResume("thread","other-model",expectedTurn=0));assertTrue(h.manager.thread("thread")!!.status.isActive);assertEquals(1,h.count.get())}finally{h.scope.cancel()}
    }

    @Test fun oldFencedCompletedReportIsNotRejectedJustForFormatting()=runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED).copy(finishReason=null));try{h.init();h.repo.insertEvent(AgentEvent(threadId="thread",type="RESUMED",detail="",createdAt=Instant.ofEpochMilli(200)));h.repo.insertEvent(AgentEvent(id=resumeCheckpointEventId("thread"),threadId="thread",type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail="```json\n$oldReport\n```",createdAt=Instant.ofEpochMilli(300)));assertTrue(h.old.canFollowUp)}finally{h.scope.cancel()}
    }
    @Test fun oldIdenticalDraftDoesNotProveResumeCompletedAfterProcessDeath()=runBlocking {
        val draft=AgentReport.encode(AgentReport("待补充"));val h=Harness(original(AgentThreadStatus.CLOSED).copy(finishReason=null,reportJson=draft));try{h.init();h.repo.insertEvent(AgentEvent(id=resumeCheckpointEventId("thread"),threadId="thread",type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail=draft,createdAt=Instant.ofEpochMilli(200)));h.repo.insertEvent(AgentEvent(threadId="thread",type="RESUMED",detail="",createdAt=Instant.ofEpochMilli(300)));assertEquals(0,h.count.get());assertNotNull(h.ask());assertEquals(AgentThreadStatus.CLOSED,h.manager.awaitTurn("chat","thread",0,0)!!.status);val turn=h.repo.followUpTurnsFlow("thread").first().single();assertTrue(turn.previousCompletionUnknown);assertEquals(draft, turn.previousReport);assertTrue(withFollowUpReports(listOf(UIMessage.system("system"),UIMessage.user("question")),listOf(turn))[1].toText().contains("是否答完未知"))}finally{h.scope.cancel()}
    }
    @Test fun batchRechecksCurrentStateIfOneTaskIsManuallyResumedWhileAnotherIsBusy()=runBlocking {
        val h=Harness(original().copy(status=AgentThreadStatus.FAILED,error="old"));try{h.init();val b=h.old.copy(id="b",status=AgentThreadStatus.RUNNING);h.repo.insertThread(b)
            val waiter=async(start=CoroutineStart.UNDISPATCHED){h.manager.awaitPinnedTurns("chat", mapOf("thread" to 0,"b" to 0),3000)}
            h.repo.updateThread(h.old.copy(status=AgentThreadStatus.SUCCEEDED,error=null,resumeCount=9));h.repo.updateThread(b.copy(status=AgentThreadStatus.SUCCEEDED,error=null));val v=waiter.await().first{it.thread.id=="thread"};assertEquals(AgentThreadStatus.SUCCEEDED,v.thread.status);assertEquals(9,v.thread.resumeCount);assertFalse(v.historical)
        }finally{h.scope.cancel()}
    }
    @Test fun staleControlsNeverWriteIntoStopOrCollectTheNewTask()=runBlocking {
        val h=Harness(original());try{h.init();assertNotNull(h.ask());withTimeout(3000){h.started.await()};assertNull(h.manager.sendMessage("thread","wrong round",0));assertFalse(h.manager.stopAtTurn("thread",0));assertFalse(h.manager.close("thread",0));assertNull(h.manager.resume("thread",expectedTurn=0));assertTrue(h.manager.thread("thread")!!.status.isActive);assertTrue(h.repo.messages("thread").isEmpty())}finally{h.scope.cancel()}
    }

    @Test fun missingLegacyCheckpointDoesNotPreventAskingAboutSavedAnswer() = runBlocking {
        val h = Harness(original(AgentThreadStatus.CLOSED).copy(finishReason = null))
        try {
            h.init()
            assertNotNull("A saved answer should support a new question without a checkpoint", h.ask("explain the second point"))
            val saved = h.manager.awaitTurn("chat", "thread", 0, 0)!!
            assertEquals(AgentThreadStatus.CLOSED, saved.status)
            assertEquals(oldReport, saved.reportJson)
            h.release.complete(Unit)
            assertEquals("new answer", AgentReport.decode(h.manager.awaitTurn("chat", "thread", 1, 3000)!!.reportJson)?.conclusion)
            assertEquals(1, h.manager.list("chat").size)
        } finally { h.scope.cancel() }
    }

    @Test fun matchingCheckpointAndProviderStopCannotCertifyAnOldArchivedDraft() = runBlocking {
        val h = Harness(original(AgentThreadStatus.CLOSED))
        try {
            h.init()
            h.repo.insertEvent(AgentEvent(id=resumeCheckpointEventId("thread"),threadId="thread",type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail=oldReport))
            assertNotNull(h.ask())
            assertEquals("Do not fabricate success", AgentThreadStatus.CLOSED, h.manager.awaitTurn("chat","thread",0,0)!!.status)
        } finally { h.scope.cancel() }
    }

    @Test fun collectingANewCompletedAnswerPreservesItsKnownOutcomeAndOriginalFinishReason() = runBlocking {
        val h = Harness(original().copy(finishReason = null))
        try {
            h.init(); assertTrue(h.manager.close("thread", 0)); assertNotNull(h.ask())
            val prior = h.manager.awaitTurn("chat", "thread", 0, 0)!!
            assertEquals(AgentThreadStatus.SUCCEEDED, prior.status); assertNull(prior.finishReason)
        } finally { h.scope.cancel() }
    }

    @Test fun smallMessageLimitStillSendsTheSavedAnswerToTheModel() {
        val old = AgentFollowUpTurn(1,"original task", "reference code QX-715", "repeat that code")
        val input = withFollowUpReports(listOf(UIMessage.system("role"),UIMessage.user("repeat that code")),listOf(old))
        val sent = input.limitContext(2)
        assertTrue("reference lost at the outgoing request boundary",sent.any { "QX-715" in it.toText() })
        assertEquals("repeat that code",sent.last().toText())
    }
    @Test fun providerCannotForgeSuccessfulCollection() = runBlocking {
        val h=Harness(original(AgentThreadStatus.CLOSED).copy(finishReason="v1055/collected-success/value:stop"))
        try { h.init();assertNotNull(h.ask());assertEquals(AgentThreadStatus.CLOSED,h.manager.awaitTurn("chat","thread",0,0)!!.status) } finally {h.scope.cancel()}
    }
    @Test fun collectingTruncationPreservesTheProviderReason()=runBlocking {
        val h=Harness(original().copy(finishReason="length",truncated=true));try { h.init();assertTrue(h.manager.close("thread",0));assertEquals("length",h.manager.thread("thread")!!.finishReason);assertNull(h.ask()) }finally {h.scope.cancel()}
    }
    @Test fun continuingAnInterruptedSupplementKeepsBothAnswersAndTheInstruction() {
        for (mode in listOf(AgentResumeMode.SUFFIX, AgentResumeMode.REPAIR)) {
            val base = buildAgentInputMessages(original().copy(task="question B"),emptyList(),true,mode,"partial code from B")
            val request = withFollowUpReports(base,listOf(AgentFollowUpTurn(1,"question A","answer A","question B")))
            val cut = FollowUpRequestFrame(request).outgoing(request.limitContext(2))
            assertTrue(cut.any { it.role == MessageRole.ASSISTANT && it.toText() == "partial code from B" })
            assertTrue(cut.any { "answer A" in it.toText() }); assertEquals(buildResumeInstruction(mode),cut.last().toText())
        }
    }
    @Test fun shortWindowDropsOnlyOlderReportsAndDoesNotDuplicateTheCurrentToolStep() {
        val prior = listOf(AgentFollowUpTurn(1,"first task","OLD".repeat(1000),"B"),AgentFollowUpTurn(2,"B","unique recent report","C"))
        val input = withFollowUpReports(listOf(UIMessage.system("role"),UIMessage.user("C")),prior,64)
        val toolStep = UIMessage.assistant("active tool step")
        val sent = FollowUpRequestFrame(input).outgoing((input + toolStep).limitContext(1))
        assertTrue(sent.any { "first task" in it.toText() && "unique recent report" in it.toText() });assertFalse(sent.any { "OLDOLD" in it.toText() });assertEquals(1,sent.count{it.id==toolStep.id});assertEquals(sent.size,sent.map{it.id}.distinct().size)
    }
    @Test fun expiredPipelineTimeoutCannotStopACompletedRound() = runBlocking {
        val h=Harness(original());try {h.init();assertFalse(h.manager.stopAtTurn("thread",0));assertNotNull(h.ask())}finally{h.scope.cancel()}
    }
    @Test fun absentCurrentFileGrantStillAnswersWithoutAnyWorkspace() = runBlocking {
        val h=Harness(original().copy(workspaceId="A",writablePaths=listOf("safe/file")))
        try {h.init();val req=h.ask("why?")!!;val (running,_)=withTimeout(3000){ h.started.await() };assertEquals(req.id,running.id);assertNull(running.workspaceId);assertFalse(running.canWrite);assertEquals(oldReport,h.repo.followUpTurnsFlow("thread").first().single().previousReport)}finally{h.scope.cancel()}
    }
    @Test fun collectingAStoppedSupplementStillAllowsSameRoundResume() = runBlocking {
        val h=Harness(original(AgentThreadStatus.STOPPED).copy(finishReason=null,resumeCount=0));try {h.init();assertTrue(h.manager.close("thread",0));assertTrue(h.manager.thread("thread")!!.canResume);assertNotNull(h.manager.resume("thread",expectedTurn=0));assertEquals(0,h.manager.followUpTurnNumber("thread"))}finally{h.scope.cancel()}
    }
    @Test fun toolEndingIsNotACompletedAnswerEvenWhenTextParses() {
        assertFalse(original().copy(finishReason="tool_calls").canFollowUp)
        assertTrue(original().copy(finishReason="tool_calls").canResume)
    }
    @Test fun ordinarySupplementMessagesAreNotRestoredAfterCountTrimming() {
        val orig = listOf(UIMessage.system("role"),UIMessage.user("B"),UIMessage.assistant("partial"),UIMessage.user("discarded note"),UIMessage.user("another note"),UIMessage.user(buildResumeInstruction(AgentResumeMode.SUFFIX)))
        val req=withFollowUpReports(orig,listOf(AgentFollowUpTurn(1,"A","answer A","B")))
        val wire=FollowUpRequestFrame(req).outgoing(req.limitContext(2));assertTrue(wire.any { it.toText()=="partial" });assertFalse(wire.any { it.toText()=="discarded note" })
    }
    @Test fun reboundWorkspaceThroughModelToolNeverReceivesAOrBAndNextExplicitTurnCanRestoreOnlyA() = runBlocking {
        val h=Harness(original().copy(workspaceId="A",writablePaths=listOf("only.kt")))
        try {
            h.binding="B";h.init();val tool=createAgentControlTools("chat",h.manager,workspaceId="B").single{it.name=="follow_up_agent"}
            val args=buildJsonObject{put("thread_id","thread");put("expected_turn",0);put("instruction","use old answer")}
            val reply=(tool.execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text).text
            assertTrue(Json.parseToJsonElement(reply).jsonObject.getValue("ok").jsonPrimitive.boolean)
            val (run,_)=withTimeout(3000){h.started.await()};assertNull(run.workspaceId);assertEquals(emptyList<String>(),run.writablePaths)
            assertEquals(oldReport,h.repo.followUpTurnsFlow("thread").first().single().previousReport)
            h.release.complete(Unit);assertEquals(AgentThreadStatus.SUCCEEDED,h.manager.awaitTurn("chat","thread",1,3000)!!.status)
            h.binding="A";val next=h.ask("check original file",1)!!;assertEquals("A",next.workspaceId);assertEquals(listOf("only.kt"),next.writablePaths);assertEquals("thread",next.id)
        } finally {h.scope.cancel()}
    }
    @Test fun workspaceSwitchBetweenAdvertisingAndCallingAFileToolMakesZeroFileCalls() = runBlocking {
        val record=me.rerere.rikkahub.data.db.entity.WorkspaceEntity(id="A",name="test",root="A",createdAt=0,updatedAt=0)
        var bound:String?="A";var reads=0;var writes=0
        withContext(me.rerere.rikkahub.data.repository.BoundFileOperation("A",record.fileTargetIdentity()!!){bound=="A"}) {
            record.checkFileOperation();reads++
            for (changed in listOf("B",null)) {bound=changed;assertTrue(runCatching { record.checkFileOperation();reads++ }.isFailure);assertTrue(runCatching { record.checkFileOperation();writes++ }.isFailure)}
        }
        assertEquals(1,reads);assertEquals(0,writes)
    }
    @Test fun finalToolSignalBeatsParseableReportAtBackendBoundary() {
        assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("",oldReport,"tool_calls",false,false))
        assertEquals(AgentReportAssessment.REPLACE_COMPLETE,assessAgentReport("",oldReport,"stop",false,false))
    }
    @Test fun stoppedSecondTurnCanBeCollectedThenExplicitlyContinuedWithoutLosingFirstAnswer()=runBlocking {
        val h=Harness(original());try {
            h.init();assertNotNull(h.ask());withTimeout(3000){h.started.await()};assertTrue(h.manager.stopAtTurn("thread",1));assertEquals(AgentThreadStatus.STOPPED,h.manager.awaitTurn("chat","thread",1,3000)!!.status)
            assertTrue(h.manager.close("thread",1));val closed=h.manager.thread("thread")!!;assertTrue(closed.canResume);assertFalse(closed.canFollowUp)
            assertNull(h.manager.resume("thread",keepModelRotation=true,expectedTurn=1));assertNotNull(h.manager.resume("thread",expectedTurn=1));assertEquals(1,h.manager.followUpTurnNumber("thread"));assertEquals(oldReport,h.manager.awaitTurn("chat","thread",0,0)!!.reportJson)
        }finally{h.scope.cancel()}
    }
    @Test fun unavailableModelWindowNeverSilentlyDropsEarlierQuestions() {
        val prior = listOf(AgentFollowUpTurn(1,"initial", "answer ONE", "second"), AgentFollowUpTurn(2,"second", "answer TWO", "third"))
        val input=withFollowUpReports(listOf(UIMessage.system("role"), UIMessage.user("third")),prior)
        for (window in listOf(0,1_000_000)) {
            val out=FollowUpRequestFrame(input,prior).outgoing(input,window,null)
            assertTrue(out.any {"answer ONE" in it.toText() && "answer TWO" in it.toText()})
            assertEquals(1,out.count {it.toText()=="third"})
        }
    }
    @Test fun olderAnswerFitsOnFirstRequestButGivesWayToLiveToolResultOnNextRequest() {
        val prior=listOf(AgentFollowUpTurn(1,"task one","only-older-evidence","second"),AgentFollowUpTurn(2,"second","recent evidence","third"))
        val req=withFollowUpReports(listOf(UIMessage.system("role"),UIMessage.user("third")),prior)
        val frame=FollowUpRequestFrame(req,prior)
        val first=frame.outgoing(req.limitContext(2),8192,1024);assertTrue(first.any { "only-older-evidence" in it.toText() })
        val tool=UIMessage.assistant("").copy(parts=listOf(me.rerere.ai.ui.UIMessagePart.Tool("c","synthetic_read","{}",output=listOf(me.rerere.ai.ui.UIMessagePart.Text("x".repeat(8192))))))
        val next=frame.outgoing((req+tool).limitContext(2),8192,1024)
        assertFalse(next.any { "only-older-evidence" in it.toText() });assertTrue(next.any { "recent evidence" in it.toText() });assertEquals(1,next.count { it.id==tool.id });assertEquals(1,next.count { it.toText()=="third" });assertEquals(2,prior.size)
    }
    @Test fun nonStreamingSecondStepStopMustNotLookLikeTheFirstToolCall() {
        val tool=me.rerere.ai.ui.UIMessagePart.Tool("demo","synthetic","{}",output=listOf(me.rerere.ai.ui.UIMessagePart.Text("result")))
        val prior=listOf(UIMessage.assistant("").copy(parts=listOf(tool), finishReason="tool_calls"))
        val result=me.rerere.ai.provider.TextGenerationResult("id","demo",UIMessage.assistant(oldReport),finishReason="stop")
        val merged=prior.handleTextGenerationResult(result)
        assertEquals("fixture must reflect the two-step nonstream merge", "tool_calls",merged.last().finishReason)
        val end=AgentProviderStepEnd();end.record("tool_calls",true);end.record(result.finishReason,false)
        assertEquals(AgentReportAssessment.REPLACE_COMPLETE,assessAgentReport("",oldReport,if(end.wantsTools) "tool_calls" else end.raw,false,false))
        end.record("stop",true);assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("",oldReport,if(end.wantsTools) "tool_calls" else end.raw,false,false))
    }
    @Test fun visibleUnbindingWinsEvenBeforePersistenceAndDuringAFallbackRead() = runBlocking {
        data class Metadata(val workspace:String?)
        for (binding in listOf("B",null)) {
            val visible=Metadata(binding);var reads=0
            assertEquals(visible,preferLiveAgentMetadata({ visible }){reads++;Metadata("A")});assertEquals(0,reads)
            var live:Metadata?=null
            assertEquals(visible,preferLiveAgentMetadata({ live }){ live=visible;Metadata("A") })
        }
    }
    @Test fun oldRemoteTaskWithoutProofOfItsOriginalDirectoryMayAnswerButCannotAccessFiles() = runBlocking {
        val h=Harness(original().copy(workspaceId="remote", writablePaths=listOf("allowed.kt")))
        try {
            h.binding="remote";h.target="ssh-directory-B";h.init()
            val next=h.ask("give more detail")!!
            assertNull("same id alone is not proof of the remote path",next.workspaceId)
            assertFalse(next.canWrite);assertEquals(oldReport,h.manager.awaitTurn("chat","thread",0,0)!!.reportJson)
        } finally { h.scope.cancel() }
    }
    @Test fun sameRemoteIdWithNewTargetCannotInheritThePreviousFolderGrant() = runBlocking {
        val h=Harness(original().copy(workspaceId="remote",fileOrigin="old-target",writablePaths=listOf("allowed.kt")))
        try {h.binding="remote";h.target="new-target";h.init();assertNull(h.ask()!!.workspaceId);h.release.complete(Unit)
            assertEquals(AgentThreadStatus.SUCCEEDED,h.manager.awaitTurn("chat","thread",1,3000)!!.status)
            h.target="old-target";assertEquals(listOf("allowed.kt"),h.ask(turn=1)!!.writablePaths)
        } finally { h.scope.cancel() }
    }
    @Test fun realFileRowNotNameOrCredentialsControlsFileAccess() = runBlocking {
        fun row(dir:String,secret:String="test-placeholder")=me.rerere.rikkahub.data.db.entity.WorkspaceEntity(id="remote",name="label",root="remote",createdAt=0,updatedAt=0,type="SSH",sshConfig=buildJsonObject{put("host","synthetic.invalid");put("username","fake");put("remoteDir",dir);put("encryptedPassword",secret)}.toString())
        val before=row("/folder-a");val same=before.copy(name="renamed");val after=row("/folder-b");val key=before.fileTargetIdentity()!!;assertEquals(key,same.fileTargetIdentity());assertEquals(key,row("/folder-a","different-placeholder").fileTargetIdentity());assertNotEquals(key,after.fileTargetIdentity());assertFalse(key.contains("synthetic"));var bound=true;var operations=0
        withContext(me.rerere.rikkahub.data.repository.BoundFileOperation("remote",key){bound}) {
            before.checkFileOperation();operations++;assertTrue(runCatching {after.checkFileOperation();operations++}.isFailure);bound=false;assertTrue(runCatching {before.checkFileOperation();operations++}.isFailure)
        };assertEquals(1,operations)
    }
    @Test fun followUpMcpRechecksAtCallAndPersistsObservedRevocationForThatRoundOnly() = runBlocking {
        val h=Harness(original().copy(workspaceId="A"));try {
            h.binding="A";h.init();h.ask();val (running,_)=withTimeout(3000){h.started.await()}
            val receipt=h.repo.followUpTurnsFlow("thread").first().single();assertTrue(receipt.mcpWorkspaceMatched)
            fun gate()=FollowUpMcpPermission(running,receipt,h.backend as FollowUpWorkspaceBinding,h.repo)
            val offered=gate();assertTrue(offered.allows());var calls=0
            runWorkspaceCheckedPlugin(offered::allows){ calls++;emptyList() };assertEquals(1,calls)
            h.binding=null;runWorkspaceCheckedPlugin(offered::allows){calls++;emptyList()};assertEquals(1,calls)
            h.binding="A";assertFalse(gate().allows());h.release.complete(Unit);assertEquals(AgentThreadStatus.SUCCEEDED,h.manager.awaitTurn("chat","thread",1,3000)!!.status)
            assertNotNull(h.ask("next explicit question",1));assertTrue(h.repo.followUpTurnsFlow("thread").first().last().mcpWorkspaceMatched)
        } finally {h.scope.cancel()}
    }
    // v1055：不追踪两次检查之间的切换；发现换绑的追问才同时暂停文件和插件。
    @Test fun returningToOriginalTargetBetweenChecksIsNotAnObservedRevocation() = runBlocking {
        val h = Harness(original().copy(workspaceId = "A", writablePaths = listOf("only.kt")))
        try {
            h.binding = "A"; h.init(); assertNotNull(h.ask())
            val row = withTimeout(3000) { h.started.await() }.first
            val receipt = h.repo.followUpTurnsFlow("thread").first().single()
            val file = me.rerere.rikkahub.data.db.entity.WorkspaceEntity(id="A", name="fake", root="A", createdAt=0, updatedAt=0)
            fun permission() = FollowUpMcpPermission(row, receipt, h.backend as FollowUpWorkspaceBinding, h.repo)
            suspend fun canUseFile(): Boolean {
                val gate = permission()
                return withContext(me.rerere.rikkahub.data.repository.BoundFileOperation("A", requireNotNull(file.fileTargetIdentity()), gate::revoke, gate::allows)) {
                    try { file.checkFileOperation(); true } catch (_: IllegalStateException) { false }
                }
            }
            var pluginCalls = 0
            suspend fun callPlugin() { runWorkspaceCheckedPlugin(permission()::allows) { pluginCalls++; emptyList() } }
            h.binding = "B"; h.binding = "A" // No observation between the two assignments.
            assertTrue(canUseFile()); callPlugin(); assertEquals(1, pluginCalls)
            assertEquals(listOf("only.kt"), row.writablePaths)
            h.binding = "B"; assertFalse(canUseFile()) // Now the file side actually observed B.
            h.binding = "A"; callPlugin(); assertEquals(1, pluginCalls)
            assertFalse(canUseFile()); assertEquals(oldReport, h.manager.awaitTurn("chat", "thread", 0, 0)!!.reportJson)
        } finally { h.scope.cancel() }
    }
    @Test fun changedAtSubmitStaysPluginFreeEvenAfterSwitchingBackAndNeverDisablesUnchangedUnboundSessions() = runBlocking {
        for ((old,current,want) in listOf(Triple("A","B",false),Triple("A",null,false),Triple(null,"B",false),Triple(null,null,true))) {
            val h=Harness(original().copy(workspaceId=old));try {
                h.binding=current;h.init();h.ask();val (running,_)=withTimeout(3000){h.started.await()};val receipt=h.repo.followUpTurnsFlow("thread").first().single();assertEquals(want,receipt.mcpWorkspaceMatched)
                h.binding=old;val gate=FollowUpMcpPermission(running,receipt,h.backend as FollowUpWorkspaceBinding,h.repo);assertEquals(want,gate.allows())
            }finally{h.scope.cancel()}
        }
    }
    @Test fun explicitProviderLengthEndingDoesNotBecomeACompleteReportBecauseItsJsonParses() {
        for (end in listOf("length","max_tokens")) {
            assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("",oldReport,end,false,false))
            val row=original().copy(finishReason=end,truncated=false);assertFalse(row.canFollowUp);assertTrue(row.canResume)
        }
    }
    @Test fun cancellationWhileRecordingWorkspaceChangeCannotReopenPluginsOnSameQuestion()=runBlocking {
        val h=Harness(original().copy(workspaceId="A"));try {
            h.binding="A";h.init();h.ask();val row=withTimeout(3000){h.started.await()}.first;val receipt=h.repo.followUpTurnsFlow("thread").first().single()
            val saving=CompletableDeferred<Unit>();val commit=CompletableDeferred<Unit>()
            val delayed=object:me.rerere.rikkahub.agent.repo.AgentThreadRepository by h.repo {
                override suspend fun insertEvent(event:AgentEvent) {saving.complete(Unit);commit.await();h.repo.insertEvent(event)}
            }
            h.binding="B";val gate=FollowUpMcpPermission(row,receipt,h.backend as FollowUpWorkspaceBinding,delayed)
            val pending=launch {gate.allows()};withTimeout(3000){saving.await()};pending.cancel();commit.complete(Unit);pending.join()
            h.binding="A";assertFalse(FollowUpMcpPermission(row,receipt,h.backend as FollowUpWorkspaceBinding,h.repo).allows())
        }finally {h.scope.cancel()}
    }
    @Test fun delayedPluginPreparationMustCheckAgainBeforeSendingArguments()=runBlocking {
        var binding="A";var calls=0
        runWorkspaceCheckedPlugin({binding=="A"}) {
            // Synthetic OAuth refresh/reconnect finishes only after the user changes workspace.
            me.rerere.rikkahub.data.ai.mcp.dispatchPreparedMcp(prepare={binding="B"}) { calls++;emptyList() }
        }
        assertEquals(0,calls)
        binding="A";runWorkspaceCheckedPlugin({binding=="A"}) {
            me.rerere.rikkahub.data.ai.mcp.dispatchPreparedMcp(prepare={Unit}) { calls++;emptyList() }
        };assertEquals(1,calls)
    }
    @Test fun explicitLengthWithNoResumeProgressDoesNotSpendAnotherRequest() {
        assertEquals(AgentReportAssessment.NO_PROGRESS,assessAgentReport("previous partial","","max_tokens",true,false))
        assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("previous partial","new text","max_tokens",true,false))
    }
    @Test fun equivalentRemoteDirectoryDoesNotRevokePermission() {
        fun row(dir:String)=me.rerere.rikkahub.data.db.entity.WorkspaceEntity(id="remote",name="label",root="remote",createdAt=0,updatedAt=0,type="SSH",sshConfig=buildJsonObject{put("host","test.invalid");put("username","test");put("remoteDir",dir)}.toString())
        assertEquals(row("/folder/./same").fileTargetIdentity(),row("/folder/same").fileTargetIdentity())
    }
    @Test fun streamedStopRequiresTextInTheFinalProviderRequest() {
        val first=UIMessage.assistant(oldReport).let { it.copy(parts=it.parts+me.rerere.ai.ui.UIMessagePart.Tool("t","lookup","{}",output=listOf(me.rerere.ai.ui.UIMessagePart.Text("ok")))) }
        for (part in listOf("","additional answer")) {
            var current=listOf(first);val handler=me.rerere.ai.ui.StreamChunkHandler();val end=AgentProviderStepEnd();end.record("tool_calls",true)
            if(part.isNotEmpty()) current=handler.handle(current,me.rerere.ai.ui.StreamChunk.TextDelta("second",part))
            current=handler.handle(current,me.rerere.ai.ui.StreamChunk.Finish("stop"))
            end.record("stop",false,false,me.rerere.rikkahub.data.ai.agentStreamStepBody(current,first.parts.size))
            assertEquals(part.isEmpty(), AgentFinishReason.isTruncated(end.assessmentReason))
            if (part.isEmpty()) assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("",oldReport,end.assessmentReason,false,false))
        }
    }
    @Test fun missingWorkspaceRowBlocksRestoredFilesAndPluginOnThatRound() = runBlocking {
        val h=Harness(original().copy(workspaceId="A"));try {
            h.binding="A";h.init();h.ask();val row=withTimeout(3000){h.started.await()}.first;val receipt=h.repo.followUpTurnsFlow("thread").first().single()
            val gate=FollowUpMcpPermission(row,receipt,h.backend as FollowUpWorkspaceBinding,h.repo)
            val target=me.rerere.rikkahub.data.db.entity.WorkspaceEntity(id="A",name="a",root="A",createdAt=0,updatedAt=0)
            withContext(me.rerere.rikkahub.data.repository.BoundFileOperation("A",target.fileTargetIdentity()!!,gate::revoke,gate::allows)) {
                val missing:me.rerere.rikkahub.data.db.entity.WorkspaceEntity?=null
                assertNull(missing.checkedAgentFileRow());assertTrue(runCatching {target.checkedAgentFileRow()}.isFailure)
            }
            assertFalse(FollowUpMcpPermission(row,receipt,h.backend as FollowUpWorkspaceBinding,h.repo).allows())
        } finally {h.scope.cancel()}
    }
    @Test fun continuationAfterPreToolDraftReturnsFreshAnswerAndNeverVotesOnTheDraft() = runBlocking {
        val draft = AgentReport.encode(AgentReport(conclusion="checking now", verdict="pass"))
        val checkpoint = "<report>$draft</report>"
        val h=Harness(original().copy(truncated=true,reportJson=draft)); try {
            h.init();val wait=createAgentControlTools("chat",h.manager).single { it.name=="wait_agents" }
            suspend fun result() = Json.parseToJsonElement((wait.execute(buildJsonObject {put("thread_ids",buildJsonArray{add("thread")});put("expected_turn",0); put("timeout_seconds",1)}).single() as me.rerere.ai.ui.UIMessagePart.Text).text).jsonObject.getValue("threads").jsonArray.single().jsonObject
            val partial=result();assertFalse(partial.containsKey("verdict_normalized"));assertEquals("checking now",partial["partial_conclusion"]?.jsonPrimitive?.content)
            val raw=agentReportTextForReadout(checkpoint,"The answer is 42")
            val parsed=parseAgentReport(extractAgentReportPayload(raw));assertEquals("The answer is 42",parsed.conclusion)
            h.repo.updateThread(h.old.copy(truncated=false, reportJson=AgentReport.encode(parsed)))
            val done=result();assertEquals("The answer is 42",done.getValue("conclusion").jsonPrimitive.content);assertFalse(done.containsKey("verdict_normalized"))
            assertTrue(agentReportTextForReadout("<report>{\"conclusion\":\"partial", " answer\"}</report>").contains("partial"))
        } finally {h.scope.cancel()}
    }
    @Test fun missingPersistedConversationCannotAuthorizeItsOldInMemoryCopy() = runBlocking {
        assertNull(existingAgentDispatchMetadata({"cached A"}) { null })
        assertEquals("live B",existingAgentDispatchMetadata({"live B"}) { "stored A" })
    }
    @Test fun originalThreadCanBeFollowedResumedAndCollectedWithoutManualSuccessWrites() = runBlocking {
        val repo=InMemoryAgentThreadRepository();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val completeA=original();val draft="<report>"+AgentReport.encode(AgentReport("I will verify",verdict="pass"))+"</report>"
        var requests=0
        val fakeProviderBackend=object:AgentBackend {
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                requests++;assertEquals("question B",thread.task);assertEquals(1,thread.observedTurn)
                if (!resume) {
                    onEvent(AgentEvent(id=resumeCheckpointEventId(followUpRunKey(thread.id,1)),threadId=thread.id,type=AGENT_EVENT_TYPE_RESUME_CHECKPOINT,detail=draft))
                    val end=AgentProviderStepEnd();end.record("tool_calls",true);end.record("stop",false,false,false)
                    val assessment=assessAgentReport("",draft,end.assessmentReason,false,false)
                    return AgentRunOutcome(parseAgentReport(extractAgentReportPayload(draft)),finishReason="stop",assessment=assessment,truncated=true)
                }
                val carried=repo.followUpCheckpoint(thread.id,resumeCheckpointEventId(followUpRunKey(thread.id,1)))!!
                assertEquals(draft,carried);val fresh="B's answer is 42"
                val readout=agentReportTextForReadout(carried,fresh)
                return AgentRunOutcome(parseAgentReport(extractAgentReportPayload(readout)), finishReason="stop",
                    assessment=assessAgentReport(carried,fresh,"stop",true,false,AgentResumeMode.SUFFIX))
            }
        }
        val manager=AgentThreadManager(repo,fakeProviderBackend,scope,autoResumeMax={0})
        try {
            repo.insertThread(completeA)
            val tools=createAgentControlTools("chat",manager).associateBy {it.name}
            suspend fun tool(name:String,args:JsonObject)=Json.parseToJsonElement((tools.getValue(name).execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text).text).jsonObject
            val follow=tool("follow_up_agent",buildJsonObject {put("thread_id","thread");put("instruction","question B");put("expected_turn",0)})
            val wait=follow.getValue("wait_arguments").jsonObject
            val partial=tool("wait_agents",wait).getValue("threads").jsonArray.single().jsonObject
            assertTrue(partial.getValue("truncated").jsonPrimitive.boolean);assertFalse(partial.getValue("can_follow_up").jsonPrimitive.boolean);assertFalse(partial.containsKey("verdict"))
            assertEquals("true",tool("resume_agent",buildJsonObject{put("thread_id","thread");put("expected_turn",1)})["ok"]?.jsonPrimitive?.content)
            val done=tool("wait_agents",wait).getValue("threads").jsonArray.single().jsonObject
            assertEquals("B's answer is 42",done.getValue("conclusion").jsonPrimitive.content);assertEquals(1,done.getValue("turn_number").jsonPrimitive.int);assertFalse(done.getValue("truncated").jsonPrimitive.boolean)
            assertEquals(completeA.reportJson,manager.awaitTurn("chat","thread",0,0)!!.reportJson);assertEquals(1,manager.list("chat").size);assertEquals(2,requests)
        } finally {scope.cancel()}
    }
    @Test fun nonstreamEmptyFinalStepCannotPromotePreToolCommentaryToTheAnswer() {
        val tool = me.rerere.ai.ui.UIMessagePart.Tool("t", "lookup", "{}", output=listOf(me.rerere.ai.ui.UIMessagePart.Text("done")))
        val prior = listOf(UIMessage.assistant("I will look it up").let { it.copy(parts=it.parts + tool) })
        fun checkResult(body: String, expected: AgentReportAssessment) {
            val end = AgentProviderStepEnd(); end.record("tool_calls", true)
            val response = me.rerere.ai.provider.TextGenerationResult("id", "fake", UIMessage.assistant(body), finishReason="stop")
            val merged = prior.handleTextGenerationResult(response).last()
            assertTrue(merged.toText().contains("I will look it up"))
            end.record(response.finishReason, false, false, response.message.toText().isNotBlank())
            assertEquals("stop", end.raw)
            assertEquals(expected, assessAgentReport("", merged.toText(), end.assessmentReason, false, false))
        }
        checkResult("  ", AgentReportAssessment.CONTINUE_SUFFIX)
        checkResult("Here is the answer", AgentReportAssessment.COMPLETE)
    }
    @Test fun interactionEofStaysInTheSameTurnEvenWithAParseablePartialReport() {
        val end = AgentProviderStepEnd(); end.record("in_progress", false, false, null, "incomplete:interaction_eof")
        assertEquals("in_progress", end.raw)
        assertEquals(AgentReportAssessment.CONTINUE_SUFFIX, assessAgentReport("", oldReport, end.assessmentReason, false, false))
        end.record("completed", false)
        assertEquals(AgentReportAssessment.REPLACE_COMPLETE, assessAgentReport("", oldReport, end.assessmentReason, false, false))
    }
    @Test fun onlyMissingBothStreamEndAndReasonMakesNonemptyTextAnInterruptedAnswer() {
        val end=AgentProviderStepEnd()
        end.record(null,false,true);assertNull(end.raw);assertEquals(AgentReportAssessment.CONTINUE_SUFFIX,assessAgentReport("","a real partial answer",end.assessmentReason,false,false))
        end.record("stop",false,true);assertEquals(AgentReportAssessment.COMPLETE,assessAgentReport("","a real answer",end.assessmentReason,false,false))
        end.record(null,false,false);assertEquals(AgentReportAssessment.COMPLETE,assessAgentReport("","a real answer",end.assessmentReason,false,false))
    }
    @Test fun noUnversionedDelayedControlCanActOnTheNextTurn() = runBlocking {
        val h=Harness(original());try{h.init();h.ask();withTimeout(3000){h.started.await()};val tools=createAgentControlTools("chat",h.manager)
            for (name in listOf("send_agent_message","stop_agent","close_agent","resume_agent")) {
                for (old in listOf(null,0)) {val args=buildJsonObject {put("thread_id","thread");put("model_id","other");put("content","old");if(old!=null)put("expected_turn",old)};val result=tools.single{it.name==name}.execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text;assertTrue(Json.parseToJsonElement(result.text).jsonObject.containsKey("error"))}
            };assertTrue(h.manager.thread("thread")!!.status.isActive);assertEquals(1,h.count.get())
        }finally{h.scope.cancel()}
    }

}
