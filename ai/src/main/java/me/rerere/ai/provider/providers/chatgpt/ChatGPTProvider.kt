package me.rerere.ai.provider.providers.chatgpt

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.UsageWindow
import me.rerere.ai.provider.providers.configureAccountAuth
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseProviderCapabilities
import me.rerere.ai.provider.providers.openai.ResponsesEndpoint
import me.rerere.ai.provider.providers.withAccountAuthenticator
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.fetchBody
import me.rerere.ai.util.json
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.http.stringOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Instant

// 参照 openai/codex（codex-rs/model-provider-info、codex-rs/login）
internal const val CODEX_BASE_URL = "https://chatgpt.com/backend-api/codex"
private const val CODEX_ORIGINATOR = "codex_cli_rs"

// 订阅用量，参照 codex-rs/backend-client 的 rate_limit_status_url
private const val CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"

// 模型列表按客户端版本过滤，太旧会拿不到新模型
// v1039：对齐 Codex CLI 0.170.0；仅影响模型目录，GPT-6.2 的目录最低版本为 0.166.0。
private const val CODEX_CLIENT_VERSION = "0.170.0"

/**
 * Codex 后端对请求体的要求，Codex CLI 也是这样发的：
 *
 * - system 提示以 developer 消息放在 `input` 开头，不使用 `instructions` 字段
 * - 不接受 `max_output_tokens`、`temperature`、`top_p`
 * - `store` 必须为 false，多轮推理要靠加密的推理内容接上
 */
internal val CODEX_CAPABILITIES = ResponseProviderCapabilities(
    systemMessageRole = "developer",
    supportsSamplingParams = false,
    alwaysIncludeEncryptedContent = true,
)

/**
 * ChatGPT 账号登录后走 Codex 后端。协议是 Responses API，但和 api.openai.com 有几处不同：
 *
 * - 只支持流式；[generateText] 用流式结果拼出完整消息
 * - 请求体的差异见 [CODEX_CAPABILITIES]
 * - 鉴权除了 Bearer token，还要带 `ChatGPT-Account-ID` 和 `originator`
 */
class ChatGPTProvider(
    client: OkHttpClient,
    private val credentials: AccountCredentialProvider,
) : Provider<ProviderSetting.ChatGPT> {
    private val client = client.withAccountAuthenticator(credentials)

    // v1044：Codex 的 Basis Points 路由在这里注入，官方 ChatGPT/Codex 默认值完全不变。
    // 必须是属性而不是构造参数：构造函数要保住 (client, credentials) 这个两参形状。
    // 尾随 lambda 永远绑到「最后一个参数」，一旦参数顺序里 credentials 后面还跟着别的，
    // 旧写法 ChatGPTProvider(client) { _, _ -> credential } 就会把 lambda 当成 Boolean 参数，
    // 整个 ai 模块的单元测试直接编译失败。
    // 默认值逐条等于改动前的行为；请在发起第一个请求之前设好，请求途中不要改。
    var requestBodyRewriter: ((JsonObject) -> JsonObject)? = null
    var requestUrlRewriter: ((String) -> String)? = null
    var requestHeadersRewriter: (Request.Builder.(OAuthCredential) -> Unit)? = null
    var sessionHeaderEnabled: Boolean = true
    // v1045：仅 BPS 显式开启，普通账号通道保持原样。
    var preserveConfiguredAuthorization: Boolean = false

    // v1044：这里必须现取 requestBodyRewriter，不能在构造期把它固化进 lambda，
    // 否则「先建对象、再赋属性」的 BPS 通道会拿不到改写器，静默退回官方请求体。
    private val responseAPI = ResponseAPI(this.client, rewriteRequestBody = { requestBodyRewriter?.invoke(it) ?: it })

    override suspend fun listModels(providerSetting: ProviderSetting.ChatGPT): List<Model> {
        val request = Request.Builder()
            .url("$CODEX_BASE_URL/models?client_version=$CODEX_CLIENT_VERSION")
            .apply { configureAuth(providerSetting) }
            .get()
            .build()
        return parseCodexModels(client.fetchBody(request))
    }

    override suspend fun getQuota(providerSetting: ProviderSetting.ChatGPT): ProviderQuota {
        val request = Request.Builder()
            .url(CODEX_USAGE_URL)
            .apply { configureAuth(providerSetting) }
            .get()
            .build()
        return parseCodexUsage(client.fetchBody(request))
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = responseAPI.streamText(
        endpoint = ResponsesEndpoint(
            url = requestUrlRewriter?.invoke("$CODEX_BASE_URL/responses") ?: "$CODEX_BASE_URL/responses",
            capabilities = CODEX_CAPABILITIES,
            configureRequest = {
                configureAuth(providerSetting, params.customHeaders, requestHeadersRewriter ?: defaultHeaders)
                if (sessionHeaderEnabled) params.sessionId?.let { header("session-id", it) }
            },
            preserveConfiguredAuthorization = preserveConfiguredAuthorization,
        ),
        messages = messages,
        params = params,
    )

    override suspend fun generateText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        var result = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = params.model.id))
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect { chunk ->
            if (chunk is StreamChunk.Finish) finish = chunk
            result = handler.handle(result, chunk)
        }
        val message = result.last()
        return TextGenerationResult(
            id = finish?.responseId.orEmpty(),
            model = finish?.model ?: params.model.modelId,
            message = message,
            finishReason = finish?.finishReason,
            usage = message.usage,
        )
    }

    private suspend fun Request.Builder.configureAuth(
        setting: ProviderSetting.ChatGPT,
        customHeaders: List<CustomHeader> = emptyList(),
        extraHeaders: Request.Builder.(OAuthCredential) -> Unit = defaultHeaders,
    ) = configureAccountAuth(credentials, setting, customHeaders, extraHeaders)

    private companion object {
        // v1044：默认头与改动前一字不差；只有显式传入 requestHeadersRewriter 才会替换它。
        val defaultHeaders: Request.Builder.(OAuthCredential) -> Unit = { credential ->
            credential.accountId?.let { header("ChatGPT-Account-ID", it) }
            header("originator", CODEX_ORIGINATOR)
        }
    }
}

/** 解析 `GET /models` 的结果，只保留 Codex 选择器里可见的模型 */
internal fun parseCodexModels(body: String): List<Model> {
    val models = json.parseToJsonElement(body).jsonObject["models"]?.jsonArray.orEmpty()
        .map { it.jsonObject }
    val visible = models.filter { it.stringOrNull("visibility") == "list" }.ifEmpty { models }
    return visible.mapNotNull { model ->
        val slug = model.stringOrNull("slug") ?: return@mapNotNull null
        val inputModalities = model["input_modalities"]?.jsonArray
            ?.mapNotNull { modality ->
                when (modality.jsonPrimitiveOrNull?.contentOrNull) {
                    "text" -> Modality.TEXT
                    "image" -> Modality.IMAGE
                    else -> null
                }
            }
            ?.ifEmpty { null }
            ?: listOf(Modality.TEXT, Modality.IMAGE)
        val reasoning = model["supported_reasoning_levels"]?.jsonArray?.isNotEmpty() == true
        Model(
            modelId = slug,
            displayName = model.stringOrNull("display_name") ?: slug,
            inputModalities = inputModalities,
            abilities = if (reasoning) listOf(ModelAbility.TOOL, ModelAbility.REASONING) else listOf(ModelAbility.TOOL),
            contextLength = model["context_window"]?.jsonPrimitiveOrNull?.intOrNull ?: Model().contextLength,
        )
    }
}

/** 解析 `GET /wham/usage`，取 `rate_limit` 下的两个窗口（通常是 5 小时和一周） */
internal fun parseCodexUsage(body: String): ProviderQuota.UsageLimits {
    val rateLimit = json.parseToJsonElement(body).jsonObject["rate_limit"] as? JsonObject
    val windows = listOf("primary_window", "secondary_window").mapNotNull { key ->
        val window = rateLimit?.get(key) as? JsonObject ?: return@mapNotNull null
        val usedPercent = window["used_percent"]?.jsonPrimitiveOrNull?.doubleOrNull ?: return@mapNotNull null
        val seconds = window["limit_window_seconds"]?.jsonPrimitiveOrNull?.longOrNull
        val resetAt = window["reset_at"]?.jsonPrimitiveOrNull?.longOrNull
        UsageWindow(
            usedPercent = usedPercent,
            windowMinutes = seconds?.takeIf { it > 0 }?.let { ((it + 59) / 60).toInt() },
            resetsAt = resetAt?.takeIf { it > 0 }?.let { Instant.fromEpochSeconds(it) },
        )
    }
    return ProviderQuota.UsageLimits(
        windows = windows,
        limitReached = rateLimit?.get("limit_reached")?.jsonPrimitiveOrNull?.booleanOrNull == true,
    )
}
