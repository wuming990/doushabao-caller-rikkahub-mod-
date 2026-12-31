package me.rerere.rikkahub.data.acp

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.util.concurrent.CopyOnWriteArrayList

private class FakeGoogle : AcpHost {
    val requests=CopyOnWriteArrayList<JsonObject>()
    var onPrompt: ((JsonObject) -> Unit)? = null
    var modeOptions=""
    var breakOnce=false
    var lengthOnce=false
    var wait=false
    var noAuth=false
    var account:me.rerere.rikkahub.data.ai.account.GoogleStamp?=null
    var usageFailure=false
    var failureText = "weekly usage limit reached"
    val opened=mutableListOf<String?>()
    override fun stamp()=account
    override fun openFor(project:String,selected:me.rerere.rikkahub.data.ai.account.GoogleStamp?):AcpChild {
        opened.add(selected?.id);return open(project)
    }
    override suspend fun exhausted(selected:me.rerere.rikkahub.data.ai.account.GoogleStamp) {
        if(account==selected)account=me.rerere.rikkahub.data.ai.account.GoogleStamp("B",2)
    }
    var closed=0
    override val attachmentRoots=emptyList<File>()
    override fun open(project:String):AcpChild {
        val lines=PipedInputStream(65536);val reply=PipedOutputStream(lines)
        val writes=object:ByteArrayOutputStream() {
            override fun flush() {
                val payload=toString("UTF-8"); if (!payload.endsWith("\n"))return
                reset()
                val req=Json.parseToJsonElement(payload).jsonObject;requests.add(req)
                val id=req["id"] ?: return
                val method=req.str("method")
                val session=req.obj("params")?.str("sessionId") ?: "sid"
                fun send(s:String) {reply.write((s+"\n").toByteArray());reply.flush()}
                val cfg="""{"sessionId":"$session","configOptions":[{"id":"model","currentValue":"one","options":[{"value":"one","name":"model"},{"value":"two","name":"model"}]},{"id":"thought_level","currentValue":"low","options":[{"value":"low","name":"Low"},{"value":"max","name":"Max"}]}]}"""
                if (noAuth && method=="session/new") {send("""{"id":$id,"jsonrpc":"2.0","error":{"code":-32000,"message":"secret"}}""");return}
                if (usageFailure && method=="session/prompt") {
                    usageFailure=false
                    send("""{"id":$id,"jsonrpc":"2.0","error":{"code":-32001,"message":"$failureText"}}""");return
                }
                val body=when(method) {
                    "initialize" -> """{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}},"mcpCapabilities":{"http":true}}}"""
                    "session/new","session/resume" -> if (modeOptions.isEmpty()) cfg else cfg.replace("[{\"id", "[$modeOptions,{\"id")
                    "session/set_config_option" -> cfg.replace("\"currentValue\":\"one\"","\"currentValue\":\"two\"").replace("\"currentValue\":\"low\"","\"currentValue\":\"max\"")
                    "session/prompt" -> {
                        onPrompt?.invoke(requests.last { it.str("method") in setOf("session/new","session/resume") }.obj("params")!!)
                        for((s,t) in listOf("wrong" to "错",session to "你",session to "好")) send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$t"}}}}""")
                        if(wait)return
                        """{"stopReason":"end_turn","usage":{"inputTokens":14,"outputTokens":6,"totalTokens":20}}"""
                    }
                    else -> "{}"
                }
                if(method=="session/prompt" && lengthOnce) {
                    lengthOnce=false;send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"max_tokens"}}""");return
                }
                if(method=="session/prompt" && breakOnce) {breakOnce=false;reply.close();return}
                send("""{"jsonrpc":"2.0","id":$id,"result":$body}""")
            }
        }
        return AcpChild(object : Process() {
            private var live=true
            override fun getOutputStream()=writes
            override fun getInputStream()=lines
            override fun getErrorStream()=ByteArrayInputStream(byteArrayOf())
            override fun waitFor()=0
            override fun exitValue():Int = if(live)throw IllegalThreadStateException() else 0
            override fun destroy() {live=false;reply.close()}
        }) {closed++}
    }
}
class AcpConnectionTest {
    // Same test-only Android context as CodexAgentGenerationTest. The JVM mockable android.jar
    // strips final and otherwise returns null, so the real interrupted-reply path needs text stubs.
    @Suppress("OVERRIDING_FINAL_MEMBER")
    private class RetryContext : android.content.ContextWrapper(null) {
        override fun getString(resId: Int): String = "Synthetic retry status"
        override fun getString(resId: Int, vararg formatArgs: Any?): String = "Synthetic retry status"
    }

    private val setting=ProviderSetting.AntigravityAcp()
    private fun input(s:String)=UIMessage(role=MessageRole.USER,parts=listOf(UIMessagePart.Text(s)))
    private val params=TextGenerationParams(model=Model(modelId="two"),reasoningLevel=ReasoningLevel.MAX,sessionId="chat-1")
    @Test fun minutesAndConcurrencyLimitsNeverSelectB() = runBlocking {
        for (text in listOf("Quota exceeded for this model. Resets in 10 seconds. Limit: 60 requests per minute.",
            "Weekly limit exceeded. Refreshes in 5 minutes; actually rate limited.",
            "Per-minute model request limit exceeded", "Model quota exceeded: 60 requests in 1 minute",
            "Model quota exceeded: 60 requests in the last minute; retry in 2 seconds", "Model request limit exceeded: QPS",
            "Model limit exceeded: request too large", "per second request limit exceeded for this model")) {
            val host=FakeGoogle().apply {account=me.rerere.rikkahub.data.ai.account.GoogleStamp("A",1);usageFailure=true;failureText=text}
            val service=AntigravityAcpProvider(host)
            assertTrue(runCatching {service.streamText(setting,listOf(input("test")),params).toList()}.exceptionOrNull() is AcpFailure)
            assertEquals(text,"A",host.account?.id);assertEquals(listOf("A"),host.opened)
        }
    }
    @Test fun acpConnectionChecksNeverAdvanceTheChatLogin()=runBlocking {
        val host=FakeGoogle().apply {account=me.rerere.rikkahub.data.ai.account.GoogleStamp("A",1)}
        val service=AntigravityAcpProvider(host)
        val probe=setting.copy(connectionProbe=true)
        for (i in 0..2) {
            host.usageFailure=true
            val result=runCatching {
                if(i==1) service.streamText(probe,listOf(input("hello")),params).toList()
                else service.generateText(probe,listOf(input("hello")),if (i==0)params else params.copy(tools=listOf(
                    Tool(name="get_current_time",description="fixture",execute={emptyList()}))))
            }
            assertTrue(result.exceptionOrNull() is AcpFailure);assertEquals("A",host.account?.id)
        }
        assertEquals(listOf("A","A","A"),host.opened)
    }
    @Test fun nextAcpAttemptMayUseBWithoutResumingA() = runBlocking {
        val host=FakeGoogle().apply {account=me.rerere.rikkahub.data.ai.account.GoogleStamp("A",1);usageFailure=true}
        val service=AntigravityAcpProvider(host)
        val ask=params.copy(tools=AcpGrant(emptyList(),{it.output},{_,_->false}))
        suspend fun send()=service.streamText(setting,listOf(input("hello")),ask).toList()
        assertTrue(runCatching{send()}.exceptionOrNull() is AcpFailure)
        assertTrue(send().any {it is StreamChunk.Finish});assertEquals(listOf("A","B"),host.opened)
        assertTrue(host.requests.none {it.str("method")=="session/resume"})
    }
    @Test fun fullChatMcpReturnsOutputOnceAndKeepsUserFile() = runChat(false,false)
    @Test fun retryAfterPublicationKeepsFileCardAndExecutesOnlyOnce() = runChat(true,false)
    @Test fun childReceivesOnlyExplicitTools() = runChat(false,true)
    @Test fun lengthAlwaysContinuesEvenWhenRegenerateWasSelected() = runChat(true,false,true)
    private fun runChat(interrupt:Boolean,child:Boolean,length:Boolean=false) = runBlocking {
        val host=FakeGoogle()
        val model=params.model.copy(abilities=listOf(ModelAbility.TOOL,ModelAbility.REASONING),contextLength=80000)
        val cfg=setting.copy(enabled=true,models=listOf(model))
        val u=sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply {isAccessible=true}.get(null) as sun.misc.Unsafe
        val manager=(u.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
            ProviderManager::class.java.getDeclaredField("providers").apply {isAccessible=true}.set(this,mutableMapOf<String,Provider<*>>())
            registerProvider("antigravity_acp",AntigravityAcpProvider(host))
        }
        val loop=me.rerere.rikkahub.data.ai.GenerationLoop(RetryContext(),manager,Json)
        var calls=0;var batches=0
        val doc=UIMessagePart.Document("file:///local/not-forwarded.zip","only-user.zip")
        val tool=Tool(if (child) "workspace_read_file" else "workspace_publish_file","test") {
            calls++
            if(child) listOf(UIMessagePart.Text("delivered-to-user")) else listOf(doc,UIMessagePart.Text("delivered-to-user"))
        }
        host.onPrompt={ setup ->
            val descriptor=setup.rows("mcpServers").single().also { check(it.str("name")=="doushabao") }
            val http=java.net.URI(descriptor.str("url")!!).toURL().openConnection() as java.net.HttpURLConnection
            try {
                http.readTimeout=6000;http.connectTimeout=3000;http.doOutput=true
                http.setRequestProperty("Authorization",descriptor.rows("headers").single().str("value"))
                http.setRequestProperty("Content-Type","application/json")
                http.outputStream.use {it.write("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"${tool.name}","arguments":{}}}""".toByteArray())}
                val receipt=http.inputStream.bufferedReader().use {it.readText()}
                assertTrue(receipt.contains("delivered-to-user"));assertFalse(receipt.contains("only-user.zip"))
            } finally {http.disconnect()}
        }
        host.breakOnce=interrupt && !length
        host.lengthOnce=length
        val rows=withTimeout(16000) {loop.generateText(
            settings=me.rerere.rikkahub.data.datastore.Settings(providers=listOf(cfg),networkSetting=me.rerere.rikkahub.data.datastore.NetworkSetting(enableAutoRetry=false)),
            model=model,messages=listOf(input("deliver")),tools=listOf(tool),useReplyBriefs=!child,conversationId=if(child)null else kotlin.uuid.Uuid.random(),
            onAgentStepEnd=if(child) {_,_,_,_,_->} else null,
            truncationAutoResumeMax=if(interrupt)1 else 0,resumeStrategy=me.rerere.rikkahub.data.datastore.ResumeStrategy.REGENERATE,
            assistant=me.rerere.rikkahub.data.model.Assistant(streamOutput=true,reasoningLevel=ReasoningLevel.MAX),
            onExecutedBatch={batches++;assertTrue(it.single().isExecuted)},
        ).toList()}
        val result=(rows.last() as me.rerere.rikkahub.data.ai.GenerationChunk.Messages).messages.last()
        assertEquals(1,calls);assertEquals(1,batches)
        if(child)assertEquals(UIMessagePart.Text("delivered-to-user"),result.getTools().single().output.first())
        else assertEquals(doc,result.getTools().single().output.first())
        val body=result.parts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text}
        if(length) assertEquals("你好你好",body) else assertEquals("你好",body)
        assertEquals(if(interrupt)2 else 1,host.closed)
        if (interrupt) {
            val last=host.requests.last { it.str("method")=="session/prompt" }.obj("params")!!.rows("prompt").last().str("text")!!
            if(length) assertEquals("继续",last)
            else assertTrue("必须重写整段而非仅续写后半句",last.contains("重新生成"))
        }
    }
    @Test fun compressionWithToolsInParamsCantGetALiveEndpoint()=runBlocking {
        val host=FakeGoogle();val provider=AntigravityAcpProvider(host)
        val t=Tool("workspace_shell","not allowed") {error("should not run")}
        provider.generateText(setting,listOf(input("summarize")),params.copy(tools=listOf(t)))
        assertTrue(host.requests.first{it.str("method")=="session/new"}.obj("params")!!.rows("mcpServers").isEmpty())
    }
    @Test fun nonDefaultPermissionModeDoesNotSilentlySendPrompt()=runBlocking {
        val host=FakeGoogle().apply {modeOptions="""{"id":"mode","currentValue":"bypass","options":[{"value":"bypass","name":"No review"}]}"""}
        val provider=AntigravityAcpProvider(host)
        val problem=runCatching {provider.generateText(setting,listOf(input("query")),params.copy(model=Model(modelId="one"),reasoningLevel=ReasoningLevel.AUTO))}.exceptionOrNull()
        assertTrue(problem?.message?.contains("审批")==true);assertFalse(host.requests.any {it.str("method")=="session/prompt"})
    }
    @Test fun changingModelsCannotEraseExistingPermissionMode()=runBlocking {
        val host=FakeGoogle().apply {modeOptions="""{"id":"mode","currentValue":"bypass","options":[{"value":"bypass","name":"No review"}]}"""}
        val provider=AntigravityAcpProvider(host)
        val problem=runCatching {provider.generateText(setting,listOf(input("query")),params)}.exceptionOrNull()
        assertTrue(problem?.message?.contains("审批")==true);assertFalse(host.requests.any {it.str("method")=="session/prompt"})
    }
    @Test fun readFreshAfterReconnectingAndWriting()=runBlocking {
        var n=0
        val tool=Tool("workspace_read_file","read"){listOf(UIMessagePart.Text("result-${++n}"))}
        val work=AcpWork();val bridge=AcpTools("chat",listOf(tool),emptyList(),work)
        fun request(i:Int)=Json.parseToJsonElement("""{"jsonrpc":"2.0","id":$i,"method":"tools/call","params":{"name":"workspace_read_file","arguments":{"path":"test"}}}""").jsonObject
        try {bridge.handle(request(1));work.nextAttempt();assertTrue(bridge.handle(request(2)).toString().contains("result-2"))}
        finally { bridge.stop() }
    }
    @Test fun publicationIgnoresPathWhitespaceOnRetry()=runBlocking {
        var n=0
        val tool=Tool("workspace_publish_file","deliver"){n++;listOf(UIMessagePart.Text("file"))}
        val work=AcpWork();val bridge=AcpTools("chat",listOf(tool),emptyList(),work)
        fun call(id:Int,path:String)=Json.parseToJsonElement("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"workspace_publish_file","arguments":{"path":"$path"}}}""").jsonObject
        try {bridge.handle(call(1,"/workspace/test.apk"));work.nextAttempt();bridge.handle(call(2,"/workspace/test.apk "));assertEquals(1,n)}finally{bridge.stop()}
    }
    @Test fun freshWaitCanReportFinishedAfterRetry()=runBlocking {
        for(name in listOf("wait_agents","workspace_shell_output")) {
            var n=0;val tool=Tool(name,"check"){listOf(UIMessagePart.Text(if(++n==1)"running" else "finished"))}
            val w=AcpWork();val bridge=AcpTools("chat",listOf(tool),emptyList(),w)
            fun query(id:Int)=Json.parseToJsonElement("""{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$name","arguments":{}}}""").jsonObject
            try{bridge.handle(query(1));w.nextAttempt();assertTrue(bridge.handle(query(2)).toString().contains("finished"))}finally{bridge.stop()}
        }
    }
    @Test fun distinctChatsWithEqualHashCanRunTogether()=runBlocking {
        assertEquals("Aa".hashCode(),"BB".hashCode())
        val first=AcpSessions.lock("Aa");val other=AcpSessions.lock("BB")
        assertTrue(first.tryLock());try {assertTrue(other.tryLock());other.unlock()}finally{first.unlock()}
    }
    @Test fun catalogDoesNotGenerateAndTwoTurnsDoNotRepeatHistory() = runBlocking {
        val host=FakeGoogle();val provider=AntigravityAcpProvider(host)
        assertEquals(2,provider.listModels(setting).size);assertFalse(host.requests.any{it.str("method")=="session/prompt"})
        val one=input("hello");val first=provider.generateText(setting,listOf(one),params)
        assertEquals("你好",first.message.toText());assertEquals(20,first.usage?.totalTokens)
        val two=input("second");val second=provider.generateText(setting,listOf(one,first.message,two),params.copy())
        assertEquals("你好",second.message.toText());assertTrue(host.requests.any{it.str("method")=="session/resume"})
        val prompt=host.requests.last { it.str("method")=="session/prompt" }.toString()
        assertTrue(prompt.contains("second"));assertFalse(prompt.contains("hello"));assertEquals(3,host.closed)
        provider.generateText(setting,listOf(input("摘要"),first.message,two),params.copy())
        val changed=host.requests.last { it.str("method")=="session/prompt" }.toString()
        assertTrue(changed.contains("摘要"));assertFalse(changed.contains("hello"))
    }
    @Test fun authenticationFailureNeverFallsBackOrLeaksRawError() = runBlocking {
        val host=FakeGoogle().apply {noAuth=true}; val provider=AntigravityAcpProvider(host)
        val e=runCatching { provider.listModels(setting) }.exceptionOrNull()
        assertTrue(e?.message?.contains("登录")==true);assertFalse(e!!.message!!.contains("secret"));assertEquals(1,host.closed)
    }
    @Test fun stoppingMidStreamClosesChildAndDoesNotRestart() = runBlocking {
        val host=FakeGoogle().apply {wait=true}; val provider=AntigravityAcpProvider(host)
        withTimeout(5000) {provider.streamText(setting,listOf(input("cancel")),params).first {it is StreamChunk.TextDelta}}
        assertEquals(1,host.closed);assertEquals(1,host.requests.count { it.str("method")=="session/prompt" })
    }
}
