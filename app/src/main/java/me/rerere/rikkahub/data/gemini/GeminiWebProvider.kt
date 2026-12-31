package me.rerere.rikkahub.data.gemini

import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.CookieJar
import okio.utf8Size
import okhttp3.logging.HttpLoggingInterceptor

/**
 * v323：Gemini 网页版（cookie 直连 gemini.google.com）。
 *
 * 协议**照抄 HanaokaYuzu/Gemini-API（3.4k★，2026-08 仍在维护）的 81 槽实现**，
 * 不是自己发明的格式：
 * - `f.req` = `[null, "<81 槽 inner json>"]`，prompt 放在 `inner[0]`；
 * - 模型选择走请求头 `x-goog-ext-525001261-jspb`，不在 body 里；
 * - 必须带 `at`（页面里的 SNlM0e），缺了带 cookie 会全部 400；
 * - 响应是 `)]}'` + “UTF-16 长度行 + JSON 行”，正文在 `payload[4][0][1][0]`。
 *
 * 注意：这是非公开接口。Google 随时可能改协议；封禁/限流风险由使用者承担。
 */
class GeminiWebProvider(
    private val client: OkHttpClient,
    private val json: Json,
    private val trustedImageRoots: List<File> = emptyList(),
    // v1044：备份导入带来的 data: HEIC/AVIF 需要先落盘才能复用转码管线；这里只给缓存目录。
    private val imageTempDir: File? = null,
) : Provider<ProviderSetting.GeminiWeb> {
    // v1043：图片上传不复用网页登录 Cookie，也不进入通用请求日志（日志拦截器会读取请求体）。
    private val uploadClient: OkHttpClient by lazy { geminiImageUploadClient(client) }

    // v1088: a slow video can take longer than the picture deadline; preserve I/O timeouts and cancellation.
    private val videoClient by lazy { uploadClient.newBuilder().callTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build() }
    private val videoUploads = GeminiVideoUploads()
    private val conversations = WebConversation()
    internal var accountBook: WebAccounts? = null
    private val attached = WebFileReferences()

    // v1047：仅模型设置页的两次已有请求不进入通用请求日志；保留代理、跳转和其他拦截器。
    // v1051：扩展到本通道全部带登录信息的请求；其他供应商仍使用原客户端。
    private val listClient by lazy {
        client.newBuilder().apply {
            interceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
            networkInterceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
        }
            .cookieJar(CookieJar.NO_COOKIES)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val sameOrigin = request.url.isHttps && request.url.host == "gemini.google.com" && request.url.port == 443
                // 正常跳转照常跟随，但不能把Gemini的host-only会话信息转发到其他origin。
                chain.proceed(if (sameOrigin) request else request.newBuilder()
                    .removeHeader("Cookie").removeHeader("Authorization").build())
            }
            .build()
    }

    companion object {
        private const val TAG = "GeminiWeb"
        private const val ORIGIN = "https://gemini.google.com"
        private const val APP_URL = "$ORIGIN/app"
        private const val STREAM_URL =
            "$ORIGIN/_/BardChatUi/data/assistant.lamda.BardFrontendService/StreamGenerate"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"
        private const val FALLBACK_BL = "boq_assistant-bard-web-server_20260525.09_p0"
        private const val MODEL_HEADER = "x-goog-ext-525001261-jspb"
        private const val UUID_HEADER = "x-goog-ext-525005358-jspb"
        // 与公开 Gemini-API 实现一致：页面没有返回动态 Push-ID 时的公开回退值。
        private const val DEFAULT_PUSH_ID = "feeds/mcudyrk2a4khkz"

        /** v1016：表单类型只留一处定义，别出现两个写法不一致的副本。 */
        private const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded;charset=utf-8"

        private const val STATUS_URL = "$ORIGIN/_/BardChatUi/data/batchexecute"
    }

    // v1020：每次按当前账号查询，不能缓存成全局固定名单，也不能把别的账号目录串进来。
    override suspend fun listModels(providerSetting: ProviderSetting.GeminiWeb): List<Model> =
        withContext(Dispatchers.IO) {
            accountBook?.checkAccess(providerSetting)
            val cookie = cookieOf(providerSetting)
            val home = GeminiListStep("打开首页时")
            val session = home.read { fetchSession(providerSetting, cookie, home) }
            val catalog = GeminiListStep("读取模型名单时", home.page)
            catalog.read { fetchCatalog(providerSetting, cookie, session, catalog) }.map { model ->
                // v1022: do not add ModelAbility.REASONING here. That flag is consumed by
                // other transports and could send reasoning fields to a providerOverwrite gateway.
                // The web thinking picker is enabled by the actual GeminiWeb provider type instead.
                Model(modelId = model.modelId, displayName = model.displayName, contextLength = 1_000_000)
            }
        }

    /**
     * v1050：登录窗口拿到的 Cookie 只能算“候选登录态”。真正写入设置前，先用这份候选
     * Cookie 请求一次 Gemini 首页；只确认首页与会话资料，不读取模型名单，也不发送聊天内容。
     */
    suspend fun verifyLoginHome(providerSetting: ProviderSetting.GeminiWeb): String? =
        withContext(Dispatchers.IO) {
            val cookie = cookieOf(providerSetting)
            val home = GeminiListStep("验证登录时")
            home.read { fetchSession(providerSetting, cookie, home, identify = true) }.email
        }

    override suspend fun generateText(
        providerSetting: ProviderSetting.GeminiWeb,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler(params.model)
        var reportedModel = params.model.modelId
        val incoming = if (messages is WebChatInput && messages.answerId == null) {
            WebChatInput(messages, messages.turn, collected.single().id)
        } else messages
        streamText(providerSetting, incoming, params).collect { chunk ->
            collected = handler.handle(collected, chunk)
            if (chunk is StreamChunk.Finish) reportedModel = chunk.model ?: reportedModel
        }
        return TextGenerationResult(
            id = "",
            model = reportedModel,
            message = collected.last(),
            finishReason = collected.last().finishReason,
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.GeminiWeb,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val turn=(messages as? WebChatInput)?.turn
        val chosen=turn?.nextLogin?.takeIf { it.id==providerSetting.id } ?: providerSetting
        val bound = turn?.boundLogin==true || messages.lastOrNull()?.getTools()?.any { it.webOrigin()!=null }==true ||
            messages.lastOrNull { it.role==MessageRole.USER && !it.isSynthetic }?.parts?.any { it is UIMessagePart.Video }==true
        if (bound && turn!=null) turn.boundLogin=true
        if (chosen.connectionProbe) accountBook?.checkAccess(chosen)
        val active=if (chosen.connectionProbe) chosen else accountBook?.route(chosen,bound) ?: chosen
        if (turn!=null && !active.sameBook(chosen)) turn.nextLogin=active
        if (active.connectionProbe || active.localLogins.isNotEmpty() || accountBook?.managed(active)==true) {
            check(sameWebLogin(active.mergeCustomHeaders(params.customHeaders),cookieOf(active))) {
                "自定义请求头与所选的 Gemini 网页版账号冲突，请先调整账号请求头"
            }
        }
        requestOnce(active,messages,params).catch { problem ->
            // Only a model usage-limit frame is sufficient. HTTP 429, temporary blocking,
            // homepage errors and quota-read failures are not proof of exhaustion.
            if (!active.connectionProbe && problem is GeminiWebProtocolProblem && problem.webCode==1037 &&
                sameWebLogin(active.mergeCustomHeaders(params.customHeaders),cookieOf(active))) {
                currentCoroutineContext().ensureActive()
                try {
                    val next=accountBook?.exhausted(active)
                    if (!bound && next!=null && turn!=null) turn.nextLogin=next
                } catch (cancel:CancellationException) {throw cancel} catch (_:Exception) { /* retain original error */ }
            }
            throw problem
        }.collect { emit(it) }
    }.deliverGeminiWebFailures()

    private fun requestOnce(providerSetting: ProviderSetting.GeminiWeb, messages: List<UIMessage>,
        params: TextGenerationParams): Flow<StreamChunk> = flow {
        (messages as? WebChatInput)?.turn?.checkAccepted()
        val cookie = cookieOf(providerSetting)
        // v1043：网页通道原来只把 Text parts 拼进 prompt，图片会在这里静默丢失。
        // 先上传本轮上下文中仍存在的图片，再把 Google 返回的引用放入 inner[0][3]。
        val session = fetchSession(providerSetting, cookie)
        val webModel = resolveGeminiWebModel(fetchCatalog(providerSetting, cookie, session), params.model.modelId)
        val merged = providerSetting.mergeCustomHeaders(params.customHeaders)
        val sameLogin = sameWebLogin(merged, cookie)
        val chat = messages as? WebChatInput
        val owner = params.sessionId?.takeIf { !it.isBlank() && chat != null && sameLogin }
            ?.let { webToolOrigin(providerSetting, it) }
        val toolOwner = owner?.takeIf { providerSetting.enableWebTools }
        val selectedWire = geminiWebThinkingWire(params.reasoningLevel, webModel.isArgonModel())
        val offer = if (toolOwner != null && params.tools.isNotEmpty()) WebToolOffer(params.tools, toolOwner) else null
        val lines = webLines(messages,toolOwner)
        val cacheKey = owner?.let {
            webFingerprint(listOf(it,params.model.id,webModel.modelId,webModel.number,webModel.capacity,
                webModel.capacityField,selectedWire,providerSetting.useNewWebRequest,
                providerSetting.enableWebTools,params.reasoningLevel,offer?.catalog,providerSetting.buildLabel,
                providerSetting.userAgent,merged.names().sorted().map { name ->
                    name to merged.values(name).map { value -> webFingerprint(value.toByteArray()) }
                }).joinToString("\u0000").toByteArray())
        }
        val step = conversations.begin(cacheKey,lines,trustedImageRoots,chat)
        val selected = step.input
        val media = uploadMedia(selected, providerSetting, sameLogin, chat, owner)
        val fullText = buildPrompt(selected, media)
        val largeCatalog = offer != null && step.metadata == null && offer.catalogLine.toByteArray().size >= WEB_TEXT_ATTACHMENT_BYTES / 2
        val instructions = offer?.describe(step.metadata != null || largeCatalog).orEmpty()
        val raw = if (chat != null) {
            (if (largeCatalog) "${offer?.catalogLine}\n\n$fullText" else fullText).toByteArray()
        } else null
        val asFile = raw != null && (largeCatalog || raw.size.toLong() + instructions.toByteArray().size >= WEB_TEXT_ATTACHMENT_BYTES ||
            (chat?.turn?.preferFile == true && raw.size > 16384))
        val upload = if (asFile) attachText(media,checkNotNull(raw),owner,checkNotNull(chat)) else media
        val main = if (asFile) webAttachmentPrompt(selected.lastOrNull()?.takeIf {
            it.message.role == MessageRole.USER && !it.message.isSynthetic }?.text) else fullText
        val prompt = if (instructions.isEmpty()) main else "$main\n\n$instructions"

        val requestUuid = UUID.randomUUID().toString()
        // v1022: actually send the selected tier; previously every request was hardcoded to low=1.
        val thinkingWire = selectedWire
        val fReq = buildFReq(
            prompt, webModel, requestUuid, thinkingWire, upload.references,
            useNewWebRequest = providerSetting.useNewWebRequest,
            metadata = step.metadata,
        )

        val body = buildString {
            append("at=").append(java.net.URLEncoder.encode(session.at, "UTF-8"))
            append("&f.req=").append(java.net.URLEncoder.encode(fReq, "UTF-8"))
        }

        val url = buildString {
            append(STREAM_URL)
            append("?hl=zh-CN&_reqid=").append((100000..999999).random()).append("&rt=c")
            append("&bl=").append(java.net.URLEncoder.encode(session.buildLabel, "UTF-8"))
            if (session.sid.isNotBlank()) append("&f.sid=").append(session.sid)
        }

        val builder = Request.Builder()
            .url(url)
            .header("content-type", FORM_CONTENT_TYPE)
            .header("origin", ORIGIN)
            .header("referer", "$ORIGIN/")
            .header("x-same-domain", "1")
            // v1016：浏览器标识必须与登录这套 Cookie 时用的那个一致，否则 Google 会判定
            // 会话被搬到了别的浏览器上。登录页抓出来的时候会一起回传 userAgent；
            // 手动粘贴的用户留空即可，行为与旧版完全相同。
            .header("user-agent", userAgentOf(providerSetting))
            .header("cookie", cookie)
            .header(
                MODEL_HEADER,
                webModel.modelHeader(session.clientSessionUuid, thinkingWire),
            )
            .header(UUID_HEADER, """["$requestUuid",1]""")
            .header("x-goog-ext-73010989-jspb", "[0]")
            .header("x-goog-ext-73010990-jspb", "[0,0,0]")
        sapisidHash(cookie)?.let { builder.header("authorization", it) }
        for (index in 0 until merged.size) {
            builder.header(merged.name(index), merged.value(index))
        }

        Log.i(
            TAG,
            "streamText requested=${params.model.modelId} selected=${webModel.modelId} name=${webModel.displayName} number=${webModel.number} capacity=${webModel.capacity} thinking=$thinkingWire bl=${session.buildLabel}",
        )

        val request = builder.post(body.toRequestBody(FORM_MEDIA)).build()
        currentCoroutineContext().ensureActive()
        val attempt = chat?.turn?.traffic?.submitted()
        withWebResponse(request) { response ->
            requireSuccessful(response)
            val source = response.body?.source() ?: error("Gemini 网页版返回空内容")
            val decoder = GeminiWebStreamDecoder(json)
            var visible = false
            // Only the most recent snapshots are useful. Do not let an unbound delta reach the
            // display or the interrupted-response retry history before the remote chat matches.
            val pending = linkedMapOf<String,StreamChunk>()
            fun preserveDraft() {
                if (chat == null || !visible || !upload.exactMedia || !decoder.sessionConfirmed(step.metadata)) return
                val partial = decoder.currentText
                if (partial.isBlank() || partial.webNoticePrefix() || offer?.mayBeCommand(partial) == true) return
                chat.turn.partial = step.draft(decoder.savedTextDraft(), partial, chat)
            }
            try {
            readGeminiWebFrames(source, json) { frame ->
                for (row in geminiWebRows(frame)) {
                    val chunks = try {
                        decoder.accept(row).also { if (chat != null) decoder.verifySession(step.metadata, false) }
                    } catch (failure: java.io.IOException) {
                        // 1003 does not identify which attachment. Never blindly replay a mixed batch.
                        if (failure.isWebAttachmentRejection() && upload.references?.size == 1) {
                            videoUploads.invalidate(upload.videos)
                            attached.invalidate(upload.keys.singleOrNull())
                        }
                        throw failure
                    }
                    val confirmed = decoder.sessionConfirmed(step.metadata)
                    if (!confirmed || pending.isNotEmpty()) {
                        for (event in chunks) when (event) {
                            is StreamChunk.TextSnapshot -> pending[event.id] = event
                            is StreamChunk.ReasoningSnapshot -> pending[event.id] = event
                            else -> Unit
                        }
                    }
                    if (!confirmed) continue
                    val safeChunks = if (pending.isEmpty()) chunks else pending.values.toList().also { pending.clear() }
                    for (chunk in safeChunks) {
                        if (chunk !is StreamChunk.TextSnapshot || chat == null) { emit(chunk); continue }
                        val reserved = offer?.mayBeCommand(chunk.text) == true || chunk.text.webNoticePrefix()
                        if (reserved) {
                            if (visible) emit(chunk.copy(text = ""))
                            visible = false
                        } else {
                            emit(chunk)
                            visible = chunk.text.isNotEmpty()
                        }
                    }
                }
            }
            } catch (broken: java.io.IOException) {
                currentCoroutineContext().ensureActive()
                // Only an already confirmed, visible, saved prose answer can outlive a socket
                // failure after the final frame. Never infer completion of a command this way.
                val confirmed = broken !is GeminiWebProtocolProblem && chat != null && visible &&
                    decoder.sessionConfirmed(step.metadata) && !decoder.currentText.webNoticePrefix() &&
                    offer?.mayBeCommand(decoder.currentText) != true && decoder.continuation() != null
                if (!confirmed) {
                    if (broken !is GeminiWebProtocolProblem) preserveDraft()
                    throw broken
                }
            }
            // v1020：只有 Google 真正完成才 stop；中途 EOF 保留截断事实，交给现有续跑机制。
            val finish = decoder.finish(webModel.modelId)
            val text = decoder.currentText
            if (chat != null && text.webUnavailable()) {
                chat.turn.preferFile = true
                throw GeminiWebProtocolProblem("Gemini 目前无法回答。请稍后重试。")
            }
            if (offer?.mayBeCommand(text) == true && finish.terminatedWithoutSentinel) {
                throw GeminiWebProtocolProblem("Gemini 网页版工具指令中断，未执行。")
            }
            if (chat != null) decoder.verifySession(step.metadata, true)
            val calls = if (!finish.terminatedWithoutSentinel) offer?.read(text).orEmpty() else emptyList()
            if (calls.isNotEmpty()) decoder.verifyAction()
            if (chat != null && calls.isEmpty() && !visible && text.isNotEmpty()) {
                emit(StreamChunk.TextSnapshot(id = "gemini-web", text = text))
            }
            if (finish.terminatedWithoutSentinel) preserveDraft()
            if (!finish.terminatedWithoutSentinel) {
                if (step.metadata != null && attempt != null) {
                    // Conservative byte estimate: omitted UTF-8 input only. Do not open media again,
                    // or count image references as full uploads, network headers or server tokens.
                    val omitted = lines.size - selected.size
                    val skipped = (0 until omitted).sumOf { lines[it].text.utf8Size() }
                    attempt.acceptedDelta(skipped)
                }
                videoUploads.accepted(upload.videos)
                currentCoroutineContext().ensureActive()
                attached.accepted(upload.keys)
                if (upload.exactMedia) {
                    val ids = decoder.continuation()
                    if (ids != null && chat != null && step.resumePrefix != null) {
                        chat.turn.reconcile = { final ->
                            if (final.id == chat.answerId) step.commitVisible(ids, final, toolOwner)
                        }
                    } else step.finish(ids, text, calls, chat?.answerId)
                }
                for (call in calls) for (event in call.webEvents()) emit(event)
            }
            emit(if (calls.isEmpty()) finish else finish.copy(finishReason = "tool_calls"))
        }
    }

    private data class WebSession(
        val at: String,
        val buildLabel: String,
        val sid: String,
        val clientSessionUuid: String = UUID.randomUUID().toString().uppercase(java.util.Locale.ROOT),
        val email: String? = null,
    )

    private fun cookieOf(providerSetting: ProviderSetting.GeminiWeb): String {
        val rawCookie = providerSetting.cookie.trim()
        if (rawCookie.isBlank()) {
            error("Gemini 网页版还没有登录。请到供应商设置里点「一键登录 Google」，或手动粘贴 gemini.google.com 的 Cookie。")
        }
        // v1007：粘贴进来的可能是一整段请求头 / 一段 JSON / 换行分隔的键值，
        // v1051：统一解析完整 Cookie，不再只挑旧三键；解析不了仍保留原有服务端报错路径。
        return normalizeGeminiWebCookie(rawCookie) ?: rawCookie
    }

    // v1020：取消会直接关闭本次 Call；没有内部重发，不会背着用户再提交一遍问题。
    private suspend fun <T> withWebResponse(
        request: Request,
        requestClient: OkHttpClient = listClient,
        read: suspend (Response) -> T,
    ): T = coroutineScope {
        val call = requestClient.newCall(request)
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response -> read(response) }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            cancelWatcher.cancel()
        }
    }

    private fun requireSuccessful(response: Response, step: GeminiListStep? = null) {
        step?.observe(response)
        if (response.isSuccessful) return
        // 模型页只显示状态码，不读取或转述 Google 的错误页。
        if (step != null) throw java.io.IOException("HTTP ${response.code}")
        val detail = response.body?.string().orEmpty().take(300)
        error("Gemini 网页版返回 HTTP ${response.code}：$detail")
    }

    private suspend fun fetchCatalog(
        setting: ProviderSetting.GeminiWeb,
        cookie: String,
        session: WebSession,
        step: GeminiListStep? = null,
    ): List<GeminiWebModel> {
        // v1046：采用网页报告的 [1] 参数；Gemini-API #381 有旧 [] 400、新 [1] 200 的对照。
        return parseGeminiWebCatalog(readAccountRows(setting,cookie,session,step,false),json)
    }

    // v1090: only the individual card's manual refresh calls this. Never called by login,
    // listModels, generation, retries or routing. Keep this out of the automatic getQuota path.
    internal suspend fun readWebUsage(setting:ProviderSetting.GeminiWeb, onEmail: (String?) -> Unit = {}) = withContext(Dispatchers.IO) {
        val cookie=cookieOf(setting)
        val step=GeminiListStep("读取用量时")
        val session=fetchSession(setting,cookie,step,identify=true)
        onEmail(session.email)
        parseWebQuota(readAccountRows(setting,cookie,session,step,true),System.currentTimeMillis())
    }

    private suspend fun readAccountRows(setting:ProviderSetting.GeminiWeb,cookie:String,session:WebSession,
        step: GeminiListStep?, usage:Boolean):List<JsonArray> {
        val rpcName=if(usage) WEB_USAGE_RPC else "otAQ7b"
        val source=if(usage) "%2Fusage" else "%2Fapp"
        val rpc = buildJsonArray { add(rpcName); add(if(usage) "[]" else "[1]"); add(JsonNull); add("generic") }
        val fReq = buildJsonArray { add(buildJsonArray { add(rpc) }) }.toString()
        val body = "at=" + java.net.URLEncoder.encode(session.at, "UTF-8") +
            "&f.req=" + java.net.URLEncoder.encode(fReq, "UTF-8")
        val url = STATUS_URL + "?rpcids=$rpcName&source-path=$source&hl=zh-CN&rt=c&_reqid=" +
            (100000..999999).random() + "&bl=" + java.net.URLEncoder.encode(session.buildLabel, "UTF-8") +
            (if (session.sid.isNotBlank()) "&f.sid=" + java.net.URLEncoder.encode(session.sid, "UTF-8") else "")
        val request = Request.Builder().url(url)
            .header("content-type", FORM_CONTENT_TYPE)
            .header("origin", ORIGIN).header("referer", "$ORIGIN/")
            .header("x-same-domain", "1")
            .header("user-agent", userAgentOf(setting)).header("cookie", cookie)
            .header(MODEL_HEADER, """[1,null,null,null,null,null,null,null,[4,5,6,8],null,null,null,null,null,null,null,"${session.clientSessionUuid}"]""")
            .header("x-goog-ext-73010989-jspb", "[0]")
        sapisidHash(cookie)?.let { request.header("authorization", it) }
        val requestClient = listClient
        return withWebResponse(request.post(body.toRequestBody(FORM_MEDIA)).build(), requestClient) { response ->
            requireSuccessful(response, step)
            val rows = mutableListOf<JsonArray>()
            val source = response.body?.source() ?: error("Gemini 网页版模型列表为空")
            readGeminiWebFrames(source, json) { frame -> rows.addAll(geminiWebRows(frame)) }
            rows
        }
    }

    /** 从 /app 页面取 at（SNlM0e）、bl（cfb2h）、f.sid（FdrFJe）。正则与 Gemini-API 一致。 */
    private suspend fun fetchSession(
        providerSetting: ProviderSetting.GeminiWeb, cookie: String, step: GeminiListStep? = null,
        identify: Boolean = false,
    ): WebSession {
        val builder = Request.Builder()
            .url(APP_URL)
            .header("cookie", cookie)
            .header("user-agent", userAgentOf(providerSetting))
            .header("accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        sapisidHash(cookie)?.let { builder.header("authorization", it) }
        val requestClient = listClient
        val html = withWebResponse(builder.get().build(), requestClient) { response ->
            requireSuccessful(response, step)
            // v1046：登录重定向页也可能有 SNlM0e，不能拿它冒充 Gemini 已登录会话。
            // 只判断最终页面的主机和路径，避免正常页面的查询参数引用登录地址时误判。
            val page = response.request.url
            val pageUrl = "${page.scheme}://${page.host}${page.encodedPath}"
            if (GeminiWebLogin.isSignInPage(pageUrl)) {
                error("Gemini 网页版登录未完成或已失效，请重新登录后再试。")
            }
            if (!GeminiWebLogin.isGeminiAppPage(pageUrl)) {
                error("Gemini 网页版没有返回有效首页，请重新登录后再试。")
            }
            response.body?.string().orEmpty()
        }

        fun pick(key: String): String =
            Regex(""""$key"\s*:\s*"(.*?)"""").find(html)?.groupValues?.get(1).orEmpty()

        val bl = providerSetting.buildLabel.trim()
            .ifBlank { pick("cfb2h") }
            .ifBlank { Regex("""boq_assistant-bard-web-server_[\d.]+_p\d+""").find(html)?.value.orEmpty() }
            .ifBlank { FALLBACK_BL }
        val at = pick("SNlM0e")
        if (at.isBlank()) error("Gemini 网页版没有取得登录态（SNlM0e），请重新登录后再试。")
        return WebSession(
            at = at,
            buildLabel = bl,
            sid = pick("FdrFJe"),
            email = if (identify) me.rerere.rikkahub.data.ai.account.webAccountEmail(html) else null,
        )
    }

    /**
     * v1016：这套 Cookie 应该用哪个浏览器标识发请求。
     *
     * 留空 = 沿用内置的桌面 Chrome UA，老配置和"手动粘贴 Cookie"的行为一点不变；
     * 一键登录会把它抓取时真正用的那个 UA 一起回传存进来 —— Cookie 和标识同源，
     * 才不会出现"Cookie 看着没问题、一发就 403"。
     */
    private fun userAgentOf(providerSetting: ProviderSetting.GeminiWeb): String =
        providerSetting.userAgent.trim().ifBlank { USER_AGENT }

    /** 与 Gemini-API/gpt4free 同一算法：sha1("<epoch> <SAPISID> <origin>")。 */
    private fun sapisidHash(cookie: String): String? {
        val sapisid = cookie.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("SAPISID=") }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val epoch = System.currentTimeMillis() / 1000
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$epoch $sapisid $ORIGIN".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${epoch}_$digest"
    }

    private data class UploadedMedia(val reference: String, val name: String)
    private data class MediaBatch(
        val references: JsonArray?, val notes: Map<Int, List<String>>,
        val videos: List<GeminiVideoUploads.Receipt>,
        val keys: List<String?>,
        val exactMedia: Boolean,
    )

    private suspend fun attachText(media: MediaBatch, bytes: ByteArray, owner: String?, chat: WebChatInput): MediaBatch {
        val key = owner?.let { "$it:txt:${webFingerprint(bytes)}" }
        val ref = attached.use(key) {
            val request = buildGeminiFileUpload("message.txt",bytes.toRequestBody("text/plain; charset=utf-8".toMediaType()),DEFAULT_PUSH_ID)
            chat.turn.upload {
                withWebResponse(request, uploadClient) { response ->
                    if (!response.isSuccessful) {
                        val detail="长文本附件上传失败，HTTP ${response.code}"
                        if (response.code in setOf(400,413,415,422)) throw VideoUploadRefused(detail)
                        error(detail)
                    }
                    try { parseGeminiImageRef(response).also { require('/' in it.removePrefix("/")) } }
                    catch (_: IllegalArgumentException) { throw VideoUploadRefused("长文本附件上传回执无效，未发送残缺消息。") }
                }
            }
        }
        val item=buildJsonArray { add(buildJsonArray { add(ref) });add("message.txt") }
        return media.copy(references=JsonArray(media.references.orEmpty()+listOf(item)),keys=media.keys+key)
    }

    private suspend fun uploadMedia(lines: List<WebLine>, provider: ProviderSetting.GeminiWeb,
        sameLogin: Boolean, chat: WebChatInput?, owner: String?): MediaBatch {
        val latestUser = lines.indexOfLast { it.message.role == MessageRole.USER && !it.message.isSynthetic }
        val keys = mutableListOf<String?>()
        var exactMedia = true
        val uploaded = linkedMapOf<Pair<Boolean, String>, UploadedMedia>()
        val route by lazy { checkNotNull(webVideoRoute(provider)) }
        val receipts = mutableListOf<GeminiVideoUploads.Receipt>()
        val notes = mutableMapOf<Int, MutableList<String>>()
        for ((index, line) in lines.withIndex()) {
            val message = line.message
            if (!line.isToolResult && (message.role != MessageRole.USER || message.isSynthetic)) continue
            for (image in message.parts) {
                if (image is UIMessagePart.Video) {
                    if (chat == null || chat.turn.tableTools || message.fromGroupChat || message.fromRoundTable || message.isContextCheckpoint) continue
                    val note = notes.getOrPut(index) { mutableListOf() }
                    if (image.metadata?.get(GEMINI_VIDEO_OWNER) != JsonPrimitive(route) ||
                        image.metadata?.containsKey("codexVideoOwner") == true) {
                        if (index == latestUser) error("这段视频不属于当前 Gemini 网页版账号，请重新选择视频。")
                        note.add("[其他通道的视频，未附原片。]")
                        continue
                    }
                    if (!sameLogin) {
                        if (index == latestUser) error("自定义请求头覆盖了网页登录账号。请移除冲突的账号请求头后再发视频。")
                        note.add("[当前账号不同，未附历史视频。]")
                        continue
                    }
                    val key = true to image.url
                    val item = uploaded[key] ?: try {
                        val clip = videoUploads.attach(image, route, trustedImageRoots, uploaded.size + 1, DEFAULT_PUSH_ID) { request ->
                            chat.turn.upload {
                                withWebResponse(request, videoClient) { response -> parseGeminiVideoRef(response) }
                            }
                        }
                        receipts.add(clip.receipt)
                        UploadedMedia(clip.receipt.reference, clip.name).also { uploaded[key] = it }
                    } catch (unavailable: WebVideoUnavailable) {
                        if (index == latestUser) throw unavailable
                        note.add("[旧视频不可用；如需查看，请用户重新选择视频。]")
                        continue
                    }
                    note.add("[视频：${item.name}]")
                    continue
                }
                if (image !is UIMessagePart.Image) continue
                currentCoroutineContext().ensureActive()
                var item = uploaded[false to image.url]
                if (item == null) {
                    val request = try {
                        buildGeminiImageUpload(
                            image,
                            uploaded.size + 1,
                            trustedImageRoots,
                            DEFAULT_PUSH_ID,
                            imageTempDir,
                        )
                    } catch (_: GeminiImageUnavailable) {
                        if (index == latestUser && !line.isToolResult) error("Gemini 网页版无法读取这张图片，请重新选择图片后再试。")
                        exactMedia = false
                        notes.getOrPut(index) { mutableListOf() }.add("[旧图片不可用；如需查看，请用户重新选择图片。]")
                        continue
                    }
                    val encoded = request.tag(WebAttachmentDigest::class.java)?.value
                    if (owner != null && image.url.startsWith("file:", true) &&
                        (encoded == null || encoded != line.observedImages[image.url])) {
                        // HEIC/AVIF may have been converted to JPEG. Keep the original conversion
                        // but do not bind a mismatched snapshot to a Google conversation.
                        exactMedia = false
                    }
                    val key = if (owner != null && encoded != null) "$owner:photo:$encoded" else null
                    val reference = attached.use(key) {
                        withWebResponse(request, uploadClient) { response ->
                            parseGeminiImageRef(response).also { ref ->
                                if ('/' !in ref.removePrefix("/")) throw GeminiWebProtocolProblem("图片上传回执无效，未发送残缺消息。")
                            }
                        }
                    }
                    keys.add(key)
                    item = UploadedMedia(reference, geminiImageUploadName(request))
                    uploaded[false to image.url] = item
                }
                notes.getOrPut(index) { mutableListOf() }.add("[图片：${item.name}]")
            }
        }
        val references = uploaded.values.takeIf { it.isNotEmpty() }?.let { entries ->
            buildJsonArray {
                entries.forEach { item ->
                    add(buildJsonArray {
                        add(buildJsonArray { add(JsonPrimitive(item.reference)) })
                        add(JsonPrimitive(item.name))
                    })
                }
            }
        }
        return MediaBatch(references, notes, receipts, keys, exactMedia)
    }

    /** 81 槽结构照抄 Gemini-API：缺槽位 Google 是宽容的，但 0/1/2/6/7/10/11/17/18/27/30/41/68/79 不能少。 */
    private fun buildFReq(
        prompt: String,
        model: GeminiWebModel,
        requestUuid: String,
        thinkingWire: Int,
        fileData: JsonArray?,
        useNewWebRequest: Boolean,
        metadata: JsonArray?,
    ): String {
        val inner = arrayOfNulls<JsonElement>(81)
        inner[0] = buildJsonArray {
            add(JsonPrimitive(prompt))
            add(0)
            add(JsonNull)
            add(fileData ?: JsonNull)
            add(JsonNull)
            add(JsonNull)
            add(0)
        }
        inner[1] = buildJsonArray { add(JsonPrimitive("zh-CN")) }
        inner[2] = metadata ?: buildJsonArray {
            add(""); add(""); add("")
            add(JsonNull); add(JsonNull); add(JsonNull)
            add(JsonNull); add(JsonNull); add(JsonNull)
            add("")
        }
        inner[4] = JsonPrimitive(requestUuid.replace("-", ""))
        inner[6] = buildJsonArray { add(1) }
        inner[7] = JsonPrimitive(1)
        inner[10] = JsonPrimitive(1)
        inner[11] = JsonPrimitive(0)
        inner[17] = buildJsonArray { add(buildJsonArray { add(0) }) }
        inner[18] = JsonPrimitive(0)
        inner[27] = JsonPrimitive(1)
        inner[30] = buildJsonArray { add(4) }
        inner[41] = buildJsonArray { add(1) }
        inner[59] = JsonPrimitive(requestUuid)
        inner[61] = buildJsonArray { }
        inner[68] = JsonPrimitive(1)
        inner[79] = JsonPrimitive(model.number)
        inner[80] = JsonPrimitive(thinkingWire) // v1022: must match header thinking slot.

        // v1060：参考 Gemini-API #385 / gpool #18，仅对目录最终编号 3、8 补数值 40。
        // 不覆盖专用工具标记；不改模型、思考档或重试策略，也不额外发一遍做对照。
        if (useNewWebRequest && (model.number == 3 || model.number == 8) && inner[49] == null) {
            inner[49] = JsonPrimitive(40)
        }

        val filled = inner.map { it ?: JsonNull }
        return buildJsonArray {
            add(JsonNull)
            add(JsonPrimitive(JsonArray(filled).toString()))
        }.toString()
    }

    /** 网页接口只收单条 prompt，把历史折叠成文本；图片单发时给网页接口一个非空任务。 */
    private fun buildPrompt(lines: List<WebLine>, upload: MediaBatch): String {
        val messages = lines.map { it.message }
        val hasMedia = upload.references != null
        val latestUser = messages.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
        val hasVideo = upload.videos.isNotEmpty() && latestUser?.parts?.any { it is UIMessagePart.Video } == true
        val hasPhoto = latestUser?.parts?.any { it is UIMessagePart.Image } == true
        val defaultTask = when {
            hasVideo && hasPhoto -> "请结合图片、视频画面和声音总结内容。"
            hasVideo -> "请结合画面和声音总结视频内容。"
            else -> "请查看图片并回答。"
        }
        if (messages.size == 1 && !lines.first().isToolResult) {
            val text = messages.first().parts.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            return text.ifBlank { if (hasMedia) defaultTask else error("消息内容为空") }
        }
        val transcript = buildString {
            messages.forEachIndexed { index, message ->
                val text = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                val annotations = upload.notes[index].orEmpty()
                if (text.isBlank() && annotations.isEmpty()) return@forEachIndexed
                if (lines[index].tag.startsWith("Tool")) append("${lines[index].tag}: ") else when (message.role) {
                    MessageRole.USER -> append("User: ")
                    MessageRole.ASSISTANT -> append("Assistant: ")
                    else -> append("System: ")
                }
                append(text)
                if (annotations.isNotEmpty()) {
                    if (text.isNotBlank()) append('\n')
                    append(annotations.joinToString(" "))
                }
                append("\n\n")
            }
            append("Assistant:")
        }.trim()
        return if (hasMedia && latestUser != null && latestUser.toText().isBlank() && (hasVideo || hasPhoto)
        ) transcript.removeSuffix("Assistant:").trimEnd() + "\n\nUser: $defaultTask\n\nAssistant:"
        else transcript
    }
}

/**
 * v1020：跨IO通道时先把异常排在已收到的正文之后，再在调用侧原样抛出。
 * 否则flowOn生产端先失败会取消尚未交给UI的正文；取消例外，用户停止仍立即停止。
 */
private fun Flow<StreamChunk>.deliverGeminiWebFailures(): Flow<StreamChunk> =
    map { Result.success(it) }
        .catch { failure ->
            if (failure is CancellationException) throw failure
            emit(Result.failure(failure))
        }
        .flowOn(Dispatchers.IO)
        .map { it.getOrThrow() }

internal fun geminiImageUploadClient(client: OkHttpClient): OkHttpClient = client.newBuilder()
    .cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    // v1043：共享客户端只有 10 分钟读取超时，不是整次调用上限；慢速持续回包会一直挂着。
    // 这里给上传单独设总时限（与公开参考实现的 300 秒一致），超时按上传失败处理。
    .callTimeout(300, java.util.concurrent.TimeUnit.SECONDS)
    .apply {
        interceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
        networkInterceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    }
    .build()

/** v1047：只跟踪本次读取的步骤、页面类别和 HTTP 数字，不持有 URL、回复或凭据。 */
private class GeminiListStep(private val label: String, private val homePage: String? = null) {
    var page: String? = null
        private set
    private var status: Int? = null

    fun observe(response: Response) {
        status = response.code
        val url = response.request.url
        val path = url.encodedPath.lowercase(java.util.Locale.ROOT).trimEnd('/')
        page = when {
            !url.isHttps || url.port != 443 -> "其他页面（类型未确认）"
            url.host == "accounts.google.com" -> when {
                path == "/accountchooser" || ACCOUNT_CHOOSER.matches(path) -> "Google 选账号页"
                path == "/servicelogin" || SIGN_IN.matches(path) -> "Google 登录页"
                else -> "Google 账号页面（类型未确认）"
            }
            url.host == "gemini.google.com" && HOME.matches(path) -> "Gemini 首页"
            url.host == "gemini.google.com" && path == "/_/bardchatui/data/batchexecute" -> "模型名单服务"
            else -> "其他页面（类型未确认）"
        }
    }

    suspend fun <T> read(block: suspend () -> T): T = try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val prefix = homePage?.let { "已取得首页资料（$it）；" }.orEmpty()
        val where = page ?: "未收到网页响应"
        val httpStatus = status
        val code = httpStatus?.let { "（HTTP $it）" }.orEmpty()
        // 只有解析器自行生成、有固定文案的错误才允许带出；不能把联网/解析异常原文当作提示。
        val detail = when {
            page == "Google 选账号页" -> "Google 返回了账号选择页面。"
            page == "Google 登录页" -> "Google 返回了登录页面。"
            e is GeminiCatalogResponseProblem -> e.message.orEmpty()
            page == null -> "请求未取得响应，无法判断账号是否有效。"
            httpStatus != null && httpStatus !in 200..299 -> "该步骤的请求未成功。"
            homePage == null -> "未取得读取名单所需的首页信息。"
            else -> "未能从返回内容读取模型名单。"
        }
        throw java.io.IOException("$prefix$label：$where$code。$detail")
    }

    private companion object {
        val ACCOUNT_CHOOSER = Regex("/(?:v[0-9]+/)?signin/(?:v[0-9]+/)?(?:accountchooser|chooser)")
        val SIGN_IN = Regex("/(?:v[0-9]+/)?signin(?:/(?:v[0-9]+/)?(?:identifier|challenge(?:/[^/]+)?))?")
        val HOME = Regex("/(?:u/[0-9]+/)?app")
    }
}

private val FORM_MEDIA = "application/x-www-form-urlencoded".toMediaType()

/**
 * v1007：把用户粘贴的东西统一成可用的 Cookie 头。
 *
 * 用户拿到 Cookie 的方式很杂，粘贴进来的形态也不一样：
 * - 完整请求头：`Cookie: __Secure-1PSID=...; NID=...; ...`；
 * - 开发者工具里复制的 JSON：`{"__Secure-1PSID":"...","__Secure-1PSIDTS":"..."}`；
 * - 换行分隔的若干行。
 *
 * v1051：旧实现只保留三个键，Google 登录流程变更后会把 OSID/SID 等同一会话的信息丢掉。
 * 现在保留这份 Cookie 的完整键值；只解析请求头里的 Cookie 行，不把其他 HTTP 头混进来。
 * 仍要求精确的 `__Secure-1PSID`，并且不把 PSAPISID 的值冒充 SAPISID。
 */
internal fun normalizeGeminiWebCookie(raw: String): String? {
    if (raw.isBlank()) return null
    val picked = LinkedHashMap<String, String>()
    val keyPattern = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    fun add(name: String, value: String) {
        if (!keyPattern.matches(name) || value.isEmpty()) return
        // Cookie 的值中可以有 '='；控制字符、分隔符则不是合法的单个键值。
        if (value.any { it <= ' ' || it >= '\u007f' || it in "\";,\\" }) return
        if (!picked.containsKey(name)) picked[name] = value
    }

    val headerPattern = Regex("^\\s*cookie\\s*:\\s*(.*)$", RegexOption.IGNORE_CASE)
    val headerLines = raw.lineSequence().mapNotNull { headerPattern.matchEntire(it)?.groupValues?.get(1) }.toList()
    val text = if (headerLines.isNotEmpty()) headerLines.joinToString("; ") else raw.trim()
    val objectValue = if (text.startsWith("{")) {
        runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    } else null
    if (objectValue != null) {
        objectValue.forEach { (name, element) ->
            val value = element as? JsonPrimitive
            if (value != null && value.isString) add(name, value.content)
        }
    } else {
        text.split(';', '\r', '\n').forEach { part ->
            val separator = part.indexOf('=')
            if (separator > 0) add(part.substring(0, separator).trim(), part.substring(separator + 1).trim())
        }
    }
    if (!picked.containsKey("__Secure-1PSID")) return null
    return picked.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

