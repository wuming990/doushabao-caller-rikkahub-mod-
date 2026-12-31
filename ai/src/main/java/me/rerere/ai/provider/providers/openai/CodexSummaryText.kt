package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// v1099: short-lived, per smart-summary response only. The client never streams this
// task to the chat UI. Never let a progress message stand in for the final answer.
internal class CodexSummaryText {
    private class Message {
        var phase: String? = null
        val parts = sortedMapOf<Int, StringBuilder>()
        // A non-final snapshot is evidence of what must still be present, not final text.
        val prefixes = mutableMapOf<Int, String>()
    }
    private val rows = linkedMapOf<String, Message>()
    private val order = linkedSetOf<String>()
    private fun unexpectedAction(): Nothing =
        error("压缩模型返回了工具请求而不是完整摘要。未执行本地工具，原对话已保留。")

    private fun incomplete(): Nothing = error("未收到完整的智能摘要，原对话已保留。")
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun Message.confirm(index: Int, text: String) {
        val buffer = parts.getOrPut(index) { StringBuilder() }
        if (!text.startsWith(buffer)) incomplete()
        buffer.append(text, buffer.length, text.length)
    }

    private fun Message.announced(index: Int, text: String?) {
        parts.getOrPut(index) { StringBuilder() }
        if (text.isNullOrEmpty()) return
        val prefix = prefixes[index].orEmpty()
        if (!text.startsWith(prefix)) incomplete()
        prefixes[index] = text
    }

    private fun message(item: JsonObject, done: Boolean, terminal: Boolean) {
        when (item.str("type")) {
            "reasoning" -> return
            "message" -> Unit
            else -> unexpectedAction()
        }
        if (item["role"] != null && item.str("role") != "assistant") incomplete()
        val key = item.str("id")?.takeIf(String::isNotBlank)
            ?: if (terminal && rows.size <= 1 && order.isEmpty()) rows.keys.singleOrNull() ?: "" else incomplete()
        val row = rows.getOrPut(key) { Message() }
        item.str("phase")?.let {
            if (row.phase != null && row.phase != it) incomplete()
            row.phase = it
        }
        if (terminal && !order.add(key)) incomplete()
        if (item["content"] == null) return
        val parts = item["content"] as? JsonArray ?: incomplete()
        if (!done) {
            // Headers often carry no text, but can already announce a refusal.
            for ((index, part) in parts.withIndex()) {
                if (part !is JsonObject || part.str("type") != "output_text") incomplete()
                row.announced(index, part.str("text"))
            }
            return
        }
        if (parts.isEmpty() && row.phase != "commentary") incomplete()
        if (row.parts.keys.any { it !in parts.indices }) incomplete()
        parts.forEachIndexed { index, part ->
            if (part !is JsonObject || part.str("type") != "output_text") incomplete()
            row.confirm(index, part.str("text") ?: incomplete())
        }
    }

    fun observe(event: JsonObject) {
        val type = event.str("type") ?: incomplete()
        // Some gateways emit task-specific status/argument events with neither an
        // output_item nor a matching terminal item. Do not treat a preamble as success.
        val family = type.removePrefix("response.").substringBefore('.')
        if (family.contains("_call") || family.startsWith("mcp_") || family.startsWith("tool_")) unexpectedAction()
        if (family == "refusal") incomplete()
        // Real errors are decoded by the normal handler. An earlier response snapshot
        // still counts even if the completed event only contains a status and usage.
        val terminal = type == "response.completed"
        if (type != "response.failed" && type != "error" && type != "response.incomplete") {
            val response = event["response"] as? JsonObject
            val output = response?.get("output")
            if (output != null && output != JsonNull) {
                for (item in output as? JsonArray ?: incomplete()) {
                    message(item as? JsonObject ?: incomplete(), done = terminal, terminal = terminal)
                }
            }
        }
        when (type) {
            "response.output_item.added", "response.output_item.done" -> {
                val item = event["item"] as? JsonObject ?: incomplete()
                message(item, type.endsWith(".done"), false)
            }
            "response.output_text.delta", "response.output_text.done",
            "response.content_part.added", "response.content_part.done" -> {
                val id = event.str("item_id") ?: incomplete()
                val row = rows.getOrPut(id) { Message() }
                val index = event["content_index"]?.let { (it as? JsonPrimitive)?.intOrNull ?: incomplete() } ?: 0
                if (index < 0) incomplete()
                // A sparse done event without text still declares this part. A later
                // complete snapshot may fill it; never accept an empty trailing gap.
                row.announced(index, null)
                when (type) {
                    "response.output_text.delta" -> row.parts.getOrPut(index) { StringBuilder() }
                        .append(event.str("delta") ?: incomplete())
                    "response.output_text.done" -> event.str("text")?.let { row.confirm(index, it) }
                    else -> {
                        val part = event["part"] as? JsonObject ?: incomplete()
                        if (part.str("type") != "output_text") incomplete()
                        if (type == "response.content_part.added") row.announced(index, part.str("text"))
                        else part.str("text")?.let { row.confirm(index, it) }
                    }
                }
            }
        }
    }

    fun result(): String {
        val final = rows.values.any { it.phase == "final_answer" }
        fun Message.wanted() = if (final) phase == "final_answer" else phase != "commentary"
        // A terminal output array can omit the earlier progress messages. An omitted
        // part of the actual summary, however, must not yield a silently shorter result.
        if (order.isNotEmpty() && rows.any { (id, row) -> id !in order && row.wanted() }) incomplete()
        val selected = (order.ifEmpty { rows.keys }).map { rows.getValue(it) }.filter { it.wanted() }
        return selected.joinToString("\n") { row ->
            if (row.parts.keys.withIndex().any { (index, value) -> index != value } ||
                row.parts.values.any { it.isEmpty() } ||
                row.prefixes.any { (i, prefix) -> !row.parts.getValue(i).startsWith(prefix) }) incomplete()
            row.parts.values.joinToString("").takeIf(String::isNotBlank) ?: incomplete()
        }.takeIf(String::isNotBlank) ?: incomplete()
    }
}
