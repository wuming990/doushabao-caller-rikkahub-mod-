package me.rerere.rikkahub.data.codex

import com.github.luben.zstd.Zstd
import java.io.Closeable
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CodexTrafficHttpTest {
    private enum class Reply(val code: Int, val detail: String = "") {
        OK(200), CUT(200), BAD_DONE(200), TOOL(415), LONG(415), STOPPED(415), ENCODING(400, "unsupported content-encoding zstd"),
        MEDIA(415, "unsupported media type"), PARAM(400, "invalid parameter: input"),
        AUTH(401), DENIED(403), LIMIT(429), BUSY(503)
    }

    private class Post(private val request: Request) {
        private val bytes = Buffer().also { request.body?.writeTo(it) }.readByteArray()

        fun verify(
            owner: String, compressed: Boolean = request.header("Content-Encoding") == "zstd", text: String = LARGE,
        ): ByteArray {
            assertEquals("POST", request.method)
            assertTrue(request.url.encodedPath.endsWith("/responses"))
            assertEquals(listOf("Bearer fake-$owner"), request.headers("Authorization"))
            assertEquals(listOf("demo-$owner"), request.headers("ChatGPT-Account-ID"))
            assertEquals(if (compressed) listOf("zstd") else emptyList(), request.headers("Content-Encoding"))
            val raw = if (compressed) {
                val buffer = ByteArray(256 * 1024)
                val size = Zstd.decompress(buffer, bytes)
                assertFalse(Zstd.isError(size))
                assertTrue(bytes.size < size)
                buffer.copyOf(size.toInt())
            } else bytes
            if (text == LARGE) assertTrue(raw.size > 8000)
            val input = Json.parseToJsonElement(raw.decodeToString()).jsonObject.getValue("input")
            assertTrue(input.toString().contains(text))
            return raw
        }
    }

    private class TrafficWire(cached: Boolean, private val replies: List<Reply>) : Closeable {
        val owner = if (cached) "b" else "a"
        val posts = CopyOnWriteArrayList<Post>()
        private val scope = AppScope().apply {
            val field = AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            field.isAccessible = true
            (field.get(this) as CoroutineScope).cancel()
            field.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .dns { throw UnknownHostException("offline fixture") }
            .addInterceptor { chain ->
                // The provider appends its quota observer AFTER injected interceptors. Terminate
                // this call after all application interceptors, before OkHttp auth/DNS/network.
                val field = chain.javaClass.getDeclaredField("interceptors").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val steps = field.get(chain) as MutableList<Interceptor>
                val boundary = steps.indexOfFirst { it.javaClass.name.startsWith("okhttp3.internal.") }
                steps.add(boundary, Interceptor { answer(it.request()) })
                chain.proceed(chain.request())
            }.build()

        private fun answer(request: Request): Response {
            val reply = replies.getOrNull(posts.size) ?: Reply.OK
            posts.add(Post(request))
            val event = when (reply) {
                Reply.OK -> DELTA + DONE
                Reply.BAD_DONE -> DELTA + """data: {"type":"response.output_item.done","item":{"type":"message","id":"m","status":"failed"}}""" + "\n\ndata: [DONE]\n\n"
                Reply.TOOL -> """data: {"type":"response.output_item.done","item":{"type":"function_call","call_id":"x","arguments":"{}"}}"""
                Reply.LONG -> "unsupported media type"+" ".repeat(5000)+DELTA
                Reply.STOPPED -> {runBlocking {repo.setEnabled(owner,false)};"unsupported media type"}
                Reply.CUT -> DELTA
                else -> "data: {\"type\":\"error\",\"error\":{\"message\":\"${reply.detail}\"}}\n\n"
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(reply.code).message("fixture").header("Content-Type", "text/event-stream")
                .header("x-codex-primary-used-percent", if (reply == Reply.OK) "24" else "12")
                .header("x-codex-secondary-used-percent", "37")
                .body(event.toResponseBody("text/event-stream".toMediaType())).build()
        }

        private val store = object : CodexAccountPersistence {
            var state = CodexAccountState(accounts = listOf("off", "a", "b", "c").map {
                CodexAccount(id = it, name = it, chatgptAccountId = "demo-$it", accessToken = "fake-$it",
                    userId = "user-$it", refreshToken = "rt-$it", expiresAt = Long.MAX_VALUE, enabled = it != "off")
            })
            override fun read() = state
            override fun write(state: CodexAccountState) { this.state = state }
        }
        val repo = CodexAccountRepository(store, client, Json).apply {
            cacheRoute.setEnabled(cached)
            if (cached) assertTrue(cacheRoute.selectStart(owner, accounts.value.map { it.id }) { true })
        }
        private val provider = CodexProvider(client, repo, Json, scope)
        private val compressed = ProviderSetting.Codex(uploadCompression = true, incrementalTransfer = false)
        private val params = TextGenerationParams(
            model = Model(modelId = "demo", inputModalities = listOf(Modality.TEXT, Modality.IMAGE)),
            sessionId = "traffic-test",
        )

        suspend fun send(
            compression: Boolean = true, whole: Boolean = false, agent: Boolean = false,
            messages: List<UIMessage> = listOf(UIMessage.user(LARGE)), cut: Boolean = false, lane: String? = null,
        ) {
            val setting = compressed.copy(uploadCompression = compression).apply { transferLane = lane }
            val args = if (agent) params.withCodexAgentCache(CodexAgentCache("traffic-child")) else params
            if (whole) {
                val message = provider.generateText(setting, messages, args).message
                assertEquals(cut, message.truncatedWithoutSentinel)
                assertEquals("ok", message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
            } else {
                val chunks = provider.streamText(setting, messages, args).toList()
                assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
                assertEquals(cut, chunks.filterIsInstance<StreamChunk.Finish>().last().terminatedWithoutSentinel)
            }
        }

        suspend fun rejectedDone(whole: Boolean) {
            if (whole) {
                val result = provider.generateText(compressed,listOf(UIMessage.user("text")),params)
                assertEquals("ok",result.message.parts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text})
                assertTrue(result.message.truncatedWithoutSentinel)
                assertEquals("incomplete:transport",result.finishReason)
            } else {
                val parts = provider.streamText(compressed,listOf(UIMessage.user("text")),params).toList()
                assertEquals("ok",parts.filterIsInstance<StreamChunk.TextDelta>().joinToString(""){it.text})
                val final = parts.filterIsInstance<StreamChunk.Finish>().single()
                assertTrue(final.terminatedWithoutSentinel)
                assertEquals("incomplete:transport",final.finishReason)
            }
        }
        suspend fun sendFromTable() {
            val memory = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            val manager = (memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }.set(this, mutableMapOf<String,Provider<*>>())
                registerProvider("codex", provider)
            }
            val target=params.model
            val settings=me.rerere.rikkahub.data.datastore.Settings(providers=listOf(compressed.copy(enabled=true,models=listOf(target))))
            val loop=me.rerere.rikkahub.data.ai.GenerationLoop(android.content.ContextWrapper(null),manager,Json)
            loop.generateText(settings=settings,model=target,assistant=me.rerere.rikkahub.data.model.Assistant(),
                messages=listOf(UIMessage.user(LARGE)),conversationId=kotlin.uuid.Uuid.parse("00000000-0000-4000-8000-000000000001"),
                inputTransformers=listOf(me.rerere.rikkahub.service.RoundTableProgress())).toList()
        }
        suspend fun failSend(expectedPosts: Int = 1) {
            val before = posts.size
            val failure = runCatching {
                provider.streamText(compressed, listOf(UIMessage.user(LARGE)), params).toList()
            }.exceptionOrNull()
            if (failure is CancellationException) throw failure
            assertTrue("HTTP rejection should reach the caller", failure is Exception)
            assertEquals(expectedPosts, posts.size - before)
        }

        fun verifyFallback(start: Int = 0) {
            val original = posts[start].verify(owner, true)
            assertArrayEquals(original, posts[start + 1].verify(owner, false))
        }

        suspend fun verifyQuota() {
            val rows = repo.accounts.first { accounts -> accounts.single { it.id == owner }.usage?.primary?.usedPercent == 24.0 }
            assertEquals(37.0, rows.single { it.id == owner }.usage!!.secondary!!.usedPercent, 0.0)
            assertTrue(rows.filterNot { it.id == owner }.all { it.usage == null })
        }

        override fun close() {
            scope.cancel()
            client.dispatcher.cancelAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun trial(vararg replies: Reply, cached: Boolean = false, test: suspend TrafficWire.() -> Unit): Unit = runBlocking {
        TrafficWire(cached, replies.toList()).use { wire -> withTimeout(20_000) { wire.test() } }
    }

    private fun firstPost(cached: Boolean = false, whole: Boolean = false, agent: Boolean = false) {
        for (compression in listOf(false, true)) trial(cached = cached) {
            send(compression, whole, agent)
            posts.single().verify(owner, compression, LARGE)
        }
    }

    @Test fun ordinaryFirstPostHasOnlyTheSelectedLogin() = firstPost()
    @Test fun cachedFirstPostHasOnlyTheManualLogin() = firstPost(cached = true)
    @Test fun wholeReplyKeepsTheSelectedLogin() = firstPost(whole = true)
    @Test fun cachedWholeReplyKeepsTheManualLogin() = firstPost(cached = true, whole = true)
    @Test fun childKeepsTheSelectedLogin() = firstPost(agent = true)
    @Test fun cachedChildKeepsTheManualLogin() = firstPost(cached = true, agent = true)

    @Test fun mixedToolErrorNeverReplays() = noReplay(Reply.TOOL)
    @Test fun trailingFrameNeverReplays() = noReplay(Reply.LONG)
    @Test fun disabledDuringUploadDoesNotRetry() = noReplay(Reply.STOPPED)
    @Test fun disabledDuringCachedUploadDoesNotRetry() = trial(Reply.STOPPED,cached=true) { failSend() }
    @Test fun tinyRequestRemainsPlain() = trial {
        send(messages = listOf(UIMessage.user("tiny")))
        posts.single().verify(owner, false, "tiny")
    }

    @Test fun compressedHistoryPreservesInlineImageAndText() = trial(cached = true) {
        val image = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="
        val history = listOf(
            UIMessage.user("image").copy(parts = listOf(UIMessagePart.Text("image"), UIMessagePart.Image(image))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("prior reply"))),
            UIMessage.user(LARGE),
        )
        send(compression = false, messages = history)
        send(messages = history)
        assertEquals(2, posts.size)
        val plain = posts[0].verify(owner, false, LARGE)
        assertTrue(plain.decodeToString().contains(image))
        assertTrue(plain.decodeToString().contains("prior reply"))
        assertArrayEquals(plain, posts[1].verify(owner, true, LARGE))
    }

    @Test fun explicitEncodingErrorRetriesPlainOnce() = trial(Reply.ENCODING) {
        send()
        assertEquals(2, posts.size)
        verifyFallback()
    }

    @Test fun unsupportedMediaRetriesPlainAndPreservesFinalQuota() = trial(Reply.MEDIA, cached = true) {
        send()
        assertEquals(2, posts.size)
        verifyFallback()
        verifyQuota()
    }

    @Test fun compressedReplyCreditsOnlyTheSelectedLogin() = trial {
        send()
        posts.single().verify(owner, true)
        verifyQuota()
    }

    @Test fun secondEncodingRejectionStopsAfterThePlainPost() = trial(Reply.MEDIA, Reply.MEDIA) {
        failSend(expectedPosts = 2)
        verifyFallback()
    }

    private fun noReplay(reply: Reply) = trial(reply) {
        failSend()
        posts.single().verify(owner, true, LARGE)
    }

    @Test fun invalidParameterIsNotAnEncodingError() = noReplay(Reply.PARAM)
    @Test fun unauthorizedIsNotReplayedByCompression() = noReplay(Reply.AUTH)
    @Test fun forbiddenIsNotReplayedByCompression() = noReplay(Reply.DENIED)
    @Test fun rateLimitIsNotReplayedByCompression() = noReplay(Reply.LIMIT)
    @Test fun unavailableIsNotReplayedByCompression() = noReplay(Reply.BUSY)

    @Test fun eofAfterTextNeverStartsANewPost() = trial(Reply.CUT) {
        send(cut = true)
        posts.single().verify(owner, true, LARGE)
    }

    @Test fun thirdFailureSwitchesOnceAndSuccessResetsTheNextSeries() = trial(
        Reply.BUSY, Reply.BUSY, Reply.BUSY, Reply.BUSY, Reply.BUSY, Reply.OK, Reply.BUSY, Reply.BUSY,
        cached = true,
    ) {
        repeat(3) { failSend() }
        assertEquals(3, posts.size)
        repeat(2) { failSend() }
        send(whole = true)
        repeat(2) { failSend() }
        send()
        assertEquals(9, posts.size)
        posts.forEachIndexed { i, post -> post.verify(if (i < 3) owner else "c", true, LARGE) }
    }

    @Test fun successfulPlainFallbackIsOneSuccessNotAThirdFailure() = trial(
        Reply.BUSY, Reply.BUSY, Reply.MEDIA, Reply.OK, Reply.BUSY, Reply.BUSY, cached = true,
    ) {
        repeat(2) { failSend() }
        send()
        assertEquals(4, posts.size)
        verifyFallback(2)
        repeat(2) { failSend() }
        send()
        assertEquals(7, posts.size)
        posts.take(2).forEach { it.verify(owner, true) }
        posts.drop(4).forEach { it.verify(owner) }
    }

    private companion object {
        val LARGE = "synthetic-正文-".repeat(2048)
        const val DELTA = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"ok\"}\n\n"
        const val DONE = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
    }
    @Test fun compressionRejectionNeverDisablesAnotherSeat() = trial(Reply.ENCODING, cached = true) {
        send(lane="run:first")
        verifyFallback()
        send(lane="run:other")
        posts.last().verify(owner,true)
        send(lane="run:first")
        posts.last().verify(owner,false)
    }

    @Test fun compressionOnlySeatsReceiveIndependentBackoffFromTheRealLoop() = trial(Reply.ENCODING,cached=true) {
        sendFromTable();verifyFallback()
        sendFromTable();posts.last().verify(owner,true)
    }

    @Test fun failedTextBeforeLegacyEndIsInterruptedInBothModes() = trial(Reply.BAD_DONE,Reply.BAD_DONE,cached=true) {
        rejectedDone(false);rejectedDone(true);assertEquals(2,posts.size)
    }
}
