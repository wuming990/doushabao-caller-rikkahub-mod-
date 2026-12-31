package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.codex.*
import kotlinx.coroutines.flow.flowOn
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.AppScope
import me.rerere.ai.provider.*
import android.content.ContextWrapper
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.*
import okio.Buffer
import sun.misc.Unsafe
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.toList
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import me.rerere.rikkahub.data.ai.mcp.acceptToolRefresh

class ToolBatchTest {
    private val provider = ProviderSetting.Codex()
    private val model = Model(modelId = "gpt-6.3-astra", abilities = listOf(ModelAbility.TOOL))
    private class Wire(val events: List<String>, dir:File?=null) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JsonObject>()
        val headers = CopyOnWriteArrayList<String?>()
        private val http = OkHttpClient.Builder().dns { error("offline only") }.addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath.endsWith("/responses"))
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            headers += request.header("session-id")
            requests += Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val body = events[requests.lastIndex] +
                """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":4096,"output_tokens":10,"input_tokens_details":{"cached_tokens":1024}}}}""" + "\n\n"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .header("Content-Type", "text/event-stream").body(body.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        private val store = object : CodexAccountPersistence {
            private var state = CodexAccountState(accounts = listOf(CodexAccount(
                id = "demo", name = "demo", chatgptAccountId = "demo", accessToken = "example",
                refreshToken = "example", expiresAt = Long.MAX_VALUE, tokenStatus = CodexTokenStatus.AVAILABLE,
            )))
            override fun read() = state
            override fun write(state: CodexAccountState) { this.state = state }
        }
        private val scope = AppScope().apply {
            val delegate = AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            delegate.isAccessible = true
            (delegate.get(this) as CoroutineScope).cancel()
            delegate.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        private val manager = run {
            // Like CodexAgentGenerationTest, avoid initializing unrelated Android providers.
            val u = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val repo = CodexAccountRepository(store, http, Json).apply { cacheRoute.setEnabled(true) }
            (u.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
                    .set(this, mutableMapOf<String, Provider<*>>())
                registerProvider("codex", CodexProvider(http, repo, Json, scope))
            }
        }
        val loop = GenerationLoop(object : ContextWrapper(null) {
            override fun getFilesDir() = checkNotNull(dir)
        }, manager, Json)
        val keys get() = requests.map { it.getValue("prompt_cache_key").jsonPrimitive.content }
        fun input(i: Int) = requests[i].getValue("input").jsonArray
        override fun close() { scope.cancel(); http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown() }
    }

    private val read = "workspace_read_file"
    private val shell = "workspace_shell"
    private fun event(vararg names: String) = names.mapIndexed { i, name ->
        val input = JsonPrimitive("""{"path":"/workspace/$i.txt"}""")
        listOf("added", "done").joinToString("") { phase ->
            """data: {"type":"response.output_item.$phase","output_index":$i,"item":{"type":"function_call","id":"fc_$i","call_id":"call_$i","name":"$name","arguments":$input}}""" + "\n\n"
        }
    }.joinToString("")
    private val done = """data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"answer"}"""+"\n\n"
    private fun text(s: String) = listOf(UIMessagePart.Text(s))
    private var checks = 0
    private var batches = 0
    private val updates = CopyOnWriteArrayList<UIMessage>()
    private suspend fun Wire.chat(tools:List<Tool>, main:Boolean=true, local:Boolean=true,
        history:List<UIMessage> = listOf(UIMessage.user("hello")),
        validate:(() -> Unit)? = null, abandon:((List<UIMessagePart.Tool>)->Unit)? = null): UIMessage {
        val flow=loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
            model=model, assistant=Assistant(),messages=history,tools=tools,toolOutputsReadable=local,useReplyBriefs=main,
            validateApproval=validate,abandonApproval=abandon,
            onExecutedBatch={batches++;assertTrue(it.all { call -> call.isExecuted })},
            pauseAfterTools={checks++;assertTrue(it.getTools().all { part -> part.isExecuted });false})
        val events=flow.flowOn(ToolMonitor(route=route,pluginTargets=mapOf("mcp__project__store" to external),workers={2}) { updates.add(it) }).toList()
        return events.filterIsInstance<GenerationChunk.Messages>().last().messages.last()
    }
    @Test fun approvalReviewNeverAnswersAQuestionOrRechecksExemptTools() = runBlocking {
        var calls=0
        val ask=Tool("answerNeeded","question",needsApproval={ true },requiresUserInput=true){ error("no") }
        val exempt=Tool(read,"read"){ error("no") }
        val required=Tool(shell,"shell",needsApproval={ true }){ error("no") }
        val review=ToolMonitor(autoApprovalEnabled={true},review={ _,_,items ->
            calls++
            assertEquals(listOf(shell),items.map{it.toolName})
            items.associate { it.toolCallId to me.rerere.ai.agent.ApprovalReview(true,"routine") }
        }) {}
        Wire(listOf(event(read,shell,ask.name),done)).use { w ->
            val output=w.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                model=model,assistant=Assistant(),messages=listOf(UIMessage.user("run")),tools=listOf(exempt,required,ask),
                useReplyBriefs=true).flowOn(review).toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last()
            assertEquals(1,calls);assertEquals(1,w.requests.size)
            assertTrue(output.getTools()[0].approvalState is ToolApprovalState.Auto)
            assertTrue(output.getTools()[1].approvalState is ToolApprovalState.AutoApproved)
            assertTrue(output.getTools()[2].isPending);assertTrue(output.getTools().none { it.isExecuted })
        }
    }
    @Test fun turningOffApprovalDuringBatchDoesNotExecuteRemainingReview() = runBlocking {
        var enabled = true; var executions = 0
        val gate = ToolMonitor(autoApprovalEnabled={enabled},review={_,_,items ->
            items.associate { it.toolCallId to me.rerere.ai.agent.ApprovalReview(true,"ok") }
        }) {}
        val cmd = Tool(shell,"execute",needsApproval={true}) { executions++; enabled=false; text("once") }
        Wire(listOf(event(shell,shell),done)).use { w ->
            val out = w.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                model=model,assistant=Assistant(),messages=listOf(UIMessage.user("execute")),tools=listOf(cmd),useReplyBriefs=true)
                .flowOn(gate).toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last()
            assertEquals(1, executions);assertEquals(1,w.requests.size)
            assertTrue(out.getTools()[0].isExecuted);assertTrue(out.getTools()[1].isPending)
        }
    }
    @Test fun reviewedPluginIsBoundAcrossReconnectAndCannotSurviveDisable() = runBlocking {
        val opt=me.rerere.rikkahub.data.ai.mcp.McpCommonOptions(name="server",tools=listOf(me.rerere.rikkahub.data.ai.mcp.McpTool(name="send",needsApproval=true)))
        val original=me.rerere.rikkahub.data.ai.mcp.McpServerConfig.SseTransportServer(commonOptions=opt,url="https://a.invalid/")
        val wanted=original.primaryTarget()
        val changed=original.copy(url="https://b.invalid/")
        for (after in listOf(changed,original.copy(commonOptions=opt.copy(enable=false)),original.copy(commonOptions=opt.copy(tools=emptyList())),original)) {
            var connected=original
            var sent=0
            val permit=me.rerere.rikkahub.data.ai.mcp.McpDispatchPermit { actual ->
                validPrimaryDispatch(wanted,connected,actual,opt.tools.first(),true)
            }
            runCatching { kotlinx.coroutines.withContext(permit) {
                me.rerere.rikkahub.data.ai.mcp.dispatchPreparedMcp(prepare={connected=after;after},actualTarget={it}) { sent++ }
            } }
            assertEquals(if(after==original)1 else 0,sent)
        }
        assertFalse(validPrimaryDispatch(wanted,original,changed,opt.tools.first(),true))
        assertFalse(validPrimaryDispatch(wanted,original,original,opt.tools.first(),false))
    }
    @Test fun laterReadCanFinishFirstWhileWireAndCompressionStayOrdered() = runBlocking {
        val gate=CompletableDeferred<Unit>()
        val t=Tool(read,"text") { args ->
            if(args.toString().contains("0.txt")) {
                val overlap=withTimeoutOrNull(1500) {gate.await();true} ?: false
                text(if(overlap) "A" else "serial")
            } else { gate.complete(Unit); text("B") }
        }
        Wire(listOf(event(read,read),done)).use { w ->
            val out=w.chat(listOf(t))
            assertEquals(2,w.requests.size); assertEquals(1,checks); assertEquals(1,batches)
            val outputs = w.input(1).map {it.jsonObject}.filter {it["type"]==JsonPrimitive("function_call_output")}
            assertEquals(listOf("call_0","call_1"),outputs.map {it["call_id"]!!.jsonPrimitive.content})
            assertEquals(listOf("A","B"),out.getTools().map {(it.output.single() as UIMessagePart.Text).text})
            assertTrue(out.getTools().all { it.startedAt!=null && it.finishedAt!=null })
            assertFalse(w.requests.last().toString().contains("local_tool_time"))
        }
    }
    @Test fun earlyResultIsVisibleBeforeSlowCommandFinishes() = runBlocking {
        var preview=false
        val first=Tool(read,"text") { text("1") }
        val next=Tool(shell,"shell") {
            preview=updates.any { update -> update.getTools().let { it.size==2 && it.first().isExecuted && !it.last().isExecuted } }
            text("ok")
        }
        Wire(listOf(event(read,shell),done)).use { it.chat(listOf(first,next)) }
        assertTrue(preview); assertEquals(1,checks)
    }
    @Test fun shellIsAnOrderingBarrierAndRunsOnlyOnce() = runBlocking {
        val events=CopyOnWriteArrayList<String>()
        val a=Tool(read,"t") { args -> delay(30);events+=args.jsonObject.getValue("path").jsonPrimitive.content;text("ok") }
        val b=Tool(shell,"t") {events+="shell"; text("ok")}
        Wire(listOf(event(read,shell,read),done)).use { it.chat(listOf(a,b)) }
        assertEquals(listOf("/workspace/0.txt","shell","/workspace/2.txt"),events.toList())
    }
    @Test fun exceptionDoesNotSwallowSuccessfulSiblingOrAbortAnotherRound() = runBlocking {
        val a=Tool(read,"t") {args -> if(args.toString().contains("0.txt")) error("simulated") else text("ok")}
        Wire(listOf(event(read,read),done)).use { w ->
            val parts=w.chat(listOf(a)).getTools()
            assertEquals(2,parts.size);assertTrue(parts.first().output.toString().contains("simulated"));assertEquals(text("ok"),parts.last().output)
            assertEquals(1,checks)
        }
    }
    @Test fun mixedApprovalDoesNotLoseTheOrdinaryReadOrStartBeforeApproval() = runBlocking {
        val events=CopyOnWriteArrayList<String>()
        val batch=listOf(Tool(read,"read") {events+="read";text("ok")},Tool(shell,"cmd",needsApproval={true}) { events+="cmd";text("ok") })
        Wire(listOf(event(read,shell),done)).use { w ->
            val first=w.chat(batch); assertTrue(events.isEmpty()); assertEquals(0,checks)
            val next=first.copy(parts=first.parts.map { if (it is UIMessagePart.Tool && it.isPending) it.copy(approvalState=ToolApprovalState.Approved) else it })
            val last=w.chat(batch,history=listOf(UIMessage.user("hello"),next),validate={})
            assertTrue(last.getTools().all { it.isExecuted });assertEquals(listOf("read","cmd"),events.toList());assertEquals(1,checks)
        }
    }
    @Test fun neitherOtherModeNorRemoteRunsTwoReadsTogether() = runBlocking {
        for ((main,local) in listOf(true to false,false to true)) {
            val busy=java.util.concurrent.atomic.AtomicInteger();var peak=0
            Wire(listOf(event(read,read),done)).use { w ->
                updates.clear()
                w.chat(listOf(Tool(read,"t") {peak=maxOf(peak,busy.incrementAndGet());delay(40);busy.decrementAndGet();text("1")}),main,local)
                assertEquals(1,peak); if(!main) assertTrue(updates.isEmpty())
            }
        }
    }
    @Test fun manualStopPreventsALaterWrite() = runBlocking {
        val entered=CompletableDeferred<Unit>();var writes=0
        val t=Tool(read,"t") {entered.complete(Unit); awaitCancellation()}
        val cmd=Tool(shell,"t") {writes++;text("changed")}
        Wire(listOf(event(read,read,shell),done)).use { w ->
            val job=launch {w.chat(listOf(t,cmd))};withTimeout(6000) {entered.await()}; job.cancelAndJoin()
            assertEquals(0,writes);assertEquals(0,checks);assertEquals(1,w.requests.size)
        }
    }
    @Test fun switchingApprovalOwnerStopsBeforeNextWrite() = runBlocking {
        var current=true;var commands=0;var kept=emptyList<UIMessagePart.Tool>()
        val approved=UIMessage.assistant("go").copy(parts=List(2) {UIMessagePart.Tool("k$it",shell,"{}",approvalState=ToolApprovalState.Approved)})
        val tool=Tool(shell,"test") { commands++;current=false;text("done") }
        Wire(emptyList()).use { w ->
            val error=runCatching {w.chat(listOf(tool),history=listOf(UIMessage.user("q"),approved),validate={check(current)},abandon={kept=it})}.exceptionOrNull()
            assertTrue(error is IllegalStateException);assertEquals(1,commands);assertTrue(kept.first().isExecuted); assertEquals(0,w.requests.size)
        }
    }
    @Test fun dynamicLanesDoNotThrottleTheNumberOfCalls() {
        assertEquals(1,readWorkers(100,8,1L));assertEquals(4,readWorkers(20,4,1024L*1024*1024))
        assertEquals(2,readWorkers(2,12,1024L*1024*1024))
        assertFalse(canOverlap(UIMessagePart.Tool("t",read,"""{"path":"/workspace/x.png "}""")))
        assertFalse(canOverlap(UIMessagePart.Tool("t",shell,"{}")))
        assertFalse(canOverlap(UIMessagePart.Tool("t","workspace_edit_file","{}")))
    }
    @Test fun timingCollectsExecutionAndKeepsSignedMetadata()=runBlocking {
        val original=UIMessagePart.Tool("r",shell,"{}",metadata=buildJsonObject {put("signature","original")})
        val output=runToolBatch(UIMessage.assistant("").copy(parts=listOf(original)),listOf(original),ToolMonitor {},true,null,null) { current, meter ->
            withContext(Dispatchers.IO) {
                val observed=checkNotNull(me.rerere.workspace.CommandTiming.current.get());assertSame(meter!!.command,observed)
                observed.launched=System.nanoTime();observed.exited=System.nanoTime()
            }
            current.copy(output=text("exit 0"))
        }.single()
        assertEquals(JsonPrimitive("original"),output.metadata?.get("signature"))
        assertEquals(setOf("queued","prepare","process","collect"),output.localTiming()?.keys)
        assertEquals(text("exit 0"),output.output);assertNull(me.rerere.workspace.CommandTiming.current.get())
    }
    @Test fun staleApprovalBetweenPreviewAndExecutionDoesNotWrite()=runBlocking {
        val seed=UIMessagePart.Tool("r",shell,"{}",approvalState=ToolApprovalState.Approved)
        var current=true;var writes=0
        val err=runCatching {
            runToolBatch(UIMessage.assistant("").copy(parts=listOf(seed)),listOf(seed),ToolMonitor {current=false},true,{check(current)},null) { t,_ -> writes++;t.copy(output=text("ok")) }
        }.exceptionOrNull()
        assertTrue(err is IllegalStateException);assertEquals(0,writes)
    }
    @Test fun repeatedIdsDoNotOverwriteAnEarlierResult() {
        val a=UIMessagePart.Tool("id",read,"{}",output=text("past"));val b=a.copy(output=emptyList());val c=b.copy()
        val initial=UIMessage.assistant("").copy(parts=listOf(a,b,c))
        val changed=initial.replaceBatch(listOf(b,c),listOf(b.copy(output=text("one")),c.copy(output=text("two"))))
        assertEquals(listOf("past","one","two"),changed.getTools().map{(it.output.single() as UIMessagePart.Text).text})
    }
    @Test fun waitingDoesNotTurnAutoIntoApprovalOrInheritNewAccess()=runBlocking {
        var executions=0
        val write="workspace_write_file"
        val clear=Tool(write,"automatic") {executions++;text("written")}
        val blocked=clear.copy(needsApproval={true})
        val manual=Tool(shell,"waiting",needsApproval={true}) {executions++;text("cmd")}
        Wire(listOf(event(write,shell),done)).use { w ->
            val result=w.chat(listOf(clear,manual))
            assertSame(ToolApprovalState.Auto,result.getTools().first().approvalState)
            val deny=result.copy(parts=result.parts.map {if(it is UIMessagePart.Tool && it.isPending) it.copy(approvalState=ToolApprovalState.Denied("no")) else it})
            val next=w.chat(listOf(blocked,manual),history=listOf(UIMessage.user("q"),deny),validate={})
            assertTrue(next.getTools().first().isPending);assertEquals(0,executions);assertEquals(1,w.requests.size)
        }
    }
    @Test fun previousReleaseMixedApprovalResumesAllOriginalSlots()=runBlocking {
        val first=UIMessagePart.Tool("id1",read,"{}")
        val second=UIMessagePart.Tool("id2",shell,"{}",approvalState=ToolApprovalState.Approved)
        val history=listOf(UIMessage.user("q"),UIMessage.assistant("old").copy(parts=listOf(first,second)))
        val actions=mutableListOf<String>()
        Wire(listOf(done)).use {w->
            val next=w.chat(listOf(Tool(read,"read") {actions+="read";text("ok")},Tool(shell,"command") {actions+="command";text("ok")}),history=history,validate={})
            assertEquals(listOf("read","command"),actions);assertTrue(next.getTools().all {it.isExecuted})
        }
    }
    @Test fun unknownToolCannotBecomeAnApprovedWriteOnResume()=runBlocking {
        var executed=0
        val command=Tool(shell,"write",needsApproval={true}) {text("ok")}
        Wire(listOf(event("unknown_then",shell),done)).use {w ->
            val first=w.chat(listOf(command));val next=first.copy(parts=first.parts.map {if (it is UIMessagePart.Tool && it.isPending) it.copy(approvalState=ToolApprovalState.Approved) else it})
            w.chat(listOf(Tool("unknown_then","new") {executed++;text("ok")},command),history=listOf(UIMessage.user("q"),next),validate={})
            assertEquals(0,executed)
        }
    }
    @Test fun changingWorkspaceDuringApprovalDoesNotRedirectAnyOperation()=runBlocking {
        val actions=mutableListOf<String>()
        val batch=listOf(Tool(read,"read"){actions+="read";text("ok")},Tool(shell,"cmd",needsApproval={true}) {actions+="cmd";text("ok")})
        Wire(listOf(event(read,shell),done)).use { w ->
            route="A";val first=w.chat(batch)
            val next=first.copy(parts=first.parts.map {if (it is UIMessagePart.Tool && it.isPending) it.copy(approvalState=ToolApprovalState.Approved) else it})
            route="B";val output=w.chat(batch,history=listOf(UIMessage.user("q"),next),validate={})
            assertTrue(actions.isEmpty());assertTrue(output.getTools().all {it.output.toString().contains("error")})
        }
    }
    private var route="test"
    @Test fun repeatedProviderIdsCannotOverwriteAnotherChatsLongOutput() = runBlocking {
        val folder=Files.createTempDirectory("response-ids").toFile()
        val dir=folder.resolve("tool_outputs").apply {mkdirs()}
        dir.resolve("call_0.txt").writeText("original")
        val contents = listOf("left","right").map { it.repeat(12000) }
        val saved=contents.map { text -> async {
            Wire(listOf(event(read),done),folder).use { w ->
                val result=w.chat(listOf(Tool(read,"read") { text(text) })).getTools().single()
                val note=(result.output.single() as UIMessagePart.Text).text
                val leaf=note.substringAfter("Output saved to: /tool_outputs/").substringBefore('\n')
                assertTrue(leaf.endsWith(".txt"));leaf
            }
        }}.awaitAll()
        assertNotEquals(saved.first(),saved.last());assertEquals("original",dir.resolve("call_0.txt").readText())
        for (index in saved.indices) assertEquals(contents[index],dir.resolve(saved[index]).readText())
    }
    @Test fun largeJobsDoNotBlockTheSmallLaneAndStayInOrder() = runBlocking {
        val calls=List(4) {UIMessagePart.Tool("id$it",read,"""{"path":"/workspace/$it.txt"}""")}
        val smallDone=CompletableDeferred<Unit>();val heavy=java.util.concurrent.atomic.AtomicInteger()
        val reply=runToolBatch(UIMessage.assistant("").copy(parts=calls),calls,
            ToolMonitor(heavyRead={ !it.endsWith("3.txt") },workers={2}) {},true,null,null) { call,_ ->
            if (call.toolCallId=="id3") smallDone.complete(Unit) else {
                assertEquals(1,heavy.incrementAndGet());withTimeout(5000) {smallDone.await()};heavy.decrementAndGet()
            }
            call.copy(output=text(call.toolCallId))
        }
        assertEquals(calls.map {it.toolCallId},reply.map {it.toolCallId});assertTrue(reply.all { it.isExecuted })
    }
    @Test fun historicalUnverifiedAutoWriteCannotRideOnARejectedCommand()=runBlocking {
        var writes=0
        val write="workspace_write_file"
        val history=listOf(UIMessage.user("q"),UIMessage.assistant("old").copy(parts=listOf(
            UIMessagePart.Tool("write",write,"{}"),UIMessagePart.Tool("command",shell,"{}",approvalState=ToolApprovalState.Denied("no")))))
        Wire(listOf(done)).use { w ->
            val next=w.chat(listOf(Tool(write,"write") {writes++;text("done")}),history=history,validate={})
            assertEquals(0,writes);assertTrue(next.getTools().first().isPending);assertTrue(w.requests.isEmpty())
        }
    }
    @Test fun secondPromptAlsoKeepsTargetOfAlreadyApprovedSibling()=runBlocking {
        val cmd=UIMessagePart.Tool("id",shell,"{}",approvalState=ToolApprovalState.Approved)
        val write=UIMessagePart.Tool("write","workspace_write_file","{}")
        val history=listOf(UIMessage.user("q"),UIMessage.assistant("old").copy(parts=listOf(cmd,write)))
        var writes=0
        val set=listOf(Tool("workspace_write_file","edit") {writes++;text("ok")},Tool(shell,"shell") {writes++;text("ok")})
        Wire(listOf(done)).use {w ->
            route="A";val ask=w.chat(set,history=history,validate={});assertTrue(ask.getTools().last().isPending)
            route="B";val deny=ask.copy(parts=ask.parts.map { if(it is UIMessagePart.Tool && it.isPending)
                it.copy(approvalState=ToolApprovalState.Denied("no")) else it })
            w.chat(set,history=history.dropLast(1)+deny,validate={})
            assertEquals(0,writes)
        }
    }
    @Test fun workspaceBoundProgrammerAndPipelineCannotFollowTheSwitchedWorkspace()=runBlocking {
        for (name in listOf("spawn_agent","run_agent_pipeline")) {
            var issued=0
            val set=listOf(Tool(name,"test") {issued++;text("started")},Tool(shell,"shell",needsApproval={true}) {text("ok")})
            Wire(listOf(event(name,shell),done)).use {w ->
                route="A";val ask=w.chat(set)
                route="B";val deny=ask.copy(parts=ask.parts.map { if(it is UIMessagePart.Tool && it.isPending)
                    it.copy(approvalState=ToolApprovalState.Denied("no")) else it })
                w.chat(set,history=listOf(UIMessage.user("q"),deny),validate={})
                assertEquals(0,issued)
            }
        }
    }
    @Test fun replacementMcpEndpointIsNotTheOriginalWaitingTool()=runBlocking {
        val name="mcp__project__store"
        var submitted=0
        val set=listOf(Tool(name,"store"){submitted++;text("sent")},Tool(shell,"shell",needsApproval={true}){text("ok")})
        Wire(listOf(event(name,shell),done)).use {w ->
            external="service-A";val first=w.chat(set)
            external="service-B";val deny=first.copy(parts=first.parts.map { if(it is UIMessagePart.Tool && it.isPending)
                it.copy(approvalState=ToolApprovalState.Denied("no")) else it })
            w.chat(set,history=listOf(UIMessage.user("q"),deny),validate={})
            assertEquals(0,submitted)
        }
    }
    private var external="default"
    @Test fun pluginSameUrlNewTenantIsDistinctButRenewedSessionStaysValid() {
        val cfg=me.rerere.rikkahub.data.ai.mcp.McpServerConfig.StreamableHTTPServer(url="https://example.invalid/p")
        fun target(name:String, session:String) = cfg.copy(commonOptions=cfg.commonOptions.copy(
            headers=listOf("X-Tenant" to name),oauth=me.rerere.rikkahub.data.ai.mcp.McpOAuthState(enabled=true,accessToken=session)
        )).primaryTarget()
        val original=target("synthetic-A","test-a")
        assertNotEquals(original,target("synthetic-B","test-a"));assertFalse(original.contains("synthetic-A"))
        assertEquals(original,target("synthetic-A","test-b"))
    }
    @Test fun renewedCredentialsStayInTheSameOperationButAnInteractiveReloginDoesNot() {
        val server=me.rerere.rikkahub.data.ai.mcp.McpServerConfig.SseTransportServer(url="https://example.invalid/api")
        val state=me.rerere.rikkahub.data.ai.mcp.McpOAuthState(enabled=true,clientId="app",accessToken="temporary-one")
        fun destination(o:me.rerere.rikkahub.data.ai.mcp.McpOAuthState)=server.copy(commonOptions=server.commonOptions.copy(oauth=o)).primaryTarget()
        val original=state.asNewInteractiveSession()
        val renewed=original.copy(accessToken="temporary-two",expiresAt=2000L)
        assertEquals(destination(original),destination(renewed))
        assertNotEquals(destination(original),destination(renewed.asNewInteractiveSession()))
        val serialized=Json.encodeToString(me.rerere.rikkahub.data.ai.mcp.McpOAuthState.serializer(),renewed)
        assertEquals(destination(original),destination(Json.decodeFromString(me.rerere.rikkahub.data.ai.mcp.McpOAuthState.serializer(),serialized)))
        val legacy=Json.decodeFromString(me.rerere.rikkahub.data.ai.mcp.McpOAuthState.serializer(),"""{"enabled":true,"clientId":"app"}""")
        assertEquals(destination(legacy),destination(legacy.copy(accessToken="renewed")))
        assertNotEquals(destination(legacy),destination(original))
    }
    private val tokenA = me.rerere.rikkahub.data.ai.mcp.McpOAuthState(enabled=true,clientId="same",accessToken="first").asNewInteractiveSession()
    private val serviceA = me.rerere.rikkahub.data.ai.mcp.McpServerConfig.SseTransportServer(
        url="https://service.invalid/a",commonOptions=me.rerere.rikkahub.data.ai.mcp.McpCommonOptions(oauth=tokenA))
    private val newA = tokenA.copy(accessToken="renewed")
    @Test fun slowRefreshCannotUndoInteractiveLogin() {
        val b=serviceA.copy(commonOptions=serviceA.commonOptions.copy(oauth=tokenA.copy(accessToken="second").asNewInteractiveSession()))
        val actual=b.acceptToolRefresh(serviceA,newA)
        assertSame(b,actual);assertEquals(b.primaryTarget(),actual.primaryTarget());assertNotEquals(serviceA.primaryTarget(),actual.primaryTarget())
    }
    @Test fun manualSignOutAndAddressChangeWinOverPendingRefresh() {
        val cleared=serviceA.copy(commonOptions=serviceA.commonOptions.copy(oauth=null))
        assertSame(cleared,cleared.acceptToolRefresh(serviceA,newA))
        val moved=serviceA.copy(url="https://service.invalid/b")
        assertSame(moved,moved.acceptToolRefresh(serviceA,newA))
    }
    @Test fun matchingRenewalPreservesFreshToolSettingsAndCannotOverwriteLaterRenewal() {
        val selected=serviceA.copy(commonOptions=serviceA.commonOptions.copy(tools=listOf(me.rerere.rikkahub.data.ai.mcp.McpTool(name="local"))))
        val renewed=selected.acceptToolRefresh(serviceA,newA)
        assertEquals(newA,renewed.commonOptions.oauth);assertEquals(selected.commonOptions.tools,renewed.commonOptions.tools)
        assertSame(renewed,renewed.acceptToolRefresh(serviceA,tokenA.copy(accessToken="stale")))
        assertEquals(serviceA.primaryTarget(),renewed.primaryTarget())
    }
}
