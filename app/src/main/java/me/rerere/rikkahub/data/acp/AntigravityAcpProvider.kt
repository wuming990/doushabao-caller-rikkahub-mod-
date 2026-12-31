package me.rerere.rikkahub.data.acp

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object AcpSessions {
    private val visible=ConcurrentHashMap.newKeySet<String>()
    fun attach(id:String) { visible.add(id) }
    fun detach(id:String) {
        visible.remove(id)
        AcpQuestions.items.value.filter {it.chat==id}.forEach { it.answer.complete(null) }
    }
    fun interactive(chat:String)=chat in visible
    private val saved=ConcurrentHashMap<String,AcpSaved>()
    // Weak values: concurrent callers hold a strong reference until leaving withLock.
    private val locks=mutableMapOf<String,java.lang.ref.WeakReference<Mutex>>()
    @Synchronized fun lock(key:String):Mutex {
        locks.entries.removeAll { it.value.get()==null }
        return locks[key]?.get() ?: Mutex().also { locks[key]=java.lang.ref.WeakReference(it) }
    }
    fun take(key:String)=saved.remove(key)
    fun remember(key:String,value:AcpSaved) { saved[key]=value }
    @Synchronized fun forget() { AcpGrant.generation.incrementAndGet(); saved.clear() }
}

internal class AntigravityAcpProvider(private val host:AcpHost) : Provider<ProviderSetting.AntigravityAcp> {
    private fun entry(cwd:String,mcp:JsonObject?,previous:String?=null) = buildJsonObject {
        put("cwd",cwd);putJsonArray("mcpServers") {if(mcp!=null)add(mcp)}
        if(previous!=null)put("sessionId",previous)
    }
    override suspend fun listModels(providerSetting:ProviderSetting.AntigravityAcp):List<Model> = withContext(Dispatchers.IO) {
        AcpLink(host.open("catalog"),"catalog").use { link ->
            val caps=link.initialize()
            val state=link.call("session/new",entry("/projects/catalog",null))
            val list=acpModels(state)
            if(state.str("sessionId")!=null && caps.obj("sessionCapabilities")?.containsKey("close")==true) {
                link.call("session/close", buildJsonObject {put("sessionId",state.str("sessionId"))})
            }
            check(list.isNotEmpty()) { "官方未返回可用模型，请检查账号和可用额度" };list
        }
    }
    override suspend fun generateText(providerSetting:ProviderSetting.AntigravityAcp,messages:List<UIMessage>,params:TextGenerationParams):TextGenerationResult {
        val handler=StreamChunkHandler(params.model)
        var collected=listOf(UIMessage(role=MessageRole.ASSISTANT,parts=emptyList()))
        streamText(providerSetting,messages,params).collect { collected=handler.handle(collected,it) }
        val last=collected.last()
        return TextGenerationResult(last.id.toString(),params.model.modelId,last,last.finishReason,handler.reportedUsage)
    }
    private suspend fun configure(link:AcpLink,state:JsonObject,params:TextGenerationParams) {
        val id=checkNotNull(link.session)
        val target=selectAcpModel(state,params.model.modelId)
        var current=state
        suspend fun set(key:String,value:String) {
            if (acpOptions(current,key)?.str("currentValue")==value) return
            val next=link.call("session/set_config_option",buildJsonObject {
                put("sessionId",id);put("configId",key);put("value",value)
            })
            if(next["configOptions"]!=null) {
                // A config response may be only the changed entries: never erase the existing mode.
                val delta=next.rows("configOptions")
                val retained=current.rows("configOptions").filter { old -> delta.none { it.str("id")==old.str("id") } }
                current=JsonObject(current+next+mapOf("configOptions" to JsonArray(retained+delta)))
            }
            val confirmed=acpOptions(next,key)?.str("currentValue")
            check(confirmed==value) { "官方未接受所选的模型或思考档位，请刷新列表" }
        }
        if(acpOptions(state,"model")!=null) set("model",target)
        else if(state.obj("models")?.str("currentModelId")!=target) link.call("session/set_model",buildJsonObject {
            put("sessionId",id);put("modelId",target)
        })
        acpEffort(current,params.reasoningLevel)?.let { set("thought_level",it) }
        val mode = acpOptions(current,"mode")
        if(mode!=null && mode.str("currentValue")!="default") {
            check(mode.rows("options").any { it.str("value")=="default" }) { "官方没有提供常规审批模式，本次未提交" }
            set("mode","default")
        }
    }
    override suspend fun streamText(providerSetting:ProviderSetting.AntigravityAcp,messages:List<UIMessage>,params:TextGenerationParams):Flow<StreamChunk> = channelFlow<Result<StreamChunk>> {
        try {
        val chat=params.sessionId ?: UUID.randomUUID().toString()
        val grant=params.tools as? AcpGrant
        val epoch=grant?.identity ?: (params.tools as? AcpTextOnly)?.identity ?: AcpGrant.generation.get()
        // v1090: bind both official session and launched HOME to the same account.
        val actual=host.stamp()
        val selected=grant?.profile(actual) ?: actual
        val key=listOf(epoch.toString(),selected?.id.orEmpty(),providerSetting.id.toString(),chat,params.model.id.toString(),params.model.modelId,
            params.reasoningLevel.name,if(grant==null) "background" else "chat",grant?.joinToString("|"){it.name}.orEmpty()).joinToString(":").fingerprint()
        val project="chat-$key"
        val cwd="/projects/$project"
        val work=grant?.begin(key) ?: AcpWork()
        AcpSessions.lock(key).withLock {
            currentCoroutineContext().ensureActive()
            val old=AcpSessions.take(key)?.takeIf { it.matches(messages) }
            val interrupted=work.session?.takeIf {work.hasAction}
            val previous=interrupted ?: old?.officialId
            val bridge=if(grant==null || grant.isEmpty())null else AcpTools(chat,grant,host.attachmentRoots,work,host) { part ->
                grant.result(part) { send(Result.success(it)) }
            }
            val events=AcpEvents(UUID.randomUUID().toString())
            try {
                AcpLink(host.openFor(project,selected),if(grant?.child==true) "agent:$chat" else chat).use { pipe ->
                    grant?.verify()
                    if (epoch!=AcpGrant.generation.get()) throw AcpLoggedOut()
                    val caps=pipe.initialize()
                    if(bridge!=null)check(caps.obj("mcpCapabilities")?.str("http")=="true") { "官方组件未提供工具连接能力" }
                    val server=bridge?.start()
                    val canResume=caps.obj("sessionCapabilities")?.containsKey("resume")==true
                    var resumed=previous!=null && canResume
                    val state=if(previous!=null && canResume) {
                        try {pipe.call("session/resume",entry(cwd,server,previous))}
                        catch(e:AcpFailure) {
                            if(e.code!=-32002 || interrupted!=null)throw e
                            resumed=false;pipe.call("session/new",entry(cwd,server))
                        }
                    } else {
                        check(interrupted==null) { "已执行操作，官方无法恢复会话，请先核对结果" }
                        pipe.call("session/new",entry(cwd,server))
                    }
                    val sid=state.str("sessionId") ?: previous?.takeIf { resumed } ?: error("官方没有返回会话编号")
                    check(!resumed || sid==previous) { "恢复的官方会话与原会话不一致" }
                    pipe.session=sid
                    configure(pipe,state,params)
                    val prompt=if(interrupted!=null) buildJsonArray {
                        val instruction=if(grant?.regenerateThisAttempt==true)
                            "请重新生成刚才中断的最后一段完整回复，从这一段的开头写到结尾。已完成的操作和交付仍然有效，不要重复执行。"
                        else "继续"
                        add(acpText(instruction))
                    }
                        else acpPrompt(messages,host.attachmentRoots,resumed)
                    val payload=buildJsonObject {
                        put("sessionId",sid)
                        putJsonArray("prompt") {
                            if(bridge!=null && !resumed) add(acpText("豆沙包的工作区和本机功能使用已连接的 doushabao 工具；官方程序当前目录是独立空目录，不是用户项目。"))
                            prompt.forEach { add(it) }
                        }
                    }
                    work.session=sid
                    val turn=try { pipe.call("session/prompt",payload) { item ->
                        events.read(item).forEach { chunk ->
                            if(chunk is StreamChunk.ServerToolStart) work.hasAction=true
                            if (grant==null && chunk is StreamChunk.ServerToolStart) error("仅生成文字时不能用工具结果替代摘要")
                            send(Result.success(chunk))
                        }
                    }
                    } catch (e:AcpFailure) {
                        if (!providerSetting.connectionProbe && selected!=null && e.quotaExhausted) {
                            currentCoroutineContext().ensureActive()
                            grant?.releaseEmptyAttempt()
                            try { host.exhausted(selected) } catch(c:CancellationException){throw c} catch(_:Exception) { /* original error */ }
                        }
                        throw e
                    }
                    acpUsage(turn)?.let { if(it!=events.lastUsage) send(Result.success(StreamChunk.Usage(it))) }
                    val reason=when(turn.str("stopReason")) {
                        "end_turn" -> "stop"
                        "max_tokens" -> "length"
                        "cancelled" -> throw CancellationException("已停止反重力本轮回复")
                        "refusal" -> "refusal"
                        "max_turn_requests" -> throw IOException("反重力本轮请求次数已达上限")
                        else -> throw IOException("反重力未确认本轮结束")
                    }
                    if(reason=="stop" && events.text.isNotBlank() && !events.hasActions && !work.hasAction) {
                        AcpSessions.remember(key,AcpSaved(sid,acpHash(messages),events.text.toString().fingerprint()))
                    }
                    send(Result.success(StreamChunk.Finish(finishReason=reason,model=params.model.modelId)))
                }
            } finally { withContext(NonCancellable+Dispatchers.IO) {bridge?.stop()} }
        }
        } catch (e:CancellationException) { throw e }
        catch (e:Exception) {
            // Preserve the order of records and a later disconnect across the channel boundary.
            send(Result.failure(e))
        }
    }.flowOn(Dispatchers.IO).transform { frame ->
        // The end/error marker comes after queued replies. Recover a committed file card even
        // if the MCP coroutine was cancelled while waiting for space in a full channel.
        val grant=params.tools as? AcpGrant
        if (frame.isFailure || frame.getOrNull() is StreamChunk.Finish) {
            grant?.pendingOutputs()?.forEach { output ->
                currentCoroutineContext().ensureActive()
                if (grant.resultOf(output)!=null) emit(output)
            }
        }
        val value=frame.getOrThrow()
        if (value !is StreamChunk.ToolCallOutput || grant?.resultOf(value)!=null) emit(value)
    }
}
