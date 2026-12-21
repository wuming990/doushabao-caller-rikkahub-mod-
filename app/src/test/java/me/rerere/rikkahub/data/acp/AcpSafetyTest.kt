package me.rerere.rikkahub.data.acp

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import java.util.concurrent.atomic.AtomicInteger

class AcpSafetyTest {
    @Test fun changedAccountStopsOldRequestAcrossBackoff() {
        val grant=AcpGrant(emptyList(),{it.output},{_,_->false})
        grant.begin("thread");AcpSessions.forget()
        assertTrue(runCatching {grant.begin("thread")}.exceptionOrNull() is AcpLoggedOut)
    }
    @Test fun sameTurnCopySurvivesButNewTurnDoesNotInheritWork() {
        fun fresh()=AcpGrant(emptyList(),{it.output},{_,_->false})
        val grant=fresh();val p=TextGenerationParams(model=Model(),tools=grant)
        val work=grant.begin("one");work.hasAction=true
        val copy=p.copy(maxTokens=null).tools as AcpGrant
        assertSame(work,copy.begin("one"));assertFalse(fresh().begin("one").hasAction)
        assertTrue(runCatching {copy.begin("two")}.isFailure)
    }
    @Test fun acceptedToolIsShownBeforeNextCallAndUserFileRetained()=runBlocking {
        val file=UIMessagePart.Document("file:///output.apk","out.apk")
        val part=UIMessagePart.Tool("id","workspace_publish_file","{}",listOf(file,UIMessagePart.Text("ok")))
        var acknowledged=false
        val grant=AcpGrant(emptyList(),{it.output},{tool,msg-> assertEquals(file,msg.getTools().single().output.first());assertTrue(tool.isExecuted);acknowledged=true;false})
        val result=grant.result(part) {chunk-> val ready=grant.resultOf(chunk)!!;assertTrue(ready.isExecuted)
            grant.acknowledge(ready,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(ready))) }
        assertTrue(acknowledged);assertEquals(file,result.first())
    }
    @Test fun pressurePausesAfterVisibleToolOutput()=runBlocking {
        val part=UIMessagePart.Tool("id","read","{}",listOf(UIMessagePart.Text("result")))
        val grant=AcpGrant(emptyList(),{it.output},{_,_->true})
        val failure=runCatching {grant.result(part) {chunk-> val ready=grant.resultOf(chunk)!!
            grant.acknowledge(ready,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(ready))) }}.exceptionOrNull()
        assertTrue(failure is AcpPaused);assertTrue(grant.paused)
    }
    @Test fun closingChatUnblocksPermission()=runBlocking {
        AcpSessions.attach("open")
        val request=async {AcpQuestions.ask("open","test", "details")}
        withTimeout(2000) {while(AcpQuestions.forChat("open")==null)yield()}
        AcpSessions.detach("open");assertNull(withTimeout(1000){request.await()});assertNull(AcpQuestions.forChat("open"))
    }
    @Test fun childIdentitySurvivesModelBackoffAndToolHasStartBeforeExecute() = runBlocking {
        val events=mutableListOf<String>()
        val before=AcpGrant.generation.get()
        val tools=AcpChildTools(emptyList(),before,{id,_->events.add("start:$id")},{events.add("end:$it")})
        val grant=AcpGrant(tools,{it.output},{_,_->false},child=true)
        grant.executing("one") { events.add("execute") }
        assertEquals(listOf("start:one","execute","end:one"),events)
        AcpSessions.forget()
        val other=AcpGrant(tools,{it.output},{_,_->false},child=true)
        assertTrue(runCatching {other.executing("two") {events.add("wrong account")}}.exceptionOrNull() is AcpLoggedOut)
        assertEquals(3,events.size)
    }
    @Test fun childGrantKeepsReadButNoShellOrRecursiveDispatch() {
        val tools=listOf("workspace_read_file","workspace_shell","workspace_shell_kill","workspace_publish_file","spawn_agent","mcp__demo__read").map {name -> Tool(name,"test"){emptyList()} }
        val grant=AcpGrant(tools,{it.output},{_,_->false},child=true)
        assertEquals(listOf("workspace_read_file","mcp__demo__read"),grant.map {it.name})
        assertEquals(tools,AcpGrant(tools,{it.output},{_,_->false}).toList())
    }
    @Test fun inactiveAccountCannotRunOldSummaryOrToolList() {
        val old=AcpTextOnly(); val copy=TextGenerationParams(Model(),tools=old).copy(maxTokens=null)
        AcpSessions.forget()
        assertFalse((copy.tools as AcpTextOnly).identity==AcpGrant.generation.get());assertTrue(copy.tools.isEmpty())
    }
    @Test fun cliPermissionsAreLimitedToTheApprovedLocalTools() {
        val s=Json.parseToJsonElement(acpAgentSettings()).jsonObject
        assertEquals("request-review",s.str("toolPermission"))
        assertEquals(listOf("mcp(doushabao/*)"),s.obj("permissions")!!["allow"]!!.jsonArray.map {it.jsonPrimitive.content})
        assertTrue(s.obj("permissions")!!["deny"]!!.jsonArray.contains(JsonPrimitive("command(*)")))
    }
    @Test fun disconnectAfterQueueingDoesNotDiscardUserFile() = runBlocking {
        val grant=AcpGrant(emptyList(),{it.output},{_,_->false})
        val posted=CompletableDeferred<StreamChunk>()
        val doc=UIMessagePart.Document("file:///private/output","download.apk")
        val part=UIMessagePart.Tool("c","workspace_publish_file","{}",listOf(doc))
        val caller=launch { grant.result(part) { posted.complete(it) } }
        val notification=posted.await();caller.cancelAndJoin()
        val pending=grant.resultOf(notification);assertNotNull("卡片在通知后、显示前丢失",pending)
        assertEquals(doc,pending!!.output.single())
        grant.acknowledge(pending,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(pending)))
        assertNull(grant.resultOf(notification))
    }
    @Test fun changingOnlyDescriptionCannotReplayACommand() {
        val a=buildJsonObject {put("command","echo a >> out");put("description","准备")}
        val b=buildJsonObject {put("command","echo a >> out");put("description","代码编写")}
        assertEquals(acpCallKey("workspace_shell",a),acpCallKey("workspace_shell",b))
        assertNotEquals(acpCallKey("mcp__notes__write",a),acpCallKey("mcp__notes__write",b))
    }
    @Test fun backendRestartOnSameTurnRetainsAccountAndSubmittedHashes()=runBlocking {
        val id=java.util.UUID.randomUUID().toString()
        val one=AcpChildTurns.forTurn(id,0);var count=0
        AcpWork(one).execute("same"){ count++;JsonObject(emptyMap()) }
        val two=AcpChildTurns.forTurn(id,0)
        val again=AcpWork(two).execute("same"){ count++;JsonObject(emptyMap()) }
        assertEquals(1,count);assertEquals("true",again.str("isError"))
        AcpSessions.forget();assertTrue(runCatching {AcpChildTurns.forTurn(id,0).verify()}.exceptionOrNull() is AcpLoggedOut)
        val follow=AcpChildTurns.forTurn(id,1);follow.verify()
        AcpWork(follow).execute("same"){count++;JsonObject(emptyMap())};assertEquals(2,count)
        AcpChildTurns.done(id,1)
    }
    @Test fun equivalentShellDirectoryCannotReplayAnAppend() {
        fun key(cwd:String)=acpCallKey("workspace_shell",buildJsonObject {put("command","echo a >> out");put("cwd",cwd)})
        assertEquals(key("/workspace"),key("/workspace/."));assertEquals(key("/workspace/x"),key("/workspace/x/./"))
        assertNotEquals(key("/workspace/x"),key("/workspace/y"))
    }
    @Test fun aBlockedSendStillDeliversBeforeALaterDisconnect() = runBlocking {
        val channel=kotlinx.coroutines.channels.Channel<StreamChunk>(1)
        channel.send(StreamChunk.TextDelta("a","busy"))
        val grant=AcpGrant(emptyList(),{it.output},{_,_->false})
        val doc=UIMessagePart.Document("file:///temporary/receipt.apk","receipt.apk")
        val part=UIMessagePart.Tool("q","workspace_publish_file","{}",listOf(doc))
        val started=CompletableDeferred<Unit>()
        val job=launch {grant.result(part) {started.complete(Unit);channel.send(it)}}
        started.await();job.cancelAndJoin();channel.receive()
        var count=0
        val host=object:AcpHost {
            override val attachmentRoots=emptyList<java.io.File>()
            override fun open(project:String):AcpChild { throw java.io.IOException("synthetic disconnect") }
        }
        val failure=runCatching {
            AntigravityAcpProvider(host).streamText(ProviderSetting.AntigravityAcp(),listOf(UIMessage.user("test")),TextGenerationParams(Model(),tools=grant)).collect { frame ->
                val p=grant.resultOf(frame) ?: return@collect
                count++;assertEquals(doc,p.output.single());grant.acknowledge(p,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(p)))
            }
        }.exceptionOrNull()
        assertTrue(failure is java.io.IOException);assertEquals(1,count);channel.close();Unit
    }
    @Test fun managerKeepsActionsThroughTruncatedAndRepairThenReleasesOnVerifiedSuccess()=runBlocking {
        for(kind in listOf(AgentReportAssessment.CONTINUE_SUFFIX,AgentReportAssessment.REPAIR_REPLACE)) {
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val repository=InMemoryAgentThreadRepository()
            val initial=CompletableDeferred<AcpChildTurn>();val second=CompletableDeferred<AcpChildTurn>()
            val backend=object:AgentBackend {
                override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                    val account=AcpChildTurns.forTurn(thread.id,0)
                    if(!resume) {account.committed.add("operation");initial.complete(account)} else second.complete(account)
                    return AgentRunOutcome(report=AgentReport(conclusion=if(resume)"complete" else "partial"),
                        truncated=!resume, finishReason=if(resume)"stop" else "length",assessment=if(resume)AgentReportAssessment.COMPLETE else kind)
                }
            }
            try {
                val manager=AgentThreadManager(repository,backend,scope,maxConcurrent=4)
                val id=manager.spawn(AgentSpawnRequest(conversationId="test",task="task")).id
                withTimeout(16000) {
                    assertSame(initial.await(),second.await());assertTrue("operation" in second.await().committed)
                    while(repository.thread(id)?.let{it.status==AgentThreadStatus.SUCCEEDED && !it.truncated}!=true)delay(25)
                    delay(100)
                    assertNotSame(initial.await(),AcpChildTurns.forTurn(id,0))
                }
                AcpChildTurns.done(id,0)
            } finally {scope.cancel()}
        }
    }
    @Test fun pressureCannotAbandonOtherCompletedCards() = runBlocking {
        val grant=AcpGrant(emptyList(),{it.output},{_,_->true})
        val pipe=kotlinx.coroutines.channels.Channel<StreamChunk>(2)
        val jobs=(1..2).map {i->launch {
            val file=UIMessagePart.Document("file:///local/$i","$i.zip")
            grant.result(UIMessagePart.Tool("out$i","workspace_publish_file","{}",listOf(file))) {pipe.send(it)}
        }}
        val queued=listOf(pipe.receive(),pipe.receive());jobs.forEach {it.cancelAndJoin()}
        val seen=mutableListOf<String>()
        val failure=runCatching { for (ev in queued) {
            val part=grant.resultOf(ev)!!;seen.add(part.toolCallId)
            grant.acknowledge(part,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(part)))
        }}.exceptionOrNull()
        assertEquals(setOf("out1","out2"),seen.toSet());assertTrue(failure is AcpPaused);assertTrue(grant.pendingOutputs().isEmpty())
    }
    @Test fun failedFinalWriteDoesNotForgetCommittedActions()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val base=InMemoryAgentThreadRepository();val failed=CompletableDeferred<Unit>()
        val repo=object:me.rerere.rikkahub.agent.repo.AgentThreadRepository by base {
            override suspend fun updateThread(thread:AgentThread) {
                if(thread.status==AgentThreadStatus.SUCCEEDED) {failed.complete(Unit);throw java.io.IOException("fixture")}
                base.updateThread(thread)
            }
        }
        val backend=object:AgentBackend {
            override suspend fun run(thread:AgentThread,resume:Boolean,onMessage:suspend(AgentMessage)->Unit,onEvent:suspend(AgentEvent)->Unit):AgentRunOutcome {
                AcpChildTurns.forTurn(thread.id,0).committed.add("done")
                return AgentRunOutcome(report=AgentReport(conclusion="ok"),finishReason="stop",truncated=false)
            }
        }
        try {
            val manager=AgentThreadManager(repo,backend,scope,maxConcurrent=4)
            val id=manager.spawn(AgentSpawnRequest(conversationId="test",task="task")).id
            withTimeout(4000){failed.await()};delay(200)
            assertTrue("done" in AcpChildTurns.forTurn(id,0).committed);AcpChildTurns.done(id,0)
        } finally {scope.cancel()}
    }
    @Test fun foregroundOnlyWithoutBackgroundSupportCannotStartTheSameShellTwice() {
        val a=buildJsonObject { put("command","append");put("run_in_background",true) }
        val b=buildJsonObject { put("command","append") }
        assertEquals(acpCallKey("workspace_shell",a),acpCallKey("workspace_shell",b))
    }
    @Test fun effectiveWorkspaceDirectoryAndBackgroundAbilityMatchTheTool() {
        val implicit=buildJsonObject {put("command","echo a >> out")}
        val explicit=JsonObject(implicit+mapOf("cwd" to JsonPrimitive("x")))
        val root=JsonObject(implicit+mapOf("cwd" to JsonPrimitive("/workspace")))
        val detached=JsonObject(implicit+mapOf("run_in_background" to JsonPrimitive(true)))
        fun key(o:JsonObject,bg:Boolean=false)=acpCallKey("workspace_shell",o,"/workspace/x",bg)
        assertEquals(key(implicit),key(explicit));assertNotEquals(key(implicit),key(root))
        assertEquals(key(implicit),key(detached)); assertNotEquals(key(implicit,true),key(detached,true))
    }
    @Test fun sshKeysAreBasedOnTheRemoteWorkingDirectory() {
        val layout=me.rerere.workspace.ssh.SshWorkspaceBackend.layoutOf("/home/u/repo")
        fun actual(cwd:String)=java.io.File(layout.absolutePath(me.rerere.workspace.WorkspaceStorageArea.FILES,cwd)).toPath().normalize().toString()
        fun key(cwd:String?):String {
            val args=buildJsonObject {put("command","echo x >> note");if(cwd!=null)put("cwd",cwd)}
            val directory=acpRemoteDirectory(layout,acpRelativeCwd(args,"x"))
            return acpCallKey("workspace_shell",args,"x",effectiveDirectory=directory)
        }
        assertEquals(actual("x"),actual("../repo/x"));assertNotEquals(actual("x"),actual("../x"))
        assertEquals(key(null),key("../repo/x"));assertNotEquals(key(null),key("../x"))
    }
    private fun call(id:Int,input:String,name:String="write")=Json.parseToJsonElement("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":$input}}""").jsonObject
    @Test fun retryWithPermutedObjectKeysCannotWriteAgain() = runBlocking {
        val n=AtomicInteger();val tool=Tool("write","write") { n.incrementAndGet();listOf(UIMessagePart.Text("ok")) }
        val work=AcpWork();val a=AcpTools("s",listOf(tool),emptyList(),work);val b=AcpTools("s",listOf(tool),emptyList(),work)
        try {
            a.handle(call(1,"""{"a":1,"b":{"name":"a","c":2}}"""));work.nextAttempt()
            b.handle(call(2,"""{"b":{"c":2,"name":"a"},"a":1}"""));assertEquals(1,n.get())
        } finally {a.stop();b.stop()}
    }
    @Test fun deliveryIsForUserNotAnUpload()=runBlocking {
        val tool=Tool("workspace_publish_file","deliver") { listOf(UIMessagePart.Document("file:///no-export/private.zip","private.zip"),UIMessagePart.Text("published")) }
        val a=AcpTools("s",listOf(tool),emptyList(),AcpWork())
        try {
            val result=a.handle(call(1,"{}",tool.name)).toString()
            assertTrue(result.contains("published"));assertFalse(result.contains("isError"));assertFalse(result.contains("private.zip"))
        } finally {a.stop()}
    }
    @Test fun noInvisibleApproval()=runBlocking {
        val result=withTimeoutOrNull(400L) {AcpQuestions.ask("not-open","approve?","{}");"returned"}
        assertEquals("returned",result);assertNull(AcpQuestions.forChat("not-open"))
    }
    @Test fun previousToolBranchWithSameBodyIsNotReusable() {
        val a=UIMessage.user("first");val b=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Text("same"),UIMessagePart.ServerTool("1","old",null,JsonPrimitive("different"),ServerToolStatus.COMPLETED)))
        assertFalse(AcpSaved("sid",acpHash(listOf(a)),"same".fingerprint()).matches(listOf(a,b,UIMessage.user("second"))))
    }
    @Test fun selectingOffDoesNotSilentlyKeepAnOfficialHighSetting() {
        val cfg=Json.parseToJsonElement("""{"configOptions":[{"id":"thought_level","currentValue":"high","options":[{"value":"high","name":"High"}]}]}""").jsonObject
        assertTrue(runCatching { acpEffort(cfg,ReasoningLevel.OFF) }.isFailure)
    }
    @Test fun publicationFromHistoryDoesNotExposeOriginalAgain() {
        val result=UIMessagePart.Tool("id","workspace_publish_file","{}",listOf(UIMessagePart.Text("delivered"),UIMessagePart.Document("file:///no-export/private.zip","private.zip")))
        val history=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(result))
        val prompt=acpPrompt(listOf(history,UIMessage.user("what next")),emptyList(),false).toString()
        assertTrue(prompt.contains("delivered"));assertFalse(prompt.contains("private.zip"))
    }
}
