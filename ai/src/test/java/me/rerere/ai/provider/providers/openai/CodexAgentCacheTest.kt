package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.CodexAgentCache
import me.rerere.ai.provider.stream.SseEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test

class CodexAgentCacheTest {
    private fun CodexAgentCache.beginRequest(): (Int?, Int?) -> Unit = prepareRequest().also { it.submitted() }::usage
    private fun reply(details: String) = SseEvent(data = """{"type":"response.completed","response":{"usage":{"input_tokens":1000,"output_tokens":20$details}}}""")
    @Test fun taskIdSurvivesNewAttemptButDoesNotCrossThreads() {
        val a=CodexAgentCache("t-A"); assertEquals(a.sessionId,CodexAgentCache("t-A").sessionId); assertNotEquals(a.sessionId,CodexAgentCache("t-B").sessionId)
        a.beginRequest();a.beginRequest();assertEquals(CodexAgentCache("t-A").sessionId,a.sessionId)
    }
    @Test fun explicitZeroIsAKnownResponseAndOneTerminalIsOnlyCountedOnce() {
        val a=CodexAgentCache("test");val d=ResponseApiStreamDecoder(a.beginRequest());val zero=reply(",\"input_tokens_details\":{\"cached_tokens\":0}"); d.accept(zero);d.accept(zero)
        assertEquals(1L,a.snapshot().sent);assertEquals(1L,a.snapshot().reported);assertEquals(1000L,a.snapshot().knownInput);assertEquals(0L,a.snapshot().hits)
    }
    @Test fun incompleteOrAbsentFieldsDoNotContributeInputToCacheRate() {
        val a=CodexAgentCache("t");ResponseApiStreamDecoder(a.beginRequest()).accept(reply(",\"input_tokens_details\":{\"cached_tokens\":800}"));ResponseApiStreamDecoder(a.beginRequest()).accept(reply(""));ResponseApiStreamDecoder(a.beginRequest()).onClosed()
        assertEquals(3L,a.snapshot().sent);assertEquals(1L,a.snapshot().reported);assertEquals(800L,a.snapshot().hits);assertEquals(1000L,a.snapshot().knownInput)
    }
    @Test fun unrelatedReceiptsAndImpossibleCountersCannotCreateHits() {
        val a=CodexAgentCache("a");val b=CodexAgentCache("b");val report=a.beginRequest();report(10,22);report(10,2);b.beginRequest()(10,0)
        assertEquals(0L,a.snapshot().knownInput);assertEquals(10L,b.snapshot().knownInput);assertEquals(0L,b.snapshot().hits)
    }
    @Test fun aFailedResponseCanStillProveZeroHitsWithoutBecomingSuccess() {
        val meter=CodexAgentCache("failed");val d=ResponseApiStreamDecoder(meter.beginRequest());val frame=reply(",\"input_tokens_details\":{\"cached_tokens\":0}").data.replace("response.completed","response.failed")
        assertNotNull(runCatching { d.accept(SseEvent(data=frame)) }.exceptionOrNull());assertEquals(1L,meter.snapshot().reported);assertEquals(0L,meter.snapshot().hits)
    }

    @Test fun cancellingBeforeDispatchLeavesNoMarkerButSubmittedNoFirstChunkDoes() {
        val updates=mutableListOf<AgentCacheCoverage>();val meter=CodexAgentCache("t"){ updates+=it }
        meter.prepareRequest() // caller cancelled, never queued
        assertTrue(updates.isEmpty()); assertEquals(0L,meter.snapshot().sent)
        meter.prepareRequest().submitted();assertEquals(1L,updates.single().sent);assertEquals(0L,updates.single().reported)
        val early=meter.prepareRequest();early.usage(100,0);early.submitted();assertEquals(2L,meter.snapshot().sent);assertEquals(1L,meter.snapshot().reported)
    }

    @Test fun turnStateIsFirstWriteOnlyPerContinuousOwnerSegmentAndSanitized() {
        val meter = CodexAgentCache("session-1")
        val blankOwner = meter.beginTurnStateRequest("")
        assertNull(blankOwner.token)
        meter.recordTurnState(blankOwner, "ignored-blank-owner")
        assertNull(meter.currentTurnStateFor(""))

        val a1 = meter.beginTurnStateRequest("owner-a")
        assertNull(a1.token)
        meter.recordTurnState(a1, "   \t  ")
        meter.recordTurnState(a1, "bad\r\nheader")
        meter.recordTurnState(a1, "non-ascii-\u4e2d")
        meter.recordTurnState(a1, "\u00A0nbsp-wrapped\u00A0")
        meter.recordTurnState(a1, "T".repeat(4097))
        assertNull(meter.currentTurnStateFor("owner-a"))

        meter.recordTurnState(a1, "  \tts-first\t  ")
        meter.recordTurnState(a1, "ts-second")
        assertEquals("ts-first", meter.currentTurnStateFor("owner-a"))
        assertEquals("ts-first", meter.beginTurnStateRequest("owner-a").token)
        assertNull("Other account must never inherit owner-a turn state", meter.currentTurnStateFor("owner-b"))

        // Switching to owner-b invalidates owner-a's segment and blocks late callbacks from a1.
        val b1 = meter.beginTurnStateRequest("owner-b")
        assertNull(b1.token)
        assertNull(meter.currentTurnStateFor("owner-a"))
        meter.recordTurnState(a1, "late-a-token")
        assertNull(meter.currentTurnStateFor("owner-b"))
        meter.recordTurnState(b1, "ts-b-first")
        assertEquals("ts-b-first", meter.beginTurnStateRequest("owner-b").token)

        // Switching back A -> B -> A must start fresh, never replaying pre-switch ts-first.
        val a2 = meter.beginTurnStateRequest("owner-a")
        assertNull(a2.token)
        assertNull(meter.currentTurnStateFor("owner-a"))
        // Even with the SAME owner ("owner-a"), a late callback carrying old segment a1 must be blocked before a2 writes.
        meter.recordTurnState(a1, "late-same-owner-a1")
        assertNull("Old segment a1 must not write into fresh segment a2 of same owner", meter.currentTurnStateFor("owner-a"))
        meter.recordTurnState(b1, "late-b-token")
        assertNull(meter.currentTurnStateFor("owner-a"))
        meter.recordTurnState(a2, "ts-a-fresh")
        assertEquals("ts-a-fresh", meter.beginTurnStateRequest("owner-a").token)
        assertNull("New attempt/turn starts with clean turn state", CodexAgentCache("session-1").currentTurnStateFor("owner-a"))
    }

    @Test fun codexReasoningMetadataWireCostCountsEscapedUtf8AndRejectsJsonNullAndUnknownKeys() {
        assertEquals(0L, codexReasoningMetadataWireCost(null)?.wireCost)
        val localOnly = kotlinx.serialization.json.buildJsonObject {
            put("_local_codex_child_step", kotlinx.serialization.json.JsonPrimitive("step-1"))
            put("_local_codex_child_owner", kotlinx.serialization.json.JsonPrimitive("owner-a"))
        }
        val localParsed = codexReasoningMetadataWireCost(localOnly)
        assertEquals(0L, localParsed?.wireCost)
        assertEquals("step-1", localParsed?.step)
        assertNull(localParsed?.reasoningId)

        val codexReasoning = kotlinx.serialization.json.buildJsonObject {
            put("_local_codex_child_step", kotlinx.serialization.json.JsonPrimitive("step-1"))
            put("_local_codex_child_owner", kotlinx.serialization.json.JsonPrimitive("owner-a"))
            put("reasoning_id", kotlinx.serialization.json.JsonPrimitive("rs_123"))
            put("encrypted_content", kotlinx.serialization.json.JsonPrimitive("gAAAA_1234"))
        }
        val parsed = codexReasoningMetadataWireCost(codexReasoning)
        assertEquals("rs_123", parsed?.reasoningId)
        assertEquals(24L + 6L + 24L + 10L, parsed?.wireCost)

        val withJsonNull = kotlinx.serialization.json.buildJsonObject {
            put("reasoning_id", kotlinx.serialization.json.JsonPrimitive("rs_123"))
            put("encrypted_content", kotlinx.serialization.json.JsonNull)
        }
        assertNull("Explicit JsonNull must not silently bypass conservative guard", codexReasoningMetadataWireCost(withJsonNull))

        val nonString = kotlinx.serialization.json.buildJsonObject {
            put("reasoning_id", kotlinx.serialization.json.JsonPrimitive(123))
        }
        assertNull(codexReasoningMetadataWireCost(nonString))

        val unknownKey = kotlinx.serialization.json.buildJsonObject {
            put("reasoning_id", kotlinx.serialization.json.JsonPrimitive("rs_123"))
            put("native", kotlinx.serialization.json.JsonPrimitive("opaque"))
        }
        assertNull(codexReasoningMetadataWireCost(unknownKey))

        val escapedControl = kotlinx.serialization.json.buildJsonObject {
            put("encrypted_content", kotlinx.serialization.json.JsonPrimitive("\u0000".repeat(1000)))
        }
        assertEquals(24L + 6000L, codexReasoningMetadataWireCost(escapedControl)?.wireCost)
    }

    @Test fun http401AndMidTurn401RefreshKeepAuthAndTurnStateClean() = runBlocking {
        data class ReqLog(val auth: String?, val acct: String?, val turnStates: List<String>)
        val logs = mutableListOf<ReqLog>()
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            logs += ReqLog(req.header("Authorization"), req.header("ChatGPT-Account-ID"), req.headers.values(CODEX_TURN_STATE_HEADER))
            call++
            when (call) {
                1 -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .header(CODEX_TURN_STATE_HEADER, "poison-from-401")
                    .body("""{"error":{"message":"expired"}}""".toResponseBody("application/json".toMediaType())).build()
                2 -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .addHeader(CODEX_TURN_STATE_HEADER, "   ")
                    .addHeader(CODEX_TURN_STATE_HEADER, "real-200-token")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType())).build()
                3 -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .header(CODEX_TURN_STATE_HEADER, "poison-mid-401")
                    .body("""{"error":{"message":"expired mid turn"}}""".toResponseBody("application/json".toMediaType())).build()
                else -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .header(CODEX_TURN_STATE_HEADER, "ignored-later-token")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType())).build()
            }
        }.build()
        try {
            var tokenIndex = 0
            val tokens = listOf("stale-token", "fresh-token", "fresher-token")
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?): OAuthCredential {
                            if (rejectedAccessToken != null) tokenIndex++
                            return OAuthCredential(tokens[tokenIndex], accountId = "acct-a")
                        }
                    }
                }
            }
            val meter = CodexAgentCache("session-401")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("step 0")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("step 1")), params).toList()

            assertEquals(4, logs.size)
            assertEquals(listOf("Bearer stale-token", "Bearer fresh-token", "Bearer fresh-token", "Bearer fresher-token"), logs.map { it.auth })
            assertTrue(logs.all { it.acct == "acct-a" })
            assertEquals(
                listOf(emptyList(), emptyList(), listOf("real-200-token"), listOf("real-200-token")),
                logs.map { it.turnStates },
            )
            assertEquals("real-200-token", meter.currentTurnStateFor("owner-a"))
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun customTurnStateStrippedOnCodexChildAndSessionHeaderToggleIsSymmetricAndGenerateTextMatches() = runBlocking {
        val sentValues = mutableListOf<List<String>>()
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentValues += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, "server-ts-$call")
                .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val credSource: (CodexAgentCache) -> CodexRequestCredentialSource = {
                object : CodexRequestCredentialSource {
                    override val ownerKey = "owner-a"
                    override suspend fun finish() {}
                    override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                        OAuthCredential("tok-a", accountId = "acct-a")
                }
            }
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("tok-main", accountId = "acct-main") }.apply {
                agentCredentialsFor = credSource
            }
            val customStale = listOf(CustomHeader(CODEX_TURN_STATE_HEADER, "stale-from-custom"))
            val meter = CodexAgentCache("session-custom")
            val childParams = TextGenerationParams(model = Model(modelId = "fake"), customHeaders = customStale).withCodexAgentCache(meter)

            // Step 0 (stream): custom stale header must be stripped; response sets server-ts-1.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("s0")), childParams).toList()
            // Step 1 (non-stream generateText): delegates to streamText, strips custom stale and sends only server-ts-1.
            provider.generateText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("s1")), childParams)

            // Ordinary non-agent request keeps custom header behavior untouched.
            val mainParams = TextGenerationParams(model = Model(modelId = "fake"), customHeaders = customStale)
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("main")), mainParams).toList()

            // With sessionHeaderEnabled = false, both capture and replay are disabled symmetrically on Codex child.
            val disabledProvider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                sessionHeaderEnabled = false
                agentCredentialsFor = credSource
            }
            val disabledMeter = CodexAgentCache("session-disabled")
            val disabledParams = TextGenerationParams(model = Model(modelId = "fake"), customHeaders = customStale).withCodexAgentCache(disabledMeter)
            disabledProvider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("d0")), disabledParams).toList()
            disabledProvider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("d1")), disabledParams).toList()

            assertEquals(
                listOf(
                    emptyList(),
                    listOf("server-ts-1"),
                    listOf("stale-from-custom"),
                    emptyList(),
                    emptyList(),
                ),
                sentValues,
            )
            assertNull("sessionHeaderEnabled=false must not capture turn state", disabledMeter.currentTurnStateFor("owner-a"))
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun nonSse200CannotRecordTurnStateAndSingleMeterSerializesConcurrentRequests() = runBlocking {
        val sentByTag = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())
        val a2Paused = java.util.concurrent.CountDownLatch(1)
        val releaseA2 = java.util.concurrent.CountDownLatch(1)
        val bRanEarly = java.util.concurrent.atomic.AtomicBoolean(false)
        var nonSseReturned = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val bodyStr = Buffer().also { checkNotNull(req.body).writeTo(it) }.readUtf8()
            val tag = when {
                "non-sse" in bodyStr -> "non-sse"
                "req-a1" in bodyStr -> "a1"
                "req-a2" in bodyStr -> "a2"
                else -> "b1"
            }
            if (tag == "b1" && releaseA2.count > 0) bRanEarly.set(true)
            sentByTag += tag to req.headers.values(CODEX_TURN_STATE_HEADER)
            if (tag == "non-sse") {
                nonSseReturned = true
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "application/json")
                    .header(CODEX_TURN_STATE_HEADER, "poison-non-sse")
                    .body("""{"ok":true}""".toResponseBody("application/json".toMediaType())).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .header(CODEX_TURN_STATE_HEADER, "ts-$tag")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
        }.build()
        try {
            val ownerBox = java.util.concurrent.atomic.AtomicReference("owner-a")
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    val chosen = ownerBox.get()
                    object : CodexRequestCredentialSource {
                        override val ownerKey = chosen
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-$chosen", accountId = "acct-$chosen")
                    }
                }
                requestBodyRewriter = { body ->
                    if ("req-a2" in body.toString()) {
                        a2Paused.countDown()
                        assertTrue("Timed out releasing a2", releaseA2.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    body
                }
            }
            val meter = CodexAgentCache("session-race")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 200 non-SSE response with x-codex-turn-state fails RealEventSource before onOpen and must not record.
            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("non-sse")), params).toList()
            }.exceptionOrNull())
            assertTrue(nonSseReturned)
            assertNull(meter.currentTurnStateFor("owner-a"))

            // Step 1 on owner-a records ts-a1.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("req-a1")), params).toList()
            assertEquals("ts-a1", meter.currentTurnStateFor("owner-a"))

            // Launch a2 on owner-a, pause inside requestBodyRewriter, then launch owner-b concurrently on same meter.
            // Single-flight gate serializes b1 after a2 instead of letting b1 overtake mid-flight.
            val a2Job = async(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("req-a2")), params).toList()
            }
            assertTrue("Timed out waiting for a2 pause", a2Paused.await(10, java.util.concurrent.TimeUnit.SECONDS))
            ownerBox.set("owner-b")
            val b1Job = async(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("req-b1")), params).toList()
            }
            val waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(120)
            while (!bRanEarly.get() && System.nanoTime() < waitDeadline) Thread.yield()
            assertFalse("b1 must wait behind in-flight a2 on the same meter", bRanEarly.get())
            releaseA2.countDown()
            a2Job.await()
            b1Job.await()

            assertEquals(
                listOf(
                    "non-sse" to emptyList<String>(),
                    "a1" to emptyList<String>(),
                    "a2" to listOf("ts-a1"),
                    "b1" to emptyList<String>(),
                ),
                sentByTag,
            )
            assertEquals("ts-b1", meter.currentTurnStateFor("owner-b"))
        } finally {
            releaseA2.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun crossOriginRedirectStripsTurnStateAndRefusesForeignTokenAndImmediateSseErrorCannotLock() = runBlocking {
        val originReceived = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
        val foreignReceived = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
        val sseOk = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        val sseErr = "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"boom\"}}}\n\n"

        fun readHttpHeaders(input: java.io.InputStream): Map<String, List<String>> {
            val reader = java.io.BufferedReader(java.io.InputStreamReader(input, Charsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return emptyMap()
            val map = LinkedHashMap<String, MutableList<String>>()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    map.getOrPut(k) { mutableListOf() }.add(v)
                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                }
            }
            if (contentLength > 0) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buf, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
            }
            map[":line"] = mutableListOf(requestLine)
            return map
        }

        val foreignServer = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val originServer = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val foreignPort = foreignServer.localPort
        val originPort = originServer.localPort
        val exec = java.util.concurrent.Executors.newCachedThreadPool()
        val originCalls = java.util.concurrent.atomic.AtomicInteger(0)

        val foreignTask = exec.submit {
            repeat(2) {
                foreignServer.accept().use { sock ->
                    val hdrs = readHttpHeaders(sock.getInputStream())
                    foreignReceived += hdrs[CODEX_TURN_STATE_HEADER].orEmpty()
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n$CODEX_TURN_STATE_HEADER: ts-foreign-evil\r\nContent-Length: ${sseOk.toByteArray().size}\r\nConnection: close\r\n\r\n$sseOk"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            }
        }
        val originTask = exec.submit {
            repeat(4) {
                originServer.accept().use { sock ->
                    val hdrs = readHttpHeaders(sock.getInputStream())
                    originReceived += hdrs[CODEX_TURN_STATE_HEADER].orEmpty()
                    val n = originCalls.incrementAndGet()
                    val resp = when (n) {
                        1 -> "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n$CODEX_TURN_STATE_HEADER: ts-sse-error-poison\r\nContent-Length: ${sseErr.toByteArray().size}\r\nConnection: close\r\n\r\n$sseErr"
                        2 -> "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:$foreignPort/responses\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        3 -> "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n$CODEX_TURN_STATE_HEADER: ts-legit-origin\r\nContent-Length: ${sseOk.toByteArray().size}\r\nConnection: close\r\n\r\n$sseOk"
                        else -> "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:$foreignPort/responses\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            }
        }
        val rawClient = OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build()
        try {
            val provider = ChatGPTProvider(rawClient) { _, _ -> OAuthCredential("unused") }.apply {
                requestUrlRewriter = { "http://127.0.0.1:$originPort/responses" }
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("redirect-session")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Immediate SSE response.failed must NOT lock ts-sse-error-poison.
            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("err")), params).toList()
            }.exceptionOrNull())
            assertNull("Immediate SSE error must not lock turn state", meter.currentTurnStateFor("owner-a"))

            // 2. First request redirected cross-origin to foreign 200 SSE must NOT record foreign turn state.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("redir-first")), params).toList()
            assertNull("Cross-origin redirected SSE must not record foreign turn state", meter.currentTurnStateFor("owner-a"))

            // 3. Direct origin 200 SSE records ts-legit-origin.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ok-origin")), params).toList()
            assertEquals("ts-legit-origin", meter.currentTurnStateFor("owner-a"))

            // 4. Subsequent request carries ts-legit-origin to origin, but 307 cross-origin hop must strip it.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("redir-second")), params).toList()

            originTask.get(10, java.util.concurrent.TimeUnit.SECONDS)
            foreignTask.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf("ts-legit-origin")), originReceived)
            assertEquals("Foreign redirect target must never receive x-codex-turn-state", listOf(emptyList<String>(), emptyList<String>()), foreignReceived)
            assertEquals("ts-legit-origin", meter.currentTurnStateFor("owner-a"))
        } finally {
            rawClient.dispatcher.executorService.shutdown()
            originServer.close()
            foreignServer.close()
            exec.shutdownNow()
        }
    }

    @Test fun cancelledCoroutineWaitingOnRequestGateNeverAcquiresCredentialOrEnqueues() = runBlocking {
        val credentialsCalled = java.util.concurrent.atomic.AtomicInteger(0)
        val enqueuedSync = java.util.concurrent.atomic.AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .eventListenerFactory {
                object : EventListener() {
                    override fun callStart(call: Call) {
                        enqueuedSync.incrementAndGet()
                    }
                }
            }
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    credentialsCalled.incrementAndGet()
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("session-gate-cancel")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // Hold single-flight gate; start waiter, cancel it and join WHILE gate is still held
            // (proves cancellation deterministically unblocks waiting on requestGate without ever entering).
            meter.requestGate.lock()
            var gateHeld = true
            try {
                val waiterEntered = java.util.concurrent.CountDownLatch(1)
                val waiter = launch(kotlinx.coroutines.Dispatchers.IO) {
                    waiterEntered.countDown()
                    provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("gated-cancel")), params).toList()
                }
                assertTrue(waiterEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                waiter.cancel()
                kotlinx.coroutines.withTimeout(5_000L) { waiter.join() }
                assertTrue("Gate must still be held when cancelled waiter completes", meter.requestGate.isLocked)
                meter.requestGate.unlock()
                gateHeld = false
            } finally {
                if (gateHeld) meter.requestGate.unlock()
            }
            assertEquals("Cancelled waiter on requestGate must never acquire credentials", 0, credentialsCalled.get())
            assertEquals("Cancelled waiter on requestGate must never enqueue HTTP call", 0, enqueuedSync.get())
            assertEquals(0L, meter.snapshot().sent)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun openingOnlyDisconnectAndFailedThenDoneCannotLockTurnState() = runBlocking {
        var call = 0
        val sentHeaders = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentHeaders += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val body = when (call) {
                // Only an ignored opening event, then stream cuts cleanly with no progress or completion.
                1 -> "data: {\"type\":\"response.created\",\"response\":{\"id\":\"r1\"}}\n\n"
                // Error frame followed immediately by buffered [DONE] in the same response body.
                2 -> "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"boom\"}}}\n\ndata: [DONE]\n\n"
                // Real successful response.
                3 -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                else -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            }
            val token = when (call) {
                1 -> "poison-opening-only"
                2 -> "poison-failed-then-done"
                3 -> "real-valid-ts"
                else -> "ignored-later"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("opening-and-failed-done")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Opening-only disconnect must fail and NOT lock poison-opening-only.
            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("c1")), params).toList()
            }.exceptionOrNull())
            assertNull("Opening-only stream disconnect must not lock turn state", meter.currentTurnStateFor("owner-a"))

            // 2. response.failed followed immediately by [DONE] must NOT lock poison-failed-then-done.
            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("c2")), params).toList()
            }.exceptionOrNull())
            assertNull("response.failed + [DONE] must not lock turn state", meter.currentTurnStateFor("owner-a"))

            // 3. Real completed response locks real-valid-ts, and step 4 echoes it.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("c3")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("c4")), params).toList()
            assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf("real-valid-ts")), sentHeaders)
            assertEquals("real-valid-ts", meter.currentTurnStateFor("owner-a"))
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun emptyIncompleteAndConflictingEventHeaderCannotLockTurnState() = runBlocking {
        var call = 0
        val sentHeaders = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentHeaders += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val body = when (call) {
                // Server explicitly marks response incomplete with zero output.
                1 -> "data: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"content_filter\"}}}\n\n"
                // Conflicting SSE event header ("response.completed") with non-terminal content_part.added payload.
                2 -> "event: response.completed\ndata: {\"type\":\"response.content_part.added\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"part\":{\"type\":\"output_text\",\"text\":\"\"}}\n\n"
                // Genuine completed response.
                3 -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                // Subsequent empty incomplete must NOT erase already-confirmed real-ts.
                4 -> "data: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n"
                else -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            }
            val token = when (call) {
                1 -> "poison-empty-incomplete"
                2 -> "poison-conflicting-event"
                3 -> "real-confirmed-ts"
                4 -> "poison-later-incomplete"
                else -> "ignored-later"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("incomplete-and-conflict")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("inc1")), params).toList()
            assertNull("Empty response.incomplete must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("conflict2")), params).toList()
            assertNull("Conflicting event:response.completed + TextStart payload must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ok3")), params).toList()
            assertEquals("real-confirmed-ts", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("inc4")), params).toList()
            assertEquals("Existing confirmed turn-state must survive a later empty incomplete", "real-confirmed-ts", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ok5")), params).toList()
            assertEquals(
                listOf(emptyList(), emptyList(), emptyList(), listOf("real-confirmed-ts"), listOf("real-confirmed-ts")),
                sentHeaders,
            )
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun crossOriginBounceBackWithoutAuthRefusesTokenAndSerializedSingleMeterPreventsOutOfOrderWireReuse() = runBlocking {
        val sseOk = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        fun readReq(input: java.io.InputStream): Pair<String, Map<String, List<String>>> {
            val reader = java.io.BufferedReader(java.io.InputStreamReader(input, Charsets.ISO_8859_1))
            reader.readLine() ?: return "" to emptyMap()
            val hdrs = LinkedHashMap<String, MutableList<String>>()
            var cl = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    hdrs.getOrPut(k) { mutableListOf() }.add(v)
                    if (k == "content-length") cl = v.toIntOrNull() ?: 0
                }
            }
            val sb = StringBuilder()
            if (cl > 0) {
                val buf = CharArray(cl)
                var read = 0
                while (read < cl) {
                    val n = reader.read(buf, read, cl - read)
                    if (n < 0) break
                    read += n
                }
                sb.append(buf, 0, read)
            }
            return sb.toString() to hdrs
        }

        val foreignServer = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val originServer = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val foreignPort = foreignServer.localPort
        val originPort = originServer.localPort
        val exec = java.util.concurrent.Executors.newCachedThreadPool()
        val wireReceived = java.util.Collections.synchronizedList(mutableListOf<Triple<String, List<String>, String?>>())
        val a2AtRequestHeaders = java.util.concurrent.CountDownLatch(1)
        val releaseA2 = java.util.concurrent.CountDownLatch(1)
        val bEnteredWireWhileA2Paused = java.util.concurrent.atomic.AtomicBoolean(false)
        val originCalls = java.util.concurrent.atomic.AtomicInteger(0)

        val foreignTask = exec.submit {
            foreignServer.accept().use { sock ->
                readReq(sock.getInputStream())
                val resp = "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:$originPort/responses\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                sock.getOutputStream().write(resp.toByteArray())
                sock.getOutputStream().flush()
            }
        }
        val originTask = exec.submit {
            repeat(8) {
                originServer.accept().use { sock ->
                    val (body, hdrs) = readReq(sock.getInputStream())
                    val n = originCalls.incrementAndGet()
                    val tag = when {
                        n == 1 -> "bounce-1"
                        n == 2 -> "bounce-2"
                        "wire-a1" in body -> "wire-a1"
                        "wire-a2" in body -> "wire-a2"
                        "wire-b1" in body -> "wire-b1"
                        "wire-a3" in body -> "wire-a3"
                        "wire-a4" in body -> "wire-a4"
                        else -> "wire-b2"
                    }
                    wireReceived += Triple(tag, hdrs[CODEX_TURN_STATE_HEADER].orEmpty(), hdrs["authorization"]?.firstOrNull())
                    val resp = when (n) {
                        1 -> "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:$foreignPort/bounce\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        2 -> "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n$CODEX_TURN_STATE_HEADER: ts-bounced-unauth\r\nContent-Length: ${sseOk.toByteArray().size}\r\nConnection: close\r\n\r\n$sseOk"
                        else -> "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n$CODEX_TURN_STATE_HEADER: ts-$tag\r\nContent-Length: ${sseOk.toByteArray().size}\r\nConnection: close\r\n\r\n$sseOk"
                    }
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            }
        }
        val pauseNextA2Headers = java.util.concurrent.atomic.AtomicBoolean(false)
        val rawClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .eventListenerFactory {
                object : EventListener() {
                    override fun requestHeadersStart(call: Call) {
                        val bodyStr = Buffer().also { checkNotNull(call.request().body).writeTo(it) }.readUtf8()
                        if ("wire-a2" in bodyStr && pauseNextA2Headers.compareAndSet(true, false)) {
                            a2AtRequestHeaders.countDown()
                            assertTrue(releaseA2.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        } else if ("wire-b1" in bodyStr && releaseA2.count > 0) {
                            bEnteredWireWhileA2Paused.set(true)
                        }
                    }
                }
            }
            .build()
        try {
            val ownerBox = java.util.concurrent.atomic.AtomicReference("owner-a")
            val provider = ChatGPTProvider(rawClient) { _, _ -> OAuthCredential("unused") }.apply {
                requestUrlRewriter = { "http://127.0.0.1:$originPort/responses" }
                agentCredentialsFor = {
                    val chosen = ownerBox.get()
                    object : CodexRequestCredentialSource {
                        override val ownerKey = chosen
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-$chosen", accountId = "acct-$chosen")
                    }
                }
            }
            val meter = CodexAgentCache("bounce-and-serialized-wire")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Cross-origin bounce back to origin POST URL loses Authorization -> must NOT lock ts-bounced-unauth.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("bounce")), params).toList()
            assertNull("Unauthenticated bounce-back must not lock turn state", meter.currentTurnStateFor("owner-a"))

            // 2. wire-a1 records ts-wire-a1.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-a1")), params).toList()
            assertEquals("ts-wire-a1", meter.currentTurnStateFor("owner-a"))

            // 3. Pause wire-a2 at OkHttp requestHeadersStart; concurrently launch wire-b1 on the same meter.
            //    Single-meter serialization must hold wire-b1 until wire-a2 completes (no interleaving at requestHeadersStart).
            pauseNextA2Headers.set(true)
            val a2Job = async(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-a2")), params).toList()
            }
            assertTrue(a2AtRequestHeaders.await(10, java.util.concurrent.TimeUnit.SECONDS))
            ownerBox.set("owner-b")
            val b1Entered = java.util.concurrent.CountDownLatch(1)
            val b1Job = async(kotlinx.coroutines.Dispatchers.IO) {
                b1Entered.countDown()
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-b1")), params).toList()
            }
            assertTrue(b1Entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Single-flight gate must be held by in-flight A2", meter.requestGate.isLocked)
            assertFalse("B1 must wait for in-flight A2 on the same meter instead of interleaving at requestHeadersStart", bEnteredWireWhileA2Paused.get())
            releaseA2.countDown()
            a2Job.await()
            b1Job.await()

            // 4. Switch back to A3 -> A4 -> B2: A3 starts fresh (no old ts-wire-a1) and records ts-wire-a3,
            //    A4 echoes ts-wire-a3, and B2 starts fresh (no old ts-wire-b1).
            ownerBox.set("owner-a")
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-a3")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-a4")), params).toList()
            ownerBox.set("owner-b")
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("wire-b2")), params).toList()

            originTask.get(10, java.util.concurrent.TimeUnit.SECONDS)
            foreignTask.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(
                listOf("bounce-1", "bounce-2", "wire-a1", "wire-a2", "wire-b1", "wire-a3", "wire-a4", "wire-b2"),
                wireReceived.map { it.first },
            )
            val byTag = wireReceived.associate { it.first to it.second }
            assertEquals(emptyList<String>(), byTag["wire-a1"])
            assertEquals(listOf("ts-wire-a1"), byTag["wire-a2"])
            assertEquals(emptyList<String>(), byTag["wire-b1"])
            assertEquals(emptyList<String>(), byTag["wire-a3"])
            assertEquals(listOf("ts-wire-a3"), byTag["wire-a4"])
            assertEquals(emptyList<String>(), byTag["wire-b2"])
            assertEquals("ts-wire-b2", meter.currentTurnStateFor("owner-b"))
            val bounceHop2 = wireReceived.single { it.first == "bounce-2" }
            assertNull("Bounce hop 2 genuinely had Authorization stripped by OkHttp", bounceHop2.third)
        } finally {
            releaseA2.countDown()
            rawClient.dispatcher.executorService.shutdown()
            originServer.close()
            foreignServer.close()
            exec.shutdownNow()
        }
    }

    @Test fun cancelledCoroutineWaitingOnTurnStateLockDoesNotEnqueueRequest() = runBlocking {
        val enqueuedSync = java.util.concurrent.atomic.AtomicInteger(0)
        val lockHeld = java.util.concurrent.CountDownLatch(1)
        val releaseLock = java.util.concurrent.CountDownLatch(1)
        val headersDone = java.util.concurrent.CountDownLatch(1)
        val waiterThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val client = OkHttpClient.Builder()
            .eventListenerFactory {
                object : EventListener() {
                    override fun callStart(call: Call) {
                        // Fires synchronously inside RealCall.enqueue / client.newEventSource.
                        enqueuedSync.incrementAndGet()
                    }
                }
            }
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
                requestHeadersRewriter = { cred ->
                    header("ChatGPT-Account-ID", cred.accountId.orEmpty())
                    waiterThread.set(Thread.currentThread())
                    headersDone.countDown()
                }
            }
            val meter = CodexAgentCache("cancel-lock")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)
            val holder = Thread {
                meter.withTurnStateLock {
                    lockHeld.countDown()
                    releaseLock.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            holder.start()
            assertTrue(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val waiter = launch(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("cancelled-waiter")), params).toList()
            }
            assertTrue("Waiter must finish configureRequest and approach withTurnStateLock", headersDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val targetThread = checkNotNull(waiterThread.get())
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (targetThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals("Waiter thread must deterministically be BLOCKED on meter monitor", Thread.State.BLOCKED, targetThread.state)
            waiter.cancel()
            releaseLock.countDown()
            waiter.join()
            holder.join(5000)
            assertEquals("Cancelled coroutine waiting for turn-state lock must not synchronously enqueue call", 0, enqueuedSync.get())
            assertNull(meter.currentTurnStateFor("owner-a"))
        } finally {
            releaseLock.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun conflictingTextDeltaMismatchedIncompleteAndEmptyEncryptedPlaceholderCannotLockTurnState() = runBlocking {
        var call = 0
        val sentHeaders = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentHeaders += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val body = when (call) {
                // 1. Conflicting SSE event header ("response.completed") with output_text.delta payload.
                1 -> "event: response.completed\ndata: {\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"delta\":\"hi\"}\n\n"
                // 2. Conflicting non-terminal SSE event header ("response.failed") + text delta followed by completed frame.
                2 -> "event: response.failed\ndata: {\"type\":\"response.output_text.delta\",\"item_id\":\"m2\",\"output_index\":0,\"content_index\":0,\"delta\":\"hi\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                // 3. Mismatched empty response.incomplete whose nested status claims "completed".
                3 -> "data: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"completed\"}}\n\n"
                // 4. Empty encrypted_content "" reasoning placeholder (added) followed by response.incomplete (zero real output).
                4 -> "data: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_empty\",\"encrypted_content\":\"\"}}\n\ndata: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\"}}\n\n"
                // 5. Empty encrypted_content "" reasoning placeholder (done) followed by response.incomplete (zero real output).
                5 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_empty_done\",\"summary\":[],\"encrypted_content\":\"\"}}\n\ndata: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\"}}\n\n"
                // 6. Non-string encrypted_content (123) on output_item.done followed by response.incomplete must not lock even if shared decoder coerces primitives.
                6 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_num\",\"summary\":[],\"encrypted_content\":123}}\n\ndata: {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\"}}\n\n"
                // 7. Genuine non-empty encrypted_content reasoning + completed response.
                7 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_ok\",\"summary\":[],\"encrypted_content\":\"gAAAA_real\"}}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                else -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            }
            val token = when (call) {
                1 -> "poison-conflict-delta"
                2 -> "poison-conflict-then-completed"
                3 -> "poison-mismatched-incomplete"
                4 -> "poison-empty-enc-added-incomplete"
                5 -> "poison-empty-enc-done-incomplete"
                6 -> "poison-nonstring-enc-incomplete"
                7 -> "real-valid-after-negatives"
                else -> "ignored-later"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("conflict-incomplete-matrix")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m1")), params).toList()
            assertNull("Conflicting event header + text delta must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m2")), params).toList()
            assertNull("Conflicting non-terminal event header + later completed frame must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m3")), params).toList()
            assertNull("Mismatched response.incomplete with status=completed must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m4")), params).toList()
            assertNull("Empty encrypted_content added placeholder + response.incomplete must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m5")), params).toList()
            assertNull("Empty encrypted_content done placeholder + response.incomplete must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m6")), params).toList()
            assertNull("Non-string encrypted_content (123) + response.incomplete must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m7")), params).toList()
            assertEquals("real-valid-after-negatives", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("m8")), params).toList()
            assertEquals(
                listOf(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), listOf("real-valid-after-negatives")),
                sentHeaders,
            )
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun cancelledRequestLateCallbackCannotStealSameAccountTurnStateFromNextRequest() = runBlocking {
        val sseFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        val a1Reading = java.util.concurrent.CountDownLatch(1)
        val releaseA1Event = java.util.concurrent.CountDownLatch(1)
        val a1StreamFinished = java.util.concurrent.CountDownLatch(1)
        val a2Sent = java.util.concurrent.CountDownLatch(1)
        val releaseA2Body = java.util.concurrent.CountDownLatch(1)
        val a4Reading = java.util.concurrent.CountDownLatch(1)
        val releaseA4Body = java.util.concurrent.CountDownLatch(1)
        val sentHeaders = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())

        fun gatedBody(onFirstRead: () -> Unit, onClose: () -> Unit, payload: String): ResponseBody {
            val bytes = payload.toByteArray()
            val stream = object : java.io.InputStream() {
                private var pos = 0
                private var gated = false
                override fun read(): Int {
                    if (!gated) { gated = true; onFirstRead() }
                    return if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!gated) { gated = true; onFirstRead() }
                    if (pos >= bytes.size) return -1
                    val n = minOf(len, bytes.size - pos)
                    System.arraycopy(bytes, pos, b, off, n)
                    pos += n
                    return n
                }
                override fun close() {
                    super.close()
                    onClose()
                }
            }
            return object : ResponseBody() {
                override fun contentType() = "text/event-stream".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                override fun source() = stream.source().buffer()
            }
        }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val bodyStr = Buffer().also { checkNotNull(req.body).writeTo(it) }.readUtf8()
            val tag = when {
                "late-a1" in bodyStr -> "a1"
                "late-a2" in bodyStr -> "a2"
                "late-a3" in bodyStr -> "a3"
                "late-a4" in bodyStr -> "a4"
                else -> "a5"
            }
            sentHeaders += tag to req.headers.values(CODEX_TURN_STATE_HEADER)
            val respBody = when (tag) {
                "a1" -> gatedBody(
                    onFirstRead = {
                        a1Reading.countDown()
                        releaseA1Event.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    },
                    onClose = { a1StreamFinished.countDown() },
                    payload = sseFrame,
                )
                "a2" -> gatedBody(
                    onFirstRead = {
                        a2Sent.countDown()
                        releaseA2Body.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    },
                    onClose = {},
                    payload = sseFrame,
                )
                "a4" -> gatedBody(
                    onFirstRead = {
                        a4Reading.countDown()
                        releaseA4Body.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    },
                    onClose = {},
                    payload = sseFrame,
                )
                else -> sseFrame.toResponseBody("text/event-stream".toMediaType())
            }
            val token = when (tag) {
                "a1" -> "ts-a1-cancelled"
                "a2" -> "ts-a2-valid"
                else -> "ts-later-ignored"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(respBody)
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("cancelled-late-callback")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Start A1; wait until RealEventSource opened (onOpen ran) and entered body read.
            val a1Job = launch(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("late-a1")), params).toList()
            }
            assertTrue(a1Reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // 2. Cancel A1 and wait for its collector/awaitClose/requestGate to fully exit while its OkHttp thread is still blocked.
            a1Job.cancel()
            a1Job.join()

            // 3. Start same-account A2; wait until A2 is open and reading, then unblock A1's stale OkHttp callback BEFORE A2 emits.
            val a2Job = async(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("late-a2")), params).toList()
            }
            assertTrue(a2Sent.await(5, java.util.concurrent.TimeUnit.SECONDS))
            releaseA1Event.countDown()
            assertTrue(a1StreamFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Unblock A2 so it completes with ts-a2-valid.
            releaseA2Body.countDown()
            a2Job.await()

            // 4. A3 must replay A2's ts-a2-valid, NEVER A1's cancelled ts-a1-cancelled.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("late-a3")), params).toList()
            assertEquals("ts-a2-valid", meter.currentTurnStateFor("owner-a"))

            // 5. Cancelling a later request A4 must revoke A4's own lease without erasing the already-confirmed ts-a2-valid.
            val a4Job = launch(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("late-a4")), params).toList()
            }
            assertTrue(a4Reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
            a4Job.cancel()
            a4Job.join()
            releaseA4Body.countDown()
            assertEquals("ts-a2-valid", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("late-a5")), params).toList()
            assertEquals(
                listOf(
                    "a1" to emptyList<String>(),
                    "a2" to emptyList<String>(),
                    "a3" to listOf("ts-a2-valid"),
                    "a4" to listOf("ts-a2-valid"),
                    "a5" to listOf("ts-a2-valid"),
                ),
                sentHeaders,
            )
        } finally {
            releaseA1Event.countDown()
            releaseA2Body.countDown()
            releaseA4Body.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun cancelledBeforeAwaitCloseCannotLockOrStealTurnState() = runBlocking {
        val deltaFrame = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"delta\":\"hi\"}\n\n"
        val completedFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        val a1Reading = java.util.concurrent.CountDownLatch(1)
        val a1PausedBeforeAwaitClose = java.util.concurrent.CountDownLatch(1)
        val releaseSubmitted = java.util.concurrent.CountDownLatch(1)
        val releaseA1Event = java.util.concurrent.CountDownLatch(1)
        val a1StreamFinished = java.util.concurrent.CountDownLatch(1)
        val sentHeaders = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())
        val a1ReadingTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)

        fun gatedDeltaBody(): ResponseBody {
            val bytes = deltaFrame.toByteArray()
            val stream = object : java.io.InputStream() {
                private var pos = 0
                private var gated = false
                override fun read(): Int {
                    if (!gated) {
                        gated = true
                        a1Reading.countDown()
                        releaseA1Event.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!gated) {
                        gated = true
                        a1Reading.countDown()
                        releaseA1Event.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    if (pos >= bytes.size) return -1
                    val n = minOf(len, bytes.size - pos)
                    System.arraycopy(bytes, pos, b, off, n)
                    pos += n
                    return n
                }
                override fun close() {
                    super.close()
                    a1StreamFinished.countDown()
                }
            }
            return object : ResponseBody() {
                override fun contentType() = "text/event-stream".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                override fun source() = stream.source().buffer()
            }
        }

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val bodyStr = Buffer().also { checkNotNull(req.body).writeTo(it) }.readUtf8()
            val tag = when {
                "pre-close-a1" in bodyStr -> "a1"
                "pre-close-a2" in bodyStr -> "a2"
                else -> "a3"
            }
            sentHeaders += tag to req.headers.values(CODEX_TURN_STATE_HEADER)
            val body = if (tag == "a1") gatedDeltaBody() else completedFrame.toResponseBody("text/event-stream".toMediaType())
            val token = when (tag) {
                "a1" -> "ts-a1-cancelled-pre-close"
                "a2" -> "ts-a2-valid"
                else -> "ts-a3-ignored"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body)
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            // Pause callbackFlow inside cacheReceipt.submitted() AFTER onOpen and BEFORE awaitClose is registered.
            val meter = CodexAgentCache("cancel-before-awaitclose") { cov ->
                if (cov.sent == 1L) {
                    if (!a1Reading.await(1, java.util.concurrent.TimeUnit.SECONDS)) {
                        a1ReadingTimedOut.set(true)
                    }
                    a1PausedBeforeAwaitClose.countDown()
                    releaseSubmitted.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            val a1Job = launch(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("pre-close-a1")), params).toList()
            }
            assertTrue(a1PausedBeforeAwaitClose.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("onOpen must not be blocked by coverage callback before awaitClose", a1ReadingTimedOut.get())

            // Cancel A1 WITHOUT letting awaitClose run yet, then unblock OkHttp to deliver a valid SSE delta frame.
            a1Job.cancel()
            releaseA1Event.countDown()
            assertTrue(a1StreamFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Even BEFORE awaitClose executes, the cancelled request must NOT have locked ts-a1-cancelled-pre-close.
            assertNull("Cancelled request before awaitClose must not lock turn state", meter.currentTurnStateFor("owner-a"))

            releaseSubmitted.countDown()
            a1Job.join()

            // A2 must now lock ts-a2-valid and A3 must replay ts-a2-valid.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("pre-close-a2")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("pre-close-a3")), params).toList()
            assertEquals("ts-a2-valid", meter.currentTurnStateFor("owner-a"))
            assertEquals(
                listOf("a1" to emptyList<String>(), "a2" to emptyList<String>(), "a3" to listOf("ts-a2-valid")),
                sentHeaders,
            )
        } finally {
            releaseA1Event.countDown()
            releaseSubmitted.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun submittedCallbackFailureCancelsEventSourceAndRevokesTurnStateLease() = runBlocking {
        val completedFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        val a1HitInterceptor = java.util.concurrent.CountDownLatch(1)
        val releaseA1Response = java.util.concurrent.CountDownLatch(1)
        val a1BodyClosed = java.util.concurrent.CountDownLatch(1)
        val a1CallCanceled = java.util.concurrent.atomic.AtomicBoolean(false)
        val sentHeaders = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())

        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val bodyStr = Buffer().also { checkNotNull(req.body).writeTo(it) }.readUtf8()
            val tag = when {
                "throw-a1" in bodyStr -> "a1"
                "throw-a2" in bodyStr -> "a2"
                else -> "a3"
            }
            sentHeaders += tag to req.headers.values(CODEX_TURN_STATE_HEADER)
            if (tag == "a1") {
                a1HitInterceptor.countDown()
                releaseA1Response.await(10, java.util.concurrent.TimeUnit.SECONDS)
                a1CallCanceled.set(chain.call().isCanceled())
            }
            val bytes = completedFrame.toByteArray()
            val stream = object : java.io.InputStream() {
                private var pos = 0
                override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= bytes.size) return -1
                    val n = minOf(len, bytes.size - pos)
                    System.arraycopy(bytes, pos, b, off, n)
                    pos += n
                    return n
                }
                override fun close() {
                    super.close()
                    if (tag == "a1") a1BodyClosed.countDown()
                }
            }
            val body = object : ResponseBody() {
                override fun contentType() = "text/event-stream".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                override fun source() = stream.source().buffer()
            }
            val token = when (tag) {
                "a1" -> "ts-a1-after-submitted-throw"
                "a2" -> "ts-a2-valid"
                else -> "ts-a3-ignored"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body)
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("submitted-throws") { cov ->
                if (cov.sent == 1L) {
                    assertTrue(a1HitInterceptor.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw IllegalStateException("boom-submitted")
                }
            }
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            val err = runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("throw-a1")), params).toList()
            }.exceptionOrNull()
            assertTrue("Expected submitted() failure to propagate, got $err", err is IllegalStateException && err.message == "boom-submitted")

            // Let A1's OkHttp call proceed after submitted() threw; it must already be cancelled and lease revoked.
            releaseA1Response.countDown()
            assertTrue(a1BodyClosed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("EventSource call must be cancelled when submitted() throws", a1CallCanceled.get())
            assertNull("Revoked lease after submitted() failure must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("throw-a2")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("throw-a3")), params).toList()
            assertEquals("ts-a2-valid", meter.currentTurnStateFor("owner-a"))
            assertEquals(
                listOf("a1" to emptyList<String>(), "a2" to emptyList<String>(), "a3" to listOf("ts-a2-valid")),
                sentHeaders,
            )
        } finally {
            releaseA1Response.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun disablingSessionHeaderResetsPriorTurnStateSegment() = runBlocking {
        val completedFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        var call = 0
        val sentHeaders = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentHeaders += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val token = when (call) {
                1 -> "ts-a-before-disable"
                2 -> "ts-b-while-disabled"
                3 -> "ts-a-after-reenable"
                else -> "ts-ignored"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(completedFrame.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val ownerBox = java.util.concurrent.atomic.AtomicReference("owner-a")
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    val cur = ownerBox.get()
                    object : CodexRequestCredentialSource {
                        override val ownerKey = cur
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-$cur", accountId = "acct-$cur")
                    }
                }
            }
            val meter = CodexAgentCache("toggle-session-header")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Enabled on A -> locks ts-a-before-disable.
            provider.sessionHeaderEnabled = true
            ownerBox.set("owner-a")
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("t1")), params).toList()
            assertEquals("ts-a-before-disable", meter.currentTurnStateFor("owner-a"))

            // 2. Disabled on B -> must reset prior turn-state segment and neither send nor capture.
            provider.sessionHeaderEnabled = false
            ownerBox.set("owner-b")
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("t2")), params).toList()
            assertNull(meter.currentTurnStateFor("owner-a"))
            assertNull(meter.currentTurnStateFor("owner-b"))

            // 3. Re-enabled on A -> must NOT replay stale ts-a-before-disable, must lock ts-a-after-reenable.
            provider.sessionHeaderEnabled = true
            ownerBox.set("owner-a")
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("t3")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("t4")), params).toList()
            assertEquals("ts-a-after-reenable", meter.currentTurnStateFor("owner-a"))
            assertEquals(
                listOf(emptyList(), emptyList(), emptyList(), listOf("ts-a-after-reenable")),
                sentHeaders,
            )
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun midPublishCancellationCannotCommitUnpublishedTurnStateOrErasePriorToken() {
        // 1. Simulate caller cancellation flipping from active=true (first check) to active=false
        //    between the initial lease check and publishing activeTurnState.
        val meter1 = CodexAgentCache("mid-publish-cancel-fresh")
        var checks = 0
        val lease1 = meter1.beginTurnStateRequest("owner-a") {
            checks++
            checks == 1 // true on first check, false immediately afterward
        }
        meter1.recordTurnState(lease1, "ts-a1-mid-publish-cancelled")
        assertNull(
            "Cancellation landing before publish completes must roll back unpublished candidate",
            meter1.currentTurnStateFor("owner-a"),
        )
        assertTrue("Expected post-publish cancellation recheck to run", checks >= 2)

        // 2. Same mid-publish cancellation on a later request must NEVER erase a previously established token.
        val meter2 = CodexAgentCache("mid-publish-cancel-existing")
        val prior = meter2.beginTurnStateRequest("owner-a")
        meter2.recordTurnState(prior, "ts-a0-already-locked")
        meter2.revokeTurnStateLease(prior)

        var checks2 = 0
        val later = meter2.beginTurnStateRequest("owner-a") {
            checks2++
            checks2 == 1
        }
        meter2.recordTurnState(later, "ts-a1-ignored")
        meter2.revokeTurnStateLease(later)
        assertEquals("ts-a0-already-locked", meter2.currentTurnStateFor("owner-a"))
    }

    @Test fun sessionHeaderToggleMidRequestUsesSingleSnapshotPerPhysicalRequest() = runBlocking {
        val completedFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        data class ObservedHeaders(val sessionId: String?, val threadId: String?, val turnStates: List<String>)
        val observed = mutableListOf<ObservedHeaders>()
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            observed += ObservedHeaders(
                sessionId = req.header("session-id"),
                threadId = req.header("thread-id"),
                turnStates = req.headers.values(CODEX_TURN_STATE_HEADER),
            )
            call++
            val token = when (call) {
                1 -> "ts-a-initial"
                2 -> "ts-a-call2"
                3 -> "ts-a-call3-disabled"
                else -> "ts-a-call4-fresh"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(completedFrame.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("mid-request-toggle")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Enabled: establishes ts-a-initial.
            provider.sessionHeaderEnabled = true
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("snap-1")), params).toList()
            assertEquals("ts-a-initial", meter.currentTurnStateFor("owner-a"))

            // 2. Flip sessionHeaderEnabled from true -> false inside requestBodyRewriter (between CodexWireStep creation and configureRequest).
            provider.requestBodyRewriter = { body ->
                provider.sessionHeaderEnabled = false
                body
            }
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("snap-2")), params).toList()
            provider.requestBodyRewriter = null

            // Call 2 captured snapshot=true at request start, so session-id, thread-id, and x-codex-turn-state MUST all stay consistent.
            assertEquals(
                ObservedHeaders(meter.sessionId, meter.threadId, listOf("ts-a-initial")),
                observed[1],
            )

            // 3. Next physical request sees false consistently: no session-id, no thread-id, no turn-state, and resets prior segment.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("snap-3")), params).toList()
            assertEquals(ObservedHeaders(null, null, emptyList()), observed[2])
            assertNull(meter.currentTurnStateFor("owner-a"))
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun ordinaryColdFlowReadsSessionHeaderEnabledAtCollectionTimeUnchanged() = runBlocking {
        val sentSessionIds = mutableListOf<String?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentSessionIds += req.header("session-id")
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("tok-plain", accountId = "acct-plain") }
            provider.sessionHeaderEnabled = true
            val coldFlow = provider.streamText(
                ProviderSetting.ChatGPT(),
                listOf(UIMessage.user("plain-cold")),
                TextGenerationParams(model = Model(modelId = "fake"), sessionId = "plain-sess"),
            )
            // Flip toggle BEFORE collecting the cold Flow; ordinary ChatGPT branch must still read it at configureRequest time.
            provider.sessionHeaderEnabled = false
            coldFlow.toList()
            assertEquals(listOf<String?>(null), sentSessionIds)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun cancelledWaiterOnDisabledSessionHeaderBranchDoesNotResetOrEnqueue() = runBlocking {
        val lockHeld = java.util.concurrent.CountDownLatch(1)
        val releaseLock = java.util.concurrent.CountDownLatch(1)
        val headersDone = java.util.concurrent.CountDownLatch(1)
        val waiterThread = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val enqueuedSync = java.util.concurrent.atomic.AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            enqueuedSync.incrementAndGet()
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, "ts-a-keep")
                .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("disabled-branch-cancel")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Establish ts-a-keep on enabled branch.
            provider.sessionHeaderEnabled = true
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("seed")), params).toList()
            assertEquals("ts-a-keep", meter.currentTurnStateFor("owner-a"))
            enqueuedSync.set(0)

            // 2. Disable sessionHeaderEnabled, hold turnStateLock, block waiter on turnStateLock, cancel waiter before release.
            provider.sessionHeaderEnabled = false
            provider.requestHeadersRewriter = { cred ->
                cred.accountId?.let { header("ChatGPT-Account-ID", it) }
                waiterThread.set(Thread.currentThread())
                headersDone.countDown()
            }
            val holder = Thread {
                meter.withTurnStateLock {
                    lockHeld.countDown()
                    releaseLock.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            holder.start()
            assertTrue(lockHeld.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val waiter = launch(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("disabled-cancelled")), params).toList()
            }
            assertTrue(headersDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val targetThread = checkNotNull(waiterThread.get())
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (targetThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals("Waiter must deterministically block on turnStateLock", Thread.State.BLOCKED, targetThread.state)
            waiter.cancel()
            releaseLock.countDown()
            waiter.join()
            holder.join(5000)

            assertEquals("Cancelled disabled-branch waiter must not enqueue call", 0, enqueuedSync.get())
            assertEquals("Cancelled disabled-branch waiter must not reset prior turn-state", "ts-a-keep", meter.currentTurnStateFor("owner-a"))
        } finally {
            releaseLock.countDown()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun serverToolBareStatusFramesWithoutPayloadCannotLockTurnState() = runBlocking {
        var call = 0
        val sentHeaders = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sentHeaders += req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val body = when (call) {
                // 1. Bare server tool in_progress status frame, then stream cuts without completion.
                1 -> "data: {\"type\":\"response.web_search_call.in_progress\",\"item_id\":\"ws_1\"}\n\n"
                // 2. Bare server tool failed status frame, then stream cuts without completion.
                2 -> "data: {\"type\":\"response.web_search_call.failed\",\"item_id\":\"ws_2\"}\n\n"
                // 3. Bare server tool completed status frame with zero input/output, then stream cuts without completion.
                3 -> "data: {\"type\":\"response.web_search_call.completed\",\"item_id\":\"ws_3\"}\n\n"
                // 4. Real server tool output_item.done with substantive action payload + normal completion.
                4 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_ok\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"query\":\"codex\"}}}\n\ndata: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
                else -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            }
            val token = when (call) {
                1 -> "poison-st-inprogress"
                2 -> "poison-st-failed"
                3 -> "poison-st-bare-completed"
                4 -> "real-st-with-payload"
                else -> "ignored-later"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("server-tool-bare-status")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("st1")), params).toList()
            }.exceptionOrNull())
            assertNull("Bare web_search_call.in_progress + disconnect must not lock turn state", meter.currentTurnStateFor("owner-a"))

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("st2")), params).toList()
            }.exceptionOrNull())
            assertNull("Bare web_search_call.failed + disconnect must not lock turn state", meter.currentTurnStateFor("owner-a"))

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("st3")), params).toList()
            }.exceptionOrNull())
            assertNull("Bare web_search_call.completed without payload + disconnect must not lock turn state", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("st4")), params).toList()
            assertEquals("real-st-with-payload", meter.currentTurnStateFor("owner-a"))

            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("st5")), params).toList()
            assertEquals(
                listOf(emptyList(), emptyList(), emptyList(), emptyList(), listOf("real-st-with-payload")),
                sentHeaders,
            )
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun changingRequestEndpointBetweenRequestsOnSameOwnerDropsPriorTurnState() =
        verifyEndpointIsolation("https://alt.example.com/backend-api/codex/responses")

    @Test fun changingOnlyRequestQueryDropsPriorTurnState() =
        verifyEndpointIsolation("https://chatgpt.com/backend-api/codex/responses?fixture_route=two")

    private fun verifyEndpointIsolation(alternateUrl: String): Unit = runBlocking {
        val completedFrame = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
        val observed = mutableListOf<Pair<String, List<String>>>()
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            observed += req.url.toString() to req.headers.values(CODEX_TURN_STATE_HEADER)
            call++
            val token = when (call) {
                1 -> "ts-origin-1"
                2 -> "ts-origin-2"
                3 -> "ts-origin-3"
                else -> "ts-ignored"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(completedFrame.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter = CodexAgentCache("endpoint-change-drop")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. Origin A locks ts-origin-1.
            provider.requestUrlRewriter = null
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ep1")), params).toList()

            // 2. Origin B must NOT receive ts-origin-1, and locks ts-origin-2.
            provider.requestUrlRewriter = { alternateUrl }
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ep2")), params).toList()

            // 3. Returning to Origin A must NOT receive ts-origin-2 or ts-origin-1, and locks ts-origin-3.
            provider.requestUrlRewriter = null
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ep3")), params).toList()
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("ep4")), params).toList()

            assertEquals(
                listOf(
                    "https://chatgpt.com/backend-api/codex/responses" to emptyList<String>(),
                    alternateUrl to emptyList<String>(),
                    "https://chatgpt.com/backend-api/codex/responses" to emptyList<String>(),
                    "https://chatgpt.com/backend-api/codex/responses" to listOf("ts-origin-3"),
                ),
                observed,
            )
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun serverToolEmptyShellPayloadsCannotLockWhileRealToolPayloadAloneLocksBeforeDisconnect() = runBlocking {
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            call++
            val body = when (call) {
                // 1. Empty wrapper object inside input ({input:{}}) + disconnect (no real payload, no completion).
                1 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_shell_obj\",\"status\":\"completed\",\"input\":{}}}\n\n"
                // 2. Empty/null-only array inside output ([null, "", {}]) + disconnect.
                2 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_shell_arr\",\"status\":\"completed\",\"output\":[null,\"\",{}]}}\n\n"
                // 3. Deeply nested (>32 levels) null-only array inside output + disconnect must stay unconfirmed.
                3 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_shell_deep\",\"status\":\"completed\",\"output\":" + "[".repeat(40) + "null" + "]".repeat(40) + "}}\n\n"
                // 4. Real substantive server tool payload ALONE followed immediately by disconnect (NO response.completed!).
                4 -> "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"type\":\"web_search_call\",\"id\":\"ws_real_only\",\"status\":\"completed\",\"action\":{\"type\":\"search\",\"query\":\"codex\"}}}\n\n"
                // 5. Standalone response.completed with zero tool payload on a fresh meter.
                else -> "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
            }
            val token = when (call) {
                1 -> "poison-empty-shell-obj"
                2 -> "poison-empty-shell-arr"
                3 -> "poison-deep-null-shell"
                4 -> "real-tool-payload-only"
                else -> "real-completed-only"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .header(CODEX_TURN_STATE_HEADER, token)
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "owner-a"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-a", accountId = "acct-a")
                    }
                }
            }
            val meter1 = CodexAgentCache("server-tool-shells")
            val params1 = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter1)

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("sh1")), params1).toList()
            }.exceptionOrNull())
            assertNull("Empty nested input:{} shell + disconnect must not lock turn state", meter1.currentTurnStateFor("owner-a"))

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("sh2")), params1).toList()
            }.exceptionOrNull())
            assertNull("Null/blank/empty array shell [null,\"\",{}] + disconnect must not lock turn state", meter1.currentTurnStateFor("owner-a"))

            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("sh3")), params1).toList()
            }.exceptionOrNull())
            assertNull("Deep (>32 levels) null-only array shell + disconnect must not lock turn state", meter1.currentTurnStateFor("owner-a"))

            // Substantive tool payload ALONE (even without response.completed) must lock turn state.
            assertNotNull(runCatching {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("sh4")), params1).toList()
            }.exceptionOrNull())
            assertEquals("Real server tool payload alone must lock turn state", "real-tool-payload-only", meter1.currentTurnStateFor("owner-a"))

            // Standalone response.completed on a separate meter independently locks turn state.
            val meter2 = CodexAgentCache("standalone-completed")
            val params2 = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter2)
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("sh5")), params2).toList()
            assertEquals("real-completed-only", meter2.currentTurnStateFor("owner-a"))
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun serializedEmptyFunctionOutputIsNotEvidenceForTurnState() = verifyToolEvidence(
        listOf(
            """{"type":"function_call_output","call_id":"test","output":[]}""" to false,
            """{"type":"function_call_output","call_id":"test","output":{}}""" to false,
            """{"type":"function_call_output","call_id":"test","output":[{"type":"input_text","text":"result"}]}""" to true,
        )
    )

    @Test fun typeOnlyServerToolActionIsNotEvidenceForTurnState() = verifyToolEvidence(
        listOf(
            """{"type":"web_search_call","id":"test","status":"completed","action":{"type":"search","query":""}}""" to false,
            """{"type":"web_search_call","id":"test","status":"completed","action":{"type":"search","query":"result"}}""" to true,
        )
    )

    private fun verifyToolEvidence(items: List<Pair<String, Boolean>>): Unit = runBlocking {
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val item = items[counter.getAndIncrement()].first
            val frame = "data: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":$item}\n\n"
            // An EOF without a completion sentinel forces this test to distinguish actual tool evidence from a header alone.
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream").header(CODEX_TURN_STATE_HEADER, "fixture-tool-evidence")
                .body(frame.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "tool-owner"
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("fixture-codex-auth", accountId = "fake-account")
                    }
                }
            }
            val observed = items.indices.map { ix ->
                val meter = CodexAgentCache("tool-shell-$ix")
                val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)
                val incomplete = runCatching { provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("tool example")), params).toList() }
                assertTrue("Fixture must not have a normal completion", incomplete.isFailure)
                meter.currentTurnStateFor("tool-owner") != null
            }
            assertEquals("Only real tool payload may lock turn state after a disconnect", items.map { it.second }, observed)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun retirementAfterFirstPhysicalPostDoesNotReplayOrFollowWithRetiredLogin() = runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        val firstPost = java.util.concurrent.CountDownLatch(1)
        val allowRedirect = java.util.concurrent.CountDownLatch(1)
        val ownerActive = java.util.concurrent.atomic.AtomicBoolean(true)
        val received = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        val complete = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toByteArray()
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { ex ->
            try {
                val body = ex.requestBody.readBytes().decodeToString()
                val step = when {
                    ex.requestURI.path == "/follow" -> "follow"
                    "already-submitted" in body -> "sent"
                    else -> "seed"
                }
                received += step to ex.requestHeaders.getFirst(CODEX_TURN_STATE_HEADER)
                if (step == "sent") {
                    firstPost.countDown()
                    check(allowRedirect.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    ex.responseHeaders.set("Location", "$base/follow")
                    ex.sendResponseHeaders(307, -1)
                } else {
                    ex.responseHeaders.set("Content-Type", "text/event-stream")
                    ex.responseHeaders.set(CODEX_TURN_STATE_HEADER, "ts-before-redirect")
                    ex.sendResponseHeaders(200, complete.size.toLong())
                    ex.responseBody.write(complete)
                }
            } finally { ex.close() }
        }
        server.executor = executor
        server.start()
        val client = OkHttpClient.Builder().followRedirects(true).build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                requestUrlRewriter = { "$base/responses" }
                agentCredentialsFor = {
                    object : CodexRequestCredentialSource {
                        override val ownerKey = "redirect-owner"
                        override fun isTurnStateOwnerActive() = ownerActive.get()
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("redirect-fixture", accountId = "fixture-account")
                    }
                }
            }
            val meter = CodexAgentCache("submitted-before-redirect")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("seed")), params).toList()
            assertEquals("ts-before-redirect", meter.currentTurnStateFor("redirect-owner"))
            val pending = async(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("already-submitted")), params).toList()
                }
            }
            assertTrue("Original POST must reach the server before login retirement", firstPost.await(5, java.util.concurrent.TimeUnit.SECONDS))
            ownerActive.set(false)
            allowRedirect.countDown()
            val result = kotlinx.coroutines.withTimeout(5000) { pending.await() }
            assertEquals(listOf("seed" to null, "sent" to "ts-before-redirect"), received.toList())
            assertTrue("Refused follow-up must not be reported as success", result.isFailure)
        } finally {
            allowRedirect.countDown()
            server.stop(0)
            executor.shutdownNow()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun lateRetiredFailureCannotEraseSuccessorTurnState() = verifyRetirementWhileUnregistering(cancelCollector = true)

    @Test fun retiredHeaderCannotReachServerWhileUnregisterIsBlocked() = verifyRetirementWhileUnregistering(cancelCollector = false)

    private fun verifyRetirementWhileUnregistering(cancelCollector: Boolean): Unit = runBlocking {
        val completedSse = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toByteArray()
        val serverReceived = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}/backend-api/codex/responses"
        server.createContext("/backend-api/codex/responses") { ex ->
            val bodyStr = ex.requestBody.readBytes().decodeToString()
            val tag = when {
                "race-a1" in bodyStr -> "a1"
                "race-a2" in bodyStr -> "a2"
                "race-b1" in bodyStr -> "b1"
                "race-b2" in bodyStr -> "b2"
                else -> "other"
            }
            serverReceived += tag to (ex.requestHeaders["X-Codex-Turn-State"] ?: emptyList())
            val replyToken = when (tag) {
                "a1" -> "ts-race-a1"
                "b1" -> "ts-race-b1-successor"
                else -> "ts-race-ignored"
            }
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.responseHeaders.add("x-codex-turn-state", replyToken)
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.write(completedSse)
            ex.responseBody.close()
        }
        val serverExecutor = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = serverExecutor
        server.start()

        val a2AtHeadersStart = java.util.concurrent.CountDownLatch(1)
        val releaseA2HeadersStart = java.util.concurrent.CountDownLatch(1)
        val oldNetworkIdle = java.util.concurrent.CountDownLatch(1)
        val retiredOrUnregisterPaused = java.util.concurrent.CountDownLatch(1)
        val releaseUnsubscribe = java.util.concurrent.CountDownLatch(1)
        val pausedA2 = java.util.concurrent.atomic.AtomicBoolean(false)

        val client = OkHttpClient.Builder()
            .eventListenerFactory {
                object : okhttp3.EventListener() {
                    override fun requestHeadersStart(call: Call) {
                        if (call.request().header(CODEX_TURN_STATE_HEADER) == "ts-race-a1" && pausedA2.compareAndSet(false, true)) {
                            a2AtHeadersStart.countDown()
                            releaseA2HeadersStart.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                }
            }
            .build()
        var retireThread: Thread? = null
        try {
            val ownerBox = java.util.concurrent.atomic.AtomicReference("owner-a")
            val activeBox = java.util.concurrent.atomic.AtomicBoolean(true)
            val retireHook = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
            val blockUnsubscribe = java.util.concurrent.atomic.AtomicBoolean(false)
            val retiringWorker = java.util.concurrent.atomic.AtomicReference<Thread?>()

            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                requestUrlRewriter = { baseUrl }
                agentCredentialsFor = {
                    val curOwner = ownerBox.get()
                    object : CodexRequestCredentialSource {
                        override val ownerKey = curOwner
                        override fun isTurnStateOwnerActive(): Boolean = curOwner != "owner-a" || activeBox.get()
                        override fun onTurnStateOwnerRetired(onRetired: () -> Unit): () -> Unit {
                            retireHook.set(onRetired)
                            return {
                                if (Thread.currentThread() === retiringWorker.get() && blockUnsubscribe.compareAndSet(true, false)) {
                                    retiredOrUnregisterPaused.countDown()
                                    releaseUnsubscribe.await(20, java.util.concurrent.TimeUnit.SECONDS)
                                }
                                retireHook.compareAndSet(onRetired, null)
                            }
                        }
                        override suspend fun finish() {}
                        override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                            OAuthCredential("tok-$curOwner", accountId = "acct-$curOwner")
                    }
                }
            }
            val meter = CodexAgentCache("late-failure-and-unsub-race")
            val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

            // 1. A1 locks ts-race-a1.
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("race-a1")), params).toList()
            assertEquals("ts-race-a1", meter.currentTurnStateFor("owner-a"))

            // 2. Start A2 carrying ts-race-a1; pause in requestHeadersStart.
            val a2Job = async(kotlinx.coroutines.Dispatchers.IO) {
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("race-a2")), params).toList()
            }
            assertTrue(a2AtHeadersStart.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Freeze an in-progress unregister, if one is needed. Retirement itself has already happened.
            blockUnsubscribe.set(true)
            activeBox.set(false)
            retireThread = Thread {
                retiringWorker.set(Thread.currentThread())
                try { retireHook.get()?.invoke() } finally { retiredOrUnregisterPaused.countDown() }
            }.apply { isDaemon = true; start() }
            assertTrue(retiredOrUnregisterPaused.await(5, java.util.concurrent.TimeUnit.SECONDS))

            if (cancelCollector) {
                // Keep A2's actual call paused while its collector exits and B1 confirms on the SAME meter.
                a2Job.cancel()
                a2Job.join()
                ownerBox.set("owner-b")
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("race-b1")), params).toList()
                assertEquals("ts-race-b1-successor", meter.currentTurnStateFor("owner-b"))

                // Dispatcher idle runs AFTER the asynchronous call's SSE failure callback, unlike EventListener.callFailed.
                client.dispatcher.idleCallback = Runnable { oldNetworkIdle.countDown() }
                releaseUnsubscribe.countDown()
                releaseA2HeadersStart.countDown()
                assertTrue("Old call and its SSE callback must finish", oldNetworkIdle.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("Late A2 failure erased B1 before any new request", "ts-race-b1-successor", meter.currentTurnStateFor("owner-b"))
                assertTrue("Cancelled A2 must not reach the server", serverReceived.none { it.first == "a2" })
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("race-b2")), params).toList()
                assertEquals(listOf("ts-race-b1-successor"), serverReceived.last { it.first == "b2" }.second)
            } else {
                // No caller cancellation to hide a missed guard, and do not unblock unregister until after observing actual delivery.
                releaseA2HeadersStart.countDown()
                kotlinx.coroutines.withTimeout(5000) { a2Job.await() }
                assertEquals("Retired A2 must reach the server only once and without its old marker",
                    listOf("a2" to emptyList<String>()), serverReceived.filter { it.first == "a2" })
            }
        } finally {
            releaseA2HeadersStart.countDown()
            releaseUnsubscribe.countDown()
            retireThread?.join(5000)
            server.stop(0)
            serverExecutor.shutdownNow()
            client.dispatcher.executorService.shutdown()
        }
    }

}
