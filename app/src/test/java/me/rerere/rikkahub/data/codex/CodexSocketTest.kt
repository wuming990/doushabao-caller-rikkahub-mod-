package me.rerere.rikkahub.data.codex

import java.io.IOException
import android.content.ContextWrapper
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import kotlinx.coroutines.flow.toList
import sun.misc.Unsafe
import kotlin.uuid.Uuid
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.AppScope
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test

// Network terminates at a deterministic WebSocket/POST boundary. Actual provider, account
// selection, credential tag, decoder, upload wrapper, cache receipts and cancellation run as shipped.
class CodexSocketTest {
    internal enum class Step { OK, TOOL, OLD_LIMIT, REFRESH_WHILE_ACTIVE, MANUAL, HOLD_OPEN, NESTED, FAIL_USAGE, FULL_LIMIT, EXPIRED, THROTTLED_HANDSHAKE, REJECT_OUTPUT, REFUSED_WS, ERROR_WITH_USAGE, SOCKET_ERROR, DENIED, RATE, BUSY, GONE, PARTIAL, UNKNOWN, STOP, INTERRUPTED, UPGRADE, CLOSED, INVALID, ERROR_AFTER_TEXT }
    internal class Endpoint(
        val sequence: List<Step>, val cache: Boolean,
        val clock: kotlinx.coroutines.test.TestCoroutineScheduler? = null,
        private val reply: ((Int) -> List<String>?)? = null,
    ) {
        val app=AppScope().apply {
            val field=AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }.apply { isAccessible=true }
            (field.get(this) as CoroutineScope).cancel()
            field.set(this,CoroutineScope(SupervisorJob()+Dispatchers.IO))
        }
        val step=AtomicInteger()
        val sent=CopyOnWriteArrayList<JsonObject>()
        val handshakes=CopyOnWriteArrayList<Request>()
        val posts=CopyOnWriteArrayList<Request>()
        val sockets=CopyOnWriteArrayList<Fake>()
        val started=CompletableDeferred<Unit>()
        val http=OkHttpClient.Builder().dns { throw UnknownHostException("offline") }.addInterceptor { chain ->
            val r=chain.request()
            if (r.url.encodedPath.endsWith("/wham/usage") || r.url.encodedPath.endsWith("/token")) {
                val json=if (r.url.encodedPath.endsWith("/token")) """{"access_token":"changed","expires_in":3600}"""
                    else """{"rate_limit":{"primary_window":{"used_percent":20,"limit_window_seconds":18000,"reset_at":4102444800},"secondary_window":{"used_percent":10,"limit_window_seconds":604800,"reset_at":4102444800}}}"""
                return@addInterceptor Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("fake").body(json.toResponseBody()).build()
            }
            check(r.method=="POST" && r.url.encodedPath.endsWith("/responses"))
            posts+=r
            val s="data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"fallback\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).code(200).message("fixture").header("Content-Type","text/event-stream").body(s.toResponseBody()).build()
        }.build()
        val store=object:CodexAccountPersistence {
            var state=CodexAccountState(accounts=listOf("a","b","c").map { id -> CodexAccount(id=id,name=id,chatgptAccountId="group-$id",accessToken="synthetic-$id",refreshToken="test-$id",expiresAt=Long.MAX_VALUE) })
            override fun read()=state
            override fun write(state: CodexAccountState){this.state=state}
        }
        val repo=CodexAccountRepository(store,http,Json).apply { cacheRoute.setEnabled(cache) }
        val provider=CodexProvider(http,repo,Json,app)
        val model=Model(modelId="test",abilities=listOf(ModelAbility.TOOL))
        val prefs=ProviderSetting.Codex(incrementalTransfer=true)
        val intro=UIMessage.user("hello")
        val first=listOf(intro)
        val next=first+UIMessage.assistant("yes")+UIMessage.user("more")
        val afterTool=first+UIMessage(role=me.rerere.ai.core.MessageRole.ASSISTANT,parts=listOf(
            UIMessagePart.Tool("x","read","{}",listOf(UIMessagePart.Text("data")))))
        val opts=TextGenerationParams(model=model,sessionId="same")
        val socketPool=CodexSockets(app, clock?.let { kotlinx.coroutines.test.StandardTestDispatcher(it) } ?: Dispatchers.IO) { _,r,l ->
            val socket=Fake(r,l);handshakes+=r;sockets+=socket
            val outcome=sequence.getOrNull(step.get())
            if(outcome==Step.HOLD_OPEN){started.complete(Unit)} else if(outcome==Step.THROTTLED_HANDSHAKE || outcome==Step.REFUSED_WS){
                step.incrementAndGet();l.onFailure(socket,IOException("failed"),Response.Builder().request(r)
                    .protocol(Protocol.HTTP_1_1).code(if(outcome==Step.REFUSED_WS) 403 else 429).message("upgrade")
                    .header("x-codex-primary-used-percent","15").body("".toResponseBody()).build())
            } else if(outcome==Step.UPGRADE){step.incrementAndGet();l.onFailure(socket,IOException("upgrade refused"),null)}
            else l.onOpen(socket,Response.Builder().protocol(Protocol.HTTP_1_1).message("connected").code(101)
                .request(r).header("x-codex-turn-state","turn-for-test").body("".toResponseBody()).build())
            socket
        }
        init {
            // Set just the WebSocket dialer, not the provider's serialization or HTTP flow.
            val field=CodexProvider::class.java.getDeclaredField("traffic\$delegate").apply { isAccessible=true }
            field.set(provider,lazyOf(CodexTrafficHub(http,repo,app,socketPool)))
        }
        inner class Fake(private val r: Request, val listener: WebSocketListener): WebSocket {
            @Volatile var canceled=false
            override fun request()=r
            override fun queueSize()=0L
            override fun close(code:Int,reason:String?):Boolean { cancel();return true }
            override fun cancel(){ canceled=true }
            override fun send(bytes:ByteString)=error("text frames required")
            fun event(data:String)=listener.onMessage(this,data)
            fun text()=event("""{"type":"response.output_text.delta","item_id":"m","delta":"yes"}""")
            override fun send(text:String):Boolean {
                if(canceled)return false
                val index=step.getAndIncrement();val action=sequence.getOrNull(index) ?: Step.OK
                if(action==Step.CLOSED)return false
                sent+=Json.parseToJsonElement(text).jsonObject
                started.complete(Unit)
                reply?.invoke(index)?.let { frames -> frames.forEach(::event); return true }
                when(action){
                    Step.NESTED -> event("""{"type":"error","status":401,"error":{"item":{"type":"function_call","call_id":"id0","arguments":"{}"}}}""")
                    Step.FAIL_USAGE -> event("""{"type":"response.failed","status":503,"response":{"usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":76}},"error":{"message":"busy"}}}""")
                    Step.REFRESH_WHILE_ACTIVE,Step.MANUAL -> {
                        if(action==Step.REFRESH_WHILE_ACTIVE)runBlocking { repo.refreshToken("a") }
                        event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":100,"window_minutes":300,"reset_at":4102444800}}}""")
                        if(action==Step.MANUAL)runBlocking { repo.refreshAccount("a") }
                        event("""{"type":"error","status":429,"error":{"message":"exhausted"}}""")
                    }
                    Step.OLD_LIMIT -> {
                        event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":100,"window_minutes":300,"reset_at":1234}}}""")
                        event("""{"type":"error","status":429,"error":{"message":"throttled"}}""")
                    }
                    Step.FULL_LIMIT -> {
                        event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":100,"window_minutes":300,"reset_at":4102444800}}}""")
                        event("""{"type":"error","status":429,"error":{"message":"exhausted"}}""")
                    }
                    Step.STOP -> Unit
                    Step.REJECT_OUTPUT -> event("""{"type":"error","error":{"code":"previous_response_not_found","message":"missing","output":[{"type":"function_call"}]}}""")
                    Step.SOCKET_ERROR -> event("""{"type":"error","status":400,"error":{"code":"websocket_connection_limit_reached","message":"connection expired"}}""")
                    Step.ERROR_WITH_USAGE -> event("""{"type":"error","status":401,"usage":{"input_tokens":122},"error":{"message":"error"}}""")
                    Step.EXPIRED -> event("""{"type":"error","status":401,"error":{"message":"expired"}}""")
                    Step.RATE -> event("""{"type":"error","status":429,"error":{"message":"rate"}}""")
                    Step.DENIED -> event("""{"type":"error","status":403,"error":{"message":"forbidden"}}""")
                    Step.BUSY -> event("""{"type":"error","status":503,"error":{"message":"busy"}}""")
                    Step.INVALID -> event("{bad")
                    Step.INTERRUPTED -> event("""{"type":"response.incomplete","response":{"status":"incomplete","id":"i","incomplete_details":{"reason":"max_output_tokens"}}}""")
                    Step.GONE,Step.ERROR_AFTER_TEXT -> {
                        if(action==Step.ERROR_AFTER_TEXT)text()
                        event("""{"type":"error","status":400,"error":{"code":"previous_response_not_found","message":"expired"}}""")
                    }
                    Step.PARTIAL,Step.UNKNOWN -> {
                        if(action==Step.PARTIAL)text()
                        listener.onFailure(this,IOException("lost after submit"),null)
                    }
                    else -> {
                        event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":12,"window_minutes":300,"reset_at":4102444800},"secondary":{"used_percent":30,"window_minutes":10080}}}""")
                        val output=if(action==Step.TOOL){
                            val callId = if (index==0) "x" else "x$index"
                            val tool="""{"type":"function_call","id":"f$index","call_id":"$callId","name":"read","arguments":"{}"}"""
                            event("""{"type":"response.output_item.added","item":$tool}""");event("""{"type":"response.output_item.done","item":$tool}""");tool
                        }else{ text();"""{"type":"message","role":"assistant","content":[{"type":"output_text","text":"yes"}]}""" }
                        event("""{"type":"response.completed","response":{"id":"resp$index","status":"completed","usage":{"input_tokens":100,"input_tokens_details":{"cached_tokens":76}},"output":[$output]}}""")
                    }
                };return true
            }
        }
        suspend fun run(messages:List<UIMessage> = first,p:TextGenerationParams=opts,s:ProviderSetting.Codex=prefs) = provider.generateText(s,messages,p)
        suspend fun rejected(messages:List<UIMessage> = first,p:TextGenerationParams=opts) {
            val e=runCatching { run(messages,p) }.exceptionOrNull();if(e is CancellationException)throw e
            assertNotNull(e)
        }
        fun full(n:Int){assertFalse(sent[n].containsKey("previous_response_id"))}
        fun close(){app.cancel();http.dispatcher.cancelAll();http.dispatcher.executorService.shutdown()}
    }
    private fun scenario(vararg actions: Step, cache:Boolean=true, body:suspend Endpoint.()->Unit):Unit=runBlocking {
        val e=Endpoint(actions.toList(),cache)
        try{ withTimeout(20_000){e.body()} }finally{ e.close() }
    }
    @Test fun sameChatUsesOneHandshakeAndOnlyNewQuestion()=scenario {
        assertEquals("yes",run().message.toText());assertEquals("yes",run(next).message.toText());assertEquals(1,handshakes.size)
        val h=handshakes.single();assertEquals("GET",h.method);assertEquals("Bearer synthetic-a",h.header("Authorization"));assertEquals("responses_websockets=2026-02-06",h.header("OpenAI-Beta"))
        assertEquals("same",sent[1].trafficText("prompt_cache_key"));assertEquals("resp0",sent[1].trafficText("previous_response_id"));assertEquals(1,sent[1]["input"]!!.jsonArray.size);assertTrue(posts.isEmpty())
    }
    @Test fun matchedToolOnlySendsResult()=scenario(Step.TOOL){
        val tool=run().message.getTools().single();assertEquals("x",tool.toolCallId);run(afterTool)
        val item=sent[1]["input"]!!.jsonArray.single().jsonObject;assertEquals("function_call_output",item.trafficText("type"));assertEquals("data",item.trafficText("output"))
    }
    @Test fun ordinaryPoolStillRotatesAndUploadsFullOnNextLogin()=scenario(cache=false){
        run();run(next);full(1);assertEquals(listOf("group-a","group-b"),handshakes.map{it.header("ChatGPT-Account-ID")});assertTrue(sockets.first().canceled)
    }
    @Test fun editedHistoryStartsClean()=scenario {run();run(listOf(UIMessage.user("edited"))+next.drop(1));full(1);assertEquals(2,handshakes.size)}
    @Test fun newConversationStartsClean()=scenario{run();run(next,opts.copy(sessionId="new"));full(1);assertEquals(2,handshakes.size)}
    @Test fun twoDiscussionLanesDoNotBorrowState()=scenario {
        run(s=prefs.copy().apply { transferLane="member 1" });run(next,s=prefs.copy().apply { transferLane="member 2" });full(1);assertEquals(2,sockets.size)
    }
    @Test fun staleIdRepostsFullOnceWithoutSwitching()=scenario(Step.OK,Step.GONE){
        run();assertEquals("fallback",run(next).message.toText());assertEquals(1,posts.size);assertEquals(2,sent.size)
        assertEquals("group-a",posts.single().header("ChatGPT-Account-ID"));val b=Buffer().also{posts.single().body!!.writeTo(it)}.readUtf8()
        assertTrue(b.contains("hello")&&b.contains("more"));assertFalse(b.contains("previous_response_id"))
    }
    @Test fun handshakeFailureUsesPostAndRemembers()=scenario(Step.UPGRADE){
        run();run(next);assertTrue(sent.isEmpty());assertEquals(2,posts.size);assertEquals(1,handshakes.size)
    }
    @Test fun unsentFrameMayFallback()=scenario(Step.CLOSED){run();assertTrue(sent.isEmpty());assertEquals(1,posts.size)}
    @Test fun droppedFrameDoesNotRepost()=scenario(Step.UNKNOWN){rejected();assertTrue(posts.isEmpty());assertEquals(1,sent.size)}
    @Test fun noInternalReplayAfterPartialReply()=scenario(Step.PARTIAL){rejected();assertTrue(posts.isEmpty());assertEquals(1,sent.size)}
    @Test fun refusalCannotResubmit()=scenario(Step.DENIED){rejected();assertTrue(posts.isEmpty());assertEquals(1,sent.size)}
    @Test fun busyAndThrottledDoNotReplay()=scenario(Step.BUSY,Step.RATE){repeat(2){rejected()};assertTrue(posts.isEmpty());assertEquals(2,sent.size)}
    @Test fun droppedIdAfterTextIsNotRetried()=scenario(Step.OK,Step.ERROR_AFTER_TEXT){run();rejected(next);assertTrue(posts.isEmpty());assertEquals(2,sent.size)}
    @Test fun malformedReplyIsNotReplayed()=scenario(Step.INVALID){rejected();assertTrue(posts.isEmpty());assertEquals(1,sent.size)}
    @Test fun stopBeforeSendingCountsNoChildRequest()=scenario(Step.HOLD_OPEN){
        val meter=CodexAgentCache("pending")
        coroutineScope { val task=launch{run(p=opts.withCodexAgentCache(meter))};started.await();task.cancelAndJoin() }
        assertEquals(0L,meter.snapshot().sent);assertTrue(posts.isEmpty());assertTrue(sent.isEmpty())
    }
    @Test fun numericFailureKeepsUsage()=scenario(Step.FAIL_USAGE){
        val meter=CodexAgentCache("bad");rejected(p=opts.withCodexAgentCache(meter));assertEquals(AgentCacheCoverage(100,76,1,1),meter.snapshot())
    }
    @Test fun lateAccountLimitBelongsToFinishedLogin()=scenario {
        run();sockets.single().event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":100,"window_minutes":300,"reset_at":4102444800}}}""")
        run(next);assertEquals("group-b",handshakes.last().header("ChatGPT-Account-ID"));full(1)
    }
    @Test fun childFullWindowThen429RetainsTimeBoundPreference()=scenario(Step.FULL_LIMIT,cache=false){
        val meter=CodexAgentCache("quota");rejected(p=opts.withCodexAgentCache(meter));withTimeout(5000){while(repo.accounts.value.first().usage==null)delay(5)}
        withTimeout(5000){while(app.coroutineContext[Job]!!.children.any())delay(5)}
        assertEquals(repo.accounts.value.first().agentAffinityFingerprint(),meter.accountPin.read())
    }
    @Test fun userChangingCustomTurnHeaderBreaksContinuity()=scenario {
        run();run(next,opts.copy(customHeaders=listOf(CustomHeader("x-codex-turn-state","custom"))));full(1);assertEquals(2,handshakes.size)
    }
    @Test fun disconnectAfterSendOnlyFallbackOnNextIndependentRequest()=scenario(Step.UNKNOWN){
        rejected();assertTrue(posts.isEmpty());run(next);assertEquals(1,sent.size);assertEquals(1,posts.size)
    }
    @Test fun nestedCallIsNeverAnAuthenticationRetry()=scenario(Step.NESTED){rejected();assertTrue(posts.isEmpty())}
    @Test fun earlyStopCancelsOnlyActiveTransport()=scenario(Step.STOP){
        coroutineScope {val job=launch{run()};started.await();job.cancelAndJoin()};assertTrue(sockets.single().canceled);assertTrue(posts.isEmpty())
    }
    @Test fun onlyConfirmedCompletionCreatesAnchor()=scenario(Step.INTERRUPTED){run();run(next);full(1);assertEquals(2,handshakes.size)}
    @Test fun realQuotaAndCacheReceipts()=scenario {
        val meter=CodexAgentCache("child");val p=opts.withCodexAgentCache(meter);run(p=p);run(next,p)
        assertEquals(AgentCacheCoverage(200,152,2,2),meter.snapshot());assertEquals(1,handshakes.size)
        withTimeout(5000){while(repo.accounts.value.first().usage?.secondary?.usedPercent!=30.0)delay(5)}
        assertEquals(12.0,repo.accounts.value.first().usage!!.primary!!.usedPercent,0.0);assertNull(repo.accounts.value[1].usage)
    }
    @Test fun distinctChildrenAndMainUseSeparateConnections()=scenario {
        run(p=opts.withCodexAgentCache(CodexAgentCache("c1")));run(next,opts.withCodexAgentCache(CodexAgentCache("c2")));run(next)
        assertEquals(3,sockets.size);full(1);full(2)
    }
    @Test fun repliesDoNotShareSimultaneousConnection()=scenario(Step.STOP,Step.OK){
        coroutineScope {val job=launch{run()};started.await();assertEquals("yes",run(next).message.toText());job.cancelAndJoin()};assertEquals(2,sockets.size);full(1)
    }

    @Test fun actualLoopExecutesThreeSequentialToolsExactlyOnceAndThenStops() = scenario(Step.TOOL,Step.TOOL,Step.TOOL,Step.OK) {
        val memory=Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible=true }.get(null) as Unsafe
        val manager=(memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
            ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible=true }.set(this,mutableMapOf<String, Provider<*>>())
            registerProvider("codex",provider)
        }
        val executed=AtomicInteger()
        val tool=Tool(name="read",description="fixture",parameters={InputSchema.Obj(JsonObject(emptyMap()))},
            execute={listOf(UIMessagePart.Text("result-${executed.incrementAndGet()}"))})
        val settings=Settings(providers=listOf(prefs.copy(models=listOf(model),enabled=true)))
        val out=GenerationLoop(ContextWrapper(null),manager,Json).generateText(settings=settings,model=model,
            assistant=Assistant(), messages=first,tools=listOf(tool),conversationId=Uuid.random(),useReplyBriefs=true).toList()
        assertTrue(out.isNotEmpty());assertEquals(3,executed.get());assertEquals(4,sent.size)
        for(i in 1..3){
            assertEquals("resp${i-1}",sent[i].trafficText("previous_response_id"))
            assertEquals("result-$i",sent[i].getValue("input").jsonArray.single().jsonObject.trafficText("output"))
        }
    }
    @Test fun closedIdleLinkDoesNotReuseItsId()=scenario {
        run();val s=sockets.single();s.listener.onClosed(s,1000,"fixture");run(next);full(1);assertEquals(2,sockets.size)
    }
    @Test fun disabledLoginCannotReceiveNextStep()=scenario {
        run();repo.setEnabled("a",false);run(next);full(1);assertEquals("group-b",handshakes[1].header("ChatGPT-Account-ID"))
    }
    @Test fun bothEnabledFallbackIsCompressedButNotDuplicated()=scenario(Step.UPGRADE) {
        run(listOf(UIMessage.user("big".repeat(20000))),s=prefs.copy(uploadCompression=true));assertEquals("zstd",posts.single().header("Content-Encoding"));assertTrue(sent.isEmpty())
    }
    @Test fun manualStartAfterFirstReplyMustUseAnotherSocket()=scenario {
        run();assertTrue(repo.cacheRoute.selectStart("c",listOf("a","b","c")){true});run(next);full(1);assertEquals("group-c",handshakes[1].header("ChatGPT-Account-ID"))
    }
    @Test fun rapidReuseDoesNotLetOldIdleTimerCloseNewLease() = scenario {
        var list=first
        repeat(101) { i ->
            run(list)
            if (i>0) assertEquals("step $i", "resp${i-1}",sent[i].trafficText("previous_response_id"))
            list=list+UIMessage.assistant("yes")+UIMessage.user("more $i")
        }
        assertEquals(1,sockets.size); assertTrue(posts.isEmpty())
    }
    @Test fun errorWithOutputEvidenceNeverReplays()=scenario(Step.OK,Step.REJECT_OUTPUT){run();rejected(next);assertTrue(posts.isEmpty())}
    @Test fun errorCarryingUsageIsNotAnUnsentHandshake()=scenario(Step.ERROR_WITH_USAGE){rejected();assertTrue(posts.isEmpty())}
    @Test fun unsupportedWsHandshakeDoesNotStrandOrdinaryChat()=scenario(Step.REFUSED_WS) {
        assertEquals("fallback",run().message.toText());assertTrue(sent.isEmpty());assertEquals(1,posts.size)
    }
    @Test fun rateLimitDuringUpgradeCanStillUseNormalFailureCounting()=scenario(Step.THROTTLED_HANDSHAKE,Step.THROTTLED_HANDSHAKE,Step.THROTTLED_HANDSHAKE,Step.OK){
        repeat(3){rejected()};run();assertTrue(posts.isEmpty());assertEquals("group-b",handshakes.last().header("ChatGPT-Account-ID"))
    }
    @Test fun expiredSocketUsesNormalRequestInsteadOfRepeatingNextHandshake()=scenario(Step.SOCKET_ERROR) {
        assertEquals("fallback",run().message.toText());assertEquals(1,posts.size)
    }

    @Test fun refreshedLoginStillGetsOldConnectionLimit()=scenario {
        run();repo.refreshToken("a")
        sockets.single().event("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":100,"window_minutes":300,"reset_at":4102444800}}}""")
        run(next);assertEquals("group-b",handshakes.last().header("ChatGPT-Account-ID"));assertEquals(100.0,repo.accounts.value.first().usage!!.primary!!.usedPercent,0.0)
    }
    @Test fun refreshedLoginStillGetsInFlightLimit()=scenario(Step.REFRESH_WHILE_ACTIVE){
        rejected();run(next);assertEquals("group-b",handshakes.last().header("ChatGPT-Account-ID"))
    }
    @Test fun manualRefreshSupersedesPriorFullFrameOnBare429()=scenario(Step.MANUAL) {
        rejected();run(next);assertEquals(20.0,repo.accounts.value.first().usage!!.primary!!.usedPercent,0.0);assertEquals("group-a",handshakes.last().header("ChatGPT-Account-ID"))
    }
    @Test fun expiredWindowCannotTurnNewThrottleIntoKnownQuota()=scenario(Step.OLD_LIMIT,cache=false){
        val meter=CodexAgentCache("child-429");val p=opts.withCodexAgentCache(meter)
        rejected(p=p);run(next,p);assertEquals("group-b",handshakes.last().header("ChatGPT-Account-ID"))
    }
    @Test fun closingAnIdleSocketRemovesItsEntryRightAway() = scenario {
        run()
        val link = sockets.single()
        link.listener.onClosed(link,1000,"test")
        val field = CodexSockets::class.java.getDeclaredField("idle").apply { isAccessible=true }
        assertTrue((field.get(socketPool) as Map<*,*>).isEmpty())
        assertTrue(link.canceled)
        assertEquals(1,sent.size)
    }
    private fun idleBoundary(tool: Boolean, limit: Long) = runBlocking {
        val time = kotlinx.coroutines.test.TestCoroutineScheduler()
        val e = Endpoint(if (tool) listOf(Step.TOOL) else emptyList(), true, time)
        try {
            e.run()
            time.runCurrent()
            time.advanceTimeBy(limit - 1)
            time.runCurrent()
            assertFalse(e.sockets.single().canceled)
            assertEquals(1, e.sent.size)
            time.advanceTimeBy(1)
            time.runCurrent()
            assertTrue(e.sockets.single().canceled)
            assertEquals(1, e.sent.size)
            e.run(if (tool) e.afterTool else e.next)
            e.full(1)
            assertEquals(2, e.sockets.size)
        } finally { e.close() }
    }
    @Test fun normalReplyLivesFifteenMinutes() = idleBoundary(false, 900_000L)
    @Test fun pendingToolsIncludingQuestionsLiveThirtyMinutes() = idleBoundary(true, 1_800_000L)
    @Test fun toolResultBeforeDeadlineResetsToNormalReplyTime() = runBlocking {
        val time = kotlinx.coroutines.test.TestCoroutineScheduler()
        val e = Endpoint(listOf(Step.TOOL), true, time)
        try {
            e.run(); time.runCurrent(); time.advanceTimeBy(1_799_999L)
            e.run(e.afterTool); time.runCurrent(); time.advanceTimeBy(2);time.runCurrent()
            assertEquals("resp0", e.sent[1].trafficText("previous_response_id"))
            assertFalse(e.sockets.single().canceled)
            time.advanceTimeBy(899_998L);time.runCurrent()
            assertTrue(e.sockets.single().canceled)
        } finally { e.close() }
    }
    @Test fun lateErrorOnIdleLeaseReleasesItBeforeNextRequest()=scenario {
        run();val socket=sockets.single()
        socket.event("""{"type":"error","error":{"code":"closed"}}""")
        assertTrue(socket.canceled)
        run(next);full(1)
    }

    @Test fun queuedFailureOnTheSamePacketDoesNotWaitForLeasing()=runBlocking {
        val e = Endpoint(emptyList(),true) { listOf(
            """{"type":"response.output_text.delta","item_id":"m","delta":"yes"}""",
            """{"type":"response.completed","response":{"id":"a","output":[{"role":"assistant","type":"message","content":[{"type":"output_text","text":"yes"}]}]}}""",
            """{"type":"error","error":{"code":"closed"}}""",
        ) }
        try {
            assertEquals("yes", e.run().message.toText())
            assertTrue(e.sockets.single().canceled)
        } finally { e.close() }
    }

}
