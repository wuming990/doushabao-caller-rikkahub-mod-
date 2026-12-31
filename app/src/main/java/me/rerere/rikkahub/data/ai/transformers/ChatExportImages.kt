package me.rerere.rikkahub.data.ai.transformers

import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.DocumentReader

private const val READ = "read_export_image"
private const val RECEIPT = "chatExportRead"
private const val SPEAKER = """\*\*(?:User|Assistant|【经典压缩总结】|【智能压缩总结】)\*\* · \*[^\r\n]*\*:"""
private val exportHeader = Regex("""\r?\n\r?\n\*Exported on [^\r\n]*\*(<!--doushabao:chat-->)?\r?\n\r?\n$SPEAKER""")
private val titleBreak = Regex("""(?m)^[ \t]*(?:`{3}|~{3}|# )""")
private val endOfMessage = Regex("""\r?\n\r?\n---(?:\r?\n|$)""")
private val messageBoundary = Regex("""---\r?\n$SPEAKER""")
private const val PHOTO_TAG = "<!--doushabao:photo-->"
private val dataHeader = Regex("""data:image/([A-Za-z0-9.+_-]++);base64,""", RegexOption.IGNORE_CASE)
private val wrappers = listOf("![Image](", "![Tool Image](")

// These are the actual raster formats emitted by the exporter. No Android bitmap allocation
// (in particular no unbounded width x height expansion) is needed to check the container.
private fun String.rasterUrl(): String? {
    val header = dataHeader.matchAt(this, 0) ?: return null
    val payload = substring(header.range.last + 1).let { data ->
        if (data.any { it.isWhitespace() }) data.filterNot { it.isWhitespace() } else data
    }
    val bytes = try { java.util.Base64.getDecoder().decode(payload) } catch (_: IllegalArgumentException) { return null }
    fun at(pos: Int, signature: String) = pos >= 0 && pos + signature.length <= bytes.size &&
        signature.indices.all { i -> bytes[pos+i].toInt() and 255 == signature[i].code }
    val mime = header.groupValues[1].lowercase()
    val valid = when (mime) {
        "png" -> bytes.size >= 45 && at(0,"\u0089PNG\r\n\u001a\n") && at(12,"IHDR") && at(bytes.size-8,"IEND\u00aeB`\u0082")
        "jpeg", "jpg" -> bytes.size >= 32 && at(0,"\u00ff\u00d8\u00ff") && at(bytes.size-2,"\u00ff\u00d9") &&
            (2 until bytes.lastIndex).any { bytes[it].toInt() == -1 && bytes[it+1].toInt() == -38 }
        "gif" -> bytes.size >= 14 && (at(0,"GIF89a") || at(0,"GIF87a")) && at(bytes.size-1,";")
        "webp" -> bytes.size >= 25 && at(0,"RIFF") && at(8,"WEBP") &&
            (at(12,"VP8 ") || at(12,"VP8L") || at(12,"VP8X"))
        else -> false
    }
    if (!valid) return null
    return if (payload.length == length - header.range.last - 1) this else header.value + payload
}

private fun UIMessage.attachmentOwner() = role == MessageRole.USER && !isSynthetic &&
    !isContextCheckpoint && !isSmartCompressionSummary && !fromRoundTable && !fromGroupChat

// v1087: recognize the actual attachment lines in exported chats, including old exports.
// Never scan ordinary text for naked data URIs and never follow links. A marker on new
// attachments keeps them distinguishable even after unfinished Markdown in a prior reply.
internal suspend fun String.exportImageView(register: ((Int, String) -> String)? = null): String =
    exportImageView(currentCoroutineContext(), register)

// Paging and search need stable offsets even after an attachment leaves the image window.
// Keep just the ordinal in this view; the preview lists the session's usable ids separately.
internal fun String.exportDocumentView(context: CoroutineContext): String =
    renderExportImages(context, null, documentView = true)

internal fun String.exportImageIndex(context: CoroutineContext, register: (Int, String) -> String): String =
    buildString { this@exportImageIndex.renderExportImages(context, register, imageIndex = this) }

internal fun String.exportImageView(context: CoroutineContext, register: ((Int, String) -> String)?): String =
    renderExportImages(context, register)

private fun String.renderExportImages(
    context: CoroutineContext,
    register: ((Int, String) -> String)?,
    documentView: Boolean = false,
    imageIndex: StringBuilder? = null,
): String {
    if (!startsWith("# ") && !startsWith("\uFEFF# ")) return this
    if (wrappers.none { contains(it) }) return this
    val header = exportHeader.find(this) ?: return this
    // Legacy titles could span lines. A nested tutorial heading/fence before the timestamp
    // is not our file. New files explicitly identify the real attachment rows.
    val title = substring(indexOf('#') + 2, header.range.first)
    if (titleBreak.containsMatchIn(title.substringAfter('\n', ""))) return this
    val markedExport = header.groups[1] != null
    fun closeInLine(start: Int, end: Int): Int? {
        for (i in start until end) if (this[i] == ')') return i
        return null
    }
    val text = StringBuilder()
    var cursor = header.range.last + 1
    var from = 0
    var index = 0
    // In unmarked legacy records a trailing run of attachment lines can follow an
    // unfinished code block. Defer the whole run until its terminator, never look ahead
    // through the rest of the document per photo. A closing fence keeps examples literal.
    data class Candidate(val start: Int, val body: Int, val close: Int)
    val pending = mutableListOf<Candidate>()
    var pendingNext = -1
    fun image(start: Int, body: Int, close: Int?, after: Int) {
        index++
        if (imageIndex == null) text.append(this, from, start)
        if (documentView) {
            text.append("[图片").append(index).append(']')
            from = after
            return
        }
        val value = if (close == null) null else substring(body, close).rasterUrl()
        // The index pass only registers valid pictures, without copying the whole long document again.
        if (imageIndex != null) {
            if (value != null && register != null) {
                imageIndex.appendLine("[图片$index，可用 $READ 查看，image_id=${register(index, value)}]")
            }
            return
        }
        val label = when {
            value == null -> "图片数据不完整或格式不支持"
            register == null -> "图片保留在原文件，当前未提供按需看图工具"
            else -> "可用 $READ 查看，image_id=" + register(index, value)
        }
        text.append("[图片").append(index).append("，").append(label).append(']')
        from = after
    }
    var fence: Char? = null
    var width = 0
    while (cursor < length) {
        context.ensureActive()
        val start = cursor
        if (start != pendingNext) pending.clear()
        val lineEnd = indexOf('\n', start).let { if (it == -1) length else it }
        cursor = lineEnd + 1
        if (this[start] == '-' && (startsWith("\n\n",start - 2) || startsWith("\r\n\r\n",start - 4)) &&
            messageBoundary.matchesAt(this, start)) {
            fence = null
            continue
        }
        var lead = start
        while (lead < lineEnd && lead - start < 3 && this[lead] == ' ') lead++
        val ch = getOrNull(lead)
        if (ch == '`' || ch == '~') {
            var end = lead + 1
            while (end < lineEnd && this[end] == ch) end++
            if (fence == null && end - lead >= 3 && (ch != '`' || (end until lineEnd).none { this[it] == '`' })) {
                fence = ch; width = end - lead
            } else if (fence == ch && end - lead >= width && substring(end, lineEnd).isBlank()) fence = null
            continue
        }
        val wrapper = wrappers.firstOrNull { startsWith(it, start) } ?: continue
        val body = start + wrapper.length
        if (!startsWith("data:image/", body, ignoreCase = true) && !startsWith("null)", body)) continue
        var stop = lineEnd
        var close = closeInLine(body, stop)
        // Older encoders can wrap a long image. Consume the entire field, not just the
        // first valid Base64 run, without eating the following paragraphs if it is broken.
        while (close == null && cursor < length) {
            context.ensureActive()
            val e = indexOf('\n', cursor).let { if (it == -1) length else it }
            val pos = closeInLine(cursor, e)
            val end = pos ?: e
            if (end == cursor && pos == null) break
            if (startsWith("---",cursor) || startsWith("![",cursor) || startsWith("```",cursor) || startsWith("~~~",cursor)) break
            // Consume long corrupted runs too, but not a following paragraph if ')' went missing.
            var letters = 0
            var invalid = false
            for (j in cursor until end) when (this[j]) {
                in 'a'..'z', in 'A'..'Z', in '0'..'9', '+', '/', '=' -> letters++
                ' ', '\t', '\r' -> Unit
                else -> invalid = true
            }
            if (invalid && (letters < 16 || letters < (end - cursor) / 2)) break
            if (pos == null && letters < 16 && (e == length || getOrNull(e + 1) == '\n')) break
            close = pos; stop = e; cursor = e + 1
        }
        val tagged = close != null && startsWith(PHOTO_TAG, close + 1)
        if (markedExport && !tagged && close != null) continue
        if (fence != null && !tagged) {
            if (markedExport || close == null || (close + 1 != stop &&
                    !(close + 2 == stop && this[close + 1] == '\r'))) continue
            pending.add(Candidate(start, body, close))
            pendingNext = cursor
            if (!endOfMessage.matchesAt(this, close + 1)) continue
            for (candidate in pending) {
                context.ensureActive()
                image(candidate.start, candidate.body, candidate.close, candidate.close + 1)
            }
            pending.clear()
        } else {
            pending.clear()
            image(start, body, close, if (close == null) stop else close + 1 + if (tagged) PHOTO_TAG.length else 0)
        }
    }
    return if (from == 0) this else text.append(this, from, length).toString()
}

// One generation, never a singleton. Store just short receipts in conversation history,
// attach the actual image only in the outgoing copy for this answer, like video replay.
internal class ChatExportImages : InputMessageTransformer {
    companion object {
        fun create(model: Model, provider: ProviderSetting?, messages: List<UIMessage>): ChatExportImages? {
            val webTools = provider is ProviderSetting.GeminiWeb && provider.enableWebTools
            if (!webTools && (provider is ProviderSetting.AntigravityAcp || ModelAbility.TOOL !in model.abilities ||
                Modality.IMAGE !in model.inputModalities)) return null
            if (messages.none { it.attachmentOwner() && it.parts.any { p -> p is UIMessagePart.Document } }) return null
            return ChatExportImages()
        }
    }

    private data class Photo(val owner: Uuid, val document: UIMessagePart.Document, val url: String)
    private data class Request(val id: String, val photo: Photo, var delivered: Boolean = false)
    private var visible = emptyMap<String, Photo>()
    private val requests = mutableMapOf<String, Request>()
    private var allowedPending = emptySet<String>()
    fun hasImages() = visible.isNotEmpty()
    fun waiting() = requests.values.any { !it.delivered }

    fun beforeWindow(history: List<UIMessage>) {
        allowedPending = emptySet()
        if (!waiting()) return
        val active = history.drop(history.indexOfLast { it.isContextCheckpoint } + 1)
        allowedPending = requests.filterValues { req ->
            !req.delivered && active.any { m ->
                m.id == req.photo.owner && m.attachmentOwner() && req.photo.document in m.parts
            }
        }.keys.toSet()
    }

    internal var documentReader: DocumentReader? = null

    private fun readDocument(document: UIMessagePart.Document) =
        documentReader?.read(document)?.promptText() ?: DocumentAsPromptTransformer.readDocumentContent(document)

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) =
        DocumentAsPromptTransformer.expand(messages, this, ctx.canReadDocuments, ::readDocument)

    internal class Window {
        private val map = linkedMapOf<String, Photo>()
        suspend fun format(message: UIMessage, doc: UIMessagePart.Document, raw: String): String =
            raw.exportImageView(registerFor(message, doc))

        fun registerFor(message: UIMessage, doc: UIMessagePart.Document): ((Int, String) -> String)? {
            if (!message.attachmentOwner()) return null
            return { index, bytes ->
                // Use the attachment identity, not a global ordinal which may point at a different
                // file after history slides. No local path is sent as the lookup key.
                val hash = MessageDigest.getInstance("SHA-256")
                hash.update(message.id.toString().toByteArray())
                hash.update(doc.url.toByteArray())
                hash.update(bytes.toByteArray())
                val id = "p${hash.digest().toHexString().take(16)}_$index"
                map[id] = Photo(message.id, doc, bytes)
                id
            }
        }
        suspend fun finish(
            session: ChatExportImages, messages: List<UIMessage>, read: (UIMessagePart.Document) -> String,
        ): List<UIMessage> {
            session.visible = map
            // A failed read / changed file that is still in the window is NOT a window slide.
            // If the message actually slid out, verify its attachment again, without making
            // it available for new reads. Only this generation's pending receipt can use it.
            val outside = Window()
            val verified = mutableSetOf<Pair<Uuid, UIMessagePart.Document>>()
            for (key in session.allowedPending) {
                val photo = session.requests[key]?.photo ?: continue
                if (messages.any { it.id == photo.owner } || !verified.add(photo.owner to photo.document)) continue
                outside.format(UIMessage.user("").copy(id = photo.owner), photo.document, read(photo.document))
            }
            return session.deliver(messages, outside.map)
        }
    }

    private fun deliver(messages: List<UIMessage>, outside: Map<String, Photo>): List<UIMessage> {
        val used = mutableSetOf<String>()
        val result = messages.map { m ->
            if (m.role != MessageRole.ASSISTANT || m.parts.none { it is UIMessagePart.Tool && it.toolName == READ }) m
            else m.copy(parts = m.parts.map part@{ part ->
                if (part !is UIMessagePart.Tool || part.toolName != READ) return@part part
                val receipt = part.output.singleOrNull() as? UIMessagePart.Text ?: return@part part
                val key = (receipt.metadata?.get(RECEIPT) as? JsonPrimitive)?.content ?: return@part part
                val request = requests[key]
                if (request != null && imageId(part.inputAsJson()) == request.id &&
                    (visible[request.id] == request.photo || (!request.delivered && key in allowedPending && outside[request.id] == request.photo)) && used.add(key)) {
                    request.delivered = true
                    part.copy(output = part.output + UIMessagePart.Image(request.photo.url))
                } else part.copy(output = listOf(UIMessagePart.Text("${receipt.text}（历史记录，本次未附图片）")))
            })
        }
        requests.keys.retainAll(used)
        allowedPending = emptySet()
        return result
    }

    // An approval resumes at execution, before any model request. Rebuild the index from
    // the still-visible attachments, not from previous task state or tool-supplied paths.
    suspend fun prepareResumedBatch(
        waiting: List<UIMessagePart.Tool>, visibleMessages: List<UIMessage>,
        read: (UIMessagePart.Document) -> String = ::readDocument,
    ) {
        if (waiting.none { it.toolName == READ && !it.isExecuted }) return
        val docs = visibleMessages.filter { it.attachmentOwner() && it.parts.any { p -> p is UIMessagePart.Document } }
        DocumentAsPromptTransformer.expand(docs, this, read)
    }

    private fun imageId(args: JsonElement) = ((args as? JsonObject)?.get("image_id") as? JsonPrimitive)?.content

    val tool = Tool(
        name = READ,
        description = "View an embedded picture from an attached chat export by its image_id. Call for the relevant image when you need its visual details. The text markers alone are not the picture.",
        parameters = { InputSchema.Obj(buildJsonObject {
            putJsonObject("image_id") { put("type", "string") }
        }, required = listOf("image_id")) },
        execute = { args ->
            currentCoroutineContext().ensureActive()
            val id = imageId(args)
            val photo = id?.let { visible[it] }
            if (id == null || photo == null) {
                listOf(UIMessagePart.Text("当前对话附件里找不到该图片，请核对图片编号。"))
            } else {
                val ticket = Uuid.random().toString()
                synchronized(requests) { requests[ticket] = Request(id, photo) }
                listOf(UIMessagePart.Text("已选取附件图片 $id", buildJsonObject { put(RECEIPT, ticket) }))
            }
        },
    )
}
