package me.rerere.rikkahub.data.codex

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.CodexAgentAccountPin
import me.rerere.ai.provider.CodexAgentCache
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.withCodexAgentCache
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexAgentLoginRoutingTest {
    @Test fun manualStartUsesChosenCredentialsAcrossOrdinaryAndAgentAndMovesOnlyOnNextSend() = withFixture(beforeReply = {
        if (requestCount == 3) throw IOException("fixture")
    }) {
        val route = repository.cacheRoute
        route.setEnabled(true)
        val child = CodexAgentCache("child-manual")
        stream(child)
        val rows = repository.accounts.value
        assertTrue(route.selectStart("b", rows.map { it.id }) { rows[it].enabled })
        assertEquals(1, requestCount)
        generate(); assertTrue(runCatching { stream(child) }.isFailure)
        assertEquals(3, requestCount)
        stream(); generate(child)
        assertRoutes("a", "b", "b", "b", "b")
    }

    @Test fun cacheModeUsesTheDisplayedLoginAcrossWholeAndStreamingCallsAndAgents() = withFixture {
        repository.cacheRoute.reordered("c\na\nb")
        repository.cacheRoute.setEnabled(true)
        stream(); stream(CodexAgentCache("test")); generate(); stream()
        assertRoutes("c", "c", "c", "c")
    }

    @Test fun dragOverridesAnExistingAgentBindingAndClosingRestoresTheOldCursor() = withFixture {
        val child = CodexAgentCache("old")
        stream(child)
        repository.cacheRoute.setEnabled(true)
        repository.cacheRoute.reordered("c\nb\na")
        generate(child); stream(); stream(CodexAgentCache("other"))
        repository.cacheRoute.reordered("b\na\nc")
        stream(child); generate()
        repository.cacheRoute.setEnabled(false)
        stream(child); stream()
        assertRoutesWithOrdinaryCalls(listOf("a" to "a", "c" to "c", "c" to "c", "c" to "c",
            "b" to "b", "b" to "b", "a" to "a", "b" to "b"))
    }

    @Test fun isolatedErrorsDoNotResubmitOrChangeTheNextLogin() = withFixture(beforeReply = {
        if (requestCount == 2 || requestCount == 4) throw IOException("synthetic failure")
    }) {
        repository.cacheRoute.setEnabled(true)
        val meter = CodexAgentCache("child")
        stream()
        assertTrue(runCatching { stream(meter) }.isFailure)
        assertEquals(2, requestCount)
        stream(meter)
        assertTrue(runCatching { generate() }.isFailure)
        assertEquals(4, requestCount)
        generate(meter);stream()
        assertRoutes("a", "a", "a", "a", "a", "a")
    }

    @Test fun previousLoginWithRestoredQuotaDoesNotStealTheCurrentOne() = withFixture {
        repository.cacheRoute.setEnabled(true)
        stream()
        repository.updateUsage("a", CodexUsageSnapshot(primary = CodexUsageWindow(100.0)))
        generate()
        repository.updateUsage("a", CodexUsageSnapshot(primary = CodexUsageWindow(10.0)))
        generate(CodexAgentCache("test"))
        repository.setEnabled("b", false)
        stream()
        assertRoutes("a", "b", "b", "c")
    }

    @Test fun `first generation sends the selected pool account credentials`() = withFixture {
        stream(CodexAgentCache("childA"))
        assertRoutes("a")
    }

    @Test fun `one meter keeps its login across streamed and whole responses`() = withFixture {
        val meter = CodexAgentCache("childA")
        stream(meter)
        generate(meter)
        stream(meter, listOf(UIMessage.user("Synthetic follow-up")))
        assertRoutes("a", "a", "a")
    }

    @Test fun `another agent thread takes the next account without replacing the first login`() = withFixture {
        val childA = CodexAgentCache("childA")
        stream(childA)
        stream(childA)
        stream(CodexAgentCache("childB"))
        stream(childA)
        assertRoutes("a", "a", "b", "a")
    }

    @Test fun `disabling the pinned account makes the replacement sticky`() = withFixture {
        val meter = CodexAgentCache("childA")
        stream(meter)
        repository.setEnabled("a", false)
        generate(meter)
        stream(meter)
        repository.setEnabled("a", true)
        stream(meter)
        assertRoutes("a", "b", "b", "b")
    }

    @Test fun `ordinary requests still rotate while an agent meter is pinned`() = withFixture {
        // The same session ID alone must not opt an ordinary request into affinity.
        val meter = CodexAgentCache("ordinary-chat")
        stream(meter)
        stream()
        generate(meter)
        generate()
        stream()
        // v1093: the following comment describes the old behavior only. A first POST now must
        // include the login matching its workspace; this still advances the cursor exactly once.
        // The intercepted status is 200 before any auth challenge. Unmarked first requests
        // retain v1057's exact physical headers (including its empty bearer) and advance the cursor.
        assertRoutesWithOrdinaryCalls(listOf("a" to "a", "b" to "b", "a" to "a", "c" to "c", "a" to "a"))
    }

    @Test fun `no available account fails without sending another request`() = withFixture {
        val meter = CodexAgentCache("childA")
        stream(meter)
        val sentBefore = requestCount
        repository.accounts.value.forEach { repository.setEnabled(it.id, false) }

        val failure = runCatching { generate(meter) }.exceptionOrNull()
        assertEquals("No request should be sent after the pool becomes unavailable", sentBefore, requestCount)
        assertTrue(
            "Expected the standard unavailable-account error",
            failure is IllegalStateException && failure.message == "No available Codex account",
        )
    }

    @Test fun `a fresh meter reloads its thread receipt and keeps the login`() = withFixture {
        stream(childMeter("childA"))
        val loaded = CompletableDeferred<Boolean>()
        generate(childMeter("childA") { loaded.complete(it) })
        assertTrue("The fresh meter must load a saved thread receipt", loaded.isCompleted && loaded.await())
        assertRoutes("a", "a")
    }

    @Test fun `siblings share their parent cache key but choose separate logins`() = withFixture {
        stream(childMeter("childA"))
        stream(childMeter("childB"))
        assertRoutes("a", "b")
        assertChildKeys("childA", "childB")
    }

    @Test fun `overlapping siblings keep their logins in actual request order`() {
        val firstSent = CompletableDeferred<Unit>()
        val releaseFirst = CountDownLatch(1)
        withFixture(beforeReply = {
            if (firstSent.complete(Unit) && !releaseFirst.await(5, TimeUnit.SECONDS)) {
                throw IOException("Timed out holding the first child response")
            }
        }) {
            coroutineScope {
                launch { stream(childMeter("childA")) }
                try {
                    // Keep the first reply pending while the sibling completes both of its requests.
                    firstSent.await()
                    generate(childMeter("childB"))
                    stream(childMeter("childB"))
                } finally {
                    releaseFirst.countDown()
                }
            }
            generate(childMeter("childA"))
            assertRoutes("a", "b", "b", "a")
            assertChildKeys("childA", "childB", "childB", "childA")
        }
    }

    @Test fun `full quota changes future requests without replaying a completion`() = withFixture(
        beforeReply = {
            // Simulate a quota update while the first successful response is still pending.
            if (requestCount == 1) runBlocking {
                repository.updateUsage("a", CodexUsageSnapshot(primary = CodexUsageWindow(usedPercent = 100.0)))
            }
        },
    ) {
        val first = childMeter("childA")
        stream(first)
        assertEquals("The first generation must report completion", 1L, first.snapshot().reported)
        assertEquals("The completed generation must not be replayed", 1, requestCount)
        generate(childMeter("childA"))
        stream(childMeter("childA"))
        assertRoutes("a", "b", "b")
    }

    @Test fun `a 429 without quota headers moves only the next request to a usable account`() =
        verifyLocalCodexHttp(listOf(429,200,200), listOf(false,true,true), listOf("a","b","b"), 0)

    @Test fun `an authentication failure is not replayed as a new task and the next request can fail over`() =
        verifyLocalCodexHttp(listOf(401,401,200), listOf(false,true), listOf("a","a-new","b"), 1)

    @Test fun `real 401 handshake refreshes the original login without losing it on the next tool step`() =
        verifyLocalCodexHttp(listOf(401,200,200), listOf(true,true), listOf("a","a-new","a-new"), 1)

    private fun withFixture(
        beforeReply: Fixture.() -> Unit = {},
        test: suspend Fixture.() -> Unit,
    ): Unit = runBlocking {
        // Replace only this AppScope's coroutine delegate; no Android main looper is needed.
        val scope = AppScope()
        val delegate = AppScope::class.java.declaredFields
            .single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            .apply { isAccessible = true }
        (delegate.get(scope) as CoroutineScope).cancel()
        delegate.set(scope, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        try {
            Fixture(scope, beforeReply).use { fixture -> withTimeout(10_000L) { test(fixture) } }
        } finally {
            scope.cancel()
        }
    }

    private class Fixture(scope: AppScope, beforeReply: Fixture.() -> Unit) : Closeable {
        private val accounts = listOf("a", "b", "c").map { label ->
            CodexAccount(
                id = label,
                userId = "fixture-user-$label",
                name = "Test $label",
                email = "$label@example.invalid",
                chatgptAccountId = "fixture-workspace-$label",
                accessToken = "fixture-access-$label",
                refreshToken = "fixture-refresh-$label",
                expiresAt = System.currentTimeMillis() + 3_600_000L,
                tokenStatus = CodexTokenStatus.AVAILABLE,
            )
        }
        private val parentSessionId = "parent-cache"
        private val accountReceipts = ConcurrentHashMap<String, String>()
        private val sent = CopyOnWriteArrayList<SentRequest>()
        val requestCount: Int get() = sent.size
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val isGeneration = request.method == "POST" && request.url.encodedPath.endsWith("/responses")
            val promptCacheKey = if (isGeneration) {
                val body = Buffer()
                request.body?.writeTo(body)
                runCatching { Json.parseToJsonElement(body.readUtf8()).jsonObject["prompt_cache_key"] }.getOrNull()
            } else null
            // v1080: distinguish an empty, read-only quota check from a model replay.
            if (request.method == "GET" && request.url.encodedPath.endsWith("/wham/usage") && request.body == null) {
                throw IOException("quota service offline")
            }
            sent += SentRequest(
                authorization = request.headers.values("Authorization"),
                workspace = request.headers.values("ChatGPT-Account-ID"),
                session = request.headers.values("session-id"),
                thread = request.headers.values("thread-id"),
                promptCacheKey = promptCacheKey,
            )
            // Never proceed to the network, even if an unexpected refresh is attempted.
            if (!isGeneration) {
                throw IOException("Unexpected non-generation request")
            }
            beforeReply(this)
            val frame = """{"type":"response.completed","response":{"usage":{"input_tokens":20,"input_tokens_details":{"cached_tokens":5},"output_tokens":2,"total_tokens":22}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .body("data: $frame\n\n".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        private val json = Json { ignoreUnknownKeys = true }
        val repository = CodexAccountRepository(
            MemoryStore(CodexAccountState(accounts = accounts, nextAccountIndex = 0)), client, json,
        )
        private val provider = CodexProvider(client, repository, json, scope)
        private val setting = ProviderSetting.Codex(enabled = true)
        private val messages = listOf(UIMessage.user("Synthetic request"))
        private val params = TextGenerationParams(model = Model(modelId = "fixture-model"), sessionId = "ordinary-chat")

        suspend fun stream(meter: CodexAgentCache? = null, input: List<UIMessage> = messages) {
            provider.streamText(setting, input, params.withCodexAgentCache(meter)).collect()
        }

        suspend fun generate(meter: CodexAgentCache? = null) {
            provider.generateText(setting, messages, params.withCodexAgentCache(meter))
        }

        fun assertRoutes(vararg accountIds: String) = assertRoutesWithOrdinaryCalls(accountIds.map { it to it })

        fun assertRoutesWithOrdinaryCalls(expected: List<Pair<String?, String>>) {
            // Match both exact header values (including absence or duplicates) without logging them.
            val observed = sent.map { headers ->
                val bearerOwner = accounts.firstOrNull {
                    headers.authorization == listOf("Bearer ${it.accessToken}")
                }?.id
                val workspaceOwner = accounts.firstOrNull {
                    headers.workspace == listOf(it.chatgptAccountId)
                }?.id
                bearerOwner to workspaceOwner
            }
            assertEquals("Per-request bearer and workspace owners", expected, observed)
        }

        fun childMeter(threadId: String, onLoad: (Boolean) -> Unit = {}) = CodexAgentCache(
            sessionId = parentSessionId,
            threadId = threadId,
            accountPin = CodexAgentAccountPin(
                load = { accountReceipts[threadId].also { onLoad(!it.isNullOrBlank()) } },
                persist = { accountReceipts[threadId] = it },
            ),
            promptFrame = null,
            changed = {},
        )

        fun assertChildKeys(vararg threadIds: String) {
            val requests = sent.toList()
            assertEquals("Number of child requests", threadIds.size, requests.size)
            requests.forEachIndexed { index, request ->
                val label = "Request ${index + 1}"
                assertTrue("$label must carry the parent session-id", request.session == listOf(parentSessionId))
                assertTrue("$label must carry the child thread-id", request.thread == listOf(threadIds[index]))
                assertTrue("$label must carry the parent prompt_cache_key", request.promptCacheKey == JsonPrimitive(parentSessionId))
            }
        }

        override fun close() {
            client.dispatcher.cancelAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private class SentRequest(
        val authorization: List<String>,
        val workspace: List<String>,
        val session: List<String>,
        val thread: List<String>,
        val promptCacheKey: JsonElement?,
    )

    private class MemoryStore(initial: CodexAccountState) : CodexAccountPersistence {
        private var state = initial
        override fun read() = state
        override fun write(state: CodexAccountState) {
            this.state = state
        }
    }
}
