package me.rerere.rikkahub.di

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderManager
// v274：三套官方账号 OAuth 登录（照搬自 ExTV rikkahub-agent）
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexCredentialStore
import me.rerere.rikkahub.data.codex.CodexOAuthManager
import me.rerere.rikkahub.data.codex.CodexProvider
import me.rerere.rikkahub.data.gemini.GeminiAccountRepository
import me.rerere.rikkahub.data.gemini.GeminiSearchClient
import me.rerere.rikkahub.data.gemini.GeminiCredentialStore
import me.rerere.rikkahub.data.gemini.GeminiOAuthManager
import me.rerere.rikkahub.data.gemini.GeminiWebProvider
import me.rerere.rikkahub.data.gemini.GeminiProvider
import me.rerere.rikkahub.data.grok.GrokAccountRepository
import me.rerere.rikkahub.data.grok.GrokCredentialStore
import me.rerere.rikkahub.data.grok.GrokOAuthManager
import me.rerere.rikkahub.data.grok.GrokProvider
import me.rerere.rikkahub.data.remote.ModelsDevUpdater
import org.koin.core.qualifier.named
import me.rerere.common.http.AcceptLanguageBuilder
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.AIRequestInterceptor
import me.rerere.rikkahub.data.ai.ConversationMetaGenerator
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkahub.data.ai.MemoryConsolidator
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.rikkahub.data.ai.ToolApprovalReviewer
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.account.ProviderAccountManager
import me.rerere.rikkahub.ui.pages.setting.components.DisplayPool
import me.rerere.rikkahub.ui.pages.setting.components.accountCacheRoute
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.transformers.AssistantTemplateLoader
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.remote.RemoteFileStore
import me.rerere.rikkahub.data.remote.RikkaHubAPI
import me.rerere.rikkahub.data.remote.SettingsProxyAuthenticator
import me.rerere.rikkahub.data.remote.SettingsProxySelector
import me.rerere.rikkahub.data.remote.SettingsSocks5Authenticator
import me.rerere.rikkahub.data.remote.SponsorAPI
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.service.memoryDreamKeepAlive
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.search.SearchService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.logging.HttpLoggingInterceptor
import org.koin.dsl.module
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 强制 HTTP/1.1 的开关，给 HTTP/2 兼容性不好的代理环境用。
 * 放在 SharedPreferences 里：OkHttpClient 在启动时就会构建，那时 Settings 可能还没读完，协议只能在构建时同步决定，改了要重启才生效
 */
const val FORCE_HTTP1_PREFERENCE = "network_force_http1"

// Only the new plan and its browser authorization. Preserve the user's network and proxy settings.
internal fun planHttpClient(parent: OkHttpClient): OkHttpClient = parent.newBuilder().apply {
    interceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    networkInterceptors().removeAll { it is RequestLoggingInterceptor || it is HttpLoggingInterceptor }
    followRedirects(false)
    followSslRedirects(false)
}.build()

val dataSourceModule = module {
    single<OkHttpClient>(named("plan-private")) { planHttpClient(get()) }
    // v323：官方 3.1 漏注册了这两个依赖（编译期不报错，运行时 Koin 找不到就直接崩）。
    // 现场症状：一进聊天页 NoDefinitionFoundException(ProviderAccountManager)，
    // 补完第一处又 InstanceCreationException(ChatVM) → 底层缺 GenerationLoop。
    // 必须用 single：ChatService 与 AgentThreadManager 都要用，且两者都是无状态对象。
    single {
        ProviderAccountManager(settingsStore = get(), appScope = get(), client = get(named("plan-private")))
    }

    single {
        GenerationLoop(context = get(), providerManager = get(), json = get())
    }

    // v1017 合并官方 3.1.1：models.dev 能力表更新器（供能力匹配与后台刷新）
    single {
        ModelsDevUpdater(context = get(), client = get())
    }

    single {
        SettingsStore(context = get(), scope = get())
    }

    single {
        val context: Context = get()
        AppDatabaseFactory.create(context)
    }

    single {
        AssistantTemplateLoader(settingsStore = get())
    }

    single {
        val engine = PebbleEngine.Builder()
            .loader(get<AssistantTemplateLoader>())
            .defaultLocale(Locale.getDefault())
            .autoEscaping(false)
            .build()
        // 消息模板按助手 ID 缓存，内容取自设置，设置变了就让已编译的模板失效
        val settingsStore = get<SettingsStore>()
        get<AppScope>().launch {
            settingsStore.settingsFlow.collect { engine.templateCache.invalidateAll() }
        }
        engine
    }

    single { TemplateTransformer(engine = get(), settingsStore = get()) }

    single {
        get<AppDatabase>().conversationDao()
    }

    single {
        get<AppDatabase>().memoryDao()
    }

    single {
        get<AppDatabase>().memoryConsolidationDao()
    }

    single {
        get<AppDatabase>().genMediaDao()
    }

    single {
        get<AppDatabase>().messageNodeDao()
    }

    single {
        get<AppDatabase>().managedFileDao()
    }

    single {
        get<AppDatabase>().favoriteDao()
    }

    single {
        get<AppDatabase>().workspaceDao()
    }

    single {
        get<AppDatabase>().folderDao()
    }

    single {
        get<AppDatabase>().mediaCreationDao()
    }

    single {
        get<AppDatabase>().translationHistoryDao()
    }

    single {
        get<AppDatabase>().usageRecordDao()
    }

    single {
        UsageRecorder(dao = get(), scope = get<AppScope>())
    }

    single {
        MessageFtsManager(get())
    }

    single { McpManager(settingsStore = get(), appScope = get(), filesManager = get()) }

    single {
        MemoryConsolidator(
            providerManager = get(),
            usageRecorder = get(),
            memoryRepository = get(),
            conversationRepo = get(),
            consolidationDao = get(),
            settingsStore = get(),
        )
    }

    single {
        MemoryConsolidationScheduler(
            scope = get<AppScope>(),
            worker = get<MemoryConsolidator>(),
            keepAlive = memoryDreamKeepAlive(get<Context>()),
            isAppVisible = { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
        )
    }

    single {
        TranslationHandler(providerManager = get(), usageRecorder = get())
    }

    single {
        ConversationMetaGenerator(context = get(), providerManager = get(), usageRecorder = get())
    }

    single {
        ToolApprovalReviewer(context = get(), providerManager = get(), usageRecorder = get())
    }

    single<OkHttpClient> {
        val settingsStore: SettingsStore = get()
        val acceptLang = AcceptLanguageBuilder.fromAndroid(get())
            .build()
        java.net.Authenticator.setDefault(SettingsSocks5Authenticator(settingsStore))
        val initialNetworkSetting = settingsStore.settingsFlow.value.networkSetting
        val appliedProxySetting = AtomicReference(
            Triple(
                initialNetworkSetting.proxyUrl,
                initialNetworkSetting.proxyUsername,
                initialNetworkSetting.proxyPassword,
            )
        )
        lateinit var client: OkHttpClient
        client = OkHttpClient.Builder()
            .proxySelector(SettingsProxySelector(settingsStore))
            .proxyAuthenticator(SettingsProxyAuthenticator(settingsStore))
            .connectTimeout(20, TimeUnit.SECONDS)
            // AI 压缩采用流式响应；允许长提示词和长摘要最多等待 30 分钟。
            .readTimeout(30, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .apply {
                if (get<Context>().readBooleanPreference(FORCE_HTTP1_PREFERENCE, false)) {
                    protocols(listOf(Protocol.HTTP_1_1))
                }
            }
            .addInterceptor { chain ->
                val networkSetting = settingsStore.settingsFlow.value.networkSetting
                val currentProxySetting = Triple(
                    networkSetting.proxyUrl,
                    networkSetting.proxyUsername,
                    networkSetting.proxyPassword,
                )
                if (appliedProxySetting.getAndSet(currentProxySetting) != currentProxySetting) {
                    client.connectionPool.evictAll()
                }

                val originalRequest = chain.request()
                val requestBuilder = originalRequest.newBuilder()
                    .addHeader(HttpHeaders.AcceptLanguage, acceptLang)

                if (originalRequest.header(HttpHeaders.UserAgent) == null) {
                    val userAgent = settingsStore.settingsFlow.value.networkSetting.userAgent
                        .trim()
                        .ifEmpty { "RikkaHub-Android/${BuildConfig.VERSION_NAME}" }
                    requestBuilder.addHeader(HttpHeaders.UserAgent, userAgent)
                }

                chain.proceed(requestBuilder.build())
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val contentTypeHeader = request.header("Content-Type")
                if (
                    contentTypeHeader != null &&
                    contentTypeHeader.contains(";") &&
                    contentTypeHeader.substringBefore(";").trim().equals("application/json", ignoreCase = true)
                ) {
                    chain.proceed(
                        request.newBuilder()
                            .header("Content-Type", contentTypeHeader.substringBefore(";").trim())
                            .build()
                    )
                } else {
                    chain.proceed(request)
                }
            }
            .addNetworkInterceptor(RequestLoggingInterceptor())
            .addInterceptor(AIRequestInterceptor())
            .addInterceptor(HttpLoggingInterceptor().apply {
                redactHeader("Proxy-Authorization")
                level = HttpLoggingInterceptor.Level.HEADERS
            })
            .build()
        client.also { SearchService.init(it, get()) }
    }

    // v274：三套官方账号 OAuth 的专用干净客户端（无默认 UA/日志拦截器，
    // 伪装头在各 Provider 请求层按需添加；read 10min 对长 SSE 必要）——照搬 ExTV
    single<OkHttpClient>(named("codex")) {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    single<OkHttpClient>(named("grok")) {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    single<OkHttpClient>(named("gemini")) {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followSslRedirects(true)
            .followRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    single {
        GrokAccountRepository(
            store = GrokCredentialStore(context = get(), json = get()),
            cacheRoute = accountCacheRoute(get<Context>(), DisplayPool.Grok),
            client = get(named("grok")),
            json = get(),
        )
    }

    single {
        GrokOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("grok")),
            repository = get(),
            json = get(),
        )
    }

    single {
        GeminiAccountRepository(
            store = GeminiCredentialStore(context = get(), json = get()),
            cacheRoute = accountCacheRoute(get<Context>(), DisplayPool.Gemini),
            client = get(named("gemini")),
            json = get(),
        )
    }

    // v310：谷歌账号通道的「独立搜索」客户端 —— 搜索拆成单独请求，与函数工具不再互斥
    single {
        GeminiSearchClient(
            repository = get(),
            baseClient = get(named("gemini")),
            json = get(),
        )
    }

    single {
        GeminiOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("gemini")),
            repository = get(),
        )
    }

    single {
        CodexAccountRepository(
            store = CodexCredentialStore(context = get(), json = get()),
            cacheRoute = accountCacheRoute(get<Context>(), DisplayPool.Codex),
            client = get(named("codex")),
            json = get(),
        )
    }

    single {
        CodexOAuthManager(
            context = get(),
            scope = get<AppScope>(),
            client = get(named("codex")),
            repository = get(),
        )
    }

    single { me.rerere.rikkahub.data.gemini.WebAccounts(get<SettingsStore>()) }
    single { me.rerere.rikkahub.data.acp.AcpRuntime(get<Context>()) { get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() } }

    // v274：ProviderManager 在官方三家之外注册三套账号登录 provider（照搬 ExTV，
    // 不含其本地模型注册）。官方三家仍走 ProviderManager init 里的 ReasoningFallbackProvider 包裹。
    single {
        val codexRepository: CodexAccountRepository = get()
        val grokRepository: GrokAccountRepository = get()
        val geminiRepository: GeminiAccountRepository = get()
        val json: Json = get()
        ProviderManager(client = get(), context = get(), accountCredentials = get<ProviderAccountManager>(),
            planClient = get(named("plan-private"))).also { pm ->
            pm.registerProvider(
                "codex",
                CodexProvider(
                    client = get(named("codex")),
                    repository = codexRepository,
                    json = json,
                    scope = get<AppScope>(),
                )
            )
            pm.registerProvider(
                "grok",
                GrokProvider(
                    client = get(named("grok")),
                    repository = grokRepository,
                    json = json,
                    scope = get<AppScope>(),
                )
            )
            pm.registerProvider(
                "gemini_oauth",
                GeminiProvider(
                    client = get(named("gemini")),
                    repository = geminiRepository,
                    json = json,
                )
            )
            pm.registerProvider(
                "antigravity_acp",
                me.rerere.rikkahub.data.acp.AntigravityAcpProvider(get<me.rerere.rikkahub.data.acp.AcpRuntime>()),
            )
            // v323：Gemini 网页版（浏览器 cookie 直连），与上面的反重力通道互不影响
            pm.registerProvider(
                "gemini_web",
                GeminiWebProvider(
                    client = get(),
                    json = json,
                    trustedImageRoots = get<Context>().filesDir.let { files ->
                        listOf(files.resolve("upload"), files.resolve("images"))
                    },
                    // v1044：data: 的 HEIC/AVIF 需要临时文件才能复用转码管线，只给缓存目录（系统可回收）。
                    imageTempDir = get<Context>().cacheDir,
                ).also { it.accountBook = get<me.rerere.rikkahub.data.gemini.WebAccounts>() }
            )
        }
    }

    single { BackupManager(context = get(), database = get(), settingsStore = get(), json = get()) }

    single {
        WebDavSync(
            backupManager = get(),
            context = get(),
            httpClient = get()
        )
    }

    single<HttpClient> {
        HttpClient(OkHttp) {
            engine {
                config {
                    connectTimeout(20, TimeUnit.SECONDS)
                    readTimeout(10, TimeUnit.MINUTES)
                    writeTimeout(120, TimeUnit.SECONDS)
                    followSslRedirects(true)
                    followRedirects(true)
                    retryOnConnectionFailure(true)
                }
            }
        }
    }

    single {
        S3Sync(
            backupManager = get(),
            context = get(),
            httpClient = get()
        )
    }

    single {
        RemoteFileStore(
            settingsStore = get(),
            httpClient = get(),
            scope = get<AppScope>()
        )
    }

    single<OkHttpClient>(named("media-private")) { mediaOnlyClient(get()) }

    single {
        MediaGenerationManager(client = get(named("media-private")))
    }

    single<Retrofit> {
        Retrofit.Builder()
            .baseUrl("https://api.rikka-ai.com")
            .addConverterFactory(get<Json>().asConverterFactory("application/json; charset=UTF8".toMediaType()))
            .build()
    }

    single<RikkaHubAPI> {
        get<Retrofit>().create(RikkaHubAPI::class.java)
    }
}
