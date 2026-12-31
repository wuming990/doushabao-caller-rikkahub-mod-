package me.rerere.ai.provider.providers.chatgpt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.provider.CodexChildInterrupted
import me.rerere.ai.provider.CodexChildUnauthorized
import me.rerere.ai.provider.providers.openai.CodexTurnStateDeliveryUnknown
import me.rerere.ai.provider.CodexRequestCredentialSource
import me.rerere.ai.provider.CodexWireStep
import me.rerere.ai.provider.hasCodexChildOutput
import me.rerere.ai.provider.providers.configureCodexAgentAuth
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
import me.rerere.ai.provider.providers.openai.CodexTurnStateOrigin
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
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import kotlin.time.Instant

// 参照 openai/codex（codex-rs/model-provider-info、codex-rs/login）
internal const val CODEX_BASE_URL = "https://chatgpt.com/backend-api/codex"
private const val CODEX_ORIGINATOR = "codex_cli_rs"

// 订阅用量，参照 codex-rs/backend-client 的 rate_limit_status_url
private const val CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"

// 模型列表按客户端版本过滤，太旧会拿不到新模型
// v1039：对齐 Codex CLI 0.170.0；仅影响模型目录，GPT-6.2 的目录最低版本为 0.166.0。
// v1060：目录对齐 Codex CLI 0.177.3，支持请求 GPT-6.3 Astra 的账号清单；不预置模型。
private const val CODEX_CLIENT_VERSION = "0.177.3"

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
 * v1059: for a routed child request, run its existing pre-header observer just before the last
 * interceptor hands the request to the transport. Header-change decisions stay in the interceptor;
 * an OkHttp event callback neither throws nor tries to cancel a request that may be writing.
 * All other events keep their original time and delegate. A Call has sequential network exchanges.
 */
private class CodexPreHeaderObserver(private val delegate: EventListener) : EventListener() {
    private var startForwarded = false

    fun beforeHandoff(call: Call) {
        delegate.requestHeadersStart(call)
        startForwarded = true
    }

    fun clearHandoff() { startForwarded = false }

    override fun requestHeadersStart(call: Call) {
        if (!startForwarded) delegate.requestHeadersStart(call)
        clearHandoff()
    }

    override fun callStart(call: Call) = delegate.callStart(call)
    override fun dispatcherQueueStart(call: Call, dispatcher: Dispatcher) = delegate.dispatcherQueueStart(call, dispatcher)
    override fun dispatcherQueueEnd(call: Call, dispatcher: Dispatcher) = delegate.dispatcherQueueEnd(call, dispatcher)
    override fun proxySelectStart(call: Call, url: HttpUrl) = delegate.proxySelectStart(call, url)
    override fun proxySelectEnd(call: Call, url: HttpUrl, proxies: List<Proxy>) = delegate.proxySelectEnd(call, url, proxies)
    override fun dnsStart(call: Call, domainName: String) = delegate.dnsStart(call, domainName)
    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) = delegate.dnsEnd(call, domainName, inetAddressList)
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) = delegate.connectStart(call, inetSocketAddress, proxy)
    override fun secureConnectStart(call: Call) = delegate.secureConnectStart(call)
    override fun secureConnectEnd(call: Call, handshake: Handshake?) = delegate.secureConnectEnd(call, handshake)
    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
        delegate.connectEnd(call, inetSocketAddress, proxy, protocol)
    override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) =
        delegate.connectFailed(call, inetSocketAddress, proxy, protocol, ioe)
    override fun connectionAcquired(call: Call, connection: Connection) = delegate.connectionAcquired(call, connection)
    override fun connectionReleased(call: Call, connection: Connection) = delegate.connectionReleased(call, connection)
    override fun requestHeadersEnd(call: Call, request: Request) = delegate.requestHeadersEnd(call, request)
    override fun requestBodyStart(call: Call) = delegate.requestBodyStart(call)
    override fun requestBodyEnd(call: Call, byteCount: Long) = delegate.requestBodyEnd(call, byteCount)
    override fun requestFailed(call: Call, ioe: IOException) = delegate.requestFailed(call, ioe)
    override fun responseHeadersStart(call: Call) = delegate.responseHeadersStart(call)
    override fun responseHeadersEnd(call: Call, response: Response) = delegate.responseHeadersEnd(call, response)
    override fun responseBodyStart(call: Call) = delegate.responseBodyStart(call)
    override fun responseBodyEnd(call: Call, byteCount: Long) = delegate.responseBodyEnd(call, byteCount)
    override fun responseFailed(call: Call, ioe: IOException) = delegate.responseFailed(call, ioe)
    override fun callEnd(call: Call) = delegate.callEnd(call)
    override fun callFailed(call: Call, ioe: IOException) = delegate.callFailed(call, ioe)
    override fun canceled(call: Call) = delegate.canceled(call)
    override fun satisfactionFailure(call: Call, response: Response) = delegate.satisfactionFailure(call, response)
    override fun cacheHit(call: Call, response: Response) = delegate.cacheHit(call, response)
    override fun cacheMiss(call: Call) = delegate.cacheMiss(call)
    override fun cacheConditionalHit(call: Call, cachedResponse: Response) = delegate.cacheConditionalHit(call, cachedResponse)
    override fun retryDecision(call: Call, exception: IOException, retry: Boolean) = delegate.retryDecision(call, exception, retry)
    override fun followUpDecision(call: Call, response: Response, nextRequest: Request?) = delegate.followUpDecision(call, response, nextRequest)
}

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
    private val client = client.withAccountAuthenticator(credentials).let { authed ->
        val baseEventListenerFactory = authed.eventListenerFactory
        authed.newBuilder()
            // v1059: compose per-call header-commit boundaries ONLY for scoped Codex child requests carrying CodexTurnStateOrigin;
            // ordinary/main-chat requests receive the caller's original EventListener unchanged.
            .eventListenerFactory { call ->
                val delegate = baseEventListenerFactory.create(call)
                val request = call.request()
                if (delegate === EventListener.NONE || request.tag(CodexTurnStateOrigin::class.java) == null ||
                    request.header(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER) == null
                ) delegate else CodexPreHeaderObserver(delegate)
            }
            // v1059: only scoped Codex child requests carry CodexTurnStateOrigin; if OkHttp follows a redirect
            // off the authenticated Codex endpoint (or auth/method/segment/login changed before bytes hit the wire),
            // strip x-codex-turn-state before sending. Do not cancel a potentially sent POST and then replay it.
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val call = chain.call()
                val origin = call.request().tag(CodexTurnStateOrigin::class.java)
                    ?: return@addNetworkInterceptor chain.proceed(request)
                val observer = chain.eventListener as? CodexPreHeaderObserver
                val unsubscribe = origin.watchOwnerRetirement()
                try {
                    if (call.isCanceled()) throw InterruptedIOException("Canceled")
                    observer?.beforeHandoff(call)
                    if (call.isCanceled()) throw InterruptedIOException("Canceled")
                    chain.proceed(origin.prepareForHandoff(request))
                } finally {
                    observer?.clearHandoff()
                    unsubscribe()
                }
            }
            .build()
    }

    // v1044：Codex 的 Basis Points 路由在这里注入，官方 ChatGPT/Codex 默认值完全不变。
    // 必须是属性而不是构造参数：构造函数要保住 (client, credentials) 这个两参形状。
    // 尾随 lambda 永远绑到「最后一个参数」，一旦参数顺序里 credentials 后面还跟着别的，
    // 旧写法 ChatGPTProvider(client) { _, _ -> credential } 就会把 lambda 当成 Boolean 参数，
    // 整个 ai 模块的单元测试直接编译失败。
    // 默认值逐条等于改动前的行为；请在发起第一个请求之前设好，请求途中不要改。
    var requestBodyRewriter: ((JsonObject) -> JsonObject)? = null
    var requestUrlRewriter: ((String) -> String)? = null
    var requestHeadersRewriter: (Request.Builder.(OAuthCredential) -> Unit)? = null
    @Volatile var sessionHeaderEnabled: Boolean = true
    // Optional only for the app's Codex account pool. A new binding is made per physical request,
    // so an authentication retry cannot borrow a sibling's selected account.
    var agentCredentialsFor: ((me.rerere.ai.provider.CodexAgentCache) -> CodexRequestCredentialSource)? = null
    // v1045：仅 BPS 显式开启，普通账号通道保持原样。
    var preserveConfiguredAuthorization: Boolean = false
    // v1093: attached only to a request-local Codex delegate, never the shared ChatGPT provider.
    var codexTransport: me.rerere.ai.provider.providers.openai.CodexTransport? = null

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
    ): Flow<StreamChunk> {
        fun raw(source: CodexRequestCredentialSource?, credential: OAuthCredential?, step: CodexWireStep?): Flow<StreamChunk> =
            responseAPI.streamText(ResponsesEndpoint(
                url = requestUrlRewriter?.invoke("$CODEX_BASE_URL/responses") ?: "$CODEX_BASE_URL/responses",
                capabilities = CODEX_CAPABILITIES,
                configureRequest = {
                    if (source == null) configureAuth(providerSetting, params.customHeaders, requestHeadersRewriter ?: defaultHeaders)
                    else {
                        configureCodexAgentAuth(providerSetting, params.customHeaders, source, checkNotNull(credential), requestHeadersRewriter ?: defaultHeaders)
                        // v1059: clear any pre-filled turn-state on the scoped Codex child branch so only a trusted
                        // same-segment server token can be sent; ordinary/main-chat requests stay untouched.
                        removeHeader(me.rerere.ai.provider.CODEX_TURN_STATE_HEADER)
                    }
                    // v1099: carry the same protocol version used by model discovery on
                    // smart summaries only, including the WebSocket upgrade. User headers win.
                    if (params.codexInputTrace?.summary == true && source == null &&
                        providerSetting.customHeaders.none { it.name.equals("version", ignoreCase = true) } &&
                        params.customHeaders.none { it.name.equals("version", ignoreCase = true) }) {
                        header("version", CODEX_CLIENT_VERSION)
                    }
                    if (step?.useTurnState ?: sessionHeaderEnabled) {
                        params.sessionId?.let { header("session-id", it) }
                        params.agentCodexCache?.let { cache ->
                            header("thread-id", cache.threadId)
                        }
                    }
                },
                preserveConfiguredAuthorization = source != null || preserveConfiguredAuthorization,
            ).also { it.codexStep = step; it.codexTransport = codexTransport }, messages, params)

        val meter = params.agentCodexCache ?: return raw(null,null,null)
        val factory = agentCredentialsFor ?: return raw(null,null,null)
        return flow {
            // v1059: enforce cancellable single-flight order on a single CodexAgentCache so turn-state
            // segments and physical HTTP sends stay strictly aligned; sibling subagents use distinct meters.
            meter.requestGate.withLock {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val binding = factory(meter)
                val receipt = meter.prepareRequest() // 401 handshake is not a second billable model step.
                try {
                    var credential = binding.getCredential(providerSetting,null)
                    var produced = false
                    var retriedUnauthorized = false
                    emitAll(flow {
                        emitAll(raw(binding, credential, CodexWireStep(
                            binding.ownerKey,
                            receipt,
                            useTurnState = sessionHeaderEnabled,
                            turnStateOwner = binding.turnStateOwnerKey,
                            isTurnStateOwnerActive = binding::isTurnStateOwnerActive,
                            onTurnStateOwnerRetired = binding::onTurnStateOwnerRetired,
                        )))
                    }.onEach {
                        if (it.hasCodexChildOutput()) produced=true
                        if (it is StreamChunk.Finish && it.terminatedWithoutSentinel) throw java.io.IOException("Codex reply interrupted: missing end frame")
                    }.retryWhen { cause, _ ->
                        if (produced) return@retryWhen false
                        if (cause !is CodexChildUnauthorized || retriedUnauthorized) return@retryWhen false
                        retriedUnauthorized = true
                        // This coroutine, not an OkHttp network thread, now owns the one same-account refresh.
                        val fresh = try { binding.getCredential(providerSetting,credential.accessToken) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { return@retryWhen false }
                        if (fresh.accessToken == credential.accessToken) return@retryWhen false
                        credential = fresh; true
                    }.catch { error ->
                        if (error is CancellationException) throw error
                        // Preserve child-only no-replay errors so GenerationLoop does not classify them
                        // as a normal IOException and submit the same physical step again.
                        if (error is CodexChildInterrupted) throw error
                        val cause = when (error) {
                            is CodexChildUnauthorized -> error.original
                            else -> error
                        }
                        if (produced) throw CodexChildInterrupted(cause) else throw cause
                    })
                } finally {
                    binding.finish() // enqueue any last receipt; no I/O on reply delivery or cancellation
                }
            }
        }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        var result = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = params.model.id))
        var finish: StreamChunk.Finish? = null
        try {
            streamText(providerSetting, messages, params).collect { chunk ->
                if (chunk is StreamChunk.Finish) finish = chunk
                result = handler.handle(result, chunk)
            }
        } catch (e: CodexChildInterrupted) {
            val partial = result.last()
            throw CodexChildInterrupted(e.original, TextGenerationResult("", params.model.modelId, partial,
                finishReason="incomplete:transport", usage=handler.reportedUsage))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            params.codexInputTrace?.takeUnless { it.summary }?.let { trace ->
                trace.completedCalls = trace.completedWork(trace.reconcile(result.last().parts))
            }
            throw error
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
