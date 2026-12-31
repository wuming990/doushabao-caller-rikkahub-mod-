package me.rerere.rikkahub.data.acp

import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import java.io.File
import java.net.URI
import java.net.URLConnection
import java.security.MessageDigest
import java.util.Base64

internal fun JsonObject.str(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(k: String) = get(k) as? JsonObject
internal fun JsonObject.rows(k: String) = (get(k) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
internal fun String.fingerprint() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).joinToString("") { "%02x".format(it) }
internal fun acpText(value: String) = buildJsonObject { put("type","text");put("text",value) }
internal fun acpOptions(cfg: JsonObject,key: String) = cfg.rows("configOptions").firstOrNull { it.str("id")==key }
private fun options(cfg: JsonObject,key: String): List<JsonObject> = acpOptions(cfg,key)?.rows("options").orEmpty().flatMap {
    it.rows("options").ifEmpty { listOf(it) }
}
internal fun acpModels(cfg: JsonObject): List<Model> = options(cfg,"model").ifEmpty {
    cfg.obj("models")?.rows("availableModels").orEmpty()
}.mapNotNull { row ->
    val id = (row.str("value") ?: row.str("modelId"))?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    Model(modelId=id,displayName=row.str("name")?.takeIf { it.isNotBlank() } ?: id,
        inputModalities=listOf(Modality.TEXT,Modality.IMAGE),abilities=listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        contextLength=row.str("contextWindow")?.toIntOrNull()?.takeIf { it>0 } ?: 0)
}.distinctBy { it.modelId }
internal fun selectAcpModel(cfg: JsonObject, target: String): String = acpModels(cfg).firstOrNull { it.modelId == target }?.modelId
    ?: error("当前 Google 账号未提供所选模型，请在供应商刷新模型后重新选择")
internal fun acpEffort(cfg: JsonObject, level: ReasoningLevel): String? {
    if (level==ReasoningLevel.AUTO) return null
    val opts = options(cfg,"thought_level")
    if (opts.isEmpty() && level==ReasoningLevel.OFF) return null
    val names = when (level) {
        ReasoningLevel.OFF -> listOf("off","none","disabled")
        ReasoningLevel.XHIGH -> listOf("xhigh","extrahigh")
        else -> listOf(level.effort.lowercase())
    }
    return opts.firstOrNull { row -> listOfNotNull(row.str("value"),row.str("name")).any {
        it.lowercase().removePrefix("thought_level_").removePrefix("level_").filter(Char::isLetterOrDigit) in names
    } }?.str("value") ?: error("所选模型不支持这个思考档位（包括关闭），请在对话中选择自动或官方可用档位")
}
internal fun acpUsage(result: JsonObject): TokenUsage? {
    val meta=result.obj("_meta")?.obj("antigravity")
    val u=result.obj("usage") ?: meta?.obj("turnUsage") ?: meta?.obj("usage") ?: result.obj("turnUsage") ?: return null
    fun n(vararg keys: String) = keys.firstNotNullOfOrNull { u.str(it)?.toIntOrNull()?.takeIf { v -> v >= 0 } }
    val prompt=n("inputTokens","input_tokens","promptTokenCount","promptTokens") ?: return null
    val output=n("outputTokens","output_tokens","completionTokens","candidatesTokenCount") ?: return null
    return TokenUsage(promptTokens=prompt,completionTokens=output,
        cachedTokens=n("cachedReadTokens","cached_read_tokens","cachedTokens","cachedContentTokenCount") ?: 0,
        totalTokens=n("totalTokens","total_tokens","totalTokenCount") ?: (prompt.toLong()+output).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        reasoningTokens=n("thoughtTokens","thought_tokens","thoughtsTokenCount","reasoningTokens") ?: 0)
}

internal fun acpMedia(part: UIMessagePart, roots: List<File>): JsonObject? {
    val uri = when(part) {
        is UIMessagePart.Image -> part.url
        is UIMessagePart.Audio -> part.url
        is UIMessagePart.Video -> {
            if (part.metadata?.containsKey("geminiWebVideoOwner") == true) return acpText("[Gemini 网页版视频，未附原片]")
            check(part.metadata?.containsKey("codexVideoOwner") != true) { "这段视频专属于原 Codex 通道，请在 ACP 重新选择视频" }
            part.url
        }
        is UIMessagePart.Document -> part.url
        else -> return null
    }
    val mime: String
    val encoded: String
    if (uri.startsWith("data:")) {
        mime=uri.substringAfter("data:").substringBefore(';')
        require(uri.startsWith("data:$mime;base64,") && mime.matches(Regex("[a-zA-Z0-9.+-]+/[a-zA-Z0-9.+-]+"))) { "附件格式错误" }
        encoded=uri.substringAfter(',')
    } else {
        val parsed=URI(uri)
        require(parsed.scheme=="file" && parsed.authority==null) { "反重力 ACP 需要本机附件，请将链接先另存再选择" }
        val file=File(parsed).canonicalFile
        check(roots.any { file.toPath().startsWith(it.canonicalFile.toPath()) } && file.isFile) { "附件已失效或不在本次允许的附件目录" }
        val runtime=Runtime.getRuntime()
        check(file.length() < (runtime.maxMemory()-runtime.totalMemory()+runtime.freeMemory()) / 9) { "手机当前可用内存不足，请缩短视频或减小附件后再发" }
        mime=(part as? UIMessagePart.Document)?.mime?.takeUnless { it.contains('*') } ?: URLConnection.guessContentTypeFromName(file.name)
            ?: when(part) { is UIMessagePart.Video -> "video/mp4";is UIMessagePart.Image -> "image/jpeg";is UIMessagePart.Audio -> "audio/mp4";else -> "application/octet-stream" }
        encoded=Base64.getEncoder().encodeToString(file.readBytes())
    }
    check(encoded.isNotBlank()) { "附件为空" }
    return buildJsonObject {
        when(part) {
            is UIMessagePart.Image, is UIMessagePart.Audio -> {
                put("type", if (part is UIMessagePart.Image) "image" else "audio"); put("mimeType",mime);put("data",encoded)
            }
            else -> {
                val name=(part as? UIMessagePart.Document)?.fileName ?: "video.${mime.substringAfter('/').filter(Char::isLetterOrDigit)}"
                put("type","resource"); putJsonObject("resource") {
                    put("uri",URI("file",null,"/attachments/"+name.substringAfterLast('/').replace('\\','_'),null).toASCIIString())
                    put("mimeType",mime);put("blob",encoded)
                }
            }
        }
    }
}

// Hash only information that can affect the visible history. IDs on generated system messages are transient.
internal fun acpHash(messages: List<UIMessage>): String {
    val md=MessageDigest.getInstance("SHA-256")
    fun append(s:String) { val bytes=s.toByteArray();md.update(bytes.size.toString().toByteArray());md.update(0.toByte());md.update(bytes) }
    for (m in messages) {
        append(m.role.name)
        if (m.role!=MessageRole.SYSTEM) append(m.id.toString())
        for (p in m.parts) if (p !is UIMessagePart.Reasoning) append(Json.encodeToString(UIMessagePart.serializer(),p))
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
internal data class AcpSaved(val officialId:String,val prefix:String,val answer:String) {
    fun matches(input:List<UIMessage>):Boolean {
        if(input.size<3 || input.last().role!=MessageRole.USER) return false
        val last=input[input.lastIndex-1]
        return last.role==MessageRole.ASSISTANT && last.replyBrief==null && !last.isContextCheckpoint &&
            last.parts.none { it !is UIMessagePart.Text && it !is UIMessagePart.Reasoning } &&
            last.parts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text}.fingerprint()==answer && acpHash(input.dropLast(2))==prefix
    }
}
internal fun acpPrompt(messages:List<UIMessage>,roots:List<File>,incremental:Boolean):JsonArray = buildJsonArray {
    val list=if(incremental) messages.takeLast(1) else messages
    list.forEachIndexed { i,m ->
        val last=i==list.lastIndex && m.role==MessageRole.USER
        val attachments=mutableListOf<JsonObject>()
        val body=buildString {
            for (p in m.parts) when(p) {
                is UIMessagePart.Text -> append(p.text)
                is UIMessagePart.Notice -> appendLine(p.text)
                is UIMessagePart.Tool -> if (p.isExecuted) {
                    appendLine("\n[此前工具 ${p.toolName} 已执行，以下是返回内容，不要重做]")
                    p.output.forEach { result -> if(result is UIMessagePart.Text) appendLine(result.text) else if (p.toolName != "workspace_publish_file") acpMedia(result,roots)?.let(attachments::add) }
                }
                is UIMessagePart.ServerTool -> if (p.isFinished) appendLine("\n[此前工具 ${p.toolName}：${p.status}] ${p.output ?: ""}")
                is UIMessagePart.Document -> if (m.parts.none { it is UIMessagePart.Text && it.text.contains("<UploadFile name=\"${p.fileName}\"") }) acpMedia(p,roots)?.let(attachments::add)
                else -> acpMedia(p,roots)?.let(attachments::add)
            }
        }
        if (body.isNotBlank()) add(acpText(if(last)body else "[${m.role.name}]\n$body\n"))
        attachments.forEach(::add)
    }
}.also { check(it.isNotEmpty()) { "没有可发送的内容" } }

internal class AcpEvents(private val prefix:String) {
    val text=StringBuilder()
    private var index=0
    private var kind=""
    var hasActions=false
    var lastUsage:TokenUsage?=null
    private val open=mutableSetOf<String>()
    fun read(update:JsonObject):List<StreamChunk> = buildList {
        val tag=update.str("sessionUpdate") ?: return@buildList
        if (tag != kind) { kind=tag;index++ }
        val id="$prefix-$index"
        when(tag) {
            "agent_message_chunk", "agent_thought_chunk" -> {
                val block=update.obj("content") ?: return@buildList
                if(block.str("type")=="image" && tag=="agent_message_chunk") {
                    block.str("data")?.let {
                        add(StreamChunk.ImageStart(id,block.str("mimeType") ?: "image/png"))
                        add(StreamChunk.ImageSnapshot(id,it)); add(StreamChunk.ImageEnd(id))
                    }; index++
                } else block.str("text")?.takeIf { it.isNotEmpty() }?.let {
                    if(tag=="agent_message_chunk") { text.append(it);add(StreamChunk.TextDelta(id,it)) }
                    else add(StreamChunk.ReasoningDelta(id,it))
                }
            }
            "tool_call", "tool_call_update" -> {
                hasActions=true
                val toolId="$prefix:"+(update.str("toolCallId") ?: return@buildList)
                if (open.add(toolId)) add(StreamChunk.ServerToolStart(toolId,update.str("title") ?: update.str("kind") ?: "反重力",update["rawInput"]))
                when(update.str("status")) {
                    "completed", "failed", "cancelled" -> {
                        open.remove(toolId)
                        add(StreamChunk.ServerToolEnd(toolId,update["rawInput"],update["rawOutput"] ?: update["content"],
                            if(update.str("status")=="completed") ServerToolStatus.COMPLETED else ServerToolStatus.FAILED))
                    }
                }
            }
            "usage_update" -> acpUsage(update)?.let { lastUsage=it; add(StreamChunk.Usage(it)) }
        }
    }
}
