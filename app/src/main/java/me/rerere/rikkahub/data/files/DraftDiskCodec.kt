package me.rerere.rikkahub.data.files

import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.utils.JsonInstant

// v1057: keep a reference to an original message, not a new copy of its reasoning, tools or inline images.
@OptIn(ExperimentalSerializationApi::class)
private fun sourceDigest(parts: List<UIMessagePart>): String {
    val sha = MessageDigest.getInstance("SHA-256")
    val sink = object : OutputStream() { override fun write(b: Int) {} ; override fun write(b: ByteArray, off: Int, len: Int) {} }
    DigestOutputStream(sink, sha).use { JsonInstant.encodeToStream(ListSerializer(UIMessagePart.serializer()), parts, it) }
    return sha.digest().joinToString("") { "%02x".format(it) }
}

private fun attachmentRef(p: UIMessagePart): JsonObject? {
    val (kind, url) = when (p) {
        is UIMessagePart.Image -> "image" to p.url
        is UIMessagePart.Video -> "video" to p.url
        is UIMessagePart.Audio -> "audio" to p.url
        is UIMessagePart.Document -> "document" to p.url
        else -> return null
    }
    if (url.isBlank() || url.startsWith("data:", ignoreCase = true)) return null
    return buildJsonObject {
        put("kind", kind); put("url", url)
        // v1067: only this routing marker travels with a new video draft, not arbitrary metadata.
        if (p is UIMessagePart.Video) (p.metadata?.get("codexVideoOwner") as? JsonPrimitive)?.let {
            put("codexVideoOwner", it)
        }
        // v1088: keep only the opaque route, never the upload receipt or login details.
        if (p is UIMessagePart.Video) (p.metadata?.get("geminiWebVideoOwner") as? JsonPrimitive)?.let {
            put("geminiWebVideoOwner", it)
            (p.metadata?.get("webVideoDigest") as? JsonPrimitive)?.let { digest -> put("webVideoDigest", digest) }
        }
        if (p is UIMessagePart.Document) { put("name", p.fileName); put("mime", p.mime) }
    }
}

internal fun packChatDraft(draft: ChatDraft): String = buildJsonObject {
    put("v", 1); put("text", draft.text)
    draft.quote?.let { put("quote", it) }
    val original = draft.editingParts.takeIf { draft.editingMessageId != null }
    if (original != null) {
        put("edit", draft.editingMessageId.toString()); put("fingerprint", sourceDigest(original))
        draft.editingReasoning?.let { text ->
            put("editableReasoning", true)
            if (original.filterIsInstance<UIMessagePart.Reasoning>().singleOrNull()?.reasoning != text) put("changedReasoning", text)
        }
    }
    put("parts", buildJsonArray {
        draft.parts.forEach { part ->
            val oldIndex = original?.indexOf(part) ?: -1
            if (oldIndex >= 0) add(buildJsonObject { put("original", oldIndex) }) else attachmentRef(part)?.let { add(it) }
        }
    })
}.toString()

internal fun unpackChatDraft(raw: String, findParts: (Uuid) -> List<UIMessagePart>?): ChatDraft {
    val json = JsonInstant.parseToJsonElement(raw).jsonObject
    require(json["v"]?.jsonPrimitive?.intOrNull == 1) { "Unknown draft format" }
    val id = json["edit"]?.jsonPrimitive?.contentOrNull?.let(Uuid::parseOrNull)
    val original = id?.let(findParts)?.takeIf { sourceDigest(it) == json["fingerprint"]?.jsonPrimitive?.contentOrNull }
    val parts = json["parts"]?.jsonArray.orEmpty().mapNotNull { entry ->
        val obj = entry.jsonObject
        obj["original"]?.jsonPrimitive?.intOrNull?.let { return@mapNotNull original?.getOrNull(it) }
        val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        if (url.startsWith("data:", ignoreCase = true)) return@mapNotNull null
        when (obj["kind"]?.jsonPrimitive?.contentOrNull) {
            "image" -> UIMessagePart.Image(url); "audio" -> UIMessagePart.Audio(url); "video" -> UIMessagePart.Video(url,
                buildJsonObject {
                    for (key in listOf("codexVideoOwner", "geminiWebVideoOwner", "webVideoDigest")) {
                        (obj[key] as? JsonPrimitive)?.let { put(key, it) }
                    }
                }.takeIf { it.isNotEmpty() })
            "document" -> UIMessagePart.Document(url, obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(), obj["mime"]?.jsonPrimitive?.contentOrNull ?: "text/*")
            else -> null
        }
    }
    val editReasoning = if (original != null && json["editableReasoning"]?.jsonPrimitive?.booleanOrNull == true)
        json["changedReasoning"]?.jsonPrimitive?.contentOrNull ?: original.filterIsInstance<UIMessagePart.Reasoning>().singleOrNull()?.reasoning else null
    return ChatDraft(json["text"]?.jsonPrimitive?.contentOrNull.orEmpty(), parts, id.takeIf { original != null }, original, editReasoning,
        quote = json["quote"]?.jsonPrimitive?.contentOrNull)
}
