package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.flowOn
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.ToolMonitor
import me.rerere.rikkahub.data.ai.prompts.RoundTableRole
import me.rerere.rikkahub.data.ai.prompts.buildRoundTableStageMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.roundTableText
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.model.Assistant
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okio.Buffer
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class GeminiWebBridgeTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val off = ProviderSetting.GeminiWeb(cookie = "__Secure-1PSID=unit-test; __Secure-1PSIDTS=unit-test")
    private val on = json.decodeFromJsonElement(ProviderSetting.GeminiWeb.serializer(), JsonObject(
        json.encodeToJsonElement(ProviderSetting.GeminiWeb.serializer(), off).jsonObject + ("enableWebTools" to JsonPrimitive(true))))
    private val model = Model(modelId="unit",displayName="Neon")
    private val read = Tool(name="lookup_file",description="locate unit fixture", parameters={ InputSchema.Obj(buildJsonObject {
        putJsonObject("path") { put("type", "string") }
    }, listOf("path")) }, execute={ error("provider must never execute directly") })
    private val picture = UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQVDIGAACuAGcVHqFfAAAAAElFTkSuQmCC")
    private fun row(n:Int, vararg pairs:Pair<Int,JsonElement>) = JsonArray(MutableList<JsonElement>(n){JsonNull}.apply { pairs.forEach{set(it.first,it.second)} })
    private fun frame(payload:JsonArray, action:String="StreamGenerate"):String {
        val text=JsonArray(listOf(buildJsonArray { add("wrb.fr");add(action);add(payload.toString()) })).toString()
        return "${text.length}\n$text\n"
    }
    private fun reply(body:String,state:Int=2,id:String="rc_1",cid:String="c_unit",rid:String="r_unit",
        save:String?="receipt",metadata:JsonElement=buildJsonArray { add(cid);add(rid) }):String {
        val candidate=row(9,0 to JsonPrimitive(id),1 to buildJsonArray{add(body)},8 to buildJsonArray{add(state)})
        val payload=row(26,1 to metadata,4 to JsonArray(listOf(candidate)),25 to JsonPrimitive(save))
        return frame(if (save==null) JsonArray(payload.take(5)) else payload)
    }
    private val catalog=frame(row(18,14 to JsonPrimitive(1000),15 to JsonArray(listOf(row(18,0 to JsonPrimitive("unit"),1 to JsonPrimitive("MODEL"),11 to JsonPrimitive("Neon"),17 to JsonPrimitive(3))))),"otAQ7b")
    private fun decode(req:Request):JsonArray {
        val data=Buffer().also{req.body!!.writeTo(it)}.readUtf8().substringAfter("&f.req=")
        return json.parseToJsonElement(json.parseToJsonElement(URLDecoder.decode(data,"UTF-8")).jsonArray[1].jsonPrimitive.content).jsonArray
    }
    private inner class Server(roots: List<java.io.File> = emptyList()) {
        val sent=mutableListOf<JsonArray>()
        val logins=mutableListOf<String>()
        val files=mutableListOf<Pair<String,ByteArray>>()
        var answer:(String)->String = { reply("known answer") }
        var status=200
        var failAfterTextAt = -1
        var receipt:String?=null
        var beforeReceipt:()->Unit = {}
        val client=OkHttpClient.Builder().dns { error("No network") }.addInterceptor { chain->
            val req=chain.request(); var code=200
            val text=when(req.url.encodedPath){
                "/app" -> """<html><script>window.data={"SNlM0e":"fake-at","cfb2h":"fake-bl","FdrFJe":"fake-sid"}</script></html>"""
                "/_/BardChatUi/data/batchexecute" -> ")]}'\n$catalog"
                "/upload" -> {
                    assertNull(req.header("Cookie"));assertNull(req.header("Authorization"));code=status
                    val part=(req.body as MultipartBody).parts.single().body
                    files.add(part.contentType().toString() to Buffer().also{part.writeTo(it)}.readByteArray());beforeReceipt();receipt ?: "/contrib_service/ttl_1d/item-${files.size}"
                }
                else -> { check(req.url.encodedPath.endsWith("/StreamGenerate")); logins.add(req.header("cookie").orEmpty()); sent.add(decode(req));")]}'\n"+answer(prompt()) }
            }
            val ordinary = text.toResponseBody("text/plain".toMediaType())
            val body = if (sent.size == failAfterTextAt && req.url.encodedPath.endsWith("/StreamGenerate")) {
                val broken = object : okio.ForwardingSource(ordinary.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val count = super.read(sink, byteCount)
                        if (count == -1L) throw java.io.IOException("trailing network loss")
                        return count
                    }
                }.buffer()
                object : okhttp3.ResponseBody() {
                    override fun contentType() = ordinary.contentType()
                    override fun contentLength() = -1L
                    override fun source() = broken
                }
            } else ordinary
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fixture").body(body).build()
        }.build()
        val provider=GeminiWebProvider(client,Json.Default,roots)
        fun prompt()=sent.last()[0].jsonArray[0].jsonPrimitive.content
        fun filesOnWire()=sent.last()[0].jsonArray[3]
        fun cid()=sent.last()[2].jsonArray[0].jsonPrimitive.content
        suspend fun send(msg:List<UIMessage>,config:ProviderSetting.GeminiWeb=on,chat:String?="one",tools:List<Tool> = listOf(read)):UIMessage {
            val input=webChatInput(msg,config,chat!=null,WebVideoTurn())
            return provider.generateText(config,input,TextGenerationParams(model=model,tools=tools,sessionId=chat)).message
        }
    }
    private val ask=UIMessage.user("first question")
    // v1090: exercise the actual quota frame and tool loop with local HTTP + temporary settings.
    @Test fun `a depleted login cannot take over the next tools result after failover`() = runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val file=java.nio.file.Files.createTempDirectory("web-cards").resolve("unit.preferences_pb").toFile()
        val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){file}
        try {
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            val key=javax.crypto.KeyGenerator.getInstance("AES").generateKey()
            val codec=WebBookCodec{key}
            val next=on.copy(cookie="__Secure-1PSID=fake-B; __Secure-1PSIDTS=fake-ts")
            val config=codec.apply(on,codec.read(on).add(next.webSeat("B")).cache(true))
            store.update{it.copy(providers=it.providers+config)}
            val f=Server();val pool=WebAccounts(store,codec);f.provider.accountBook=pool
            var actions=0
            f.answer={s-> when(f.sent.size) {
                1 -> frame(row(6,5 to JsonPrimitive(1037)))
                2 -> reply(instruction(s))
                else -> reply("end",id="rc_b",rid="r_b")
            }}
            val out=f.loop(listOf(read.copy(execute={actions++;listOf(UIMessagePart.Text("B-result"))})),config,retry=true,resumes=2)
            assertEquals("end",out.toText().trim());assertEquals(1,actions)
            assertEquals(listOf(config.cookie,next.cookie,next.cookie),f.logins)
            assertTrue(f.prompt().contains("B-result"))
            assertEquals(next.cookie,(store.settingsFlow.value.providers.first{it.id==on.id} as ProviderSetting.GeminiWeb).cookie)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }
    @Test fun `a tool committed on A cannot be reissued by B within automatic recovery`() = runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val file=java.nio.file.Files.createTempDirectory("web-cards").resolve("unit.preferences_pb").toFile()
        val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){file}
        try {
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            val key=javax.crypto.KeyGenerator.getInstance("AES").generateKey()
            val codec=WebBookCodec{key}
            val next=on.copy(cookie="__Secure-1PSID=fake-B; __Secure-1PSIDTS=fake-ts")
            val config=codec.apply(on,codec.read(on).add(next.webSeat("B")).cache(true))
            store.update{it.copy(providers=it.providers+config)}
            val f=Server();val pool=WebAccounts(store,codec);f.provider.accountBook=pool
            var actions=0
            f.answer={s-> when(f.sent.size) {
                1 -> reply(instruction(s))
                2 -> frame(row(6,5 to JsonPrimitive(1037)))
                3 -> if (f.logins.last()==next.cookie) reply(instruction(s)) else reply("end")
                else -> reply("end")
            }}
            val out=f.loop(listOf(read.copy(execute={actions++;listOf(UIMessagePart.Text("action-result"))})),config,retry=true,resumes=2)
            assertEquals("end",out.toText().trim());assertEquals(1,actions)
            assertEquals(listOf(config.cookie,config.cookie,config.cookie),f.logins)
            assertEquals(next.cookie,(store.settingsFlow.value.providers.first{it.id==on.id} as ProviderSetting.GeminiWeb).cookie)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }
    @Test fun `partial text and synthetic continuation still use original tool owner`() = runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob()+kotlinx.coroutines.Dispatchers.Default)
        val file=java.nio.file.Files.createTempDirectory("web-cards").resolve("unit.preferences_pb").toFile()
        val disk=androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(scope=scope){file}
        try {
            val store=me.rerere.rikkahub.data.datastore.SettingsStore(disk,scope)
            val key=javax.crypto.KeyGenerator.getInstance("AES").generateKey()
            val codec=WebBookCodec{key}
            val next=on.copy(cookie="__Secure-1PSID=fake-B; __Secure-1PSIDTS=fake-ts")
            val config=codec.apply(on,codec.read(on).add(next.webSeat("B")).cache(true))
            store.update{it.copy(providers=it.providers+config)}
            val f=Server();val pool=WebAccounts(store,codec);f.provider.accountBook=pool
            var actions=0
            f.answer={s-> when(f.sent.size) {
                1 -> reply(instruction(s))
                2 -> reply("partial",state=1)+frame(row(6,5 to JsonPrimitive(1037)))
                3 -> if (f.logins.last()==next.cookie) reply(instruction(s)) else reply("end")
                else -> reply("end")
            }}
            val out=f.loop(listOf(read.copy(execute={actions++;listOf(UIMessagePart.Text("action-result"))})),config,retry=true,resumes=2)
            assertTrue(out.toText().contains("end"));assertEquals(1,actions)
            assertEquals(listOf(config.cookie,config.cookie,config.cookie),f.logins)
            assertEquals(next.cookie,(store.settingsFlow.value.providers.first{it.id==on.id} as ProviderSetting.GeminiWeb).cookie)
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }
    @Test fun `custom login override must not send another accounts request in card mode`()=runBlocking {
        val f=Server();val wrong=on.copy(customHeaders=listOf(CustomHeader("Cookie","different-account")),localLogins="managed")
        assertTrue(runCatching { f.send(listOf(ask),wrong) }.isFailure);assertTrue(f.sent.isEmpty())
    }
    @Test fun `connection test cannot use a stale provider or model cookie`()=runBlocking {
        val f=Server()
        val other=listOf(CustomHeader("Cookie","old-login"))
        for (i in 0..1) {
            val probe=on.copy(localLogins="",connectionProbe=true,customHeaders=if(i==0)other else emptyList())
            val result=runCatching {f.provider.generateText(probe,listOf(ask),TextGenerationParams(model=model,
                customHeaders=if(i==1)other else emptyList()))}
            assertTrue(result.isFailure);assertTrue(f.logins.isEmpty())
        }
        val b=on.copy(connectionProbe=true,cookie="__Secure-1PSID=probeB; __Secure-1PSIDTS=ts")
        f.provider.generateText(b,listOf(ask),TextGenerationParams(model=model))
        assertEquals(listOf(b.cookie),f.logins)
    }
    @Test fun `web opt in survives persistence`() {
        assertEquals(JsonPrimitive(true),json.encodeToJsonElement(ProviderSetting.GeminiWeb.serializer(),on).jsonObject["enableWebTools"])
    }
    @Test fun `tools reach a normal enabled web request`()=runBlocking {
        val f=Server();f.send(listOf(ask));assertTrue(f.prompt().contains("lookup_file") && f.prompt().contains("locate unit fixture"))
    }
    @Test fun `disabled stays ordinary text`()=runBlocking {
        val f=Server();f.send(listOf(ask),off);assertEquals("first question",f.prompt())
    }
    @Test fun `no tool declarations on auxiliary request`()=runBlocking {
        val f=Server();f.send(listOf(ask),chat=null);assertFalse(f.prompt().contains("lookup_file"))
    }
    @Test fun `valid completed action is delivered as tool not prose`()=runBlocking {
        val f=Server();f.answer={reply("DSB_CALL_"+(Regex("DSB_CALL_([0-9a-f]+)").find(it)?.groupValues?.get(1)?:"old")+"\n"+"""[{"name":"lookup_file","arguments":{"path":"test"}}]""")}
        val result=f.send(listOf(ask));assertEquals(1,result.getTools().size);assertTrue(result.toText().isBlank())
    }
    @Test fun `followups include new user only with real conversation metadata`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask),off);f.send(listOf(ask,a,UIMessage.user("second")),off)
        assertEquals("c_unit",f.cid());assertEquals("second",f.prompt())
    }
    @Test fun `do not repeat previous image in a valid session`()=runBlocking {
        val f=Server();val u=ask.copy(parts=ask.parts+picture);val a=f.send(listOf(u),off);f.send(listOf(u,a,UIMessage.user("next")),off)
        assertEquals(1,f.files.size);assertEquals(JsonNull,f.filesOnWire())
    }
    @Test fun `long text goes to intact UTF8 file not a clipped message`()=runBlocking {
        val f=Server();val data="first\n"+"正文🌿".repeat(95000)+"\nlast";f.send(listOf(UIMessage.user(data)),off)
        assertEquals(1,f.files.size);assertTrue(f.files.single().first.startsWith("text/plain"));assertArrayEquals(data.toByteArray(),f.files.single().second);assertTrue(f.prompt().length<2000)
    }
    @Test fun `exact web failure notice is not a successful answer`()=runBlocking {
        val f=Server();f.answer={ reply("Gemini 目前无法回答。请稍后重试。") };assertNotNull(runCatching{f.send(listOf(ask))}.exceptionOrNull())
    }
    private fun marker(s:String)=checkNotNull(Regex("DSB_CALL_[0-9a-f]{32}").find(s)).value
    private fun instruction(s:String, body:String = """[{"name":"lookup_file","arguments":{"path":"test"}}]""") = marker(s)+"\n"+body
    private suspend fun Server.loop(
        tools:List<Tool>,config:ProviderSetting.GeminiWeb=on,history:List<UIMessage> = listOf(ask),
        streaming:Boolean=true,main:Boolean=true,retry:Boolean=false,resumes:Int=0,chat:kotlin.uuid.Uuid=kotlin.uuid.Uuid.random(),
        table:Conversation?=null,
    ):UIMessage {
        val u=sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible=true }.get(null) as sun.misc.Unsafe
        val manager=(u.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
            ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible=true }.set(this,mutableMapOf<String,Provider<*>>())
            registerProvider("gemini_web",this@loop.provider)
        }
        @Suppress("OVERRIDING_FINAL_MEMBER")
        val loop=GenerationLoop(object: android.content.ContextWrapper(null){
            override fun getString(resId:Int)="Retry"
            override fun getString(resId:Int,vararg formatArgs:Any?)="Retry"
        },manager,Json)
        val settings=Settings(providers=listOf(config.copy(models=listOf(model))),networkSetting=NetworkSetting(enableAutoRetry=retry))
        val flow=if (table!=null) loop.roundTableText(settings=settings,model=model,conversation=table,
            assistant=Assistant(id=table.assistantId,streamOutput=streaming),messages=history,tools=tools,
            inputTransformers=emptyList(),outputTransformers=emptyList())
        else loop.generateText(settings=settings,model=model,messages=history,assistant=Assistant(streamOutput=streaming),
            conversationId=chat,useReplyBriefs=main,reportEmptyReplyAsError=main,tools=tools,maxSteps=5,truncationAutoResumeMax=resumes)
        return flow.flowOn(ToolMonitor(route="local",show={})).toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last()
    }
    private fun action(vararg values:String)=values.joinToString(",","[","]") { """{"name":"lookup_file","arguments":{"path":"$it"}}""" }
    private fun Server.roundTrip() {
        answer={ s-> if (sent.size==1) reply(instruction(s)) else reply("final result",id="rc_2",rid="r_2") }
    }
    @Test fun `actual main chat runs tool once and returns its output before final answer`()=runBlocking {
        val f=Server();f.roundTrip();var executed=0
        val a=f.loop(listOf(read.copy(execute={ executed++;listOf(UIMessagePart.Text("from actual tool")) })))
        assertEquals(1,executed);assertEquals(2,f.sent.size);assertTrue(f.prompt().contains("from actual tool"));assertEquals("c_unit",f.cid())
        assertFalse(f.prompt().contains("first question"));assertEquals("final result",a.toText().trim());assertTrue(a.getTools().single().isExecuted)
    }
    @Test fun `nonstreaming mode uses the same real execution path`()=runBlocking {
        val f=Server();f.roundTrip();var executed=0
        val a=f.loop(listOf(read.copy(execute={ executed++;listOf(UIMessagePart.Text("nonstream-value")) })),streaming=false)
        assertEquals(1,executed);assertTrue(f.prompt().contains("nonstream-value"));assertTrue(a.getTools().single().isExecuted)
    }
    @Test fun `batch sends both calls once and resumes with both outputs in order`()=runBlocking {
        val f=Server();val hits=mutableListOf<String>()
        f.answer={s->if(f.sent.size==1) reply(instruction(s, action("A","B"))) else reply("done")}
        val a=f.loop(listOf(read.copy(execute={val path=it.jsonObject["path"]!!.jsonPrimitive.content;hits.add(path);listOf(UIMessagePart.Text("read-"+path))})))
        assertEquals(listOf("A","B"),hits);assertEquals(2,a.getTools().map{it.toolCallId}.distinct().size)
        assertTrue(f.prompt().indexOf("read-A") in 0 until f.prompt().indexOf("read-B"));assertEquals("c_unit",f.cid())
    }
    @Test fun `ask waits and a users own answer goes directly to the next request`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();val askTool=me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool()
        f.answer={s->if(f.sent.size==1) reply(instruction(s,"""[{"name":"ask_user","arguments":{"questions":[{"id":"a","question":"哪一个","selection_type":"single","options":["甲","乙"]}]}}]""")) else reply("ok")}
        val a=f.loop(listOf(askTool),chat=chat);val q=a.getTools().single();assertTrue(q.isPending);assertEquals(1,f.sent.size)
        val approved=q.copy(approvalState=ToolApprovalState.Answered("我自己写的回答"))
        f.loop(listOf(askTool),history=listOf(ask,a.copy(parts=listOf(approved))),chat=chat)
        assertEquals(2,f.sent.size);assertTrue(f.prompt().contains("我自己写的回答"));assertEquals("c_unit",f.cid())
    }
    @Test fun `rejected operation never runs and returns original reason`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var runs=0;f.roundTrip()
        val tool=read.copy(needsApproval={true},execute={runs++;listOf(UIMessagePart.Text("bad"))})
        val a=f.loop(listOf(tool),chat=chat);val q=a.getTools().single();assertTrue(q.isPending)
        f.loop(listOf(tool),history=listOf(ask,a.copy(parts=listOf(q.copy(approvalState=ToolApprovalState.Denied("not-today"))))),chat=chat)
        assertEquals(0,runs);assertTrue(f.prompt().contains("not-today"))
    }
    @Test fun `approval cannot be inherited after switching web login`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var hits=0;f.roundTrip()
        val tool=read.copy(needsApproval={true},execute={hits++;listOf(UIMessagePart.Text("bad"))})
        val a=f.loop(listOf(tool),chat=chat);val q=a.getTools().single();assertTrue(q.isPending)
        val change=on.copy(cookie="__Secure-1PSID=other-fixture")
        val error=runCatching{f.loop(listOf(tool),config=change,history=listOf(ask,a.copy(parts=listOf(q.copy(approvalState=ToolApprovalState.Approved)))),chat=chat)}.exceptionOrNull()
        assertTrue(error?.message?.contains("账号")==true);assertEquals(0,hits);assertEquals(1,f.sent.size)
    }
    @Test fun `tool screenshots return to the same web chat`()=runBlocking {
        val f=Server();f.roundTrip();f.loop(listOf(read.copy(execute={listOf(picture,UIMessagePart.Text("phone-marker"))})))
        assertEquals(1,f.files.size);assertTrue(f.prompt().contains("phone-marker"));assertFalse(f.prompt().contains("data:image/"));assertEquals(1,f.filesOnWire().jsonArray.size)
    }
    @Test fun `background generation cannot borrow the tool loop`()=runBlocking {
        val f=Server();val a=f.loop(listOf(read),main=false);assertFalse(f.prompt().contains("lookup_file"));assertTrue(a.getTools().isEmpty())
    }
    @Test fun `failed next step does not repeat already executed tool`()=runBlocking {
        val f=Server();var executions=0;f.answer={ if(f.sent.size==1) reply(instruction(it)) else reply("Gemini 目前无法回答。请稍后重试。") }
        val failure=runCatching{f.loop(listOf(read.copy(execute={executions++;listOf(UIMessagePart.Text("real result"))})))}.exceptionOrNull()
        assertNotNull(failure);assertEquals(1,executions);assertEquals(2,f.sent.size)
    }
    @Test fun `a real quoted example is not a tool action`()=runBlocking {
        val f=Server();f.answer={reply("这里是示例：\n```\n"+instruction(it)+"\n```")}; val a=f.send(listOf(ask));assertTrue(a.getTools().isEmpty());assertTrue(a.toText().contains("示例"))
    }
    @Test fun `generic json outside protocol is normal prose`()=runBlocking {
        val f=Server();f.answer={reply(action("x"))};val a=f.send(listOf(ask));assertEquals(action("x"),a.toText());assertTrue(a.getTools().isEmpty())
    }
    @Test fun `a stale tool instruction cannot be replayed on a fresh turn`()=runBlocking {
        val f=Server();f.send(listOf(ask));val earlier=instruction(f.prompt());f.answer={reply(earlier)}
        assertTrue(f.send(listOf(ask)).getTools().isEmpty());assertFalse(f.prompt().contains(earlier.substringBefore('\n')))
    }
    @Test fun `interrupted command is not visible or executable`()=runBlocking {
        val f=Server();var hits=0;f.answer={reply(instruction(it),state=1)}
        val problem=runCatching{f.loop(listOf(read.copy(execute={ hits++;emptyList() })))}.exceptionOrNull()
        assertNotNull(problem);assertEquals(0,hits)
    }
    @Test fun `a partial command followed by a real answer never leaves a tool card`()=runBlocking {
        val f=Server();f.answer={reply(instruction(it),state=1)+reply("正常回复",id="rc_2")};val result=f.send(listOf(ask));assertTrue(result.getTools().isEmpty());assertEquals("正常回复",result.toText())
    }
    @Test fun `same snapshot repeated produces only one invocation`()=runBlocking {
        val f=Server();f.answer={reply(instruction(it),state=1)+reply(instruction(it))+reply(instruction(it))}
        val a=f.send(listOf(ask));assertEquals(1,a.getTools().size);assertEquals("test",a.getTools()[0].inputAsJson().jsonObject["path"]!!.jsonPrimitive.content)
    }
    @Test fun `prior text draft replaced with a command does not retain that draft`()=runBlocking {
        val f=Server();f.answer={reply("discard this",1)+reply(instruction(it))};val a=f.send(listOf(ask));assertEquals(1,a.getTools().size);assertFalse(a.toText().contains("discard this"))
    }
    private fun bad(input:String) {
        val offer=WebToolOffer(listOf(read),"synthetic")
        val e=runCatching { offer.read(instruction(offer.describe(false),input)) }.exceptionOrNull()
        assertTrue(e is java.io.IOException)
    }
    @Test fun `empty action batch rejected`() = bad("[]")
    @Test fun `missing path rejected`() = bad("""[{"name":"lookup_file","arguments":{}}]""")
    @Test fun `array instead of object rejected`() = bad("""[{"name":"lookup_file","arguments":[]}]""")
    @Test fun `unknown name in a batch never executes even a valid action first`() = bad(action("good").dropLast(1)+""",{"name":"no_tool","arguments":{}}]""")
    @Test fun `no approval injection`() = bad("""[{"name":"lookup_file","arguments":{"path":"t"},"approved":true}]""")
    @Test fun `numeric path is not a string`() = bad("""[{"name":"lookup_file","arguments":{"path":1}}]""")
    @Test fun `duplicated name cannot override entry`() = bad("""[{"name":"other","name":"lookup_file","arguments":{"path":"t"}}]""")
    @Test fun `escaped key cannot override earlier path`() = bad("""[{"name":"lookup_file","arguments":{"path":"x","p\u0061th":"t"}}]""")
    @Test fun `malformed tool retries show actual reason not a disconnected network`() {
        val offer=WebToolOffer(listOf(read),"synthetic")
        val fail=runCatching{offer.read(instruction(offer.describe(false),"[{"))}.exceptionOrNull() as java.io.IOException
        assertTrue(geminiWebRetryMessage(fail)?.contains("未执行")==true)
    }
    @Test fun `recognized failure notice is not confused with a quoted explanation`()=runBlocking {
        val f=Server();f.answer={reply("Gemini 目前无法回答。请稍后重试。是这段文字吗？")};assertTrue(f.send(listOf(ask)).toText().endsWith("吗？"))
    }
    @Test fun `when retry is already scheduled a shorter long failed question uses a text attachment`()=runBlocking {
        val f=Server();val input=webChatInput(listOf(UIMessage.user("长".repeat(17000))),off,true);val params=TextGenerationParams(model=model,sessionId="stable")
        f.answer={reply("Gemini 目前无法回答。请稍后重试。")};val e=runCatching{f.provider.generateText(off,input,params)}.exceptionOrNull() as java.io.IOException
        assertTrue(f.files.isEmpty());f.answer={reply("ok")};f.provider.generateText(off,input,params);assertEquals(1,f.files.size);assertTrue(geminiWebRetryMessage(e)?.contains("目前无法回答")==true)
    }
    @Test fun `unchanged conversation continues with ten slots and selected candidate`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(ask,a,UIMessage.user("another question")))
        val ids=f.sent.last()[2].jsonArray;assertEquals(10,ids.size);assertEquals(listOf("c_unit","r_unit","rc_1"),ids.take(3).map{it.jsonPrimitive.content});assertEquals("receipt",ids[9].jsonPrimitive.content)
        assertTrue(f.prompt().contains("another question"));assertFalse(f.prompt().contains("first question"))
    }
    @Test fun `changed history does not use a stale remote continuation`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(UIMessage.user("edited"),a,UIMessage.user("more")));assertEquals("",f.cid());assertTrue(f.prompt().contains("edited"));assertFalse(f.prompt().contains("first question"))
    }
    @Test fun `changed answer does not use one from a different branch`()=runBlocking {
        val f=Server();f.send(listOf(ask));f.send(listOf(ask,UIMessage.assistant("edited answer"),UIMessage.user("more")));assertEquals("",f.cid());assertTrue(f.prompt().contains("edited answer"))
    }
    @Test fun `no reuse between chat ids with identical prompts`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(ask,a,UIMessage.user("more")),chat="other");assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `no reuse on a different account`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(ask,a,UIMessage.user("more")),on.copy(cookie="__Secure-1PSID=different-fixture"));assertEquals("",f.cid())
    }
    @Test fun `no reuse after disabling tools`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(ask,a,UIMessage.user("more")),off);assertEquals("",f.cid());assertFalse(f.prompt().contains("lookup_file"))
    }
    @Test fun `no session or tool grant on custom login mismatch`()=runBlocking {
        val f=Server();val wrong=on.copy(customHeaders=listOf(CustomHeader("X-Goog-AuthUser","2")))
        val a=f.send(listOf(ask),wrong);f.send(listOf(ask,a,UIMessage.user("next")),wrong);assertEquals("",f.cid());assertFalse(f.prompt().contains("DSB_CALL_"))
    }
    @Test fun `no history replay after a summary checkpoint`()=runBlocking {
        val f=Server();f.send(listOf(ask));f.send(listOf(UIMessage.user("summary").copy(isContextCheckpoint=true),UIMessage.user("next")))
        assertFalse(f.prompt().contains("first question"));assertEquals("",f.cid())
    }
    @Test fun `a new synthetic system message id with identical text does not break the session`()=runBlocking {
        val f=Server();val a=f.send(listOf(UIMessage.system("same"),ask));f.send(listOf(UIMessage.system("same"),ask,a,UIMessage.user("more")));assertEquals("c_unit",f.cid())
    }
    @Test fun `reasoning part does not make the same answer look like an edit`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));val withThought=a.copy(parts=listOf(UIMessagePart.Reasoning("private thought"))+a.parts)
        f.send(listOf(ask,withThought,UIMessage.user("more")));assertEquals("c_unit",f.cid());assertFalse(f.prompt().contains("private thought"))
    }
    @Test fun `long text rejection cannot silently submit a bare instruction`()=runBlocking {
        val f=Server();f.status=413;val input=webChatInput(listOf(UIMessage.user("文".repeat(120000))),off,true)
        val p=TextGenerationParams(model=model,sessionId="fixed");repeat(2){ assertTrue(runCatching{f.provider.generateText(off,input,p)}.isFailure) }
        assertEquals(1,f.files.size);assertTrue(f.sent.isEmpty())
    }
    @Test fun `image receipt reuse does not require remote chat state`()=runBlocking {
        val f=Server();val u=ask.copy(parts=ask.parts+picture);f.answer={ reply("ans",cid="") };val a=f.send(listOf(u));f.send(listOf(u,a,UIMessage.user("more")))
        assertEquals(1,f.files.size);assertEquals(1,f.filesOnWire().jsonArray.size);assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `image receipt is not borrowed by another login`()=runBlocking {
        val f=Server();val u=ask.copy(parts=ask.parts+picture);f.send(listOf(u));f.send(listOf(u),config=on.copy(cookie="__Secure-1PSID=other-fixture"));assertEquals(2,f.files.size)
    }
    @Test fun `do not replay foreign tool result images`()=runBlocking {
        val f=Server();val old=UIMessagePart.Tool("old","lookup_file","{}",listOf(picture,UIMessagePart.Text("private-data")))
        f.send(listOf(ask,UIMessage.assistant("answer").copy(parts=listOf(old)),UIMessage.user("next")))
        assertTrue(f.files.isEmpty());assertFalse(f.prompt().contains("private-data"))
    }
    @Test fun `provider login changes preserve the draft tool choice`() {
        assertTrue(rebaseGeminiWebLoginDraft(on,off,off.copy(cookie="updated")).enableWebTools)
        assertTrue(rebaseGeminiWebLoginDraft(off,off,on).enableWebTools)
        assertTrue((mergeVerifiedGeminiWebLogin(listOf(on),off).single() as ProviderSetting.GeminiWeb).enableWebTools)
    }
    @Test fun `old settings stay off until enabled`() {
        assertFalse(json.decodeFromString(ProviderSetting.GeminiWeb.serializer(),"{}").enableWebTools)
    }
    @Test fun `indented code cannot execute even when it contains the current marker`()=runBlocking {
        for (prefix in listOf("    ","\t")) {
            val f=Server();var calls=0;f.answer={s-> if(f.sent.size==1) reply(instruction(s).prependIndent(prefix)) else reply("ok") }
            val a=f.loop(listOf(read.copy(execute={ calls++;listOf(UIMessagePart.Text("ran")) })))
            assertEquals(0,calls);assertTrue(a.getTools().isEmpty());assertTrue(a.toText().contains("lookup_file"))
        }
    }
    @Test fun `a malformed final candidate cannot promote a tool draft to executed`()=runBlocking {
        val f=Server();var calls=0
        f.answer={s-> if(f.sent.size==1) reply(instruction(s),1)+frame(row(5,4 to JsonArray(listOf(row(9,0 to JsonPrimitive("rc_1"),1 to buildJsonArray{add(123)},8 to buildJsonArray{add(2)}))))) else reply("ok") }
        val fail=runCatching{f.loop(listOf(read.copy(execute={calls++;listOf(UIMessagePart.Text("ran"))})))}.exceptionOrNull()
        assertEquals(0,calls);assertNotNull(fail)
    }
    @Test fun `wrong remote session cannot execute a valid tool even with the right marker`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var calls=0
        val tool=read.copy(execute={calls++;listOf(UIMessagePart.Text("ran"))});val a=f.loop(listOf(tool),chat=chat)
        f.answer={s->if (f.sent.size==2) reply(instruction(s),cid="c_other") else reply("more")}
        val err=runCatching{f.loop(listOf(tool),history=listOf(ask,a,UIMessage.user("again")),chat=chat)}.exceptionOrNull()
        assertEquals(0,calls);assertEquals("c_unit",f.cid());assertNotNull(err)
    }
    @Test fun `same visible response but different selected assistant row does not inherit remote branch`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.answer={reply("known answer",cid="c_other")}
        val b=f.send(listOf(ask));assertNotEquals(a.id,b.id);f.send(listOf(ask,a,UIMessage.user("next")))
        assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `changing a model override header invalidates the previous web session`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));val cfg=on.copy(customHeaders=listOf(CustomHeader("x-goog-ext-525001261-jspb","[3]")))
        f.send(listOf(ask,a,UIMessage.user("next")),cfg);assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `missing receipt never lets a remote branch swallow earlier questions`()=runBlocking {
        val f=Server();f.answer={ frame(row(5,1 to buildJsonArray{add("c_unit");add("r_1")},4 to JsonArray(listOf(row(9,0 to JsonPrimitive("rc_x"),1 to buildJsonArray{add("saved?")},8 to buildJsonArray{add(2)}))))) }
        val a=f.send(listOf(ask));f.send(listOf(ask,a,UIMessage.user("next")));assertEquals("",f.cid())
    }
    @Test fun `inconsistent session ids in later sparse frames must not commit`()=runBlocking {
        val f=Server();f.answer={reply("part",1,cid="c_one")+reply("ending",2,cid="c_two")}
        assertTrue(runCatching{f.send(listOf(ask))}.isFailure)
    }
    @Test fun `identical size and timestamp do not bypass actual local picture verification`()=runBlocking {
        val root=java.nio.file.Files.createTempDirectory("web-local-synthetic").toFile()
        val file=java.io.File(root,"image.png");val bytes=java.util.Base64.getDecoder().decode(picture.url.substringAfter(','));file.writeBytes(bytes)
        val user=ask.copy(parts=ask.parts+UIMessagePart.Image(file.toURI().toString()))
        val f=Server(listOf(root));val a=f.send(listOf(user));val stamp=file.lastModified()
        bytes[bytes.size-15]=42;file.writeBytes(bytes);check(file.setLastModified(stamp));f.send(listOf(user,a,UIMessage.user("next")))
        assertEquals("",f.cid());assertEquals(2,f.files.size)
    }
    @Test fun `a huge plugin directory is itself diverted without losing this turns control marker`()=runBlocking {
        val f=Server();val big=read.copy(description="begin-tools"+"中".repeat(125000)+"end-tools")
        f.send(listOf(ask),tools=listOf(big));assertTrue(f.prompt().length<3000);assertNotNull(marker(f.prompt()))
        val body=f.files.single().second.toString(Charsets.UTF_8);assertTrue(body.contains("begin-tools") && body.contains("end-tools") && body.contains("first question"))
    }
    @Test fun `auto retry after a committed operation only replays its receipt`()=runBlocking {
        val f=Server();var count=0
        f.answer={s->when(f.sent.size){1->reply(instruction(s));2->reply("Gemini 目前无法回答。请稍后重试。");else->reply("ok after retry")}}
        val result=f.loop(listOf(read.copy(execute={count++;listOf(UIMessagePart.Text("result-1"))})),retry=true)
        assertEquals(1,count);assertEquals(3,f.sent.size);assertTrue(f.prompt().contains("result-1"));assertEquals("ok after retry",result.toText().trim())
    }
    @Test fun `no tools when offer empty or only a pasted past marker`()=runBlocking {
        val f=Server();f.answer={reply("DSB_CALL_0123456789abcdef0123456789abcdef\n"+action("demo"))}
        val result=f.send(listOf(ask),tools=emptyList());assertTrue(result.getTools().isEmpty());assertFalse(f.prompt().contains("DSB_CALL_"))
    }
    @Test fun `a tool attachment with a real file uri is sent as a picture not a path`()=runBlocking {
        val root=java.nio.file.Files.createTempDirectory("web-image-roundtrip").toFile()
        val file=java.io.File(root,"internal.png");file.writeBytes(java.util.Base64.getDecoder().decode(picture.url.substringAfter(',')))
        val f=Server(listOf(root));f.roundTrip();f.loop(listOf(read.copy(execute={ listOf(UIMessagePart.Image(file.toURI().toString())) })))
        assertEquals(1,f.files.size);assertEquals(1,f.filesOnWire().jsonArray.size);assertFalse(f.prompt().contains("internal.png"))
    }
    private suspend fun noExecution(create: (String) -> String) {
        val f=Server();var hits=0
        f.answer={p->if(f.sent.size==1) create(p) else reply("unexpected next step")}
        val result=runCatching { f.loop(listOf(read.copy(execute={hits++;listOf(UIMessagePart.Text("ran"))}))) }
        assertEquals(0,hits);assertTrue(result.getOrNull()?.getTools().isNullOrEmpty());assertEquals(1,f.sent.size)
    }
    @Test fun `a code block just below a plain marker is not actionable`()=runBlocking {
        noExecution { reply(marker(it)+"\n\n    "+action("demo")) }
    }
    @Test fun `a mixed carriage return cannot hide a disclaimer`()=runBlocking {
        noExecution { reply(marker(it)+"\rquoted example\n"+action("demo")) }
    }
    @Test fun `well formed CRLF request stays executable`()=runBlocking {
        val f=Server();f.answer={reply(instruction(it).replace("\n","\r\n"))};assertEquals(1,f.send(listOf(ask)).getTools().size)
    }
    @Test fun `a non generation RPC cannot impersonate the response`()=runBlocking {
        noExecution { reply(instruction(it)).substringAfter('\n').let { old ->
            val changed=old.trimEnd().replace("StreamGenerate","otAQ7b");"${changed.length}\n$changed\n"
        } }
    }
    @Test fun `missing candidate identity on a broken trailing update is not a grant`()=runBlocking {
        noExecution { reply(instruction(it))+reply("not a valid choice",id="") }
    }
    @Test fun `a malformed candidate id cannot authorize actions`()=runBlocking {
        noExecution { reply(instruction(it),id="  wrong candidate  ") }
    }
    @Test fun `repeated candidate identity in one frame is ambiguous for actions`()=runBlocking {
        noExecution { s-> val id=JsonPrimitive("rc_1");val c=row(9,0 to id,1 to buildJsonArray {add(instruction(s))},8 to buildJsonArray{add(2)})
            frame(row(5,4 to JsonArray(listOf(c,c)))) }
    }
    @Test fun `replaced candidate does not borrow earlier candidate save receipt`()=runBlocking {
        val f=Server();f.answer={reply("old draft",1)+frame(row(5,4 to JsonArray(listOf(row(9,0 to JsonPrimitive("rc_new"),1 to buildJsonArray{add("different")},8 to buildJsonArray{add(2)})))))}
        val a=f.send(listOf(ask));f.answer={reply("ok")};f.send(listOf(ask,a,UIMessage.user("next")))
        assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `unbound text is never delivered to a partial continuation`()=runBlocking {
        val f=Server();val id=kotlin.uuid.Uuid.random();val a=f.loop(listOf(read),chat=id)
        f.answer={if(f.sent.size==2) reply("FOREIGN_PART",1,cid="")+reply("later",2,cid="c_other") else reply("clean")}
        val b=f.loop(listOf(read),history=listOf(ask,a,UIMessage.user("next")),chat=id,retry=true,resumes=1)
        assertEquals(3,f.sent.size);assertFalse(f.prompt().contains("FOREIGN_PART"));assertTrue(f.prompt().contains("first question"));assertEquals("clean",b.toText().trim())
    }
    @Test fun `deferred valid cid retains matching prose not just final state`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.answer={reply("preview",1,cid="")+reply("preview complete",2,cid="c_unit")}
        val result=f.send(listOf(ask,a,UIMessage.user("next")));assertEquals("preview complete",result.toText());assertEquals("c_unit",f.cid())
    }
    @Test fun `an invalid image reference must not continue to the model or get cached`()=runBlocking {
        val f=Server();val input=ask.copy(parts=ask.parts+picture);f.receipt="ERROR"
        assertTrue(runCatching{f.send(listOf(input))}.isFailure);assertTrue(f.sent.isEmpty());f.receipt=null;f.send(listOf(input));assertEquals(2,f.files.size)
    }
    @Test fun `switching tools off during approval does not run the old operation`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var hits=0;f.roundTrip()
        val t=read.copy(needsApproval={true},execute={hits++;listOf(UIMessagePart.Text("bad"))})
        val a=f.loop(listOf(t),chat=chat);val q=a.getTools().single();assertTrue(q.isPending)
        val problem=runCatching{f.loop(listOf(t),config=off,history=listOf(ask,a.copy(parts=listOf(q.copy(approvalState=ToolApprovalState.Approved)))),chat=chat)}.exceptionOrNull()
        assertNotNull(problem);assertEquals(0,hits);assertEquals(1,f.sent.size)
    }
    @Test fun `mixed ordinary action and ask wait until an answer and are not repeated`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var hits=0
        val tools=listOf(read.copy(execute={hits++;listOf(UIMessagePart.Text("result-mixed"))}),me.rerere.rikkahub.data.ai.tools.local.buildAskUserTool())
        f.answer={s->if(f.sent.size==1)reply(instruction(s,action("a").dropLast(1)+""",{"name":"ask_user","arguments":{"questions":[{"id":"q","question":"name?"}]}}]""")) else reply("done")}
        val a=f.loop(tools,chat=chat);assertEquals(0,hits);assertTrue(a.getTools().last().isPending)
        val decided=a.copy(parts=a.parts.map{if(it is UIMessagePart.Tool && it.isPending) it.copy(approvalState=ToolApprovalState.Answered("user-answer")) else it})
        f.loop(tools,history=listOf(ask,decided),chat=chat);assertEquals(1,hits);assertTrue(f.prompt().contains("user-answer"));assertTrue(f.prompt().contains("result-mixed"))
    }
    @Test fun `image reference can be renewed again after intervening success`()=runBlocking {
        val f=Server();val u=ask.copy(parts=ask.parts+picture)
        repeat(2) {f.answer={frame(row(6,5 to JsonPrimitive(1003)))};assertTrue(runCatching{f.send(listOf(u))}.isFailure)
            f.answer={reply("ok")};f.send(listOf(u))}
        assertEquals(3,f.files.size)
    }
    @Test fun `repeated question with same answer id and changed text cannot borrow history`()=runBlocking {
        val f=Server();val a=f.send(listOf(ask));f.send(listOf(ask,a.copy(parts=listOf(UIMessagePart.Text("other"))),UIMessage.user("more")));assertEquals("",f.cid())
    }
    @Test fun `a damaged terminal state after a confirmed command revokes execution`()=runBlocking {
        for (invalid in listOf<JsonElement>(buildJsonArray{add("damaged")},JsonPrimitive(2),buildJsonArray{add("2")},JsonArray(emptyList()))) {
            noExecution { s -> reply(instruction(s))+frame(row(5,4 to JsonArray(listOf(row(9,0 to JsonPrimitive("rc_1"),8 to invalid))))) }
        }
    }
    @Test fun `a conflicting receipt candidate cannot inherit an answer or remote history`()=runBlocking {
        val f=Server();f.answer={reply("known answer")+frame(row(2,1 to buildJsonArray{add("c_unit");add("r_unit");add("rc_other")}))}
        val a=f.send(listOf(ask));f.answer={reply("ok")};f.send(listOf(ask,a,UIMessage.user("next")))
        assertEquals("",f.cid());assertTrue(f.prompt().contains("known answer"));assertTrue(f.prompt().contains("first question"))
    }
    @Test fun `an explicitly conflicting reply receipt cannot authorize a tool`()=runBlocking {
        noExecution { s->reply(instruction(s))+frame(row(2,1 to buildJsonArray{add("c_unit");add("r_unit");add("rc_other")})) }
    }
    @Test fun `unrelated rpc error and sparse metadata do not invalidate a confirmed result`()=runBlocking {
        val f=Server();f.answer={s-> reply(instruction(s))+frame(row(2,1 to buildJsonArray{add("c_unit");add("r_unit");add("rc_1")}))}
        val a=f.send(listOf(ask));assertEquals(1,a.getTools().size)
    }
    @Test fun `an image changed during upload cannot prime a wrong conversation`()=runBlocking {
        val root=java.nio.file.Files.createTempDirectory("web-images").toFile()
        val one=java.io.File(root,"one.png");val two=java.io.File(root,"two.png")
        val bytes=java.util.Base64.getDecoder().decode(picture.url.substringAfter(','));one.writeBytes(bytes);two.writeBytes(bytes)
        val u=ask.copy(parts=ask.parts+UIMessagePart.Image(one.toURI().toString())+UIMessagePart.Image(two.toURI().toString()))
        val f=Server(listOf(root));val stamp=two.lastModified();f.beforeReceipt={ if (f.files.size==1){two.writeBytes(bytes.clone().apply{this[size-15]=42});check(two.setLastModified(stamp))} }
        val a=runCatching{f.send(listOf(u))}.getOrNull();two.writeBytes(bytes);check(two.setLastModified(stamp));f.beforeReceipt={}
        if(a!=null){f.send(listOf(u,a,UIMessage.user("next")));assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))}
        else assertTrue(f.sent.isEmpty())
    }
    private suspend fun threeToolSteps(newRequest:Boolean,streaming:Boolean,mixed:Boolean) {
        val f=Server();val hits=mutableListOf<String>()
        val tool=read.copy(execute={
            val path=it.jsonObject.getValue("path").jsonPrimitive.content
            hits.add(path);listOf(UIMessagePart.Text("result-$path"))
        })
        f.answer={s->
            val n=f.sent.size
            if (n>3) reply("done",id="rc_4",rid="r_4") else {
                val body=instruction(s,action("step$n"))
                when {
                    !mixed -> reply(body,id="rc_$n",rid="r_$n",save=null)
                    n==1 -> reply(body,rid="r_1",save="saved-1")+frame(row(26,25 to JsonPrimitive(" ")))
                    n==2 -> frame(row(2,1 to row(4,0 to JsonPrimitive("c_unit"),3 to JsonPrimitive(7))))+
                        reply(body,id="rc_2",save="",metadata=row(10,1 to JsonPrimitive("r_2"),
                            2 to JsonPrimitive("rc_2"),5 to JsonPrimitive("extra"),9 to JsonPrimitive(" ")))
                    else -> reply(body,id="rc_3",save=" \t",metadata=row(10,0 to JsonPrimitive("c_unit"),
                        1 to JsonPrimitive("r_3"),9 to JsonPrimitive("saved-3")))+
                        frame(row(2,1 to row(10,9 to JsonPrimitive(""))))
                }
            }
        }
        val a=f.loop(listOf(tool),config=on.copy(useNewWebRequest=newRequest),streaming=streaming)
        assertEquals("done",a.toText().trim());assertEquals(listOf("step1","step2","step3"),hits)
        assertEquals(4,f.sent.size);assertEquals(List(4){on.cookie},f.logins)
        val counts = checkNotNull(a.incrementalUsage)
        assertEquals(4,counts.requests);assertEquals(3,counts.hits);assertTrue(counts.savedBytes > 0)
        assertEquals("",f.sent.first()[2].jsonArray[0].jsonPrimitive.content)
        for ((n,request) in f.sent.withIndex()) {
            assertEquals(if(newRequest) JsonPrimitive(40) else JsonNull,request[49])
            if(n==0) continue
            val ids=request[2].jsonArray
            assertEquals(10,ids.size)
            assertEquals(listOf("c_unit","r_$n","rc_$n"),ids.take(3).map{it.jsonPrimitive.content})
            assertEquals(JsonPrimitive(if(mixed && n!=2) "saved-$n" else ""),ids[9])
            if(mixed && n==2) {assertEquals(JsonPrimitive(7),ids[3]);assertEquals(JsonPrimitive("extra"),ids[5])}
            val prompt=request[0].jsonArray[0].jsonPrimitive.content
            assertTrue(prompt.contains("result-step$n"));assertFalse(prompt.contains("first question"))
            for (prior in 1 until n) assertFalse(prompt.contains("result-step$prior"))
        }
    }
    @Test fun `three tool results continue each verified reply without save markers in both request modes`()=runBlocking {
        for (newRequest in listOf(false,true)) for (streaming in listOf(false,true)) {
            threeToolSteps(newRequest,streaming,mixed=false)
        }
    }
    @Test fun `a missing middle save and blank updates preserve only matching sparse slots`()=runBlocking {
        for (newRequest in listOf(false,true)) threeToolSteps(newRequest,streaming=true,mixed=true)
    }
    @Test fun `a rewritten tool candidate cannot borrow earlier ids or save markers`()=runBlocking {
        for (freshIds in listOf(false,true)) {
            val f=Server()
            f.answer={s->if(f.sent.size==1) reply("old draft",state=1)+
                reply(instruction(s),id="rc_new",save=null,metadata=if(freshIds) buildJsonArray {
                    add("c_unit");add("r_unit");add("rc_new")
                } else JsonNull) else reply("done")}
            f.loop(listOf(read.copy(execute={listOf(UIMessagePart.Text("new-result"))})))
            assertEquals(2,f.sent.size);assertEquals(if(freshIds) "c_unit" else "",f.cid())
            assertEquals(if(freshIds) "rc_new" else "",f.sent[1][2].jsonArray[2].jsonPrimitive.content)
            assertEquals(JsonPrimitive(""),f.sent[1][2].jsonArray[9]);assertTrue(f.prompt().contains("new-result"))
            assertEquals(!freshIds,f.prompt().contains("first question"))
        }
    }
    @Test fun `invalid chat or reply ids never continue a tool result`()=runBlocking {
        for ((cid,rid) in listOf("" to "r_unit","c_unit" to "r_","c_ bad" to "r_unit","c_unit" to "r_bad\n")) {
            val f=Server();f.answer={s->if(f.sent.size==1) reply(instruction(s),cid=cid,rid=rid,save=null) else reply("done")}
            f.loop(listOf(read.copy(execute={listOf(UIMessagePart.Text("fresh-result"))})))
            assertEquals(2,f.sent.size);assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
        }
    }
    @Test fun `missing saves cannot bypass tool completion or identity checks`()=runBlocking {
        noExecution { reply(instruction(it),state=1,save=null) }
        val statusOnly=row(9,0 to JsonPrimitive("rc_1"),8 to buildJsonArray{add(2)})
        noExecution { reply(instruction(it),state=1,save=null)+frame(row(5,4 to JsonArray(listOf(statusOnly)))) }
        noExecution { reply(instruction(it),id="rc_",save=null) }
        noExecution { reply(instruction(it),save=null)+frame(row(2,1 to row(3,2 to JsonPrimitive("rc_other")))) }
        noExecution { reply(instruction(it),save=null)+frame(row(2,1 to row(2,1 to JsonPrimitive("r_other")))) }
        noExecution { reply(instruction(it),save=null)+frame(row(2,1 to row(1,0 to JsonPrimitive("c_other")))) }
    }
    @Test fun `a verified tool without a save marker stays bound to its account and branch`()=runBlocking {
        for (changeLogin in listOf(false,true)) {
            val f=Server();f.answer={reply(instruction(it),save=null)}
            val a=f.send(listOf(ask));val call=a.getTools().single().copy(output=listOf(UIMessagePart.Text("local-result")))
            val config=if(changeLogin) on.copy(cookie="__Secure-1PSID=other-fixture") else on
            val branch=if(changeLogin) a else a.copy(id=kotlin.uuid.Uuid.random())
            f.answer={reply("done")};f.send(listOf(ask,branch.copy(parts=listOf(call)),UIMessage.user("more")),config)
            assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
            if(changeLogin) assertFalse(f.prompt().contains("local-result"))
        }
    }
    @Test fun confirmedProseThenTransportFailureKeepsTheReceipt() = runBlocking {
        val f=Server(); val id=kotlin.uuid.Uuid.random(); f.failAfterTextAt=1
        f.answer={ if(f.sent.size==1)reply("finished",id="rc_A",rid="r_A") else reply("next",id="rc_B",rid="r_B") }
        val first=f.loop(listOf(read),chat=id,retry=true,resumes=1)
        assertEquals("finished",first.toText().trim());assertEquals(1,f.sent.size)
        f.loop(listOf(read),history=listOf(ask,first,UIMessage.user("more")),chat=id)
        assertEquals("r_A",f.sent.last()[2].jsonArray[1].jsonPrimitive.content)
        assertFalse(f.prompt().contains("first question"))
    }
    @Test fun transportFailureAfterToolCannotGrantExecution() = runBlocking {
        val f=Server();f.failAfterTextAt=1;f.answer={reply(instruction(it))};var executed=0
        val t=read.copy(execute={executed++;listOf(UIMessagePart.Text("ok"))})
        assertTrue(runCatching{f.loop(listOf(t))}.isFailure);assertEquals(0,executed);assertEquals(1,f.sent.size)
    }
    @Test fun `a saved partial resumes on the same thread and the next real question follows it`() = runBlocking {
        val chat = kotlin.uuid.Uuid.random(); val f = Server(); var executions = 0
        val op = read.copy(execute={ executions++;listOf(UIMessagePart.Text("confirmed-tool-data")) })
        f.answer = { request -> when (val n=f.sent.size) {
            1 -> reply(instruction(request),id="rc_1",rid="r_1",save=null)
            2 -> reply("beginning-",state=1,id="rc_2",rid="r_2")
            else -> reply("finish-$n",id="rc_$n",rid="r_$n")
        } }
        val first=f.loop(listOf(op),chat=chat,retry=true,resumes=1)
        assertEquals(1,executions);assertEquals(3,f.sent.size)
        assertTrue(first.toText().contains("beginning-finish-3"))
        assertEquals("c_unit",f.cid()); assertEquals("r_2",f.sent.last()[2].jsonArray[1].jsonPrimitive.content)
        assertFalse(f.prompt().contains("first question"));assertFalse(f.prompt().contains("confirmed-tool-data"))
        assertTrue(f.prompt().contains("继续"))
        val another=f.loop(listOf(op),chat=chat,history=listOf(ask,first,UIMessage.user("new question")))
        assertEquals(1,executions);assertEquals("finish-4",another.toText().trim());assertEquals("c_unit",f.cid())
        assertEquals("r_3",f.sent.last()[2].jsonArray[1].jsonPrimitive.content)
        assertFalse(f.prompt().contains("beginning-")); assertFalse(f.prompt().contains("first question"))
        assertTrue(f.prompt().contains("new question"))
    }
    @Test fun `unconfirmed partial requires a complete replay but keeps next confirmed reply`()=runBlocking {
        val chat=kotlin.uuid.Uuid.random();val f=Server()
        f.answer={when(f.sent.size){1->reply("left-",state=1,cid="",save=null);2->reply("right",rid="r_2");else->reply("answer",rid="r_3")}}
        val first=f.loop(listOf(read),chat=chat,retry=true,resumes=1)
        assertEquals(2,f.sent.size); assertEquals("",f.cid());assertTrue(f.prompt().contains("first question"))
        f.loop(listOf(read),chat=chat,history=listOf(ask,first,UIMessage.user("more")))
        assertEquals("c_unit",f.cid());assertEquals("r_2",f.sent.last()[2].jsonArray[1].jsonPrimitive.content)
        assertFalse(f.prompt().contains("first question"))
    }
    @Test fun `edited partial and regenerated answer have no shared continuation`()=runBlocking {
        val chat=kotlin.uuid.Uuid.random();val f=Server()
        f.answer={if(f.sent.size==1)reply("left-",state=1) else reply("right",rid="r_2")}
        val first=f.loop(listOf(read),chat=chat,retry=true,resumes=1)
        val changed=first.copy(parts=listOf(UIMessagePart.Text("inserted")))
        f.loop(listOf(read),chat=chat,history=listOf(ask,changed,UIMessage.user("more")))
        assertEquals("",f.cid());assertTrue(f.prompt().contains("inserted"))
    }
    @Test fun `a real user turn following two tools still resumes the last server reply`()=runBlocking {
        val f=Server();val chat=kotlin.uuid.Uuid.random();var runs=0
        val op=read.copy(execute={runs++;listOf(UIMessagePart.Text("confirmed-$runs"))})
        f.answer={s->when(f.sent.size) {1,2 ->reply(instruction(s,action("q${f.sent.size}")),rid="r_${f.sent.size}");else ->reply("reply-${f.sent.size}",rid="r_${f.sent.size}")}}
        val a=f.loop(listOf(op),chat=chat);assertEquals(2,runs);val b=f.loop(listOf(op),chat=chat,history=listOf(ask,a,UIMessage.user("minimal")))
        assertEquals("reply-4",b.toText().trim());assertEquals("c_unit",f.cid());assertFalse(f.prompt().contains("first question"));assertEquals("r_3",f.sent.last()[2].jsonArray[1].jsonPrimitive.content)
    }
    // v1095: exercise the service entry point, including two explorers on the same model and table.
    @Test fun `round table runs read once per stage and isolates same model seats in both request modes`()=runBlocking {
        for (newRequest in listOf(false,true)) {
            val f=Server();val table=Conversation.ofId(kotlin.uuid.Uuid.random())
            val config=on.copy(useNewWebRequest=newRequest)
            for ((seat,role) in (RoundTableRole.entries+RoundTableRole.EXPLORATION).withIndex()) {
                val stage=UIMessage.user(buildRoundTableStageMessage(role,emptyList()))
                val start=f.sent.size;val cid="c_seat$seat";var hits=0
                val tool=read.copy(execute={hits++;listOf(UIMessagePart.Text("seat-result-$seat"))})
                f.answer={s->if(f.sent.size==start+1 && "DSB_CALL_" in s) reply(instruction(s),cid=cid)
                    else reply("done-$seat",id="rc_2",rid="r_2",cid=cid)}
                val out=f.loop(listOf(tool),config,listOf(ask,stage),table=table)
                assertEquals(1,hits);assertEquals(start+2,f.sent.size);assertTrue(out.getTools().single().isExecuted)
                val first=f.sent[start];val prompt=first[0].jsonArray[0].jsonPrimitive.content
                assertEquals("",first[2].jsonArray[0].jsonPrimitive.content);assertEquals(cid,f.cid())
                assertTrue(prompt.contains(read.name));assertFalse(prompt.contains("seat-result-"))
                assertTrue(f.prompt().contains("seat-result-$seat"));assertEquals("done-$seat",out.toText().trim())
                for (prior in 0 until seat) assertFalse(f.prompt().contains("seat-result-$prior"))
                for (request in f.sent.takeLast(2)) assertEquals(if(newRequest) JsonPrimitive(40) else JsonNull,request[49])
            }
        }
    }
    @Test fun `round table offers no tools when disabled or empty in both request modes`()=runBlocking {
        for (newRequest in listOf(false,true)) {
            var hits=0;val tool=read.copy(execute={hits++;emptyList()})
            for ((config,tools) in listOf(off to listOf(tool),on to emptyList<Tool>())) {
                val f=Server();val table=Conversation.ofId(kotlin.uuid.Uuid.random())
                f.answer={reply("DSB_CALL_0123456789abcdef0123456789abcdef\n"+action("demo"))}
                val stage=UIMessage.user(buildRoundTableStageMessage(RoundTableRole.CONTRACT,emptyList()))
                val out=f.loop(tools,config.copy(useNewWebRequest=newRequest),listOf(ask,stage),table=table)
                assertEquals(0,hits);assertEquals(1,f.sent.size);assertTrue(out.getTools().isEmpty())
                assertFalse(f.prompt().contains(read.name));assertFalse(f.prompt().contains("DSB_CALL_"))
            }
        }
    }
}
