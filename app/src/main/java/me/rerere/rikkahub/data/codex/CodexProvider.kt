package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import me.rerere.ai.provider.CodexAgentAccountPin
import me.rerere.rikkahub.data.ai.account.CacheAttempt
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody

/**
 * v1009：Codex 通道的请求构造整体改为复用官方新版的 ChatGPT 通道
 * （ai 模块的 [ChatGPTProvider]），这里只保留「账号池 + 用量/失效记账」这层壳。
 *
 * 为什么改：v274 那套是自己拼 Codex 请求（写死 `codex_cli_rs/0.144.5` 的 UA、
 * 自加 `OpenAI-Beta: responses=experimental`、用通用 Responses 能力集，
 * 没有 `session-id` 头）。2026-10 真机实测：登录成功、模型列表能拉到，
 * 但一发消息就被服务端拒绝，报
 * `401 We got your request, but your ChatGPT login did not make it to this service.`
 * —— 同一条票在 /models 能用、在 /responses 不能用，说明问题出在「发消息这次请求的形状」，
 * 不是账号本身。官方新版的三条通道（ChatGPT / Grok / Gemini）才是随上游维护的那一套，
 * 所以把 Codex 也改成走它，两边的地址、请求头、请求体一字不差。
 *
 * 保留不变：ProviderSetting.Codex 这个入口、CodexAccountRepository 里的登录账号与轮换、
 * 响应头里的额度记账、401 标失效。也就是说老用户升级后**不需要重新登录**。
 *
 * v1009 审查位抓到的三处（已修）：
 * 1. 官方通道把 `ReasoningLevel.MAX` 原样发成 `effort:"max"`，而 Codex 只认到 `xhigh`
 *    → 委托前统一降档（[codexSafeReasoningLevel]）；
 * 2. 只在「刷新后仍 401」（`priorResponse != null`）时才把账号标失效 —— 首次 401 是刷新握手，
 *    标了会把健康账号打出轮换池；
 * 3. 401 重试必须走 [CodexAccountRepository.refreshToken]（强制换票且不掺用量抓取），
 *    否则用量接口一失败就退回旧票，等于白重试。
 * v1051：上述第1条是历史兼容取舍，现已取消MAX降档；第2/3条账号握手规则保留。
 */
class CodexProvider(
    private val client: OkHttpClient,
    private val repository: CodexAccountRepository,
    @Suppress("unused") private val json: Json,
    private val scope: AppScope,
) : Provider<ProviderSetting.Codex> {
    private val credentials = CodexAccountCredentials(repository)
    private val traffic by lazy { CodexTrafficHub(client, repository, scope) }
    // A synchronous authentication challenge must not occupy a slot needed by a status read
    // that already holds the repository mutex. Keep one bounded dispatcher for this pool.
    private val cacheDispatcher by lazy { okhttp3.Dispatcher() }

    private val chatGpt: ChatGPTProvider by lazy {
        ChatGPTProvider(usageAwareClient(), credentials).apply {
            // v1093: also keep the selected credential on the first ordinary generation POST.
            preserveConfiguredAuthorization = true
            // v1058: login already supplied the correct bearer; the API-key roulette must not erase it.
            agentCredentialsFor = { cache -> CodexAgentRequestCredentials(repository, cache.accountPin, scope) }
        }
    }

    // v1044/v1045 曾增加的实验通道已按用户要求于 v1046 撤下。
    // 旧备份字段不再参与路由；目录与两条生成路径统一复用官方实现，账号池与记账不变。
    override suspend fun listModels(providerSetting: ProviderSetting.Codex): List<Model> {
        val preview = repository.cacheRoute.begin(preview = true)
            ?: return chatGpt.listModels(providerSetting.asChatGpt())
        return forAttempt(bindingFor(preview)).listModels(providerSetting.asChatGpt())
    }

    // v1062: an isolated credential binding per request, not a mutable switch on the shared client.
    // The ordinary path has no key roulette. Preserve the bearer paired with the selected account.
    private fun bindingFor(attempt: CacheAttempt) =
        CodexAgentRequestCredentials(repository, CodexAgentAccountPin(), scope, attempt)

    private fun forAttempt(binding: CodexAgentRequestCredentials): ChatGPTProvider {
        return ChatGPTProvider(usageAwareClient(binding), binding).apply {
            preserveConfiguredAuthorization = true
            agentCredentialsFor = { binding }
        }
    }

    // Each physical generation keeps its existing account selection and authenticator. No
    // changing flags on the singleton while other conversations are generating.
    private fun optimized(setting: ProviderSetting.Codex, params: TextGenerationParams,
                          binding: CodexAgentRequestCredentials?): ChatGPTProvider {
        val delegate = if (binding != null) forAttempt(binding) else {
            // One ordinary generation owns its login across a 401, not the round-robin cursor.
            ChatGPTProvider(usageAwareClient(), CodexGenerationLogin(repository)).apply {
                preserveConfiguredAuthorization = true
                requestUrlRewriter = chatGpt.requestUrlRewriter
                agentCredentialsFor = { CodexAgentRequestCredentials(repository, it.accountPin, scope) }
            }
        }
        if (setting.uploadCompression || setting.incrementalTransfer) {
            delegate.codexTransport = traffic.forRequest(setting, params, binding)
        }
        return delegate
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val route = repository.cacheRecovery.beginGeneration()
        val useTransport = providerSetting.uploadCompression || providerSetting.incrementalTransfer
        if (route == null) {
            if (!useTransport && params.agentCodexCache != null) return chatGpt.generateText(providerSetting.asChatGpt(), messages, params.codexSafe())
            return optimized(providerSetting, params, null).generateText(providerSetting.asChatGpt(), messages, params.codexSafe())
        }
        val binding = bindingFor(route)
        val result = try {
            val delegate = if (useTransport) optimized(providerSetting, params, binding) else forAttempt(binding)
            delegate.generateText(providerSetting.asChatGpt(), messages, params.codexSafe())
        } catch (failure: Exception) {
            binding.propagateGeneration(failure)
        }
        currentCoroutineContext().ensureActive()
        binding.settleGeneration(failed = result.message.truncatedWithoutSentinel || result.finishReason == "incomplete:transport")
        return result
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val route = repository.cacheRecovery.beginGeneration()
        val useTransport = providerSetting.uploadCompression || providerSetting.incrementalTransfer
        if (route == null) {
            if (!useTransport && params.agentCodexCache != null) emitAll(chatGpt.streamText(providerSetting.asChatGpt(), messages, params.codexSafe()))
            else emitAll(optimized(providerSetting, params, null).streamText(providerSetting.asChatGpt(), messages, params.codexSafe()))
        } else {
            val binding = bindingFor(route)
            var interrupted = false
            // Flow.catch excludes cancellations and errors thrown by the downstream UI/collector.
            emitAll(flow {
                val delegate = if (useTransport) optimized(providerSetting, params, binding) else forAttempt(binding)
                emitAll(delegate.streamText(providerSetting.asChatGpt(), messages, params.codexSafe()))
            }.onEach { if (it is StreamChunk.Finish) interrupted = it.terminatedWithoutSentinel }
                .catch { binding.propagateGeneration(it) })
            currentCoroutineContext().ensureActive()
            binding.settleGeneration(failed = interrupted)
        }
    }

    private suspend fun CodexAgentRequestCredentials.propagateGeneration(error: Throwable): Nothing {
        if (error is CancellationException || error !is Exception) throw error
        currentCoroutineContext().ensureActive()
        settleGeneration(failed = true)
        throw error
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported by the Codex provider")
    }

    /** v1051：原样保留用户档位；现代 Codex 已区分 max 与 xhigh，不再统一降档。 */
    private fun TextGenerationParams.codexSafe(): TextGenerationParams {
        val safe = codexSafeReasoningLevel(reasoningLevel)
        return if (safe == reasoningLevel) this else copy(reasoningLevel = safe)
    }

    /**
     * 官方 ChatGPT 通道不认 ProviderSetting.Codex，这里做一次等价映射：
     * id / 名称 / 模型列表 / 自定义请求头照搬，凭据不放在 setting 里（由 [credentials] 现取）。
     */
    private fun ProviderSetting.Codex.asChatGpt() = ProviderSetting.ChatGPT(
        id = id,
        enabled = enabled,
        name = name,
        models = models,
        customHeaders = customHeaders,
        builtIn = builtIn,
    )

    /**
     * 在官方通道的 client 上再包一层：记账（`x-codex-*` 响应头）、真正的失效判定，
     * 外加补一个缺失的 Content-Type，避免个别响应被 OkHttp 当成普通文本而不是 SSE。
     */
    private fun usageAwareClient(): OkHttpClient = usageAwareClient(null)

    private fun usageAwareClient(bound: CodexAgentRequestCredentials?): OkHttpClient = client.newBuilder()
        .apply {
            if (bound != null) {
                dispatcher(cacheDispatcher)
                // Only a call that entered HTTP execution counts, including resets before headers.
                // Building an invalid local request may already have acquired the login.
                interceptors().add(0, okhttp3.Interceptor { chain ->
                    val request = chain.request()
                    if (request.method == "POST" && request.url.pathSegments.lastOrNull() == "responses") {
                        bound.submittedGeneration()
                    }
                    chain.proceed(request)
                })
                // No follow-up to a different URL with this scoped chat or model-list login.
                followRedirects(false)
                followSslRedirects(false)
                addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val response = chain.proceed(request)
                    // The ordinary authenticator consumes a 401 before the outer interceptor
                    // returns. Capture just its quota against the original login before refresh.
                    if (response.code == 401 && !bound.refreshedForChallenge && request.method == "POST" &&
                        request.url.pathSegments.lastOrNull() == "responses" &&
                        request.tag(me.rerere.ai.provider.CodexRequestCredentialSource::class.java) == null
                    ) {
                        parseCodexUsage(response.headers)?.let { usage ->
                            bound.observe(request.header("Authorization")?.removePrefix("Bearer "),
                                request.header("ChatGPT-Account-ID"), 200, usage,
                                request.tag(CodexAccountRepository.HeaderArrival::class.java)?.sequence)
                        }
                    }
                    response
                }
            }
        }
        .addNetworkInterceptor(repository::stampCodexHeaderArrival)
        .addInterceptor { chain ->
            // v1052: outer interceptor sees the final authenticated response and its ACTUAL credential.
            val original=chain.request()
            val scoped = bound?.takeIf { original.method == "POST" && original.url.pathSegments.lastOrNull() == "responses" }
            val arrival=if (scoped != null || original.tag(me.rerere.ai.provider.CodexRequestCredentialSource::class.java) != null) CodexAccountRepository.HeaderArrival() else null
            val physical=if (arrival == null) original else original.newBuilder().tag(CodexAccountRepository.HeaderArrival::class.java,arrival).build()
            val response = chain.proceed(physical)
            val request = response.request
            // v1009：按 `ChatGPT-Account-ID` 找账号，比按 token 找稳 —— token 刷新后
            // 请求头里已经是新票，用旧票反查会找不到账号、额度条就不动了（自查发现的退化）。
            // v1052: a workspace can contain multiple users; never guess an owner from workspace alone.
            val accountId = request.header("ChatGPT-Account-ID")
            val token = request.header("Authorization")?.let {
                if (it.startsWith("Bearer ", ignoreCase = true)) it.substringAfter(' ').trim() else null
            }
            val account = token?.takeIf { it.isNotBlank() }?.let { credential ->
                repository.accounts.value.filter {
                    it.accessToken == credential && (accountId == null || it.chatgptAccountId == accountId)
                }.singleOrNull()
            }
            val child = request.tag(me.rerere.ai.provider.CodexRequestCredentialSource::class.java) as? CodexAgentRequestCredentials
            if (child != null) {
                // Only capture the physical request's return here. Do not wait for Room, the
                // credential pool or another HTTP request while a networking slot is occupied.
                child.observe(token, accountId, response.code, parseCodexUsage(response.headers), arrival?.sequence)
            } else if (scoped != null && request.method == "POST" && original.url == request.url) {
                // v1062: normal cache-mode requests can receive a full quota on a successful answer.
                // Enqueue it before returning headers; only the next selection waits for the write.
                val alreadyCaptured = response.code == 401 && !scoped.refreshedForChallenge && arrival?.sequence != null
                val quota = if (alreadyCaptured) null else parseCodexUsage(response.headers)
                scoped.observe(token, accountId, response.code, quota, arrival?.sequence, finalResponse = true)
            } else if (bound == null && account != null) {
                parseCodexUsage(response.headers)?.let { usage ->
                    scope.launch { repository.updateUsage(account.id, usage) }
                }
                // v1009：**只有「刷新之后仍然 401」才标失效**。
                // `priorResponse != null` 说明这是 OkHttp 的 authenticator 用新票重试后的第二次响应；
                // 首次 401（priorResponse == null）只是握手，在这一步标失效会把刚刷新成功的
                // 健康账号打出轮换池，下一条消息直接报「没有可用账号」。
                // 反过来，重试后还 401 说明这张票是真的不被接受 —— 该退休，换下一个号。
                val retriedUnauthorized = response.priorResponse != null &&
                    generateSequence(response.priorResponse) { it.priorResponse }.any { it.code == 401 }
                if (response.code == 401 && retriedUnauthorized) {
                    // This client serves both catalog GETs and model generation POST /responses.
                    // The original AND final operation must be generation; never infer it from
                    // error prose, a hostname, or a redirect from another operation.
                    val generation = original.method == "POST" && request.method == "POST" &&
                        original.url.pathSegments.lastOrNull() == "responses" && original.url.encodedPath == request.url.encodedPath
                    scope.launch {
                        if (generation && token != null) repository.markGenerationInvalid(account.id, token)
                        else repository.markInvalid(account.id, token)
                    }
                }
            }
            if (response.isSuccessful && response.header("Content-Type") == null) {
                val body = response.body
                response.newBuilder()
                    .header("Content-Type", "text/event-stream")
                    .body(
                        body.source().asResponseBody(
                            contentType = "text/event-stream".toMediaType(),
                            contentLength = body.contentLength(),
                        )
                    )
                    .build()
            } else {
                response
            }
        }
        .build()
}

// v1093: scoped to a single ordinary POST including the authenticator follow-up. Reuse
// the existing single-flight refresh for that login; never rotate a rejected model body.
private class CodexGenerationLogin(private val repository: CodexAccountRepository) : AccountCredentialProvider {
    @Volatile private var selected: CodexAccountRepository.IssuedAgentLogin? = null
    override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?): OAuthCredential {
        val issued = if (rejectedAccessToken == null) {
            repository.acquireOrdinaryLogin()
        } else {
            val first = checkNotNull(selected)
            check(first.account.accessToken == rejectedAccessToken && first.lifetime.active)
            repository.refreshOrdinaryLogin(first,rejectedAccessToken)
        }
        selected = issued
        val row = issued.account
        return OAuthCredential(row.accessToken,row.refreshToken,row.expiresAt,row.chatgptAccountId,row.email)
    }
}

/**
 * 把 Codex 账号池接到官方通道需要的 [AccountCredentialProvider] 上。
 *
 * - 平时：交给 [CodexAccountRepository.acquireAccount]，它自己会挑可用账号、快过期先刷新；
 * - 401 重试：按被拒的 token 找回账号，**强制换票**再试（官方通道的 authenticator 只重试一次）。
 */
private class CodexAccountCredentials(
    private val repository: CodexAccountRepository,
) : AccountCredentialProvider {
    override suspend fun getCredential(
        setting: ProviderSetting.Account,
        rejectedAccessToken: String?,
    ): OAuthCredential = withContext(Dispatchers.IO) {
        val account = if (rejectedAccessToken == null) {
            repository.acquireAccount()
        } else {
            val current = repository.accounts.value
                .firstOrNull { it.accessToken == rejectedAccessToken }
            if (current == null) {
                // 并发请求已经换过票了：直接用新的
                repository.acquireAccount()
            } else {
                try {
                    // 只换票、不抓用量：抓用量失败不该把「已经换到的新票」吞掉。
                    repository.refreshToken(current.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 换票失败（多为 refresh token 也废了，仓库已标 INVALID）：
                    // 把旧票交回去，让 401 的真实报错原样显示给用户。
                    current
                }
            }
        }
        OAuthCredential(
            accessToken = account.accessToken,
            refreshToken = account.refreshToken,
            expiresAt = account.expiresAt,
            accountId = account.chatgptAccountId,
            email = account.email,
        )
    }
}

/**
 * v1051：保留历史集中接线，但不再把 MAX 强制改成 XHIGH。
 * 官方已有原生 max；是否支持由用户选择的模型决定，拒绝时保留服务端真实错误，不静默降档。
 * 抽成纯函数是为了能真单测（接线在 [CodexProvider.codexSafe]）。
 */
internal fun codexSafeReasoningLevel(level: ReasoningLevel): ReasoningLevel =
    level
