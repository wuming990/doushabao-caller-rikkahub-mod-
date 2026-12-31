package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val MAX_RAW_ERROR_LENGTH = 500

/**
 * 接口返回的错误。[statusCode]、[retryAfter]、[limitSource] 只有请求直接被拒绝（非 2xx 响应）时才有，
 * 此时模型还没有开始输出；流式响应中途收到的错误事件不带这些信息。
 */
class HttpException(
    message: String,
    // v274：可选状态码（照搬 ExTV——Gemini 官方账号通道用它区分 401 等；默认 null，
    // 现有所有构造点不受影响）
    val statusCode: Int? = null,
    /** Retry-After 响应头要求的等待时间 */
    val retryAfter: Duration? = null,
    /** OpenRouter 在 error.metadata.limit_source 里给出的限制来源 */
    val limitSource: String? = null,
) : RuntimeException(message)

/** 把非 2xx 响应转成异常；[message] 为空时从响应体 [body] 里取，取不到就用状态码和原文 */
internal fun Response.toHttpException(body: String?, message: String? = null): HttpException {
    val element = body?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() }
        // 宽松地看，一段纯文本或 null 也能解析成基本类型，但那不是结构化的错误信息
        ?.takeIf { it is JsonObject || it is JsonArray }
    val metadata = ((element as? JsonObject)?.get("error") as? JsonObject)?.get("metadata") as? JsonObject
    return HttpException(
        message = message
            ?: element?.parseErrorDetail()?.message
            ?: listOf("HTTP $code", body.orEmpty().trim().take(MAX_RAW_ERROR_LENGTH))
                .filter { it.isNotEmpty() }
                .joinToString(": "),
        statusCode = code,
        retryAfter = retryAfter(),
        limitSource = (metadata?.get("limit_source") as? JsonPrimitive)?.contentOrNull,
    )
}

// 非 2xx 的错误体可能被拦截器包装过；读到一半断开时响应体已经被剥离，保留原来的网络异常。
internal fun Response.sseFailureBody(): String? = runCatching {
    if (isSuccessful) body.stringSafe() else body.string()
}.getOrNull()

/**
 * SSE 请求失败时要抛给调用方的异常。
 *
 * 非 2xx 响应的 [error] 是 null，直接拿去关闭 Flow 会被当成正常结束，所以这里保证总有一个异常。
 */
internal fun sseFailure(error: Throwable?, response: Response?): Throwable =
    sseFailure(error, response, response?.sseFailureBody())

// Claude 在判定是否降档前已经读过响应体，不能再读一次。
internal fun sseFailure(error: Throwable?, response: Response?, body: String?): Throwable {
    if (response != null && !response.isSuccessful) return response.toHttpException(body)
    // 200 但返回的是 JSON 错误体
    val detail = body?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Json.parseToJsonElement(it).parseErrorDetail() }.getOrNull() }
    return detail ?: error ?: streamFailureFallback(response, body)
}

// 秒数或 HTTP 日期；已经过去的时间当作没有给
private fun Response.retryAfter(): Duration? {
    val value = header("Retry-After")?.trim() ?: return null
    val wait = value.toLongOrNull()?.seconds
        ?: headers.getDate("Retry-After")?.let { (it.time - Clock.System.now().toEpochMilliseconds()).milliseconds }
    return wait?.takeIf { it.isPositive() }
}

fun JsonElement.parseErrorDetail(): HttpException {
    return when (this) {
        is JsonObject -> {
            // 尝试获取常见的错误字段
            val errorFields = listOf("error", "detail", "message", "description")

            // 查找第一个存在的错误字段
            val foundField = errorFields.firstOrNull { this[it] != null }

            if (foundField != null) {
                // 递归解析找到的字段值
                this[foundField]!!.parseErrorDetail()
            } else {
                // 如果没有找到任何错误字段，序列化整个对象
                HttpException(Json.encodeToString(JsonElement.serializer(), this))
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) {
                HttpException("Unknown error: Empty JSON array")
            } else {
                // 递归解析数组的第一个元素
                this.first().parseErrorDetail()
            }
        }

        is JsonPrimitive -> {
            // 对于基本类型，直接使用其内容
            HttpException(this.jsonPrimitive.content)
        }

        else -> {
            // 其他情况，序列化整个元素
            HttpException(Json.encodeToString(JsonElement.serializer(), this))
        }
    }
}

/**
 * v285：流式请求失败、但既没有异常对象也读不到错误正文时的兜底异常。
 *
 * ## 这是在补一个会造成「空回复、零报错」的真实缺陷
 *
 * SSE 建流失败时 OkHttp 会回调 `EventSourceListener.onFailure(source, t, response)`，
 * 而在「响应不是 event-stream」这条路上它给的 `t` 是 **null**；错误正文又可能读不出来
 * （[stringSafe] 只认 OkHttp 原装的 `RealResponseBody`，被拦截器重建过或已消费的 body
 * 一律返回 null）。两个都空时，旧代码执行的是 `close(null)` ——
 * 在 `callbackFlow` 里那等于告诉上层「这次回答顺利结束了」。
 *
 * 后果有三层：界面上是空回复、一个字都没有；没有任何报错可看；
 * 而且自动续跑因为「看起来是正常完成」也不会触发。
 *
 * 谷歌通道早就有这个兜底（`Exception("Unknown error: ${response.code}")`），
 * OpenAI 兼容通道（含 Grok / Codex 这些借道它的官方账号通道）与 Claude 通道一直没有。
 *
 * ## 为什么一定要把状态码写进 message
 *
 * 上层的错误分级（能不能自动续跑）是按 message 里的状态码判的：
 * 429/500/502/503/504 值得重试，400/401/403/404 重试也没用。
 * 兜底异常如果只写一句「未知错误」，续跑判断就只能猜。
 */
fun streamFailureFallback(response: Response?, bodyRaw: String? = null): HttpException {
    val snippet = bodyRaw?.trim()?.takeIf { it.isNotBlank() }?.take(500)
    val code = response?.code
    val message = when {
        code != null && snippet != null -> "Stream failed with HTTP $code: $snippet"
        code != null -> "Stream failed with HTTP $code (server returned no error detail)"
        snippet != null -> "Stream failed: $snippet"
        else -> "Stream failed before any response was received (no error detail)"
    }
    return HttpException(message, statusCode = code)
}
