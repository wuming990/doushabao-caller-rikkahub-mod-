package me.rerere.rikkahub.data.acp

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import java.io.Closeable
import java.io.IOException

internal class AcpFailure(val code:Int, message:String) : IllegalStateException(acpError(code,message)) {
    // v1090: generic RESOURCE_EXHAUSTED/429 or per-minute rate limiting is not a depleted plan.
    val quotaExhausted = code !in setOf(-32000,-32601,-32602) && isAcpPlanLimit(message)
}

private fun isAcpPlanLimit(detail: String): Boolean {
    val text=detail.lowercase().replace(Regex("""[\s_-]+""")," ").trim()
    // A recharge ETA may itself include minutes/seconds. Inspect the quota reason, not the ETA.
    val eta = Regex("""\b(?:resets?|refresh(?:es)?|replenish(?:es)?) (?:in|after)\s+(?:\d+(?:\.\d+)?\s*(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s|days?|d)(?![a-z])(?:\s*,?\s*(?:and\s+)?)?)+""")
    val diagnosis=eta.replace(text," ")
    val window="(?:weekly|daily|5 hour|five hour|subscription|plan)"
    val used="(?:exhausted|reached|exceeded|depleted)"
    // Reject throughput, concurrency or payload-size diagnoses even when another clause says quota.
    if (Regex("""disk|storage|concurren|context|input|output|length|tokens?\b|throughput|too long|requests?\s*/|rate ?limit|\b(?:minutes?|seconds?|secs?|mins?|rpm|tpm|qps|rps)\b|\d+\s*(?:s|m)\b|too many requests|限速|请求频率|并发|上下文""").containsMatchIn(diagnosis)) return false
    val named=Regex("""\b$window (?:usage |request |model )?(?:quota|limit) (?:has been |is )?$used\b|\b$used (?:your |the )?$window (?:usage )?(?:quota|limit)\b""")
    val explicitModel=Regex("""\b$used (?:your |the )?(?:quota|usage limit) for (?:this |the )?model\b|\b(?:quota|usage limit) $used for (?:this |the )?model\b""")
    return named.containsMatchIn(diagnosis) || explicitModel.containsMatchIn(diagnosis) ||
        Regex("""(?:模型|本周|本日|套餐)额度已(?:耗尽|用完)""").containsMatchIn(diagnosis)
}

/** Exactly one outstanding client request. While waiting, answer server RPCs on this same pipe. */
internal class AcpLink(private val child:AcpChild, private val chat:String) : Closeable {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val incoming=Channel<JsonObject>(32)
    private val writer=child.process.outputStream.bufferedWriter()
    var session:String?=null
    private var serial=0
    private var inTurn=false
    init {
        scope.launch { child.process.errorStream.discardOutput() }
        scope.launch {
            try {
                child.process.inputStream.bufferedReader().use { stream ->
                    while (isActive) {
                        val line=stream.readLine() ?: break
                        if(line.isBlank())continue
                        val value=Json.parseToJsonElement(line).jsonObject
                        if(value.str("jsonrpc")=="2.0") incoming.send(value)
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) {incoming.close(IOException("反重力组件返回了异常数据"))}
            finally { incoming.close(IOException("反重力会话连接已中断")) }
        }
    }
    private fun write(frame:JsonObject) {
        writer.write(frame.toString()); writer.newLine(); writer.flush()
    }
    suspend fun initialize():JsonObject {
        val result=call("initialize",buildJsonObject {
            put("protocolVersion",1)
            putJsonObject("clientInfo") { put("name","doushabao");put("version","1071") }
            putJsonObject("clientCapabilities") {
                put("terminal",false);putJsonObject("fs") {put("readTextFile",false);put("writeTextFile",false)}
                putJsonObject("elicitation") { putJsonObject("form") {} }
            }
        })
        check(result.str("protocolVersion")=="1") { "官方组件协议版本不匹配" }
        return result.obj("agentCapabilities") ?: JsonObject(emptyMap())
    }
    suspend fun call(method:String, args:JsonObject, update:suspend (JsonObject)->Unit = {}):JsonObject {
        val id=++serial
        if(method=="session/prompt") inTurn=true
        write(buildJsonObject {put("jsonrpc","2.0");put("id",id);put("method",method);put("params",args)})
        while (true) {
            currentCoroutineContext().ensureActive()
            val f=if(inTurn)incoming.receive() else withTimeoutOrNull(90000L){incoming.receive()}
                ?: throw IOException("反重力组件连接超时")
            val serverMethod=f.str("method")
            if(serverMethod!=null) {
                val params=f.obj("params") ?: JsonObject(emptyMap())
                if (f["id"] != null) answer(f.getValue("id"),serverMethod,params)
                else if (inTurn && session!=null && serverMethod=="session/update" && params.str("sessionId")==session) {
                    params.obj("update")?.let {update(it)}
                }
                continue
            }
            if(f["id"]!=JsonPrimitive(id))continue
            inTurn=false
            f.obj("error")?.let { throw AcpFailure(it.str("code")?.toIntOrNull() ?: -1,it.str("message").orEmpty()) }
            return f.obj("result") ?: error("反重力组件响应缺少结果")
        }
    }
    private suspend fun answer(id:JsonElement,method:String,p:JsonObject) {
        val same=p.str("sessionId")?.let { it==session } ?: (method=="elicitation/create")
        val result=when(method) {
            "session/request_permission" -> {
                val info=p.obj("toolCall")
                val allow=p.rows("options").firstOrNull { it.str("kind")=="allow_once" }?.str("optionId")
                val reject=p.rows("options").firstOrNull { it.str("kind")=="reject_once" }?.str("optionId")
                val selected=if(same && inTurn && allow!=null && AcpSessions.interactive(chat) &&
                    AcpQuestions.ask(chat,info?.str("title") ?: "允许官方助手进行这次操作？",info?.get("rawInput")?.toString().orEmpty())!=null)allow else reject
                buildJsonObject {putJsonObject("outcome") {
                    if(selected!=null) {put("outcome","selected");put("optionId",selected)} else put("outcome","cancelled")
                }}
            }
            "elicitation/create" -> {
                val schema=p.obj("requestedSchema")
                val req=(schema?.get("required") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                val fields=schema?.obj("properties")?.mapNotNull { (name,value) ->
                    val spec=value as? JsonObject ?: return@mapNotNull null
                    val type=spec.str("type") ?: "string"
                    val choices=if(type=="boolean") listOf("true","false") else ((spec.obj("items") ?: spec)["enum"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    AcpField(name,spec.str("title") ?: spec.str("description") ?: name,choices,type=="array",type,name in req)
                }.orEmpty()
                val value=if(same && inTurn && fields.isNotEmpty() && AcpSessions.interactive(chat))
                    AcpQuestions.ask(chat,"反重力正在询问你",p.str("message").orEmpty(),fields) else null
                buildJsonObject {if(value!=null){put("action","accept");put("content",value)}else put("action","decline")}
            }
            else -> null
        }
        write(buildJsonObject {put("jsonrpc","2.0");put("id",id)
            if(result==null) putJsonObject("error") {put("code",-32601);put("message","Unsupported client method")}
            else put("result",result)
        })
    }
    override fun close() {
        if(inTurn && session!=null) runCatching { write(buildJsonObject {
            put("jsonrpc","2.0");put("method","session/cancel");putJsonObject("params"){put("sessionId",session)}
        }) }
        scope.cancel();incoming.cancel();child.close()
    }
}
