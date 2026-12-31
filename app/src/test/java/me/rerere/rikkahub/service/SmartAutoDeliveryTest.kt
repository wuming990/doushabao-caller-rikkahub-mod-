package me.rerere.rikkahub.service
import android.content.ContextWrapper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.*
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.local.LocalTools
import me.rerere.rikkahub.data.datastore.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.*
import me.rerere.rikkahub.data.codex.*
import me.rerere.rikkahub.service.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import sun.misc.Unsafe
class SmartAutoDeliveryTest {
    // Exercise the shipped fork entry and first real GenerationLoop request. Only the Android
    // services and persistence are replaced; no network or live preferences are reachable.
    private val unsafe=Unsafe::class.java.getDeclaredField("theUnsafe").apply{isAccessible=true}.get(null) as Unsafe
    private inline fun <reified C> blank()=unsafe.allocateInstance(C::class.java) as C
    private fun Any.set(key:String,v:Any){javaClass.getDeclaredField(key).apply{isAccessible=true}.set(this,v)}
    private val echo="""{"type":"response.output_text.delta","item_id":"m","delta":"summary plus"}"""
    private val end="""{"type":"response.completed","response":{"id":"item","status":"completed"}}"""
    private suspend fun sample(kind:String, mode:AutoCompressModelSource=AutoCompressModelSource.CURRENT_CHAT) {
        val store=blank<SettingsStore>()
        val service=blank<ChatService>()
        val tool=Tool("read", "fixture",parameters={InputSchema.Obj(JsonObject(emptyMap()))}, execute={error("cannot run")})
        val local=blank<LocalTools>().apply {set("timeTool\$delegate",lazyOf(tool))}
        val job=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val factory=blank<ChatRequestFactory>()
        val app=blank<ConversationRepository>().apply {set("removedFromHome",ConcurrentHashMap.newKeySet<Uuid>())}
        val blankTools=blank<ChatToolFactory>().apply {
            set("localTools",local); set("mcpManager",blank<McpManager>().apply {set("settingsStore",store)})
            set("workspaceRepository",blank<WorkspaceRepository>());set("geminiSearchClient",blank<me.rerere.rikkahub.data.gemini.GeminiSearchClient>())
        }
        val manager=blank<ProviderManager>().apply{set("providers",mutableMapOf<String,Provider<*>>())}
        val model=Model(modelId="gpt-6.3-astra", abilities=listOf(ModelAbility.TOOL,ModelAbility.REASONING))
        val owner=Assistant(chatModelId=model.id,systemPrompt="stub",contextMessageLimit=1,
            compression=AutoPlan(enabled=true, fork=true,classic=false,modelSource=mode, tokens=1))
        val provider=ProviderSetting.Codex(enabled=true,models=listOf(model),incrementalTransfer=true)
        val other=model.copy(id=Uuid.random(),customHeaders=listOf(CustomHeader("X-Fixed","yes")))
        val fixed=provider.copy(id=Uuid.random(),models=listOf(other))
        val settings=Settings(assistantId=owner.id, assistants=listOf(owner), providers=listOf(provider,fixed),compressModelId=if (kind=="other") other.id else model.id)
        val state=MutableStateFlow(settings)
        store.apply {set("state",state);set("settingsFlow",state);set("persisted",settings);set("persistMutex",Mutex());set("stateLock",Any())}
        factory.apply { set("context",ContextWrapper(null));set("providerManager",manager);set("inputTransformers",emptyList<Any>());set("chatToolFactory",blankTools) }
        val mem=object:ConversationStore {
            override suspend fun prepareWrite():(Conversation)->Conversation = { it }
            override suspend fun write(previous:Conversation?,current:Conversation)=error("cannot touch source")
        }
        val sessions=ConversationSessionManager(job,mem,{Conversation.ofId(it)},{_,_->})
        service.apply {set("homeDeleting",ConcurrentHashMap.newKeySet<Uuid>());set("sessionManager",sessions);set("providerManager",manager);set("settingsStore",store);set("requestFactory",factory);set("conversationRepo",app);set("_errors",MutableStateFlow<List<ChatError>>(emptyList()))}
        val refused=kind=="refused"
        val ep=CodexSocketTest.Endpoint(emptyList(),true) {
            if (refused) listOf("""{"type":"error","status":400,"error":{"code":"model_not_found","message":"The 'gpt-6.3-astra' model is not supported when using Codex with a ChatGPT account."}}""")
            else listOf(echo,end)
        }
        manager.registerProvider("codex",ep.provider)
        val words="甲".repeat(18000)+"中段必须保留"+"乙".repeat(18000)
        val first=UIMessage.user("first 🧭")
        val old=UIMessage.assistant("secret tool data")
        val earlier=listOf(first,old)
        val card=UIMessage.user("classic"+classicVerbatimUserAppendix(earlier)).copy(isContextCheckpoint=true)
        val source=Conversation(assistantId=owner.id,config=ConversationConfig(chatModelId=model.id,reasoningLevel=ReasoningLevel.HIGH),messageNodes=(earlier+listOfNotNull(card.takeUnless {kind=="huge"},UIMessage.user(if(kind=="huge") words else "more"),UIMessage.assistant("history"))).map {it.toMessageNode()})
        val id=source.id; val session=sessions.acquire(id);session.initialize({source}); val saved=mutableListOf<Conversation>()
        val keep:suspend(Conversation)->Conversation={fork->
            val c=fork.withFirstForkInput(listOf(UIMessagePart.Text("newest")))
            JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(c)).also{ saved.add(it) }
        }
        try {
            val method=ChatService::class.java.declaredMethods.single{ it.name=="createAutoFork" }.apply {isAccessible=true}
            val result=runCatching {
                suspendCoroutineUninterceptedOrReturn<Conversation> { cc ->method.invoke(service,id,source,mode,{true},keep,cc)}
            }
            if (refused) {
                assertTrue(result.isFailure);assertTrue(saved.isEmpty());assertEquals(1,ep.sent.size)
                assertTrue(ep.posts.isEmpty());assertEquals(source,session.state.value)
                val error=checkNotNull(result.exceptionOrNull())
                assertTrue("gpt-6.3-astra" in error.message.orEmpty())
                assertTrue((if (mode==AutoCompressModelSource.FIXED) "固定压缩模型" else "当前对话模型") in error.message.orEmpty())
                assertFalse(error.canShortenSmartInput(200));assertFalse(error.isTemporarySummaryFailure())
                return
            }
            val next=result.getOrThrow()
            assertEquals(1,saved.size);assertEquals(next,saved.single());assertEquals(source,session.state.value);assertNotEquals(source.id,next.id)
            val msg=next.currentMessages;val after=msg.forSmartRequest().limitedWithSummary(1)
            assertEquals(1,ep.sent.size)
            val post=ep.sent.single();val v=ep.handshakes.single().header("version")
            assertFalse(post.toString().contains("secret tool data") && kind!="huge")
            val endInput=GenerationLoop(ContextWrapper(null),manager,Json).generateText(settings=settings,model=model,
                assistant=owner,messages=msg,tools=listOf(tool),conversationId=next.id,useReplyBriefs=true,truncationAutoResumeMax=0).last()
            assertTrue(endInput is GenerationChunk.Messages)
            assertEquals(2, ep.sent.size)
            assertEquals(next.id.toString(),ep.sent.last()["prompt_cache_key"]!!.jsonPrimitive.content)
            assertEquals(2,ep.handshakes.size)
            val sent=ep.sent.last();val wire=sent.getValue("input").jsonArray.filter{it.jsonObject["role"]==JsonPrimitive("user")}.map{it.jsonObject["content"]!!.jsonPrimitive.content}
            val expect=listOf(first.toText(),if(kind=="huge") words else "more",CodexCompaction.withSummaryPrefix("summary plus"),"newest")
            when(kind) {
                "other" -> {
                    assertEquals(next.id.toString(), post.getValue("prompt_cache_key").jsonPrimitive.content)
                    assertFalse(post.toString().contains("stub")); assertFalse(post.containsKey("tools"))
                    assertEquals("yes",ep.handshakes.first().header("X-Fixed")); assertNull(ep.handshakes.last().header("X-Fixed"))
                    assertTrue(wire==expect)
                }
                "session" -> assertEquals(id.toString(),post["prompt_cache_key"]!!.jsonPrimitive.content)
                "choice" -> {assertEquals(JsonPrimitive("none"),post["tool_choice"]);assertNull(sent["tool_choice"])}
                "version" -> {assertNotNull(v);assertNull(ep.handshakes.last().header("version"))}
                else -> {assertTrue(msg.map{it.toText()}==expect);assertTrue(after.map{it.toText()}==expect);assertTrue(wire==expect)}
            }
        } finally { ep.close(); job.cancel() }
    }
    @Test fun fixedRefusalLeavesBothSourceAndNextInputForManualRetry()=runBlocking {sample("refused",AutoCompressModelSource.FIXED)}
    @Test fun currentRefusalIsNotSilentlyRetriedWithAnotherModel()=runBlocking {sample("refused")}
    @Test fun differentFixedSupplierAndSameDisplayedNameRemainIsolated()=runBlocking {sample("other",AutoCompressModelSource.FIXED)}
    @Test fun classicThenSmartAuto()=runBlocking { sample("classic") }
    @Test fun pastBudget()=runBlocking { sample("huge",AutoCompressModelSource.FIXED) }
    @Test fun transferFromSource()=runBlocking { sample("session") }
    @Test fun textOnly()=runBlocking {sample("choice")}
    @Test fun compatibleVersion()=runBlocking {sample("version")}
}
