package me.rerere.rikkahub.data.acp

import io.ktor.http.*
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.parseAskUserQuestions
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class AcpField(val id:String,val title:String,val options:List<String>,val multi:Boolean=false,
    val type:String="string",val required:Boolean=true)
internal data class AcpQuestion(val chat:String,val title:String,val details:String,val fields:List<AcpField>,
    val answer:CompletableDeferred<JsonObject?>)
internal object AcpQuestions {
    private val pending=MutableStateFlow<List<AcpQuestion>>(emptyList())
    val items=pending.asStateFlow()
    fun add(q:AcpQuestion) = pending.update { it + q }
    fun remove(q:AcpQuestion) = pending.update { it - q }
    fun forChat(chat:String)=pending.value.firstOrNull { it.chat==chat }
    suspend fun ask(chat:String,title:String,details:String,fields:List<AcpField> = emptyList()):JsonObject? {
        if(!AcpSessions.interactive(chat)) return null
        val q=AcpQuestion(chat,title,details,fields,CompletableDeferred());add(q)
        if(!AcpSessions.interactive(chat)) q.answer.complete(null)
        return try { q.answer.await() } finally { remove(q) }
    }
}

private fun canonical(element:JsonElement):JsonElement = when(element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

internal fun acpRemoteDirectory(layout: me.rerere.workspace.WorkspaceLayout, relative:String):String {
    val absolute=layout.absolutePath(me.rerere.workspace.WorkspaceStorageArea.FILES,relative)
    // layoutOf uses normalizeAbsolute, the very same SSH function used by executeCommand.
    return me.rerere.workspace.ssh.SshWorkspaceBackend.layoutOf(absolute).workspaceDir
}
internal fun acpRelativeCwd(args:JsonObject,defaultCwd:String?):String {
    val base=defaultCwd.orEmpty().removePrefix("/workspace/").removePrefix("/workspace")
    return (args.str("cwd") ?: base).removePrefix("/workspace/").removePrefix("/workspace")
}
internal fun acpCallKey(name:String,args:JsonObject,defaultCwd:String?=null,backgroundAvailable:Boolean=false,
    effectiveDirectory:String?=null):String {
    val pathTool = name in setOf("workspace_publish_file","workspace_write_file","workspace_edit_file")
    val effective=if (name=="workspace_shell") buildJsonObject {
        put("command",args.str("command"))
        val cwd=acpRelativeCwd(args,defaultCwd)
            .replace('\\','/').trim().trimStart('/')
        put("cwd", effectiveDirectory ?: File("/",cwd).toPath().normalize().toString())
        put("run_in_background",backgroundAvailable && args.str("run_in_background")=="true")
        // Descriptive labels and wait time are not a different command.
    } else args
    val normalized = JsonObject(effective.mapValues { (k,v) ->
        when {
            pathTool && k=="path" && v is JsonPrimitive && v.isString -> JsonPrimitive(v.content.replace('\\','/').trim())
            name=="spawn_agent" && k=="task" && v is JsonPrimitive && v.isString -> JsonPrimitive(v.content.trim())
            else -> v
        }
    })
    return (name+":"+canonical(normalized)).fingerprint()
}

internal class AcpWork(private val turn:AcpChildTurn?=null) {
    @Volatile var hasAction=false
    @Volatile var session:String?=null
    private val previous=ConcurrentHashMap<String,JsonObject>()
    private val locks=ConcurrentHashMap<String,Mutex>()
    private val seen=ConcurrentHashMap.newKeySet<String>()
    private val replay=ConcurrentHashMap.newKeySet<String>()
    fun nextAttempt() { replay.addAll(seen) }
    suspend fun execute(key:String, block:suspend () -> JsonObject):JsonObject =
        locks.getOrPut(key){ Mutex() }.withLock {
            turn?.verify()
            if (key in replay || (key !in seen && turn!=null && !turn.committed.add(key))) {
                return@withLock previous[key] ?: acpToolError("上一轮已请求该操作，结果未确认，没有再次执行。")
            }
            seen.add(key);hasAction=true
            block().also { previous[key]=it }
        }
}
private fun acpToolError(text:String)=buildJsonObject { put("isError",true);putJsonArray("content") {add(acpText(text))} }
private fun acpRpcError(code:Int,reason:String)=buildJsonObject {put("code",code);put("message",reason)}
internal class AcpTools(private val chat:String,entries:List<Tool>,private val roots:List<File>,private val work:AcpWork,
    private val host:AcpHost?=null,
    private val delivered:suspend (UIMessagePart.Tool)->List<UIMessagePart> = {it.output}) {
    private val grant=entries as? AcpGrant
    // The normal app also completes & acknowledges a local tool before beginning the next.
    // Serialize one bridge only; independent conversations and child agents have their own bridges.
    private val delivery=Mutex()
    private val tools=entries.associateBy {it.name}
    private val secret="Bearer ${UUID.randomUUID()}${UUID.randomUUID()}"
    private var server:EmbeddedServer<CIOApplicationEngine,CIOApplicationEngine.Configuration>?=null
    private val lock=Mutex()
    private val calls=mutableMapOf<String,Pair<String,CompletableDeferred<JsonObject>>>()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    @Volatile private var stopped=false
    init { require(tools.size==entries.size) { "有重名的工具，请先区分名称" } }

    suspend fun start():JsonObject {
        check(server==null && !stopped)
        val running=embeddedServer(CIO,host="127.0.0.1",port=0) {
            routing {
                post("/mcp") {
                    val auth=call.request.headers[HttpHeaders.Authorization].orEmpty()
                    if(stopped || call.request.headers[HttpHeaders.Origin]!=null ||
                        !MessageDigest.isEqual(auth.toByteArray(),secret.toByteArray())) {
                        call.respond(HttpStatusCode.Forbidden);return@post
                    }
                    val req=try { Json.parseToJsonElement(call.receiveText()).jsonObject }
                    catch (e:CancellationException) {throw e} catch (_:Exception) {call.respond(HttpStatusCode.BadRequest); return@post}
                    val response=handle(req)
                    if(response==null) call.respond(HttpStatusCode.Accepted)
                    else call.respondText(response.toString(),ContentType.Application.Json)
                }
            }
        }
        server=running
        running.start(wait=false)
        val port=running.engine.resolvedConnectors().single().port
        return buildJsonObject {
            put("name","doushabao");put("type","http");put("url","http://127.0.0.1:$port/mcp")
            putJsonArray("headers") { add(buildJsonObject { put("name","Authorization");put("value",secret) }) }
        }
    }
    fun stop() {
        stopped=true;scope.cancel();server?.stop(0,1000);server=null
    }
    suspend fun handle(req:JsonObject):JsonObject? {
        val id=req["id"] as? JsonPrimitive ?: return null
        if (id==JsonNull || req.str("jsonrpc")!="2.0" || stopped) return null
        val args=req.obj("params") ?: JsonObject(emptyMap())
        fun frame(value:JsonObject, error:Boolean=false)=buildJsonObject {put("jsonrpc","2.0");put("id",id);put(if (error)"error" else "result",value)}
        return when(req.str("method")) {
            "initialize" -> frame(buildJsonObject {
                put("protocolVersion",args.str("protocolVersion")?.takeIf { it in listOf("2025-03-26","2025-06-18","2025-11-25") } ?: "2025-06-18")
                putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged",false) } }
                putJsonObject("serverInfo") {put("name","doushabao");put("version","1")}
            })
            "ping" -> frame(JsonObject(emptyMap()))
            "tools/list" -> frame(buildJsonObject { putJsonArray("tools") {
                tools.values.forEach { t -> add(buildJsonObject {
                    put("name",t.name);put("description",t.description)
                    val spec=t.parameters() as? InputSchema.Obj
                    putJsonObject("inputSchema") {
                        put("type","object");put("properties",spec?.properties ?: JsonObject(emptyMap()))
                        spec?.required?.let { required -> putJsonArray("required") {required.forEach { add(it) }} }
                    }
                }) }
            } })
            "tools/call" -> {
                val t=tools[args.str("name")] ?: return frame(acpRpcError(-32602,"未知工具"),true)
                val input=if ("arguments" !in args) JsonObject(emptyMap()) else args.obj("arguments") ?: return frame(acpRpcError(-32602,"工具参数错误"),true)
                val workspaceId=grant?.workspaceId
                val directory=if(t.name=="workspace_shell" && workspaceId!=null) {
                    checkNotNull(host).resolveDirectory(workspaceId,acpRelativeCwd(input,grant.defaultCwd))
                } else null
                val key=acpCallKey(t.name,input,grant?.defaultCwd,"workspace_shell_output" in tools,directory)
                val pending=lock.withLock {
                    val old=calls[id.toString()]
                    if(old!=null) {
                        if(old.first!=key) return frame(acpRpcError(-32602,"调用编号已被其他操作使用"),true)
                        old.second
                    } else {
                        val ticket=CompletableDeferred<JsonObject>(scope.coroutineContext.job)
                        calls[id.toString()]=key to ticket
                        scope.launch {
                            try {
                                val readOnly=t.name in me.rerere.rikkahub.data.ai.tools.workspaceQueryDescriptions ||
                                    t.name in setOf("workspace_read_file","workspace_list_files","workspace_search_text",
                                    "workspace_find_files","read_conversation_images","use_skill","list_agents","list_agent_images",
                                    "wait_agents","workspace_shell_output","list_agent_models")
                                val result=delivery.withLock {
                                    currentCoroutineContext().ensureActive()
                                    if (stopped || grant?.paused==true) throw CancellationException("本轮工具已暂停")
                                    if(readOnly)invokeTool(t,input) else work.execute(key) { invokeTool(t,input) }
                                }
                                ticket.complete(result)
                            }
                            catch(e:CancellationException) {ticket.cancel(e);throw e}
                            catch(_:Exception) {ticket.complete(acpToolError("工具没有完成，请检查输入和授权"))}
                        }
                        ticket
                    }
                }
                frame(pending.await())
            }
            else -> frame(acpRpcError(-32601,"不支持的方法"),true)
        }
    }
    private suspend fun invokeTool(t:Tool,input:JsonObject):JsonObject {
        if(t.name=="ask_user") {
            val questions=parseAskUserQuestions(input).map { AcpField(it.id,it.question,it.options,it.selectionType=="multi") }
            if(questions.isEmpty()) return acpToolError("没有可读的问题，请重新提供题干和选项")
            val answer=AcpQuestions.ask(chat,"反重力正在询问你","",questions) ?: return acpToolError("用户拒绝回答")
            val text = buildJsonObject {put("answers",answer)}.toString()
            delivered(UIMessagePart.Tool(UUID.randomUUID().toString(),t.name,input.toString(),listOf(UIMessagePart.Text(text)),
                me.rerere.ai.ui.ToolApprovalState.Answered(text)))
            return buildJsonObject {putJsonArray("content") {add(acpText(text))} }
        }
        if(t.needsApproval(input) && AcpQuestions.ask(chat,"允许这次调用 ${t.name}？",input.toString())==null) return acpToolError("用户拒绝了本次操作")
        currentCoroutineContext().ensureActive();check(!stopped)
        val operation=UUID.randomUUID().toString()
        val output=(grant?.executing(operation,t.name) { t.execute(input) } ?: t.execute(input))
            .ifEmpty { listOf(UIMessagePart.Text("工具执行完毕")) }
        val visible = delivered(UIMessagePart.Tool(operation,t.name,input.toString(),output))
        val parts = visible.mapNotNull { part ->
            when {
                part is UIMessagePart.Text -> acpText(part.text)
                t.name=="workspace_publish_file" -> null // Document/image for phone only, not an upload
                else -> acpMedia(part,roots)
            }
        }.ifEmpty { listOf(acpText("工具已返回，没有可显示的数据。")) }
        return buildJsonObject { put("content",JsonArray(parts)) }
    }
}
