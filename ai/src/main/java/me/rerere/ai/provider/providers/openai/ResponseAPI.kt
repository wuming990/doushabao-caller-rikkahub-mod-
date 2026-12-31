package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.ensureActive
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CodexChildDeliveryUnknown
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KEY_RETRYABLE_CODES
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.canRetryWithNextKey
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.splitKey
import me.rerere.ai.util.untriedKey
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.logResponseContent
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.sseFailure
import me.rerere.ai.util.streamFailureFallback
import me.rerere.ai.util.toHttpException
import me.rerere.ai.util.toJsonRequestBody
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.common.http.await
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.sse.newEventSource
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import kotlin.time.Clock

private const val TAG = "ResponseAPI"

// v1067: only a video-reading request can add ephemeral 24 kHz WAV clips. No file I/O here.
fun supportsCodexVideoModel(id: String): Boolean = codexVideoModel.matches(id)
private val codexVideoModel = Regex("gpt-6[.]3(?:-astra)?(?:-[0-9]{4}-[0-9]{2}-[0-9]{2})?", RegexOption.IGNORE_CASE)

private fun UIMessagePart.isClipForCodex(): Boolean = this is UIMessagePart.Audio &&
    metadata?.get("codexVideoClip") == JsonPrimitive(true) && url.startsWith("data:audio/wav;base64,")

// Even after the original user turn leaves the window, a tool output can contain the clip.
internal fun canLogResponseInput(messages: List<UIMessage>, tools: List<me.rerere.ai.core.Tool>): Boolean =
    tools.none { it.name == "read_codex_video" } && messages.none { message ->
        message.parts.any { part ->
            part.metadata?.containsKey("codexVideoPreview") == true || part.isClipForCodex() ||
                (part is UIMessagePart.Tool && part.toolName == "read_codex_video")
        }
    }

private fun JsonArrayBuilder.addVideoAudio(part: UIMessagePart.Audio) = add(buildJsonObject {
    put("type", "input_audio")
    put("audio_url", part.url)
})

/**
 * Responses API 请求的目标：发往哪里、怎么鉴权，以及该网关对请求体的特殊要求（[capabilities]）。
 *
 * OpenAI 兼容提供商由 [ProviderSetting.OpenAI] 生成；地址写死的账号型提供商各自构造。
 */
/** v1059: tag placed only on scoped Codex child requests to bind x-codex-turn-state to the authenticated endpoint & active lease. */
internal class CodexTurnStateOrigin(
    val url: okhttp3.HttpUrl,
    private val authorization: String?,
    private val accountId: String?,
    private val meter: me.rerere.ai.provider.CodexAgentCache,
    private val lease: me.rerere.ai.provider.CodexAgentCache.TurnStateLease,
    private val isOwnerActive: () -> Boolean,
    private val onOwnerRetired: (() -> Unit) -> (() -> Unit) = { {} },
) {
    // v1059: remember earlier handoffs on this Call (redirect/connection follow-up). A handoff means
    // delivery might have begun; do not infer that a POST is unsent from the absence of a reply.
    private var handedOff = false
    @Volatile private var ownerRetired = false

    fun matches(request: Request): Boolean =
        request.method == "POST" &&
            request.url.scheme == url.scheme &&
            request.url.host == url.host &&
            request.url.port == url.port &&
            request.url == url &&
            request.header("Authorization") == authorization &&
            request.header("ChatGPT-Account-ID") == accountId

    fun isLeaseActive(): Boolean = !ownerRetired && meter.isTurnStateLeaseActive(lease)

    fun watchOwnerRetirement(): () -> Unit = onOwnerRetired { ownerRetired = true }

    fun prepareForHandoff(request: Request): Request = meter.withTurnStateLock {
        val isActive = isLeaseActive()
        if (!isActive && handedOff) {
            // Non-recoverable inside OkHttp. This also prevents repeating a POST after an earlier exchange
            // may have started: only the caller's existing continuation policy sees the resulting error.
            throw CodexTurnStateDeliveryUnknown(knownUnsent = false)
        }
        if (!isActive && (ownerRetired || !isOwnerActive())) {
            meter.resetRetiredTurnState(lease)
        }
        // If this is the first handoff, remove an invalid marker in place. No second Call is needed, and
        // the original request's body, authentication, and other headers are unchanged.
        val header = me.rerere.ai.provider.CODEX_TURN_STATE_HEADER
        val outgoing = if (isActive && matches(request) && request.header(header) == lease.token) request
            else request.newBuilder().removeHeader(header).build()
        handedOff = true
        outgoing
    }
}

private enum class CodexTurnStateEventDecision { IGNORE, CONFIRM, ABORT }

/** v1059: strict SSE confirmation for Codex turn-state locking only; never alters shared ResponseApiStreamDecoder. */
private fun evaluateCodexTurnStateEvent(
    eventTypeHeader: String?,
    data: String,
    chunks: List<StreamChunk>,
): CodexTurnStateEventDecision {
    if (data == "[DONE]") {
        return if (!eventTypeHeader.isNullOrEmpty()) CodexTurnStateEventDecision.ABORT else CodexTurnStateEventDecision.IGNORE
    }
    val payload = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull()
        ?: return CodexTurnStateEventDecision.ABORT
    val payloadType = (payload["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?: return CodexTurnStateEventDecision.ABORT
    if (!eventTypeHeader.isNullOrEmpty() && eventTypeHeader != payloadType) {
        return CodexTurnStateEventDecision.ABORT
    }
    if (payloadType == "response.incomplete") {
        return CodexTurnStateEventDecision.ABORT
    }
    if (payloadType == "response.completed") {
        val responseStatus = (payload["response"] as? JsonObject)
            ?.get("status")
            ?.let { it as? JsonPrimitive }
            ?.takeIf { it.isString }
            ?.content
        val completedOk = responseStatus == "completed" && chunks.any { chunk ->
            chunk is StreamChunk.Finish && !chunk.terminatedWithoutSentinel && chunk.finishReason == "completed"
        }
        return if (completedOk) CodexTurnStateEventDecision.CONFIRM else CodexTurnStateEventDecision.ABORT
    }
    if (payloadType == "response.output_item.done") {
        val item = payload["item"] as? JsonObject
        val itemType = (item?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (itemType == "reasoning") {
            val rawEncrypted = item["encrypted_content"] as? JsonPrimitive
            val hasRawEncrypted = rawEncrypted != null && rawEncrypted.isString && rawEncrypted.content.isNotBlank()
            return if (hasRawEncrypted && chunks.any { it.isConfirmedCodexTurnStateOutput() }) {
                CodexTurnStateEventDecision.CONFIRM
            } else {
                CodexTurnStateEventDecision.IGNORE
            }
        }
    }
    return if (chunks.any { it.isConfirmedCodexTurnStateOutput() }) {
        CodexTurnStateEventDecision.CONFIRM
    } else {
        CodexTurnStateEventDecision.IGNORE
    }
}

internal class CodexTurnStateDeliveryUnknown(val knownUnsent: Boolean) :
    java.io.IOException("Codex turn-state delivery status is unknown after the request was handed off")

private fun Throwable?.findCodexTurnStateDeliveryUnknown(): CodexTurnStateDeliveryUnknown? {
    var current = this
    repeat(16) {
        if (current is CodexTurnStateDeliveryUnknown) return current
        current = current?.cause
    }
    return null
}

private fun okhttp3.HttpUrl.codexTurnStateEndpointKey(): String = toString()

private fun kotlinx.serialization.json.JsonElement?.hasSubstantiveCodexPayload(depth: Int = 0): Boolean {
    // v1059: reaching the inspection limit is not evidence that this tool returned anything.
    if (depth > 32) return false
    return when (this) {
        null, JsonNull -> false
        is JsonPrimitive -> !isString || content.isNotBlank()
        is JsonObject -> values.any { it.hasSubstantiveCodexPayload(depth + 1) }
        is JsonArray -> any { it.hasSubstantiveCodexPayload(depth + 1) }
    }
}

private fun kotlinx.serialization.json.JsonElement?.hasSubstantiveCodexToolPayload(depth: Int = 0): Boolean {
    if (depth > 32) return false
    return when (this) {
        null, JsonNull -> false
        is JsonPrimitive -> !isString || content.isNotBlank()
        is JsonObject -> entries.any { (key, value) ->
            key !in setOf("type", "status", "id") && value.hasSubstantiveCodexToolPayload(depth + 1)
        }
        is JsonArray -> any { it.hasSubstantiveCodexToolPayload(depth + 1) }
    }
}

private fun String.hasSubstantiveCodexToolOutput(): Boolean {
    val parsed = runCatching { json.parseToJsonElement(this) }.getOrNull()
    return parsed?.hasSubstantiveCodexToolPayload() ?: isNotBlank()
}

private fun StreamChunk.isConfirmedCodexTurnStateOutput(): Boolean = when (this) {
    is StreamChunk.TextDelta -> text.isNotEmpty()
    is StreamChunk.TextSnapshot -> text.isNotEmpty()
    is StreamChunk.ReasoningDelta -> text.isNotEmpty()
    is StreamChunk.ReasoningSnapshot -> text.isNotEmpty()
    is StreamChunk.ReasoningEnd -> {
        val encrypted = metadata?.get("encrypted_content") as? JsonPrimitive
        encrypted != null && encrypted.isString && encrypted.content.isNotBlank()
    }
    is StreamChunk.ToolCallStart -> toolName.isNotEmpty()
    is StreamChunk.ToolCallOutput -> output.hasSubstantiveCodexToolOutput()
    is StreamChunk.ServerToolStart -> input.hasSubstantiveCodexToolPayload()
    is StreamChunk.ServerToolEnd ->
        status == ServerToolStatus.COMPLETED &&
            (input.hasSubstantiveCodexToolPayload() || output.hasSubstantiveCodexToolPayload())
    is StreamChunk.ToolCallDelta -> toolNameDelta.isNotEmpty() || inputDelta.isNotEmpty()
    is StreamChunk.ServerToolInputDelta -> inputDelta.isNotEmpty()
    is StreamChunk.ImageDelta -> data.isNotEmpty()
    is StreamChunk.ImageSnapshot -> data.isNotEmpty()
    else -> false
}

internal class ResponsesEndpoint(
    val url: String,
    val capabilities: ResponseProviderCapabilities = ResponseProviderCapabilities(),
    // 构建请求时调用，负责请求头和鉴权；可挂起，以便先刷新 token
    val configureRequest: suspend Request.Builder.() -> Unit,
    /**
     * v323 合并 3.1.0：官方把「怎么发请求」抽成了 endpoint，我们原来的多密钥轮询是直接写在
     * 请求构造里的。这里把轮询状态挂到 endpoint 上，两边的能力都不丢：
     * - 官方：账号型 provider 自己构造 endpoint，不传这个字段（null），行为与官方一字不差；
     * - 二改：API Key 型 provider 传进来，换 key / 标记失败 / 重发都还能用。
     */
    val keyRotation: KeyRotation? = null,
    // v1045：BPS 保留 configureRequest 已写入的账号鉴权，不用空 API key 覆盖。
    val preserveConfiguredAuthorization: Boolean = false,
) {
    // Set only on this physical Codex child request, after its credential was selected.
    internal var codexStep: me.rerere.ai.provider.CodexWireStep? = null
    internal var codexTransport: CodexTransport? = null
}

/**
 * v323：一次生成过程中的密钥轮询状态。
 *
 * 为什么要有它：官方的 configureRequest 每次被调用都会重新取一次 key（keyRoulette.next），
 * 但**失败标记**和「这一趟已经用过哪把」需要跨请求保存，否则限流 key 会被反复选中。
 */
internal class KeyRotation(
    private val apiKey: String,
    private val providerId: String,
    private val roulette: KeyRoulette,
) {
    private val pool = splitKey(apiKey)
    private val tried = linkedSetOf<String>()
    var currentKey: String = roulette.untriedKey(pool, providerId, tried)
        private set
    val poolSize: Int get() = pool.size

    // v1073: only an upstream rejection can retire the key. Never interpret a 5xx
    // (including a 524 page containing words like 'quota') as a credential error.
    suspend fun trySwitchKey(error: Throwable, emittedAny: Boolean): Boolean {
        if (error is CancellationException) throw error
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (error !is ResponseKeyFailure) return false
        roulette.markFailed(providerId, currentKey)
        if (!canRetryWithNextKey(tried.size, poolSize, emittedAny)) {
            // 先按原判据结束轮询，再把非 2xx 的状态码和限流信息交给上层。
            error.httpFailure?.let { throw it }
            return false
        }
        tried += currentKey
        currentKey = roulette.untriedKey(pool, providerId, tried)
        return true
    }
}

// v1073: distinguish a provider's actual rejection from an echoed request field such as
// "unknown parameter: quota". The generic multi-provider matcher also matches bare nouns.
private class ResponseKeyFailure(message: String, val httpFailure: HttpException? = null) : RuntimeException(message)

private val responseRejection = Regex(
    """(?i)\b(?:invalid[_ -]api[_ -]key|unauthorized|authentication[_ -](?:failed|error)|insufficient[_ -](?:quota|balance|credits?|funds)|rate[_ -]limit(?:ed|[_ -](?:exceeded|reached))|too many requests|(?:tpm|rpm|qpm|quota|credits?|balance|tokens? per (?:minute|day)|requests? per (?:minute|day)) (?:is |has been )?(?:exhausted|exceeded|depleted|insufficient)|throttled)\b|exceeded (?:your |the )?(?:current )?(?:rate limit|quota)\b|(?:余额|额度|配额)(?:已)?(?:不足|耗尽|用完|超限)|欠费|权重不可用"""
)

private fun normalizedMarker(value: String) = value.trim().lowercase().replace('_', ' ').replace('-', ' ')

private fun isRejectionCode(code: String): Boolean {
    val value = normalizedMarker(code)
    return value == "rate limit" || value == "rate limit error" || value == "resource exhausted" ||
        responseRejection.matches(value)
}

private val invalidField = Regex(
    """(?i)\b(?:parameter|field|argument|property|validation|schema|must be|unknown name|invalid type)\b|参数|字段"""
)

private fun rejectionInMessage(message: String): Boolean {
    val value = normalizedMarker(message)
    if (invalidField.containsMatchIn(value)) return false
    return isRejectionCode(value) || responseRejection.containsMatchIn(value)
}

// Error codes can be useful even when the server localizes the message. Never interpret
// arbitrary response bodies as authority to swap credentials after output was produced.
private fun JsonObject.hasResponseOutput(): Boolean {
    fun kotlinx.serialization.json.JsonElement?.hasData(): Boolean = when (this) {
        null, JsonNull -> false
        is JsonArray -> isNotEmpty()
        is JsonObject -> isNotEmpty()
        is JsonPrimitive -> content.isNotBlank()
    }
    return this["output"].hasData() || this["output_text"].hasData()
}

private fun JsonObject.responseMarkers(): List<String> =
    listOfNotNull(this["code"], this["type"], this["status_code"], this["status"])
        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.length <= 64 }

private fun JsonObject.isFailureEnvelope(): Boolean {
    fun JsonObject.hasFailure() = this["error"]?.let { it !is JsonNull } == true ||
        (this["status"] as? JsonPrimitive)?.contentOrNull == "failed" ||
        responseMarkers().any { marker ->
            marker == "error" || marker == "response.failed" ||
                marker.toIntOrNull()?.let { it in 400..599 } == true || isRejectionCode(marker)
        }
    return hasFailure() || (this["response"] as? JsonObject)?.hasFailure() == true
}

private fun responseFailure(root: JsonObject?, fallback: String, response: Response? = null): Exception {
    val status = response?.code
    val details = root?.get("response") as? JsonObject ?: root
    val failure = (details?.get("error") ?: root?.get("error"))?.takeUnless { it is JsonNull } ?: details
    val info = failure as? JsonObject
    val envelopes = listOfNotNull(root, details, info)
    val markers = envelopes.flatMap { it.responseMarkers() }
    val message = (if (info != null) {
        listOf("message", "detail", "description", "code").firstNotNullOfOrNull { (info[it] as? JsonPrimitive)?.contentOrNull }
    } else (failure as? JsonPrimitive)?.contentOrNull)?.takeIf { it.isNotBlank() }
        ?: if (root == null) fallback.take(500) else "Response failed"
    val detail = if (status == null) message else "Failed to get response: $status $message"
    // Any output (including calls) takes precedence over a rejection, even on HTTP 429.
    // Do not hand such a response to KeyRotation as a retryable provider rejection.
    if (envelopes.any { it.hasResponseOutput() }) return IllegalStateException(detail)
    val statuses = listOfNotNull(status) + markers.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 400..599 } }
    val keyCode = markers.firstOrNull(::isRejectionCode)
    val hardFailure = statuses.firstOrNull { it >= 500 }
    val rejected = statuses.firstOrNull { it in KEY_RETRYABLE_CODES }
    // A generic invalid_request_error may wrap an explicit balance or TPM refusal.
    // Only specific parameter/schema failures override rejection prose.
    val invalid = markers.any {
        normalizedMarker(it) in setOf("invalid parameter", "validation error", "invalid value", "invalid type",
            "invalid enum value", "unsupported value", "unknown parameter", "missing required parameter")
    }
    // Classify only the original provider fields, never the formatted exception string.
    val display = if (keyCode == null || detail.contains(keyCode)) detail else "$keyCode: $detail"
    val keyFailure = hardFailure == null && (rejected != null || keyCode != null ||
        (!invalid && rejectionInMessage(message)))
    val httpFailure = response?.takeUnless { it.isSuccessful }?.toHttpException(fallback, display)
    if (keyFailure) return ResponseKeyFailure(display, httpFailure)
    // 保留网关错误体中 5xx 优先的判据，不把它降为外层的 4xx。
    if (httpFailure != null && (hardFailure == null || hardFailure == status)) return httpFailure
    return HttpException(display, hardFailure ?: statuses.firstOrNull(), httpFailure?.retryAfter, httpFailure?.limitSource)
}

class ResponseAPI(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette = KeyRoulette.default(),
    // v1044：Basis Points 用 task_id/turn_id/agent_iteration 识别会话，不是 Responses 的 prompt_cache_key。
    private val rewriteRequestBody: (JsonObject) -> JsonObject = { it },
) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        generateText(providerSetting.toResponsesEndpoint(params), messages, params)
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = flow {
        // Each collection starts a fresh key cycle. Each attempt owns its own decoder,
        // listener and cancellation handle. Late frames cannot close a successor.
        val endpoint = withContext(Dispatchers.IO) { providerSetting.toResponsesEndpoint(params) }
        var emittedAny = false
        // Do not add a second flowOn buffer: its producer failure can overtake a partial answer.
        emitAll(streamText(endpoint, messages, params)
            .onEach { emittedAny = true }
            .retryWhen { cause, _ ->
                withContext(Dispatchers.IO) { endpoint.keyRotation?.trySwitchKey(cause, emittedAny) == true }
            })
    }

    private fun ProviderSetting.OpenAI.toResponsesEndpoint(params: TextGenerationParams): ResponsesEndpoint {
        val rotation = if (splitKey(apiKey).isEmpty()) null else KeyRotation(apiKey, id.toString(), keyRoulette)
        return ResponsesEndpoint(
            url = "$baseUrl$responsesPath",
            capabilities = resolveResponseProviderCapabilities(baseUrl.toHttpUrl().host),
            keyRotation = rotation,
            preserveConfiguredAuthorization = true,
            configureRequest = {
                headers(mergeCustomHeaders(params.customHeaders))
                if (rotation != null) header("Authorization", "Bearer ${rotation.currentKey}")
                configureReferHeaders(baseUrl)
                configureSessionHeaders(baseUrl, params.sessionId)
            },
        )
    }

    internal suspend fun generateText(
        endpoint: ResponsesEndpoint,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val requestBody = rewriteRequestBody(buildRequestBody(
            capabilities = endpoint.capabilities,
            messages = messages,
            params = params,
            stream = false,
        ))

        // v255/v290：密钥类错误自动换下一把 key；最多把密钥池轮完一遍。
        // 官方 3.1.0 把请求构造抽成 endpoint.configureRequest，这里复用它的头/鉴权，
        // 只在失败时调用 rotation 换 key 后重建请求。
        val rotation = endpoint.keyRotation
        val maxAttempts = rotation?.poolSize ?: 1
        var lastError: Throwable? = null
        repeat(maxAttempts) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val request = Request.Builder()
                .url(endpoint.url)
                .apply { endpoint.configureRequest(this) }
                .post(requestBody.toJsonRequestBody())
                .addHeader("Content-Type", "application/json")
                .build()

            logRequestBody(TAG, "generateText") { json.encodeToString(requestBody) }

            try {
                // await() waits for the response headers; reading the body can still block.
                return@withContext client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        val raw = response.body.string()
                        if (rotation != null) {
                            val failure = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                            throw responseFailure(failure, raw, response)
                        }
                        val message = "Failed to get response: ${response.code} $raw"
                        if (endpoint.capabilities === me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES) {
                            throw Exception(message)
                        }
                        throw response.toHttpException(raw, message)
                    }

                    val bodyStr = response.body.string()
                    logResponseContent(TAG) { "generateText: $bodyStr" }
                    val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                    if (rotation != null) {
                        val result = bodyJson["response"] as? JsonObject ?: bodyJson
                        val empty = !result.hasResponseOutput() && !bodyJson.hasResponseOutput()
                        if (empty && bodyJson.isFailureEnvelope()) throw responseFailure(bodyJson, "Response failed")
                    }
                    parseResponseOutput(bodyJson)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (rotation?.trySwitchKey(e, emittedAny = false) != true) throw e
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("unreachable")
    }

    internal fun streamText(
        endpoint: ResponsesEndpoint,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = callbackFlow {
        val requestBody = rewriteRequestBody(buildRequestBody(
            capabilities = endpoint.capabilities,
            messages = messages,
            params = params,
            stream = true,
            owner = endpoint.codexStep?.owner,
        ))

        // v255/v290：密钥轮询状态（endpoint.keyRotation 为 null 时退化为单 key，与官方一致）。
        // emittedAny 记录本流是否已对用户吐出过内容 —— 吐过之后绝不换 key 重发（v285 规矩）。
        // v1073: the outer flow owns switching; this collector opens exactly one stream.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val initialRequest = Request.Builder()
            .url(endpoint.url)
            .apply { endpoint.configureRequest(this) }
            .post(requestBody.toJsonRequestBody())
            .addHeader("Content-Type", "application/json")
            .build()

        // v323：回调里不能调用 suspend 的 configureRequest，换 key 时只替换鉴权头。
        // v1073: configureRequest already attached the selected key or account credential.

        // v1067: do not put video frames or sound into the provider debug log.
        if (canLogResponseInput(messages, params.tools)) {
            logRequestBody(TAG, "streamText") { json.encodeToString(requestBody) }
        }

        val cacheReceipt = endpoint.codexStep?.receipt ?: params.agentCodexCache?.prepareRequest()
        val decoder = ResponseApiStreamDecoder(cacheReceipt?.let { it::usage }).apply {
            codexReceipt = endpoint.capabilities === me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
            codexReplay = codexReceipt && params.agentCodexCache == null && endpoint.codexStep == null
            val current = params.codexInputTrace
            if (codexReplay && current != null) {
                trace = current
                if (!current.summary) {
                    current.prepared(requestBody, initialRequest.body?.contentLength() ?: -1L)
                    onFailedOutput = { output -> trySend(output) }
                    onFailedUsage = { usage ->
                        current.failureUsage = usage
                        trySend(StreamChunk.Usage(usage))
                    }
                }
            }
        }

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            // v290：只要对用户发出去过内容就标记 —— 换 key 重发的双保险之一（见 trySwitchKey）
            // v1073: onEach marks progress before forwarding the first decoded chunk.
            chunks.forEach { chunk ->
                trySend(endpoint.codexStep?.stamp(chunk) ?: chunk).onFailure { e ->
                    Log.w(TAG, "onEvent: chunk dropped (${e?.message})")
                }
            }
        }

        // v255：当前生效的事件源。必须在 listener 之前声明 —— 换 key 重试时 onFailure 会重新
        // 赋值，awaitClose 取消的永远是最新那一个（否则取消的是已经失败的旧连接）。
        var activeEventSource: EventSource? = null

        // v290：换下一把 key 并重建连接的统一入口。返回 true 表示已切换，调用方直接 return。
        // canRetryWithNextKey 内含双保险：已吐过内容不重发；单趟最多把密钥池轮完（每把一遍）。
        // 池子轮完后错误上抛，由上层续跑 / 网络重试开新一趟 —— 冷却满 5 分钟的 key 会自动
        // 恢复参与选择，形成「反复轮询直到续跑次数耗尽」的完整闭环。
        // v1073: trySwitchKey now runs in retryWhen, after the preceding source has closed.

        val turnStateOrigin = java.util.concurrent.atomic.AtomicReference<CodexTurnStateOrigin?>(null)

        val listener = object : EventSourceListener() {
            private var pendingTurnStates: List<String> = emptyList()
            private var turnStateAborted: Boolean = false

            override fun onOpen(eventSource: EventSource, response: Response) {
                val origin = turnStateOrigin.get() ?: return
                if (turnStateAborted || endpoint.codexStep?.turnStateLease == null || params.agentCodexCache == null) return
                // v1059: accept candidate turn-state headers only from the authenticated Codex endpoint on an active segment;
                // defer locking until real SSE progress or normal completion is decoded in onEvent.
                if (!origin.matches(response.request) || !origin.isLeaseActive()) return
                pendingTurnStates = response.headers(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER)
            }

            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                logResponseContent(TAG) { "onEvent: $id/$type $data" }
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    val pending = pendingTurnStates
                    if (!turnStateAborted && pending.isNotEmpty()) {
                        when (evaluateCodexTurnStateEvent(type, data, result.chunks)) {
                            CodexTurnStateEventDecision.CONFIRM -> {
                                pendingTurnStates = emptyList()
                                val lease = endpoint.codexStep?.turnStateLease
                                val meter = params.agentCodexCache
                                if (lease != null && meter != null) {
                                    pending.forEach { value -> meter.recordTurnState(lease, value) }
                                }
                            }
                            CodexTurnStateEventDecision.ABORT -> {
                                turnStateAborted = true
                                pendingTurnStates = emptyList()
                            }
                            CodexTurnStateEventDecision.IGNORE -> Unit
                        }
                    }
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    turnStateAborted = true
                    pendingTurnStates = emptyList()
                    // v290：流内 error（HTTP 200 + SSE error 事件）以前直接 close —— 换 key 逻辑
                    // 只挂在 onFailure 的 HTTP 状态码上，流内限流一次 key 都不换就放弃。
                    // 现在按密钥类文本判定补上。
                    // Propagate to the owning flow; never reopen from inside this callback.
                    if (endpoint.keyRotation != null && e is HttpException) {
                        val root = runCatching { json.parseToJsonElement(data) as? JsonObject }.getOrNull()
                        close(responseFailure(root, e.message ?: "Response failed").apply { initCause(e) })
                    } else close(e)
                }
            }

            override fun onFailure(source: EventSource, t: Throwable?, response: Response?) {
                turnStateAborted = true
                pendingTurnStates = emptyList()
                t.findCodexTurnStateDeliveryUnknown()?.let { unknown ->
                    // This is scoped to a Codex child request. The caller must not classify it as a
                    // normal IOException and issue the same physical step again.
                    close(CodexChildDeliveryUnknown(unknown))
                    return
                }
                // v1059: this failure can arrive after a successor request; it does not clear the shared turn state.
                // v255：密钥类错误（401/402/403/429）→ 标记失败并换下一个 key 重试。
                // v290：换 key 次数与重发保护收敛进 trySwitchKey（把密钥池轮完为止）。
                val code = response?.code
                // Keep the HTTP status even if the error body lacks a message.
                var exception = t

                t?.printStackTrace()
                println("[onFailure] 发生错误: ${t?.javaClass?.name} ${t?.message} / $response")

                val keyErrorBody = endpoint.keyRotation != null && response != null &&
                    (response.code >= 400 || response.body.contentType()?.subtype?.endsWith("json") == true)
                // Codex 继续走下面的原有兜底和子请求 401 分流；密钥拒绝先交给轮询判据。
                if (!keyErrorBody && endpoint.codexStep == null &&
                    endpoint.capabilities !== me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
                ) {
                    val failure = if (t is CancellationException) t else sseFailure(t, response)
                    logResponseContent(TAG) { "onFailure: $failure" }
                    close(failure)
                    return
                }
                val bodyRaw = if (keyErrorBody) {
                    try { response.body.string() } catch (_: java.io.IOException) { null }
                } else response?.body?.stringSafe()
                if (keyErrorBody && code != null) {
                    if (t is CancellationException) close(t) else {
                        val detail = bodyRaw?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                        if (code < 400 && detail?.isFailureEnvelope() != true) {
                            close(t ?: HttpException("Invalid streaming response: HTTP $code", code))
                        } else {
                            close(responseFailure(detail, bodyRaw?.takeIf { it.isNotBlank() } ?: "HTTP $code", response))
                        }
                    }
                    return
                }
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        val bodyElement = Json.parseToJsonElement(bodyRaw)
                        logResponseContent(TAG) { "onFailure: $bodyElement" }
                        exception = bodyElement.parseErrorDetail()
                        Log.i(TAG, "onFailure: $exception")
                    }
                } catch (e: Throwable) {
                    logResponseContent(TAG) { "onFailure: failed to parse from $bodyRaw" }
                    e.printStackTrace()
                } finally {
                    // v285：exception 为 null 时**绝不能**直接 close() —— 在 callbackFlow 里那等于
                    // 告诉上层「这次回答顺利结束了」，界面上就是空回复、一个字都没有、零报错，
                    // 自动续跑也因为「看起来正常完成」而不会触发。
                    // OkHttp 在「响应不是 event-stream」这条路上给的 t 就是 null，而错误正文又
                    // 可能读不出来（stringSafe 只认原装 RealResponseBody），两个都空是真实场景：
                    // v284 的 Grok 额度用尽就是这样变成空回复的。
                    val cause = exception ?: streamFailureFallback(response, bodyRaw)
                    close(when {
                        cause is CancellationException -> cause
                        endpoint.codexStep != null && code == 401 -> me.rerere.ai.provider.CodexChildUnauthorized(cause)
                        else -> cause
                    })
                }
            }

            override fun onClosed(eventSource: EventSource) {
                turnStateAborted = true
                pendingTurnStates = emptyList()
                try {
                    sendChunks(decoder.onClosed())
                    close()
                } catch (failure: Exception) {
                    // Never throw on the network callback thread or strand the consumer.
                    close(failure)
                }
            }
        }

        // v1073: API-key providers opt into the exact header written by configureRequest.
        // Unmarked account endpoints keep the existing 401/authenticator handshake.
        val firstRequest = if (endpoint.preserveConfiguredAuthorization || endpoint.keyRotation != null) {
            initialRequest
        } else {
            initialRequest.newBuilder().header("Authorization", "Bearer").build()
        }
        val callerJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val codexStep = endpoint.codexStep
        val codexMeter = params.agentCodexCache
        // v1093: wrap the final, credential-bound request only. Keep the exact shared stream
        // decoder, tool ordering, usage/child metering and normal SSE cancellation contract.
        var deferredSubmission = false
        fun openStream(post: Request): EventSource {
            val transport = endpoint.codexTransport
            if (transport == null || endpoint.keyRotation != null ||
                endpoint.capabilities !== me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
            ) return client.newEventSource(post, listener).also { decoder.trace?.submitted = true }
            deferredSubmission = true
            val segment = codexStep?.turnStateLease?.let { it.segment }
            return transport.open(this, client, post, requestBody, listener, {
                decoder.trace?.submitted = true
                cacheReceipt?.submitted()
            }, segment) {
                callerJob?.isActive != false && codexStep?.isTurnStateOwnerActive?.invoke() != false &&
                    turnStateOrigin.get()?.isLeaseActive() != false
            }
        }
        fun cleanupActiveStream() {
            if (codexMeter != null) {
                codexStep?.turnStateLease?.let { codexMeter.revokeTurnStateLease(it) }
            }
            activeEventSource?.cancel()
        }
        try {
            activeEventSource = if (codexStep != null && codexMeter != null && codexStep.useTurnState) {
                // v1059: check cancellation and live login lifetime, bind continuous segment + endpoint, tag origin, and enqueue atomically.
                codexMeter.withTurnStateLock {
                    callerJob?.ensureActive()
                    if (!codexStep.isTurnStateOwnerActive()) {
                        codexMeter.resetTurnState()
                        val cleaned = firstRequest.newBuilder()
                            .removeHeader(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER)
                            .build()
                        openStream(cleaned)
                    } else {
                        val lease = codexMeter.beginTurnStateRequest(
                            owner = codexStep.turnStateOwner,
                            endpoint = firstRequest.url.codexTurnStateEndpointKey(),
                        ) { callerJob?.isActive != false && codexStep.isTurnStateOwnerActive() }
                        codexStep.turnStateLease = lease
                        val origin = CodexTurnStateOrigin(
                            url = firstRequest.url,
                            authorization = firstRequest.header("Authorization"),
                            accountId = firstRequest.header("ChatGPT-Account-ID"),
                            meter = codexMeter,
                            lease = lease,
                            isOwnerActive = codexStep.isTurnStateOwnerActive,
                            onOwnerRetired = codexStep.onTurnStateOwnerRetired,
                        )
                        turnStateOrigin.set(origin)
                        val wired = firstRequest.newBuilder().apply {
                            removeHeader(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER)
                            tag(CodexTurnStateOrigin::class.java, origin)
                            if (codexStep.isTurnStateOwnerActive()) {
                                lease.token?.let { header(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER, it) }
                            }
                        }.build()
                        openStream(wired)
                    }
                }
            } else if (codexStep != null && codexMeter != null) {
                codexMeter.withTurnStateLock {
                    callerJob?.ensureActive()
                    codexMeter.resetTurnState()
                    openStream(firstRequest)
                }
            } else {
                openStream(firstRequest)
            }
            if (!deferredSubmission) cacheReceipt?.submitted() // only after handing the request to OkHttp; never a billing event
        } catch (t: Throwable) {
            cleanupActiveStream()
            throw t
        }

        awaitClose {
            println("[awaitClose] 关闭eventSource ")
            cleanupActiveStream()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    internal fun buildRequestBody(
        capabilities: ResponseProviderCapabilities,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean
    ): JsonObject = buildRequestBody(capabilities, messages, params, stream, null)

    private fun buildRequestBody(
        capabilities: ResponseProviderCapabilities,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean, owner: String?
    ): JsonObject {
        return buildJsonObject {
            put("model", params.model.modelId)
            put("stream", stream)
            put("store", false)

            if (capabilities.supportsSamplingParams) {
                if (isModelAllowTemperature(params.model)) {
                    if (params.temperature != null) put("temperature", params.temperature)
                    if (params.topP != null) put("top_p", params.topP)
                }
                if (params.maxTokens != null) put("max_output_tokens", params.maxTokens)
            }

            // system instructions
            val systemPrompt = messages.firstOrNull { it.role == MessageRole.SYSTEM }
                ?.parts?.filterIsInstance<UIMessagePart.Text>()?.joinToString("\n") { it.text }
            val systemRole = capabilities.systemMessageRole
            if (systemPrompt != null && systemRole == null) put("instructions", systemPrompt)

            val useFunctionTools = ModelAbility.TOOL in params.model.abilities && params.tools.isNotEmpty()

            // messages
            putJsonArray("input") {
                if (capabilities.functionToolsInInput && useFunctionTools) {
                    add(buildJsonObject {
                        put("type", "additional_tools")
                        put("role", "developer")
                        put("tools", buildJsonArray { addFunctionTools(params) })
                    })
                }
                val frame = params.agentCodexCache?.promptFrame?.takeIf { systemRole == "developer" }
                val suffix = frame?.suffixOf(systemPrompt)
                if (frame != null && suffix != null) {
                    if (!frame.background.isNullOrBlank()) {
                        add(buildJsonObject { put("role", "developer"); put("content", frame.backgroundNotice) })
                        add(buildJsonObject { put("role", "user"); put("content", frame.background) })
                    }
                    add(buildJsonObject { put("role", "developer"); put("content", frame.rules + suffix) })
                } else if (!systemPrompt.isNullOrEmpty() && systemRole != null) {
                    add(buildJsonObject {
                        put("role", systemRole)
                        put("content", systemPrompt)
                    })
                }
                val effectiveMessages = owner?.let { currentOwner ->
                    params.agentCodexCache?.refineFollowUpMessages?.invoke(messages, currentOwner)
                } ?: messages
                val codexVideo = capabilities === me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES &&
                    params.agentCodexCache == null && supportsCodexVideoModel(params.model.modelId)
                val replay = capabilities === me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES &&
                    params.agentCodexCache == null && owner == null
                buildMessages(effectiveMessages, params.agentCodexCache, owner, codexVideo, replay).forEach { add(it) }
            }

            // reasoning
            val reasoningModel = params.model.abilities.contains(ModelAbility.REASONING)
            if (reasoningModel) {
                val reasoning = buildJsonObject {
                    if (capabilities.supportsReasoningSummary) {
                        put("summary", "auto")
                    }
                    capabilities.reasoningEffort(params.reasoningLevel, params.model.modelId)?.let { put("effort", it) }
                }
                if (reasoning.isNotEmpty()) put("reasoning", reasoning)
            }
            if (capabilities.supportEncryptedContent &&
                (reasoningModel || capabilities.alwaysIncludeEncryptedContent)) {
                put("include", buildJsonArray {
                    add("reasoning.encrypted_content")
                })
            }
            // 会话 ID 作为 prompt_cache_key，同一会话的请求能命中提示缓存
            params.sessionId?.let { put("prompt_cache_key", it) }

            // tools
            // Response API 的 tools 是扁平数组, 函数工具和内置工具可以共存, 必须写在同一个 key 下,
            // 否则后写入的会覆盖前者
            val topLevelFunctions = useFunctionTools && !capabilities.functionToolsInInput
            if (topLevelFunctions || params.model.tools.isNotEmpty()) {
                val topLevelTools = buildJsonArray {
                    if (topLevelFunctions) addFunctionTools(params)
                    // built-in tools
                    params.model.tools.forEach { builtInTool ->
                        when (builtInTool) {
                            BuiltInTools.Search -> {
                                add(buildJsonObject {
                                    put("type", "web_search")
                                })
                            }

                            BuiltInTools.UrlContext -> {} // not supported

                            BuiltInTools.ImageGeneration -> if (capabilities.supportsImageGenerationTool) {
                                add(buildJsonObject {
                                    put("type", "image_generation")
                                    put("model", "gpt-image-2.5-sunburst")
                                })
                            }
                        }
                    }
                }
                // 仅套餐路由省略过滤后为空的 tools；旧通道只选 UrlContext 时仍发空数组。
                if (topLevelTools.isNotEmpty() || !capabilities.functionToolsInInput) put("tools", topLevelTools)
            }
        }.let { original ->
            // v1099: only smart Codex summaries have no execution loop. Keep historical
            // calls/results and the tool schema, but request a text reply. Never let a
            // chat-level forced call or stale input replace this specific summary request.
            if (capabilities !== me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES ||
                params.agentCodexCache != null || params.codexInputTrace?.summary != true) {
                original.mergeCustomBody(params.customBody)
            } else {
                val merged = original.mergeCustomBody(params.customBody.filterNot { it.key in setOf(
                    "input", "model", "stream", "store", "tool_choice", "previous_response_id", "conversation",
                ) })
                if ((merged["tools"] as? JsonArray).isNullOrEmpty()) merged
                else JsonObject(merged + ("tool_choice" to JsonPrimitive("none")))
            }
        }.let { body ->
            // v1054: only the explicitly opted-in Codex agent has a private thread cache key.
            val meter = params.agentCodexCache ?: return@let body
            JsonObject(body + ("prompt_cache_key" to kotlinx.serialization.json.JsonPrimitive(meter.sessionId)))
        }
    }

    private fun JsonArrayBuilder.addFunctionTools(params: TextGenerationParams) {
        params.tools.forEach { tool ->
            add(buildJsonObject {
                put("type", "function")
                put("name", tool.name)
                put("description", tool.description)
                put("parameters", json.encodeToJsonElement(tool.parameters()))
                // Response API 不传 strict 时默认按严格模式处理, 会把 schema 里的可选字段全部变成必填,
                // 模型只能给本应省略的字段硬填默认值 (0 / "" / []), 导致工具参数校验失败
                put("strict", false)
            })
        }
    }

    internal fun buildMessages(messages: List<UIMessage>) = buildMessages(messages, null, null)

    private fun buildMessages(messages: List<UIMessage>, meter: me.rerere.ai.provider.CodexAgentCache?, owner: String?, codexVideo: Boolean = false, replay: Boolean = false) = buildJsonArray {
        messages
            .filter { message ->
                message.role != MessageRole.SYSTEM && (
                    message.isValidToUpload() || message.parts.any { part ->
                        part is UIMessagePart.Reasoning &&
                            part.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent != null
                    }
                    )
            }
            .forEach { message ->
                if (message.role == MessageRole.ASSISTANT) {
                    if (owner != null) addScopedCodexItems(message, owner)
                    else if (replay) addRecordedItems(message, codexVideo)
                    else addAssistantItems(message, meter, codexVideo)
                } else {
                    addUserItems(message, codexVideo)
                }
            }
    }

    private fun JsonArrayBuilder.addScopedCodexItems(message: UIMessage, owner: String) {
        // Model output items stay in provider order. Local tool outputs belong AFTER all model items
        // of that same physical response, even if reasoning/text appeared between two calls.
        var start = 0
        while (start < message.parts.size) {
            val step = me.rerere.ai.provider.CodexWireStep.step(message.parts[start])
            var end = start + 1
            while (end < message.parts.size && me.rerere.ai.provider.CodexWireStep.step(message.parts[end]) == step) end++
            val portable = message.parts.subList(start,end).filter { part ->
                (part !is UIMessagePart.Reasoning && part !is UIMessagePart.ServerTool) ||
                    me.rerere.ai.provider.CodexWireStep.owner(part) == owner
            }
            val items = buildJsonArray { addAssistantItems(message.copy(parts=portable), null) }
            if (step == null) items.forEach { add(it) } // checkpoint/legacy text has no inference about step identity.
            else {
                val (results, generated) = items.partition { (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "function_call_output" }
                generated.forEach { add(it) }; results.forEach { add(it) }
            }
            start=end
        }
    }

    // v1096: the complete response precedes the local results, even when a progress
    // message or a reasoning item came between two simultaneous calls. Only use recorded
    // boundaries. Unmarked legacy calls keep the original grouping, not a guessed split.
    private fun JsonArrayBuilder.addRecordedItems(message: UIMessage, codexVideo: Boolean) {
        var start = 0
        fun emitRange(end: Int, deferResults: Boolean) {
            if (end <= start) return
            val section = message.copy(parts = message.parts.subList(start,end))
            if (!deferResults) addAssistantItems(section, null, codexVideo, true)
            else {
                val items = buildJsonArray { addAssistantItems(section, null, codexVideo, true) }
                val (outputs, generated) = items.partition { (it as? JsonObject)?.get("type") == JsonPrimitive("function_call_output") }
                generated.forEach { add(it) }
                outputs.forEach { add(it) }
            }
            start = end
        }
        fun batchOf(part: UIMessagePart) = part.metadata?.get("_codexBatch") as? JsonPrimitive
        var batch = message.parts.firstOrNull()?.let(::batchOf)
        message.parts.forEachIndexed { i, part ->
            val marker = batchOf(part)
            if (marker != batch) {
                emitRange(i, batch != null)
                batch = marker
            }
        }
        emitRange(message.parts.size, batch != null)
    }

    private fun JsonArrayBuilder.addAssistantItems(message: UIMessage, meter: me.rerere.ai.provider.CodexAgentCache?, codexVideo: Boolean = false, replay: Boolean = false) {
        val original = groupPartsByToolBoundary(message.parts)
        // v1058: parallel calls remain together; a later model request cannot move already-sent results.
        val groups = if (meter == null) original else original.flatMap { group ->
            if (group is PartGroup.Tools) meter.splitObservedBatches(group.tools) { it.toolCallId }.map(PartGroup::Tools)
            else listOf(group)
        }
        val contentBuffer = mutableListOf<UIMessagePart>()
        fun flushText() {
            if (!replay) return addContentItem(MessageRole.ASSISTANT, contentBuffer)
            var start = 0
            while (start < contentBuffer.size) {
                val part = contentBuffer[start]
                val mark = part.metadata?.get("_codexMessage")
                var end = start + 1
                while (end < contentBuffer.size && contentBuffer[end].metadata?.get("_codexMessage") == mark) end++
                val phase = (part.metadata?.get("_codexPhase") as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { mark != null && (it == "commentary" || it == "final_answer") }
                addContentItem(MessageRole.ASSISTANT, contentBuffer.subList(start, end), phase)
                start = end
            }
        }

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    val emittedReasoningIds = mutableSetOf<String>()
                    group.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Reasoning -> {
                                val reasoningMetadata = part.metadataAs<OpenAIReasoningMetadata>()
                                val reasoningId = reasoningMetadata?.reasoningId
                                if (reasoningId != null && !emittedReasoningIds.add(reasoningId)) {
                                    return@forEach
                                }
                                // 先输出累积的文本/图片内容
                                if (contentBuffer.isNotEmpty()) {
                                    flushText()
                                    contentBuffer.clear()
                                }
                                // 输出 reasoning item
                                val reasoningParts = if (reasoningId == null) {
                                    listOf(part)
                                } else {
                                    group.parts.filterIsInstance<UIMessagePart.Reasoning>().filter {
                                        it.metadataAs<OpenAIReasoningMetadata>()?.reasoningId == reasoningId
                                    }
                                }
                                add(buildJsonObject {
                                    put("type", "reasoning")
                                    reasoningId?.let { put("id", it) }
                                    put("summary", buildJsonArray {
                                        reasoningParts
                                            .filter { it.reasoningType == ReasoningType.SUMMARY_TEXT }
                                            .filter { it.reasoning.isNotEmpty() }
                                            .forEach {
                                                add(buildJsonObject {
                                                    put("type", "summary_text")
                                                    put("text", it.reasoning)
                                                })
                                            }
                                    })
                                    // 二改版: 不回传 reasoning 的 content。
                                    // Responses API 的 reasoning 输入项只接受 summary(+encrypted_content),
                                    // content 的允许长度是 0; 把思考正文放进去会被拒:
                                    // Invalid 'input[n].content': array too long.
                                    // Expected an array with maximum length 0, but got an array with length 1.
                                    // 思考正文仍完整保留在本地会话里显示, 只是不再随请求上传。
                                    //
                                    // v234 合并上游 2.4.10：上游把这里改成「只有 encryptedContent == null
                                    // 时才发 content」，用来修「连续对话重复发送推理内容」。二改的做法更彻底
                                    // ——无论有没有 encrypted_content 都不发 content，因为实测被拒与
                                    // encrypted_content 是否存在无关。上游那处修复想达到的效果（不重复发推理
                                    // 正文）在这里天然成立，因此只吸收它的局部变量重构，便于将来继续对齐上游。
                                    val encryptedContent = reasoningMetadata?.encryptedContent
                                    encryptedContent?.let {
                                        put("encrypted_content", it)
                                    }
                                })
                            }

                            is UIMessagePart.Image -> {
                                if (contentBuffer.isNotEmpty()) {
                                    flushText()
                                    contentBuffer.clear()
                                }
                                addContentItem(MessageRole.USER, listOf(part))
                            }

                            is UIMessagePart.Text -> {
                                contentBuffer.add(part)
                            }

                            is UIMessagePart.ServerTool -> {
                                if (contentBuffer.isNotEmpty()) {
                                    flushText()
                                    contentBuffer.clear()
                                }
                                addServerToolItem(part)
                            }

                            else -> {}
                        }
                    }
                }

                is PartGroup.Tools -> {
                    // 先输出累积的内容
                    if (contentBuffer.isNotEmpty()) {
                        flushText()
                        contentBuffer.clear()
                    }

                    // 同一批并发工具调用需先输出全部 function_call，再输出对应结果。
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call")
                            put("call_id", tool.toolCallId)
                            put("name", tool.toolName)
                            // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                            put("arguments", tool.inputAsJson().toString())
                        })
                    }
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function_call_output")
                            put("call_id", tool.toolCallId)
                            val hasImage = tool.output.any { it is UIMessagePart.Image }
                            val hasSound = codexVideo && tool.toolName == "read_codex_video" && tool.output.any { it.isClipForCodex() }
                            if (hasImage || hasSound) {
                                putJsonArray("output") {
                                    tool.output.forEach { part ->
                                        when (part) {
                                            is UIMessagePart.Image -> add(buildJsonObject {
                                                part.encodeBase64().onSuccess { encoded ->
                                                    put("type", "input_image")
                                                    put("image_url", encoded.base64)
                                                }.onFailure {
                                                    it.printStackTrace()
                                                    put("type", "input_text")
                                                    put("text", "Error: Failed to encode image to base64")
                                                }
                                            })
                                            is UIMessagePart.Text -> add(buildJsonObject {
                                                put("type", "input_text")
                                                put("text", part.text)
                                            })
                                            is UIMessagePart.Audio -> if (hasSound && part.isClipForCodex()) {
                                                addVideoAudio(part)
                                            }
                                            else -> {}
                                        }
                                    }
                                }
                            } else {
                                put(
                                    "output",
                                    tool.output.filterIsInstance<UIMessagePart.Text>()
                                        .joinToString("\n") { it.text }
                                )
                            }
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            flushText()
        }
    }

    private fun JsonArrayBuilder.addServerToolItem(tool: UIMessagePart.ServerTool) {
        val metadata = tool.metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.OPENAI_RESPONSES) return

        val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.OPENAI_RESPONSES }
        if (rawCall != null) {
            add(rawCall)
            return
        }

        add(buildJsonObject {
            put("type", "${tool.toolName.removeSuffix("_call")}_call")
            put("id", tool.toolCallId)
            put("status", tool.status.toOpenAIStatus())
            tool.input?.let { input ->
                if (tool.toolName.removeSuffix("_call") == "web_search") {
                    put("action", input)
                } else if (input is JsonObject) {
                    input.forEach { (key, value) -> put(key, value) }
                } else {
                    put("input", input)
                }
            }
            tool.output?.let { put("output", it) }
        })
    }

    private fun JsonArrayBuilder.addUserItems(message: UIMessage, codexVideo: Boolean) {
        val contentParts = message.parts.filter {
            it is UIMessagePart.Text || it is UIMessagePart.Image ||
                (codexVideo && message.role == MessageRole.USER && it.isClipForCodex())
        }
        if (contentParts.isNotEmpty()) {
            addContentItem(message.role, contentParts)
        }
    }

    private fun JsonArrayBuilder.addContentItem(role: MessageRole, parts: List<UIMessagePart>, phase: String? = null) {
        if (parts.isEmpty()) return

        add(buildJsonObject {
            put("role", JsonPrimitive(role.name.lowercase()))
            if (phase != null && role == MessageRole.ASSISTANT) put("phase", phase)

            if (parts.isOnlyTextPart() && parts.none { it is UIMessagePart.Audio }) {
                put("content", (parts.first() as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", if (role == MessageRole.USER) "input_text" else "output_text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "input_image")
                                        put("image_url", encodedImage.base64)
                                    }.onFailure {
                                        it.printStackTrace()
                                        put("type", "input_text")
                                        put("text", "Error: Failed to encode image to base64")
                                    }
                                })
                            }

                            is UIMessagePart.Audio -> if (part.isClipForCodex()) addVideoAudio(part)
                            else -> {}
                        }
                    }
                }
            }
        })
    }

    internal fun parseResponseOutput(jsonObject: JsonObject): TextGenerationResult {
        val outputs = jsonObject["output"]?.jsonArray ?: error("output not found")
        val parts = arrayListOf<UIMessagePart>()

        outputs.forEach { outputItem ->
            val output = outputItem.jsonObject
            val type = output["type"]?.jsonPrimitive?.content ?: error("output type not found")
            when (type) {
                "reasoning" -> {
                    val reasoningMetadata = OpenAIReasoningMetadata(
                        reasoningId = output["id"]?.jsonPrimitive?.contentOrNull,
                        encryptedContent = output["encrypted_content"]?.jsonPrimitive?.contentOrNull,
                    ).toMetadata()
                    val reasoningPartStart = parts.size
                    output["summary"]?.jsonArray.orEmpty().map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "summary_text" -> {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Reasoning(
                                        reasoning = text,
                                        createdAt = Clock.System.now(),
                                        finishedAt = Clock.System.now(),
                                        metadata = reasoningMetadata,
                                        reasoningType = ReasoningType.SUMMARY_TEXT,
                                    )
                                )
                            }
                        }
                    }
                    output["content"]?.jsonArray.orEmpty().map { it.jsonObject }.forEach { part ->
                        if (part["type"]?.jsonPrimitive?.contentOrNull == "reasoning_text") {
                            parts.add(
                                UIMessagePart.Reasoning(
                                    reasoning = part["text"]?.jsonPrimitive?.content ?: error("text not found"),
                                    createdAt = Clock.System.now(),
                                    finishedAt = Clock.System.now(),
                                    metadata = reasoningMetadata,
                                    reasoningType = ReasoningType.REASONING_TEXT,
                                )
                            )
                        }
                    }
                    if (parts.size == reasoningPartStart) {
                        parts.add(
                            UIMessagePart.Reasoning(
                                reasoning = "",
                                createdAt = Clock.System.now(),
                                finishedAt = Clock.System.now(),
                                metadata = reasoningMetadata,
                                reasoningType = ReasoningType.REASONING_TEXT,
                            )
                        )
                    }
                }

                "function_call" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val name = output["name"]?.jsonPrimitive?.content ?: error("name not found")
                    val arguments =
                        output["arguments"]?.jsonPrimitive?.content ?: error("arguments not found")
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = callId,
                            toolName = name,
                            input = arguments,
                            output = emptyList()
                        )
                    )
                }

                // 部分兼容网关会在服务端执行函数工具，并把结果作为 function_call_output 一起返回
                "function_call_output" -> {
                    val callId = output["call_id"]?.jsonPrimitive?.content ?: error("call_id not found")
                    val index = parts.indexOfLast { it is UIMessagePart.Tool && it.toolCallId == callId }
                    if (index >= 0) {
                        val tool = parts[index] as UIMessagePart.Tool
                        parts[index] = tool.copy(output = listOf(UIMessagePart.Text(output.functionCallOutputText())))
                    }
                }

                "message" -> {
                    val content = output["content"]?.jsonArray ?: error("content not found")
                    content.map { it.jsonObject }.forEach { part ->
                        val partType = part["type"]?.jsonPrimitive?.content ?: error("part type not found")
                        when (partType) {
                            "output_text" -> {
                                val text = part["text"]?.jsonPrimitive?.content ?: error("text not found")
                                parts.add(
                                    UIMessagePart.Text(
                                        text = text
                                    )
                                )
                            }

                            else -> error("unknown part type $partType")
                        }
                    }
                }

                else -> if (isOpenAIServerToolCall(type)) {
                    parts.add(output.toOpenAIServerTool())
                }
            }
        }

        return TextGenerationResult(
            id = jsonObject["id"]?.jsonPrimitive?.contentOrNull ?: "",
            model = jsonObject["model"]?.jsonPrimitive?.contentOrNull ?: "",
            message = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = parts,
            ),
            finishReason = jsonObject["status"]?.jsonPrimitive?.contentOrNull,
            usage = parseTokenUsage(jsonObject["usage"]?.jsonObject)
        )
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        return TokenUsage(
            promptTokens = jsonObject["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens = jsonObject["input_tokens_details"]?.jsonObjectOrNull
                ?.get("cached_tokens")?.jsonPrimitive?.intOrNull ?: 0,
            // v297：思考 token 单列（Responses API 放在 output_tokens_details 下）
            reasoningTokens = jsonObject["output_tokens_details"]?.jsonObjectOrNull
                ?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0
        )
    }
}

// function_call_output.output 可以是字符串，也可以是 input_text 等内容数组
internal fun JsonObject.functionCallOutputText(): String = when (val output = get("output")) {
    null, is JsonNull -> ""
    is JsonPrimitive -> output.content
    is JsonArray -> output.mapNotNull { item ->
        item.jsonObjectOrNull?.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "input_text" }
            ?.get("text")?.jsonPrimitive?.contentOrNull
    }.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: output.toString()
    else -> output.toString()
}

internal fun isOpenAIServerToolCall(type: String): Boolean =
    type.endsWith("_call") && type !in setOf(
        "function_call",
        "custom_tool_call",
        "computer_call",
        "local_shell_call",
        "shell_call",
        "image_generation_call",
    )

internal fun JsonObject.toOpenAIServerTool(): UIMessagePart.ServerTool {
    val type = get("type")?.jsonPrimitive?.contentOrNull ?: "server_tool_call"
    val protocolFields = setOf("type", "id", "status", "result", "output")
    val input = get("action") ?: JsonObject(filterKeys { it !in protocolFields })
        .takeUnless { it.isEmpty() }
    return UIMessagePart.ServerTool(
        toolCallId = get("id")?.jsonPrimitive?.contentOrNull ?: "",
        toolName = type.removeSuffix("_call"),
        input = input,
        output = get("output") ?: get("result"),
        status = get("status")?.jsonPrimitive?.contentOrNull.toServerToolStatus(),
        metadata = ServerToolMetadata(
            protocol = ServerToolProtocol.OPENAI_RESPONSES,
            call = this,
        ).toMetadata(),
    )
}

internal fun String?.toServerToolStatus(): ServerToolStatus = when (this) {
    "completed" -> ServerToolStatus.COMPLETED
    "failed", "incomplete", "cancelled" -> ServerToolStatus.FAILED
    else -> ServerToolStatus.IN_PROGRESS
}

private fun ServerToolStatus.toOpenAIStatus(): String = when (this) {
    ServerToolStatus.IN_PROGRESS -> "in_progress"
    ServerToolStatus.COMPLETED -> "completed"
    ServerToolStatus.FAILED -> "failed"
}

private fun isModelAllowTemperature(model: Model): Boolean {
    return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) && !ModelRegistry.GPT_5.match(model.modelId)
}

private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
    val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
    val texts = filter { it is UIMessagePart.Text }.size
    return gonnaSend == texts && texts == 1
}

internal data class ResponseProviderCapabilities(
    val supportsReasoningSummary: Boolean = true,
    val supportEncryptedContent: Boolean = true,
    // 不为 null 时 system 提示以这个角色的消息放在 input 开头，不用 instructions 字段
    val systemMessageRole: String? = null,
    // 是否接受 temperature、top_p 和 max_output_tokens
    val supportsSamplingParams: Boolean = true,
    // 非推理模型也请求加密推理内容：不保存会话时，自带推理的模型要靠它接上多轮推理
    val alwaysIncludeEncryptedContent: Boolean = false,
    // 函数工具放在 input 开头的 additional_tools 里，不放进顶层 tools
    val functionToolsInInput: Boolean = false,
    // 是否支持服务端的 image_generation 工具
    val supportsImageGenerationTool: Boolean = true,
    // 推理档位对应的 reasoning.effort（参数依次是档位、模型 id），返回 null 时不带
    val reasoningEffort: (
        ReasoningLevel,
        String,
    ) -> String? = { level, _ -> level.effort.takeIf { level != ReasoningLevel.AUTO } },
)

internal fun resolveResponseProviderCapabilities(host: String): ResponseProviderCapabilities {
    return when (host) {
        "ark.cn-beijing.volces.com" -> ResponseProviderCapabilities(
            supportsReasoningSummary = false,
            supportEncryptedContent = false
        )

        else -> ResponseProviderCapabilities()
    }
}
