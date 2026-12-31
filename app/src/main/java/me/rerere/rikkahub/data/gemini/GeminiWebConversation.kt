package me.rerere.rikkahub.data.gemini

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

// v1089: ephemeral, exact prefix match. Only hashes and Google receipts, never chat/file contents.
internal fun webFingerprint(bytes: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding()
    .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))

internal data class WebLine(val message: UIMessage, val tag: String = when (message.role) {
    MessageRole.USER -> "User"
    MessageRole.ASSISTANT -> "Assistant"
    else -> "System"
}) {
    val text get() = message.parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n") { it.text }
    val isToolResult get() = tag == "ToolResult"
    // For local media this observation must be checked against the actual encoded request.
    // These values are request-local and never enter the session cache.
    val observedImages = mutableMapOf<String, String>()
    suspend fun fingerprint(roots: List<File>): String {
        val context = currentCoroutineContext()
        context.ensureActive()
        val digest=MessageDigest.getInstance("SHA-256")
        fun field(s:String) {
            val bytes=s.toByteArray()
            digest.update("${bytes.size}:".toByteArray());digest.update(bytes)
        }
        field(tag);field(text)
        if ((message.role==MessageRole.USER && !message.isSynthetic) || tag=="Assistant" || tag=="ToolCall") {
            field(message.id.toString())
        }
        field("${message.isSynthetic && message.role == MessageRole.USER}:${message.isContextCheckpoint}:${message.fromGroupChat}:${message.fromRoundTable}")
        for (p in message.parts) {
            if (!isToolResult && (message.role!=MessageRole.USER || message.isSynthetic)) continue
            val url=when (p) {
                is UIMessagePart.Image -> p.url
                is UIMessagePart.Video -> { field(p.metadata.toString());p.url }
                else -> continue
            }
            field(p.javaClass.name);field(url)
            if (url.startsWith("file:",true)) {
                val file = try { resolveTrustedFile(url,roots) } catch (_: GeminiImageUnavailable) { null }
                field(if (file==null) "missing" else "${file.path}:${file.length()}:${file.lastModified()}")
                // A restored image can have the same name, length and mtime but different pixels.
                if (p is UIMessagePart.Image && file!=null) {
                    try {
                        val hash = MessageDigest.getInstance("SHA-256")
                        file.inputStream().use { stream ->
                            val buffer = ByteArray(64*1024)
                            while (true) {
                                context.ensureActive()
                                val n = stream.read(buffer)
                                if (n < 0) break
                                hash.update(buffer,0,n)
                            }
                        }
                        val content = hash.digest()
                        observedImages[url] = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(content)
                        digest.update(content)
                    } catch (_: java.io.IOException) { field("unavailable") }
                }
            }
        }
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }
}

internal data class WebPartialReceipt(
    val owner: String, val answer: kotlin.uuid.Uuid, val base: List<String>, val textHash: String, val ids: JsonArray,
)

internal class WebConversation(private val now: () -> Long = System::currentTimeMillis) {
    internal data class Receipt(val prefix:List<String>,val ids:JsonArray,val created:Long)
    private val rows = LinkedHashMap<String,Receipt>(16,.75f,true)

    // Consume once: an overlapping send, cancellation or a retry after an ambiguous response
    // must not append to a remote branch that may already have advanced.
    suspend fun begin(key: String?, lines: List<WebLine>, roots: List<File>,
                      chat: WebChatInput? = null): Step {
        val hashes=if (key!=null) lines.map { it.fingerprint(roots) } else emptyList()
        val hit = if (key!=null) synchronized(rows) { rows.remove(key) } else null
        // No global draft lookup. Even a failed attempt consumes its temporary continuation.
        val turn = chat?.turn
        val draft = turn?.partial
        turn?.partial = null
        val prefix = if (turn?.continuing == true && key != null && chat.answerId != null) {
            val base = turn.resumeBase
            val added = if (base != null) chat.size - base.size else 0
            if (base != null && added in 1..2 && base.indices.all { chat[it] === base[it] } &&
                chat.last().role == MessageRole.USER && chat.last().toText() == "继续" &&
                (added == 1 || chat[base.size].role == MessageRole.ASSISTANT) && lines.size >= added)
                hashes.dropLast(added) else null
        } else null
        if (prefix != null && draft != null && draft.owner == key && draft.answer == chat?.answerId &&
            prefix == draft.base && lines.size == prefix.size + 2 &&
            webFingerprint(lines[lines.lastIndex-1].text.toByteArray()) == draft.textHash) {
            return Step(key,hashes,Receipt(prefix,draft.ids,now()),lines.takeLast(1), prefix)
        }
        val previous=hit?.takeIf { now()-it.created in 0 until TimeUnit.HOURS.toMillis(12) &&
            it.prefix.size<hashes.size && it.prefix==hashes.subList(0,it.prefix.size) &&
            lines[it.prefix.size].let { first -> first.message.role==MessageRole.USER || first.isToolResult } }
        return Step(key,hashes,previous,lines.drop(previous?.prefix?.size ?: 0),prefix)
    }

    internal inner class Step(
        private val key: String?, private val hashes:List<String>, private val previous:Receipt?, val input:List<WebLine>,
        val resumePrefix: List<String>? = null,
    ) {
        val metadata get()=previous?.ids
        fun draft(ids:JsonArray?, text:String, chat:WebChatInput): WebPartialReceipt? {
            if (key == null || ids == null || chat.answerId == null) return null
            val earlier = if (resumePrefix != null && hashes.size == resumePrefix.size + 2)
                chat[chat.lastIndex - 1].toText() else ""
            return WebPartialReceipt(key,chat.answerId,resumePrefix ?: hashes,webFingerprint((earlier+text).toByteArray()),ids)
        }
        suspend fun commitVisible(ids:JsonArray, answer:UIMessage, origin:String?) {
            if (key == null || resumePrefix == null || answer.role != MessageRole.ASSISTANT) return
            val originalAnswer = webLines(listOf(answer),origin)
            val prefix = if (answer.getTools().isNotEmpty()) {
                // The original request may already end in calls from earlier steps. Only append
                // the visible text and the still-unexecuted tail; do not duplicate earlier results.
                originalAnswer.drop(originalAnswer.indexOfLast { it.isToolResult } + 1)
            } else originalAnswer
            if (prefix.isEmpty()) return
            save(Receipt(resumePrefix + prefix.map { it.fingerprint(emptyList()) },ids,now()))
        }
        private fun save(next: Receipt) {
            if (key == null) return
            synchronized(rows) {
                rows[key] = next
                if (rows.size > 128) rows.remove(rows.keys.first())
            }
        }
        suspend fun finish(ids:JsonArray?,text:String,actions:List<UIMessagePart.Tool>,answerId:kotlin.uuid.Uuid?) {
            if (key==null || ids==null || answerId==null) return
            val response = if (actions.isEmpty()) listOf(WebLine(UIMessage.assistant(text).copy(id=answerId)))
                else actions.map { it.webCallLine(answerId) }
            val next=Receipt(hashes+response.map { it.fingerprint(emptyList()) },ids,now())
            save(next)
        }
    }
}

// Image/TXT uploads are immutable. Bind every saved reference to the provider, actual
// login, chat and content digest. The caller reopens and checks original media before reuse.
internal class WebFileReferences(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Saved(val reference:String,val at:Long,var renewed:Boolean, var invalid:Boolean=false)
    private val files=LinkedHashMap<String,Saved>(16,.75f,true)
    private val locks=Array(16){Mutex()}
    suspend fun use(key:String?,upload:suspend ()->String):String {
        if (key==null) return upload()
        return locks[key.hashCode() and 15].withLock {
            currentCoroutineContext().ensureActive()
            val old=synchronized(files){files[key]?.takeIf { clock()-it.at in 0 until TimeUnit.MINUTES.toMillis(15) }}
            if (old!=null && !old.invalid) return@withLock old.reference
            val id=upload()
            currentCoroutineContext().ensureActive()
            synchronized(files){
                files[key]=Saved(id,clock(),old!=null)
                if (files.size>256) files.remove(files.keys.first())
            }
            id
        }
    }
    fun accepted(keys:List<String?>) = synchronized(files) {
        for (key in keys) if (key!=null) files[key]?.takeUnless { it.invalid }?.renewed=false
    }
    fun invalidate(key:String?) {
        if(key!=null) synchronized(files) { files[key]?.takeUnless { it.renewed }?.invalid=true }
    }
}

// A byte routing threshold, not a context limit. We keep all bytes, including the very last question.
internal const val WEB_TEXT_ATTACHMENT_BYTES=320_000
internal fun webAttachmentPrompt(latest:String?):String = buildString {
    append("请先完整阅读附件 message.txt，其中是本次对话资料和请求。按对话顺序回答最后的问题或处理最后的工具结果。")
    if (!latest.isNullOrBlank() && latest.length<=1024) append("\n本轮问题：$latest")
}

private val webNotices = setOf(
    "Gemini 目前无法回答。请稍后重试。", "Gemini 目前無法回答。請稍後再試。",
    "Gemini can't answer right now. Please try again later.", "Gemini can’t answer right now. Please try again later.",
)

internal fun String.webUnavailable() = trim() in webNotices
internal fun String.webNoticePrefix() = length <= 128 && webNotices.any { it.startsWith(trim()) }
