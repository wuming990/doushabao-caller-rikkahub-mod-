package me.rerere.rikkahub.data.codex

import java.security.MessageDigest
import kotlinx.serialization.json.*

// v1093: the connection retains digests, never old message bodies, pictures or tool output.
internal class CodexAnchor(
    val id: String, val options: String, val prefix: List<String>, val calls: List<String>,
    val mergedPrefix: List<String>? = null,
)

internal fun trafficHash(value: String): String = java.util.Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))
internal fun JsonObject.trafficText(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
// JSON objects are unordered. Only sort fields of protocol items, never input arrays,
// tool schemas, embedded argument strings or the payload sent to the server.
private fun JsonElement.canonical(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.canonical() })
    is JsonArray -> JsonArray(map { it.canonical() })
    else -> this
}
// v1094: compare text as seen by the model, not how a transport split its chunks.
// Only the ordinary assistant text view emitted by ResponseAPI is equivalent. Other
// fields, roles, call order, white space, binary data and exact history stay significant.
private fun JsonElement.fingerprint(): String {
    if (this is JsonObject && trafficText("role") == "assistant" &&
        (size == 2 || size == 3 && trafficText("phase") in setOf("commentary", "final_answer"))) {
        val parts = get("content") as? JsonArray
        if (parts != null && parts.isNotEmpty() && parts.all {
                it is JsonObject && it.size == 2 && it.trafficText("type") == "output_text" && it.trafficText("text") != null
            }) {
            return assistantLine(parts.joinToString("") { (it as JsonObject).trafficText("text").orEmpty() }, trafficText("phase")).fingerprint()
        }
    }
    return trafficHash(canonical().toString())
}
private fun assistantLine(text: String, phase: String? = null) = buildJsonObject {
    put("role","assistant"); put("content",text); phase?.let { put("phase",it) }
}
private fun JsonObject.confirmedItem() = (get("status").let { it == null || it is JsonNull } || trafficText("status") == "completed") &&
    get("error").let { it == null || it is JsonNull } && get("incomplete_details").let { it == null || it is JsonNull }


// Success of this request is separate from the ability to use it as the next anchor.
internal fun JsonObject.confirmedCodexCompletion(done: List<JsonObject>): JsonObject? {
    if (trafficText("type") != "response.completed" || !confirmedItem()) return null
    val reply = this["response"] as? JsonObject ?: return null
    if (!reply.confirmedItem() || reply.trafficText("id").isNullOrBlank()) return null
    if (done.any { !it.confirmedItem() }) return null
    val output = reply["output"]
    if (output != null && output !is JsonNull && (output !is JsonArray ||
            output.any { it !is JsonObject || !it.confirmedItem() })) return null
    return reply
}

/** Compare the actual wire prefix, not just the last message id. A deletion, reordering, new
 * summary, image, tool schema or parameter must not resurrect the old server-side turn. */
internal class CodexDelta(private val body: JsonObject) {
    private val input = body["input"] as? JsonArray ?: JsonArray(emptyList())
    private val options = trafficHash(JsonObject(body - "input").toString())
    private val previous = input.map { it.fingerprint() }

    fun missReason(anchor: CodexAnchor?): String = when {
        anchor == null -> "F"
        anchor.options != options -> "T"
        previous.size < anchor.prefix.size || previous.take(anchor.prefix.size) != anchor.prefix -> "H"
        else -> "X"
    }

    fun packet(anchor: CodexAnchor?): JsonObject {
        val delta = anchor?.takeIf { it.options == options }?.let { old ->
            val prefix = listOfNotNull(old.prefix, old.mergedPrefix).firstOrNull { known ->
                known.size < previous.size && previous.subList(0,known.size) == known
            } ?: return@let null
            val tail = input.drop(prefix.size)
            val valid = if (old.calls.isEmpty()) {
                tail.all { (it as? JsonObject)?.trafficText("role") == "user" }
            } else {
                tail.size == old.calls.size && tail.zip(old.calls).all { (item, id) ->
                    item is JsonObject && item.trafficText("type") == "function_call_output" &&
                        item.trafficText("call_id") == id && item.containsKey("output")
                }
            }
            if (valid) JsonArray(tail) else null
        }
        return buildJsonObject {
            put("type", "response.create")
            for ((key, value) in body) if (key != "input") put(key, value)
            if (delta != null) put("previous_response_id", checkNotNull(anchor).id)
            put("input", delta ?: input)
        }
    }

    fun complete(event: JsonObject, done: List<JsonObject> = emptyList()): CodexAnchor? {
        val reply = event.confirmedCodexCompletion(done) ?: return null
        val id = reply.trafficText("id") ?: return null
        val terminal = reply["output"]
        if (terminal != null && terminal !is JsonArray && terminal !is JsonNull) return null
        val output = (terminal as? JsonArray)?.takeIf { it.isNotEmpty() } ?: done
        if (output.isEmpty()) return null
        val keys = ArrayList(previous)
        // Preserve individual response items. Accept the v1094 merged text view only
        // for the final reply segment without a phase; earlier input is always exact.
        val merged = ArrayList(previous)
        val calls = mutableListOf<String>()
        val prose = StringBuilder()
        fun flush() {
            if (prose.isNotEmpty()) { merged += assistantLine(prose.toString()).fingerprint(); prose.setLength(0) }
        }
        for (element in output) {
            val item = element as? JsonObject ?: return null
            if (!item.confirmedItem()) return null
            val kind = item.trafficText("type")
            if (kind == "message") {
                if (item.trafficText("role") != "assistant") return null
                val pieces = (item["content"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: return null
                val one = StringBuilder()
                for (piece in pieces) {
                    if (piece !is JsonObject || piece.trafficText("type") != "output_text") return null
                    one.append(piece.trafficText("text") ?: return null)
                }
                val messageId = item.trafficText("id")
                val prior = messageId?.let { id -> done.singleOrNull { it.trafficText("id") == id && it.trafficText("type") == "message" } }
                val phase = item.trafficText("phase") ?: prior?.trafficText("phase")
                if (phase != null && phase !in setOf("commentary", "final_answer")) return null
                if (phase != null && prior?.trafficText("phase")?.let { it != phase } == true) return null
                if (one.isEmpty()) return null
                val value = assistantLine(one.toString(), phase).fingerprint()
                keys += value
                if (phase == null) prose.append(one) else { flush(); merged += value }
                continue
            }
            flush()
            // Project server-only item wrappers into the exact format of ResponseAPI's next input.
            // Unknown item forms deliberately have no anchor. Do not filter the local request.
            val projected = when (kind) {
                "function_call" -> {
                    val call = item.trafficText("call_id")?.takeIf { it.isNotBlank() } ?: return null
                    val name = item.trafficText("name") ?: return null
                    val args = item.trafficText("arguments") ?: return null
                    val normalized = try { Json.parseToJsonElement(args) as? JsonObject ?: return null }
                        catch (_: IllegalArgumentException) { return null }
                    if (call in calls) return null
                    calls += call
                    buildJsonObject { put("type","function_call");put("call_id",call);put("name",name);put("arguments",normalized.toString()) }
                }
                // ResponseAPI re-emits these server tools from their original metadata verbatim.
                "web_search_call", "file_search_call", "code_interpreter_call" -> {
                    if (item.trafficText("id").isNullOrBlank() || item.trafficText("status") != "completed") return null
                    item
                }
                "reasoning" -> {
                    val key = item.trafficText("id")?.takeIf { it.isNotBlank() } ?: return null
                    val prior = done.singleOrNull { it.trafficText("type") == kind && it.trafficText("id") == key }
                    if (prior != null && !prior.confirmedItem()) return null
                    val earlier = prior?.trafficText("encrypted_content")?.takeIf { it.isNotBlank() }
                    val current = item.trafficText("encrypted_content")?.takeIf { it.isNotBlank() }
                    if (earlier != null && current != null && earlier != current) return null
                    val encrypted = current ?: earlier
                    val rawSummary = item["summary"] ?: prior?.get("summary")
                    if (rawSummary != null && rawSummary !is JsonArray && rawSummary !is JsonNull) return null
                    val summary = rawSummary as? JsonArray ?: JsonArray(emptyList())
                    val parts = summary.map { part ->
                        if (part !is JsonObject || part.trafficText("type") != "summary_text") return null
                        val value = part.trafficText("text") ?: return null
                        buildJsonObject { put("type","summary_text");put("text",value) }
                    }
                    if (encrypted == null && parts.none { !it.trafficText("text").isNullOrBlank() }) return null
                    buildJsonObject {
                        put("type","reasoning"); put("id",key)
                        put("summary",JsonArray(parts.filter { it.trafficText("text") != "" }))
                        if (encrypted != null) put("encrypted_content",encrypted)
                    }
                }
                else -> return null
            }
            val itemHash = projected.fingerprint()
            keys += itemHash
            merged += itemHash
        }
        flush()
        if (keys.size == previous.size) return null
        return CodexAnchor(id, options, keys, calls, merged.takeIf { it != keys })
    }
}

// Account-wide events only. Model-specific limits must never exhaust the whole login.
internal fun codexTrafficQuota(event: JsonObject): CodexUsageSnapshot? {
    if (event.trafficText("type") != "codex.rate_limits") return null
    val bucket = event.trafficText("metered_limit_name") ?: event.trafficText("limit_name")
    if (!bucket.isNullOrBlank() && !bucket.equals("codex",true)) return null
    val limits = event["rate_limits"] as? JsonObject ?: return null
    fun window(key: String): CodexUsageWindow? {
        val w = limits[key] as? JsonObject ?: return null
        val used = (w["used_percent"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 } ?: return null
        val minutes = (w["window_minutes"] as? JsonPrimitive)?.longOrNull
        val reset = (w["reset_at"] as? JsonPrimitive)?.longOrNull
        if (minutes != null && minutes <= 0 || reset != null && reset !in 1..(Long.MAX_VALUE / 1000)) return null
        return CodexUsageWindow(used,minutes,reset)
    }
    val p = window("primary");val s = window("secondary")
    return if (p == null && s == null) null else CodexUsageSnapshot(p,s)
}

// Never replay an ambiguous model request, even if the error is nested in a second envelope.
internal fun JsonElement.hasDeliveryEvidence(): Boolean = when (this) {
    is JsonObject -> entries.any { (key,value) ->
        key in setOf("response","usage","output","output_text","response_id","tool_calls","choices","delta",
            "item","item_id","call_id","arguments","content","input_tokens","output_tokens","encrypted_content",
            "reasoning","function_call","tool_call","text","image_url","audio_url","results") ||
            (key == "type" && (value as? JsonPrimitive)?.contentOrNull?.let { type ->
                type.startsWith("response.") || type.endsWith("_call") || type.endsWith("_output") ||
                    type in setOf("message","reasoning","output_text","output_image","output_audio") } == true) ||
            value.hasDeliveryEvidence()
    }
    is JsonArray -> any { it.hasDeliveryEvidence() }
    else -> false
}
