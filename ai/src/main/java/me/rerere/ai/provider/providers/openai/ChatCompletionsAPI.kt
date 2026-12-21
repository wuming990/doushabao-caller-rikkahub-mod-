package me.rerere.ai.provider.providers.openai

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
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
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.sensenovaDeepSeekOutputBudget
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.canRetryWithNextKey
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.json
import me.rerere.ai.util.logRequestBody
import me.rerere.ai.util.logResponseContent
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.KEY_RETRYABLE_CODES
import me.rerere.ai.util.isKeyRetryableError
import me.rerere.ai.util.streamFailureFallback
import me.rerere.ai.util.stringSafe
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.withKeyRetry
import me.rerere.common.http.await
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.sse.newEventSource
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import kotlin.time.Clock

private const val TAG = "ChatCompletionsAPI"

class ChatCompletionsAPI(
    private val client: OkHttpClient,
    private val keyRoulette: KeyRoulette
) : OpenAIImpl {
    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        val requestBody =
            buildChatCompletionRequest(
                messages = messages,
                params = params,
                providerSetting = providerSetting
            )

        // v255：密钥类错误（余额不足/鉴权失败/限速）自动换下一个 key 重试一次
        keyRoulette.withKeyRetry(
            providerSetting.apiKey,
            providerSetting.id.toString(),
        ) { key ->
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
                .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                .addHeader("Authorization", "Bearer $key")
                .configureReferHeaders(providerSetting.baseUrl)
                .apply {
                    if (providerSetting.baseUrl.toHttpUrl().host == "opencode.ai") {
                        params.sessionId?.let { header("x-opencode-session", it) }
                    }
                }
                .build()

            logRequestBody(TAG, "generateText") { json.encodeToString(requestBody) }

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                throw Exception("Failed to get response: ${response.code} ${response.body?.string()}")
            }

            val bodyStr = response.body?.string() ?: ""
            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

            // 从 JsonObject 中提取必要的信息
            val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
            val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
            val choice = bodyJson["choices"]?.jsonArray?.get(0)?.jsonObject ?: error("choices is null")

            val message = choice["message"]?.jsonObject ?: throw Exception("message is null")
            val finishReason = choice["finish_reason"]
                ?.jsonPrimitive
                ?.content
                ?: "unknown"
            val usage = parseTokenUsage(bodyJson["usage"] as? JsonObject)

            TextGenerationResult(
                id = id,
                model = model,
                message = parseMessage(message),
                finishReason = finishReason,
                usage = usage,
            )
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = callbackFlow {
        val requestBody = buildChatCompletionRequest(
            messages = messages,
            params = params,
            providerSetting = providerSetting,
            stream = true,
        )

        // v255：当前使用的 key；遇到密钥类错误时换 key 重试。
        // v290：从「同一流只换一次」放宽为「把整个密钥池轮完为止」（用户拍板：10 把轮 10 把）；
        // emittedAny 记录本流是否已对用户吐出过内容 —— 吐过之后绝不换 key 重发（重发必然
        // 前半段重复，v285 定下的规矩），那种情况交给上层续跑机制处理。
        val providerId = providerSetting.id.toString()
        val keyPoolSize = keyRoulette.keyCount(providerSetting.apiKey)
        var currentKey = keyRoulette.next(providerSetting.apiKey, providerId)
        var keySwitchCount = 0
        var emittedAny = false

        fun buildRequest(key: String): Request = Request.Builder()
            .url("${providerSetting.baseUrl}${providerSetting.chatCompletionsPath}")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(providerSetting.baseUrl)
            .apply {
                if (providerSetting.baseUrl.toHttpUrl().host == "opencode.ai") {
                    params.sessionId?.let { header("x-opencode-session", it) }
                }
            }
            .build()

        logRequestBody(TAG, "streamText") { json.encodeToString(requestBody) }

        // just for debugging response body
        // println(client.newCall(request).await().body?.string())

        val decoder = ChatCompletionsStreamDecoder()

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            // v290：只要对用户发出去过内容就标记 —— 换 key 重发的双保险之一（见 trySwitchKey）
            if (chunks.any()) emittedAny = true
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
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
        fun trySwitchKey(reason: String, retryable: Boolean, source: EventSourceListener): Boolean {
            if (!retryable) return false
            if (!canRetryWithNextKey(keySwitchCount, keyPoolSize, emittedAny)) return false
            keySwitchCount++
            keyRoulette.markFailed(providerId, currentKey)
            currentKey = keyRoulette.next(providerSetting.apiKey, providerId)
            Log.w(TAG, "$reason，已切换 key 重试（第 $keySwitchCount 把 / 池共 $keyPoolSize 把）")
            activeEventSource =
                client.newEventSource(buildRequest(currentKey), source)
            return true
        }

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                logResponseContent(TAG) { "onEvent: $data" }
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: Throwable) {
                    // v290：流内 error（HTTP 200 + SSE error 事件）以前直接 close —— 换 key 逻辑
                    // 只挂在 onFailure 的 HTTP 状态码上，Kimi「RPM (Requests Per Minute) limit」
                    // 这类流内限流一次 key 都不换就放弃。现在按密钥类文本判定补上。
                    if (trySwitchKey("onEvent: ${e.message}", isKeyRetryableError(e), this)) return
                    close(e)
                }
            }

            override fun onFailure(source: EventSource, t: Throwable?, response: Response?) {
                // v255：密钥类错误（401/402/403/429）→ 标记失败并换下一个 key 重试。
                // v290：换 key 次数与重发保护收敛进 trySwitchKey（把密钥池轮完为止）。
                val code = response?.code
                if (trySwitchKey(
                        reason = "onFailure: key 错误(code=$code)",
                        retryable = code != null && code in KEY_RETRYABLE_CODES,
                        source = this,
                    )
                ) {
                    return
                }

                var exception = t

                t?.printStackTrace()
                println("[onFailure] 发生错误: ${t?.javaClass?.name} ${t?.message} / $response")

                val bodyRaw = response?.body?.stringSafe()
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
                    exception = e
                } finally {
                    // v285：同 ResponseAPI —— exception 为 null 时必须造一个带状态码的异常，
                    // 否则失败会被当成「顺利结束」，表现为空回复、零报错、不触发自动续跑。
                    close(exception ?: streamFailureFallback(response, bodyRaw))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                sendChunks(decoder.onClosed())
                close()
            }
        }

        activeEventSource = client.newEventSource(buildRequest(currentKey), listener)

        awaitClose {
            println("[awaitClose] 关闭eventSource ")
            activeEventSource?.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun buildChatCompletionRequest(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        providerSetting: ProviderSetting.OpenAI,
        stream: Boolean = false,
    ): JsonObject {
        val host = providerSetting.baseUrl.toHttpUrl().host
        val isOpenRouter = host == "openrouter.ai"
        // v1010：DeepSeek 思考模式 + 带 tools 时，官方要求历史里**每一条 assistant 消息**都带回
        // reasoning_content，缺字段就 400，而且这条消息已经进了会话历史 —— 之后每一句都会失败
        // （用户看到的正是「旧对话升级后一直报、新开对话才好」）。
        // 官方文档 + 社区实测：上游偶尔就是会给出一轮**零思考**的工具调用（reasoning_tokens = 0），
        // 这种轮次客户端造不出思考，唯一正确的做法是把字段带上、值为空串。
        // qwen-code / langchain / openclaw / hermes 全是同一招，本处照抄，不自创清理逻辑。
        val needsReasoningReplay = requiresReasoningContentReplay(
            modelId = params.model.modelId,
            // 与请求体里**实际输出 tools 的条件**保持一致（:515 那条），否则会出现
            // 「补了字段却没带 tools」的不对称形状（审查位 v1010 P1-3）
            hasTools = params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty(),
        )
        return buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                buildMessages(
                    messages = messages,
                    includeHistoryReasoning = providerSetting.includeHistoryReasoning,
                    reasoningReplayFormat = when (host) {
                        "openrouter.ai" -> ReasoningReplayFormat.OPENROUTER_DETAILS
                        "api.mistral.ai" -> ReasoningReplayFormat.MISTRAL_THINKING_CHUNK
                        else -> ReasoningReplayFormat.REASONING_CONTENT
                    },
                    supportInputModalities = params.model.inputModalities,
                    alwaysIncludeReasoning = needsReasoningReplay,
                )
            )

            if (isModelAllowTemperature(params.model)) {
                if (params.temperature != null) put("temperature", params.temperature)
                if (params.topP != null) put("top_p", params.topP)
            }
            // v297：商汤网关把思考内容与正文共享同一份输出配额，而「输出上限」留空时我们
            // 一个配额字段都不发、只用网关自己的小默认值 → 思考吃满配额、正文被挤成零
            // （真机「输出完了但一个字没有」的落点）。只给商汤的 deepseek 兜，用户填过照填的。
            val effectiveMaxTokens = params.maxTokens ?: sensenovaDeepSeekOutputBudget(
                host = host,
                modelId = params.model.modelId,
                userMaxTokens = params.maxTokens,
                reasoningEnabled = params.model.abilities.contains(ModelAbility.REASONING) &&
                        params.reasoningLevel.isEnabled,
            )
            if (effectiveMaxTokens != null) put("max_tokens", effectiveMaxTokens)

            put("stream", stream)
            if (stream) {
                if (host != "api.mistral.ai") { // mistral 不支持 stream_options
                    put("stream_options", buildJsonObject {
                        put("include_usage", true)
                    })
                }
            }

            // open router适配
            if (isOpenRouter) {
                params.sessionId?.let { put("session_id", it) }
                if (params.model.outputModalities.contains(Modality.IMAGE)) {
                    put("modalities", buildJsonArray {
                        add("image")
                        add("text")
                    })
                }
            }

            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                val level = params.reasoningLevel
                when (host) {
                    "openrouter.ai" -> {
                        // https://openrouter.ai/docs/use-cases/reasoning-tokens
                        put("reasoning", buildJsonObject {
                            when (level) {
                                ReasoningLevel.OFF -> put("effort", "none")
                                ReasoningLevel.AUTO -> put("enabled", true)
                                else -> put("effort", level.effort)
                            }
                        })
                    }

                    "dashscope.aliyuncs.com" -> {
                        // 阿里云百炼
                        // https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }

                    "ark.cn-beijing.volces.com" -> {
                        // 豆包 (火山)
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.mistral.ai" -> {
                        // Mistral 不支持
                    }

                    "chat.intern-ai.org.cn" -> {
                        // 书生
                        // https://internlm.intern-ai.org.cn/api/document?lang=zh
                        put("thinking_mode", level.isEnabled)
                    }

                    "api.siliconflow.cn" -> {
                        // https://docs.siliconflow.cn/cn/userguide/capabilities/reasoning#3-1-api-%E5%8F%82%E6%95%B0
                        val modelId = params.model.modelId
                        val siliconflowThinkingModels = setOf(
                            "Pro/moonshotai/Kimi-K2.5",
                            "Pro/zai-org/GLM-5",
                            "Pro/zai-org/GLM-5.1",
                            "Pro/zai-org/GLM-4.7",
                            "deepseek-ai/DeepSeek-V3.2",
                            "Pro/deepseek-ai/DeepSeek-V3.2",
                            "Qwen/Qwen3.5-397B-A17B",
                            "Qwen/Qwen3.5-122B-A10B",
                            "Qwen/Qwen3.5-35B-A3B",
                            "Qwen/Qwen3.5-27B",
                            "Qwen/Qwen3.5-9B",
                            "Qwen/Qwen3.5-4B",
                            "zai-org/GLM-4.6",
                            "Qwen/Qwen3-8B",
                            "Qwen/Qwen3-14B",
                            "Qwen/Qwen3-32B",
                            "Qwen/Qwen3-30B-A3B",
                            "tencent/Hunyuan-A13B-Instruct",
                            "zai-org/GLM-4.5V",
                            "deepseek-ai/DeepSeek-V3.1-Terminus",
                            "Pro/deepseek-ai/DeepSeek-V3.1-Terminus",
                            "deepseek-ai/DeepSeek-V4-Flash",
                            "Pro/deepseek-ai/DeepSeek-V4-Flash",
                            "deepseek-ai/DeepSeek-V4-Pro",
                            "Pro/deepseek-ai/DeepSeek-V4-Pro",
                        )
                        if (modelId in siliconflowThinkingModels) {
                            put("enable_thinking", level.isEnabled)
                        }
                    }

                    "aiping.cn" -> {
                        put("enable_thinking", level.isEnabled)
                    }

                    "open.bigmodel.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.xiaomimimo.com", "token-plan-cn.xiaomimimo.com" -> {
                        // 小米 MiMo
                        // https://mimo.mi.com/docs/zh-CN/api/chat/openai-api
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                    }

                    "api.moonshot.cn" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                            // K2.6 的 thinking.keep 默认为 null（忽略历史思考），思考开启时
                            // 需显式传 "all" 才是保留式思考；文档推荐与 enabled 搭配（#1586）
                            if (level.isEnabled && ModelRegistry.KIMI_K2_6.match(params.model.modelId)) {
                                put("keep", "all")
                            }
                        })
                    }

                    "api.deepseek.com" -> {
                        put("thinking", buildJsonObject {
                            put("type", if (!level.isEnabled) "disabled" else "enabled")
                        })
                        if (level.isEnabled && level != ReasoningLevel.AUTO) {
                            val effort = when (level) {
                                ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                                ReasoningLevel.MAX -> "max"
                                else -> level.effort
                            }
                            put("reasoning_effort", effort)
                        }
                    }

                    "integrate.api.nvidia.com" -> {
                        if ("deepseek-v4" in params.model.modelId.lowercase()) {
                            if (level != ReasoningLevel.AUTO) {
                                val effort = when (level) {
                                    ReasoningLevel.XHIGH, ReasoningLevel.MAX -> "max"
                                    ReasoningLevel.OFF -> "none"
                                    else -> "high"
                                }
                                put("reasoning_effort", effort)
                            }
                        } else {
                            if (level != ReasoningLevel.AUTO) {
                                put("reasoning_effort", if (level.effort == "none") "low" else level.effort)
                            }
                        }
                    }

                    "opencode.ai" -> {
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }

                    // v297：这里**不放商汤分支**。上一版（v296）在本应发 reasoning_effort 的位置
                    // 改发了思考开关字段，而商汤参数表里没有那个字段（对外表是拒收不是忽略），
                    // 方向是错的；用户真机实测 kimi-k3 的 MAX 档比 high 思考更久，说明它认更高档位，
                    // 所以也不许把档位往 high 钳。商汤一律走下面 else 兜底（与 v295 及以前一字不差）。
                    // 空回的真正止血点在上面的 max_tokens 兜底（只给 deepseek 兜输出配额）。

                    else -> {
                        if (level != ReasoningLevel.AUTO) {
                            put("reasoning_effort", level.effort)
                        }
                    }
                }
            }

            if (params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put(
                                    "parameters",
                                    json.encodeToJsonElement(
                                        tool.parameters()
                                            ?: InputSchema.Obj(properties = JsonObject(emptyMap()))
                                    )
                                )
                            })
                        })
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
    }

    private fun isModelAllowTemperature(model: Model): Boolean {
        val isMoonshotRestricted = ModelRegistry.KIMI_K2_5.match(model.modelId) ||
            ModelRegistry.KIMI_K2_6.match(model.modelId) ||
            ModelRegistry.KIMI_K3.match(model.modelId) ||
            ModelRegistry.KIMI_K3_ALIAS.match(model.modelId)
        return !ModelRegistry.OPENAI_O_MODELS.match(model.modelId) &&
            !ModelRegistry.GPT_5.match(model.modelId) &&
            !isMoonshotRestricted
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        includeHistoryReasoning: Boolean = true,
        reasoningReplayFormat: ReasoningReplayFormat = ReasoningReplayFormat.REASONING_CONTENT,
        supportInputModalities: List<Modality> = listOf(Modality.TEXT, Modality.IMAGE),
        alwaysIncludeReasoning: Boolean = false,
    ) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() }

        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(
                    message = message,
                    includeReasoning = includeHistoryReasoning,
                    reasoningReplayFormat = reasoningReplayFormat,
                    supportInputModalities = supportInputModalities,
                    alwaysIncludeReasoning = alwaysIncludeReasoning,
                )
            } else {
                addNonAssistantMessage(message)
            }
        }
    }

    private fun JsonArrayBuilder.addAssistantMessages(
        message: UIMessage,
        includeReasoning: Boolean,
        reasoningReplayFormat: ReasoningReplayFormat,
        supportInputModalities: List<Modality>,
        alwaysIncludeReasoning: Boolean = false,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()
        var reasoningPart: UIMessagePart.Reasoning? = null

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    // 从当前 group 中提取 reasoning（保持顺序）
                    if (includeReasoning) {
                        group.parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.let {
                            reasoningPart = it
                        }
                    }
                    group.parts
                        .filter { it is UIMessagePart.Text || it is UIMessagePart.Image }
                        .forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 输出 assistant 消息（包含累积的内容 + tool_calls）
                    buildAssistantMessageJson(
                        contentParts = contentBuffer,
                        tools = group.tools,
                        reasoningPart = reasoningPart,
                        reasoningReplayFormat = reasoningReplayFormat,
                        alwaysIncludeReasoning = alwaysIncludeReasoning,
                    )?.let { assistantMessage ->
                        add(assistantMessage)
                    }
                    contentBuffer.clear()
                    reasoningPart = null // 清空，下一个 group 可能有新的 reasoning

                    // 紧跟 tool 结果消息
                    // v306 合并上游 2.5.3：官方删掉了这里的 name 字段 ——
                    // 部分 OpenAI 兼容网关拒收 tool 结果消息里的 name（官方新增测试
                    // ChatCompletionsRequestMessageTest 钉着「Tool results must omit
                    // unsupported name field」）。tool_calls 里 function.name 保留不动。
                    group.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", tool.toolCallId)
                            put("content", tool.toToolResultContent(supportInputModalities))
                        })
                    }
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty() || reasoningPart != null) {
            buildAssistantMessageJson(
                contentParts = contentBuffer,
                tools = emptyList(),
                reasoningPart = reasoningPart,
                reasoningReplayFormat = reasoningReplayFormat,
                alwaysIncludeReasoning = alwaysIncludeReasoning,
            )?.let { assistantMessage ->
                add(assistantMessage)
            }
        }
    }

    private fun buildAssistantMessageJson(
        contentParts: List<UIMessagePart>,
        tools: List<UIMessagePart.Tool>,
        reasoningPart: UIMessagePart.Reasoning?,
        reasoningReplayFormat: ReasoningReplayFormat,
        alwaysIncludeReasoning: Boolean = false,
    ): JsonObject? {
        val hasUsableContent = contentParts.any { part ->
            when (part) {
                is UIMessagePart.Text -> part.text.isNotBlank()
                is UIMessagePart.Image -> part.url.isNotBlank()
                else -> false
            }
        }
        val reasoningDetails = if (reasoningReplayFormat == ReasoningReplayFormat.OPENROUTER_DETAILS) {
            reasoningPart?.metadataAs<OpenRouterReasoningMetadata>()?.reasoningDetails
        } else {
            null
        }
        val hasReasoning = !reasoningPart?.reasoning.isNullOrBlank() || !reasoningDetails.isNullOrEmpty()
        if (!hasUsableContent && !hasReasoning && tools.isEmpty()) {
            return null
        }

        return buildJsonObject {
            put("role", "assistant")

            // Mistral 不接受 reasoning_content 字段，思考内容要作为 content 里的 thinking 块回传
            // https://docs.mistral.ai/capabilities/reasoning
            // v1034：我们的 DeepSeek 空串补字段（alwaysIncludeReasoning）在这档下必须闭嘴，见下面两处判断
            val mistralThinking = if (hasReasoning &&
                reasoningReplayFormat == ReasoningReplayFormat.MISTRAL_THINKING_CHUNK) {
                reasoningPart?.reasoning.orEmpty()
            } else {
                null
            }

            // reasoning_content
            if (hasReasoning && mistralThinking == null) {
                if (!reasoningDetails.isNullOrEmpty()) {
                    put("reasoning_details", reasoningDetails)
                } else {
                    put("reasoning_content", reasoningPart?.reasoning.orEmpty())
                }
            } else if (alwaysIncludeReasoning && mistralThinking == null) {
                // v1010：DeepSeek 带 tools 时字段必须存在，**空串就能过校验**（社区多方实测）。
                // 不补就会让整条会话从此每句都 400，且无法自愈。
                // v1034：Mistral 那档不能补，它压根不认这个字段（加了反而 400）。
                put("reasoning_content", "")
            }

            // content
            if (mistralThinking == null && contentParts.isEmpty()) {
                put("content", "")
            } else if (mistralThinking == null && contentParts.size == 1 && contentParts[0] is UIMessagePart.Text) {
                put("content", (contentParts[0] as UIMessagePart.Text).text)
            } else {
                putJsonArray("content") {
                    if (mistralThinking != null) {
                        add(buildJsonObject {
                            put("type", "thinking")
                            putJsonArray("thinking") {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", mistralThinking)
                                })
                            }
                        })
                    }
                    contentParts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        it.printStackTrace()
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }

            // tool_calls
            if (tools.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    tools.forEach { tool ->
                        add(buildJsonObject {
                            put("id", tool.toolCallId)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.toolName)
                                // 使用 inputAsJson() 归一化，避免流式中断导致的残缺 JSON 被发送
                                put("arguments", tool.inputAsJson().toString())
                            })
                        })
                    }
                })
            }
        }
    }

    private fun JsonArrayBuilder.addNonAssistantMessage(message: UIMessage) {
        add(buildJsonObject {
            put("role", JsonPrimitive(message.role.name.lowercase()))

            if (message.parts.isOnlyTextPart()) {
                put("content", message.parts.filterIsInstance<UIMessagePart.Text>().first().text)
            } else {
                putJsonArray("content") {
                    message.parts.forEach { part ->
                        when (part) {
                            is UIMessagePart.Text -> {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }

                            is UIMessagePart.Image -> {
                                add(buildJsonObject {
                                    part.encodeBase64().onSuccess { encodedImage ->
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", encodedImage.base64)
                                        })
                                    }.onFailure {
                                        it.printStackTrace()
                                        put("type", "text")
                                        put("text", "")
                                    }
                                })
                            }

                            else -> {}
                        }
                    }
                }
            }
        })
    }

    private fun UIMessagePart.Tool.toToolResultContent(supportInputModalities: List<Modality>): JsonElement {
        // 只考虑文字和图片;只有模型支持图片输入时,图片才作为多模态内容回传,否则以文本占位,避免发给不支持的模型报错
        val supportsImageInput = Modality.IMAGE in supportInputModalities
        val hasImageToSend = output.any { it is UIMessagePart.Image && supportsImageInput }
        return if (!hasImageToSend) {
            JsonPrimitive(output.mapNotNull { part ->
                when (part) {
                    is UIMessagePart.Text -> part.text
                    is UIMessagePart.Image -> "[Image output omitted: current model does not support image input]"
                    else -> null
                }
            }.joinToString("\n"))
        } else {
            buildJsonArray {
                output.forEach { part ->
                    when (part) {
                        is UIMessagePart.Text -> {
                            if (part.text.isNotBlank()) {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", part.text)
                                })
                            }
                        }

                        is UIMessagePart.Image -> {
                            add(buildJsonObject {
                                part.encodeBase64().onSuccess { encodedImage ->
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject {
                                        put("url", encodedImage.base64)
                                    })
                                }.onFailure {
                                    Log.w(TAG, "encode tool result image failed: ${part.url}", it)
                                    put("type", "text")
                                    put("text", "Error: Failed to encode image to base64")
                                }
                            })
                        }

                        else -> {}
                    }
                }
            }
        }
    }

    private fun parseMessage(jsonObject: JsonObject): UIMessage {
        val role = MessageRole.fromValueOrNull(jsonObject["role"]?.jsonPrimitiveOrNull?.contentOrNull)
            ?: MessageRole.ASSISTANT

        // 也许支持其他模态的输出content?
        // v1034 合并官方 3.2.0：Mistral 的 content 块列表改由官方 parseChatCompletionsContent 统一解析
        // （它会遍历**所有**块，我们原先只看第 0 个块，收尾帧会漏）。此处保留我们 v2xx 的意图注释：
        // {"delta":{"content":[{"type":"thinking","thinking":[{"type":"text","text":"好的"}]}]}}
        val parsedContent = parseChatCompletionsContent(jsonObject["content"])
        val content = parsedContent.text
        val reasoning = jsonObject["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: jsonObject["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
            ?: parsedContent.reasoning
        val reasoningMetadata = jsonObject["reasoning_details"]?.jsonArrayOrNull?.let {
            OpenRouterReasoningMetadata(reasoningDetails = it).toMetadata()
        }
        val toolCalls = jsonObject["tool_calls"] as? JsonArray ?: JsonArray(emptyList())
        val images = jsonObject["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty() || reasoningMetadata != null) {
                    add(
                        UIMessagePart.Reasoning(
                            reasoning = reasoning.orEmpty(),
                            createdAt = Clock.System.now(),
                            finishedAt = null,
                            metadata = reasoningMetadata,
                        )
                    )
                }
                toolCalls.forEach { toolCalls ->
                    val type = toolCalls.jsonObject["type"]?.jsonPrimitive?.contentOrNull
                    if (!type.isNullOrEmpty() && type != "function") error("tool call type not supported: $type")
                    val toolCallId = toolCalls.jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    val toolName =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                    val arguments =
                        toolCalls.jsonObject["function"]?.jsonObject?.get("arguments")?.jsonPrimitive?.contentOrNull
                    add(
                        UIMessagePart.Tool(
                            toolCallId = toolCallId ?: "",
                            toolName = toolName ?: "",
                            input = arguments ?: "",
                            output = emptyList()
                        )
                    )
                }
                if (content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    val type = imageObject["type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (type != "image_url") return@forEach
                    val url =
                        imageObject["image_url"]?.jsonObjectOrNull?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: return@forEach
                    require(url.startsWith("data:image")) { "Only data uri is supported" }
                    add(UIMessagePart.Image(url))
                }
            },
            annotations = parseAnnotations(
                jsonArray = jsonObject["annotations"]?.jsonArrayOrNull ?: JsonArray(
                    emptyList()
                )
            ),
        )
    }

    private fun parseAnnotations(jsonArray: JsonArray): List<UIMessageAnnotation> {
        return jsonArray.map { element ->
            val type =
                element.jsonObject["type"]?.jsonPrimitive?.contentOrNull ?: error("type is null")
            when (type) {
                "url_citation" -> {
                    UIMessageAnnotation.UrlCitation(
                        title =
                        element.jsonObject["url_citation"]?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                            ?: "",
                        url = element.jsonObject["url_citation"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
                            ?: "",
                    )
                }

                else -> error("unknown annotation type: $type")
            }
        }
    }

    private fun parseTokenUsage(jsonObject: JsonObject?): TokenUsage? {
        if (jsonObject == null) return null
        return TokenUsage(
            promptTokens = jsonObject["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = jsonObject["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = jsonObject["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            // 各 provider 汇报缓存命中的字段形状不统一，按方言兜底解析（#1576）：
            // OpenAI 嵌套 -> Moonshot 顶层 cached_tokens -> DeepSeek prompt_cache_hit_tokens
            cachedTokens =
            jsonObject["prompt_tokens_details"]?.jsonObjectOrNull?.get("cached_tokens")?.jsonPrimitive?.intOrNull
                ?: jsonObject["cached_tokens"]?.jsonPrimitive?.intOrNull
                ?: jsonObject["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
                ?: 0,
            // v297：思考 token 单列。服务商已把它算进 completion_tokens（OpenAI 官方口径：
            // reasoning tokens 计入 output 并按输出计费），这里只作展示，不再相加。
            reasoningTokens = jsonObject["completion_tokens_details"]?.jsonObjectOrNull
                ?.get("reasoning_tokens")?.jsonPrimitive?.intOrNull ?: 0
        )
    }

    private fun List<UIMessagePart>.isOnlyTextPart(): Boolean {
        val gonnaSend = filter { it is UIMessagePart.Text || it is UIMessagePart.Image }.size
        val texts = filter { it is UIMessagePart.Text }.size
        return gonnaSend == texts && texts == 1
    }
}

/** 历史 assistant 消息里的思考内容按什么格式回传给接口 */
internal enum class ReasoningReplayFormat {
    /** 通用的 reasoning_content 字段 */
    REASONING_CONTENT,

    /** OpenRouter 的 reasoning_details（没有时退回 reasoning_content） */
    OPENROUTER_DETAILS,

    /** Mistral 的 content thinking 块 */
    MISTRAL_THINKING_CHUNK,
}

/**
 * v1010：DeepSeek 系在**带 tools** 的请求里，要求历史每条 assistant 都带回 reasoning_content。
 *
 * 判据刻意放宽（不看模型有没有标推理能力、不看用户选的档位）：
 * ① DeepSeek V4 的思考模式**默认就是开的**，中转站还常常不透传 `thinking` 参数，
 *    按档位判会漏；② 多带一个空串字段对不思考的情况无害（官方文档：不带 tools 时该字段被忽略）。
 * 其它模型一律不受影响。
 */
internal fun requiresReasoningContentReplay(modelId: String, hasTools: Boolean): Boolean =
    hasTools && modelId.contains("deepseek", ignoreCase = true)
