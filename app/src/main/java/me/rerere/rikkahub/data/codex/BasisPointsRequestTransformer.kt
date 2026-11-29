package me.rerere.rikkahub.data.codex

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * v1044：把 Codex 的 Responses 请求改成 Basis Points 能接收的形状。
 *
 * 形状来自公开实现 JaxsonWang/cpa-plugin-oai-basispoints（固定提交
 * a5f698da41ed4d33eb1fe532116a96383e1df821）与 MIKUbiu/bps-local（固定提交
 * 6ef15cc9833b13b45e75018acb78f3f5cbb915af）：上游仍走 Responses 流式协议，但额外要求
 * model_selection / reasoning_effort / context_management，并用 metadata 里的
 * task_id、turn_id、agent_iteration 识别会话。该通道不是 OpenAI 对外承诺的公开 API。
 *
 * 三条刻意的取舍（都是「宁可报错，也不静默退化」）：
 * - **会话标识只能用 prompt_cache_key**（同一对话每轮都传同一个值）；缺它就直接报错。
 *   不能退回 input 第一条内容：Codex 把系统提示放在开头，两个开场白相同的独立对话
 *   会算出同一个 task_id，被上游当成同一个会话。
 * - **带工具调用的请求直接拒绝**：参考实现是把客户端工具目录改写成 run_officejs 中继，
 *   本项目没有实现那套传输。静默丢掉 tools 会让模型「不会用工具」却看不出原因。
 * - 不发 include / temperature 等参考实现白名单外的字段。
 */
internal object BasisPointsRequestTransformer {
    private val supportedEfforts = setOf("low", "medium", "high", "xhigh", "ultra")
    private val noneEfforts = setOf("none", "minimal")
    private val xhighAliases = setOf("xhigh", "x-high", "extra-high", "extra_high", "max")
    fun transform(body: JsonObject): JsonObject {
        val input = body["input"]?.jsonArray ?: JsonArray(emptyList())
        if (body.containsKey("tools")) {
            error("BPS 通道暂不支持工具调用（本地工具、联网搜索等）。请关闭 BPS 通道，或在这个对话里不要开启工具后再发。")
        }
        val effort = normalizeEffort(
            body["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.contentOrNull
                ?: body["reasoning_effort"]?.jsonPrimitive?.contentOrNull
        )
        // 会话种子必须是「本对话固定值」prompt_cache_key。不能用内容代替：
        // 两个都以同样开场白开头的独立对话会算出同一个 task_id，被上游当成同一会话。
        val conversation = body["prompt_cache_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: error("BPS 通道缺少稳定的会话标识，这次不发送。请重试或改用官方 Codex 通道。")
        val turn = turnState(input)
        return buildJsonObject {
            body["model"]?.let { put("model", it) }
            put("model_selection", "explicit")
            put("stream", body["stream"]?.jsonPrimitive?.booleanOrNull ?: true)
            put("store", false)
            put("input", input)
            put("reasoning_effort", effort)
            body["prompt_cache_key"]?.let { put("prompt_cache_key", it) }
            put("context_management", buildJsonArray {
                add(buildJsonObject {
                    put("type", "compaction")
                    put("compact_threshold", 200_000)
                })
            })
            put("metadata", buildJsonObject {
                put("task_id", uuidV5("task/" + conversation))
                put("turn_id", uuidV5("turn/" + conversation + "/" + turn.first))
                put("agent_iteration", turn.second.toString())
            })
        }
    }

    private fun normalizeEffort(raw: String?): String {
        val value = raw?.lowercase()?.trim().orEmpty()
        return when {
            value.isEmpty() || value == "medium" -> "medium"
            value in setOf("low", "high", "ultra") -> value
            value in xhighAliases -> "xhigh"
            value in noneEfforts -> "low"
            value in supportedEfforts -> value
            else -> "medium"
        }
    }

    private fun turnState(input: JsonArray): Pair<String, Int> {
        var iteration = 1
        var boundary = if (input.isEmpty()) 0 else 1
        for (index in input.lastIndex downTo 0) {
            val item = input[index] as? JsonObject ?: continue
            if (item["role"]?.jsonPrimitive?.contentOrNull == "user") {
                boundary = index + 1
                break
            }
            if (item["type"]?.jsonPrimitive?.contentOrNull == "function_call_output") iteration++
        }
        return fingerprint(input.take(boundary).toString()) to iteration
    }

    private fun fingerprint(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    // 与参考实现同为 UUID v5（SHA-1 + 固定命名空间）。注意命名空间取值不同，
    // 因此这里算出的 task_id 与 cpa-plugin/bps-local 的数值**不互通**：
    // 只保证本项目内「同一对话稳定、不同对话隔离」，不宣称能与别的实现共享会话。
    private val NAMESPACE: UUID = UUID.fromString("6ba7b812-6dad-11d1-80b4-00c04fd430c8")

    private fun uuidV5(name: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val ns = ByteBuffer.allocate(16)
        ns.putLong(NAMESPACE.mostSignificantBits)
        ns.putLong(NAMESPACE.leastSignificantBits)
        sha1.update(ns.array())
        sha1.update(name.toByteArray())
        val bytes = sha1.digest().copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val buffer = ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long).toString()
    }
}
