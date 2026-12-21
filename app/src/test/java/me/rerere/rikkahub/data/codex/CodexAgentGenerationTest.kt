package me.rerere.rikkahub.data.codex

import android.content.Context
import android.content.ContextWrapper
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CodexAgentCache
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.withCodexAgentCache
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

class CodexAgentGenerationTest {
    @Test
    fun `interleaved parallel calls precede their outputs and the next step appends to input`() = withFixture(
        completed(1, call("a", 0) + text("X", 1) + reasoning(2) + call("b", 3)),
        completed(2, call("c", 0) + text("Y", 1)),
        completed(3, text("Z", 0)),
    ) {
        generate(tools = listOf(tool("a"), tool("b"), tool("c"))).collect()

        assertEquals(listOf("a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf("a", "b", "c"), executed)
        val second = sent[1].input
        val third = sent[2].input
        assertEquals("X", second.assistantText())
        second.assertToolBatch("a", "b")
        assertEquals("The previous input must remain an item-for-item prefix", second, third.take(second.size))
        val suffix = third.drop(second.size)
        assertEquals("Y", suffix.assistantText())
        suffix.assertToolBatch("c")
    }

    @Test
    fun `the replacement login receives text and local results without the first login's reasoning`() =
        verifyReasoningReplay(switchLogin = true)

    @Test
    fun `the same login still receives its encrypted reasoning`() = verifyReasoningReplay(switchLogin = false)

    private fun verifyReasoningReplay(switchLogin: Boolean) = withFixture(
        completed(1, text("X", 0) + reasoning(1) + text("Y", 2) + call("a", 3)),
        completed(2, text("Z", 0)),
    ) {
        generate(tools = listOf(tool("a") {
            if (switchLogin) repository.setEnabled("a", false)
        })).collect()

        assertEquals(listOf("a", if (switchLogin) "b" else "a"), sent.map { it.owner })
        assertEquals(listOf("a"), executed)
        val next = sent[1]
        assertEquals("XY", next.input.assistantText())
        next.input.assertToolBatch("a")
        if (switchLogin) {
            val body = next.body.toString()
            assertFalse("Another login must not receive the reasoning ID", REASONING_ID in body)
            assertFalse("Another login must not receive the ciphertext", CIPHERTEXT in body)
        } else {
            val replayed = next.input.single { it.field("type") == "reasoning" }
            assertEquals(REASONING_ID, replayed.field("id"))
            assertEquals(CIPHERTEXT, replayed.field("encrypted_content"))
        }
    }

    @Test
    fun `an IO error after a published delta neither replays the POST nor erases the partial text`() {
        val published = CountDownLatch(1)
        val cut = AtomicBoolean(false)
        withFixture(
            { interrupted(published, cut) },
            // The fallback is served only if production actually issues another POST.
            completed(2, text("replayed", 0)),
            context = RetryContext(),
        ) {
            var lastText = ""
            generate(autoRetry = true, maxSteps = 1)
                .catch { error ->
                    if (generateSequence(error) { it.cause }.none { it is IOException && it.message == CUT_ERROR }) {
                        throw error
                    }
                }
                .collect { chunk ->
                    if (chunk is GenerationChunk.Messages) {
                        lastText = chunk.messages.last().parts.filterIsInstance<UIMessagePart.Text>()
                            .joinToString("") { it.text }
                        if (lastText == PARTIAL) published.countDown()
                    }
                }

            assertTrue("The response body must fail after the partial was collected", cut.get())
            assertEquals("No repeat POST after delivering model output", 1, sent.size)
            assertEquals(PARTIAL, lastText)
        }
    }

    @Test fun wholeResponseModeKeepsThePartialWithoutSubmittingItAgain() {
        val cut = AtomicBoolean()
        withFixture({ interrupted(CountDownLatch(0), cut) }, completed(2, text("replayed",0)), context=RetryContext()) {
            val seen = mutableListOf<String>()
            val failure=runCatching { generate(autoRetry=true,maxSteps=1,stream=false).collect { chunk ->
                if(chunk is GenerationChunk.Messages) seen+=chunk.messages.last().parts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text}
            } }.exceptionOrNull()
            assertTrue("body really disconnected",cut.get()); assertEquals("actual POST count",1,sent.size)
            assertTrue("partial was delivered before the error, observed=$seen",seen.contains(PARTIAL))
            assertTrue("real transport cause must survive: $failure",generateSequence(failure){it.cause}.any{it is IOException && it.message==CUT_ERROR})
        }
    }

    @Test fun normalHttpEofWithoutATerminalFrameCannotCompleteWholeResponse() = withFixture(
        {text(PARTIAL,0).toResponseBody(SSE_TYPE)}, context=RetryContext()
    ) {
        var partial=""; var missing=false
        val failure=runCatching { generate(autoRetry=false,maxSteps=1,stream=false,onStep={r,m,_,_,_-> missing=missing||m||r?.startsWith("incomplete:")==true }).collect { chunk ->
            if(chunk is GenerationChunk.Messages) partial=chunk.messages.last().parts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text}
        } }.exceptionOrNull()
        assertEquals(PARTIAL,partial); assertEquals(1,sent.size);assertTrue("A clean socket close is not a completed model answer", missing || failure is me.rerere.ai.provider.CodexChildInterrupted)
    }

    @Test fun actualFollowupKeepsBothSavedAnswersWhenShortLocalToolAppends() = withFixture(
        completed(1,call("a",0)), completed(2,text("ok",0))
    ) {
        val previous=listOf(me.rerere.rikkahub.agent.model.AgentFollowUpTurn(1,"one","OLDER_THREAD_ANSWER","two"),me.rerere.rikkahub.agent.model.AgentFollowUpTurn(2,"two","NEWER_THREAD_ANSWER","three"))
        val base=me.rerere.rikkahub.agent.runtime.withFollowUpReports(listOf(UIMessage.user("three")),previous)
        generate(tools=listOf(tool("a")),input=base,transform=listOf(me.rerere.rikkahub.agent.runtime.FollowUpRequestFrame(base,previous)),reserve=1024).collect()
        assertEquals(2,sent.size);assertTrue(sent.first().input.toString().contains("OLDER_THREAD_ANSWER"));assertTrue(sent.first().input.toString().contains("NEWER_THREAD_ANSWER"));assertEquals(sent.first().input,sent[1].input.take(sent.first().input.size));sent[1].input.assertToolBatch("a")
    }

    @Test fun `v1059 codex subagent echoes first x-codex-turn-state across steps in one turn`() = withFixture(
        completed(1, reasoning(0) + call("a", 1)),
        completed(2, reasoning(0) + call("b", 1)),
        completed(3, text("done", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "turn-state-a-1"),
            mapOf("x-codex-turn-state" to "turn-state-a-2"),
            mapOf("x-codex-turn-state" to "turn-state-a-3"),
        ),
    ) {
        generate(tools = listOf(tool("a"), tool("b"))).collect()

        assertEquals(listOf("a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf(null, "turn-state-a-1", "turn-state-a-1"), sent.map { it.turnState })
    }

    @Test fun `v1059 switching codex account mid-turn never leaks previous owner turn state`() = withFixture(
        completed(1, call("a", 0)),
        completed(2, call("b", 0)),
        completed(3, call("c", 0)),
        completed(4, call("d", 0)),
        completed(5, text("done", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "turn-state-owner-a-old"),
            mapOf("x-codex-turn-state" to "turn-state-owner-b"),
            emptyMap(),
            mapOf("x-codex-turn-state" to "turn-state-owner-a-fresh"),
            emptyMap(),
        ),
    ) {
        generate(
            tools = listOf(
                tool("a") { repository.setEnabled("a", false) },
                tool("b"),
                tool("c") {
                    repository.setEnabled("a", true)
                    repository.setEnabled("b", false)
                },
                tool("d"),
            ),
        ).collect()

        assertEquals(listOf("a", "b", "b", "a", "a"), sent.map { it.owner })
        assertEquals(
            listOf(null, null, "turn-state-owner-b", null, "turn-state-owner-a-fresh"),
            sent.map { it.turnState },
        )
        assertTrue("Each request must carry at most one x-codex-turn-state header", sent.all { it.turnStateValues.size <= 1 })
    }

    @Test fun `v1059 ordinary non-agent codex requests never send x-codex-turn-state`() = withFixture(
        completed(1, call("a", 0)),
        completed(2, text("ok", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "turn-state-ordinary"),
            emptyMap(),
        ),
    ) {
        generate(tools = listOf(tool("a")), cache = null).collect()

        assertEquals(2, sent.size)
        assertEquals(listOf(null, null), sent.map { it.turnState })
    }

    @Test fun `v1059 bounded third turn followup keeps older report and exact prefix after codex reasoning`() = withFixture(
        completed(1, reasoning(0) + call("a", 1)),
        completed(2, text("ok", 0)),
    ) {
        val previous = listOf(
            me.rerere.rikkahub.agent.model.AgentFollowUpTurn(1, "one", "OLDER_REPORT_V1059", "two"),
            me.rerere.rikkahub.agent.model.AgentFollowUpTurn(2, "two", "NEWER_REPORT_V1059", "three"),
        )
        val base = me.rerere.rikkahub.agent.runtime.withFollowUpReports(listOf(UIMessage.user("three")), previous)
        generate(
            tools = listOf(tool("a")),
            input = base,
            transform = listOf(me.rerere.rikkahub.agent.runtime.FollowUpRequestFrame(base, previous)),
            reserve = 1024,
        ).collect()

        assertEquals(2, sent.size)
        assertTrue(sent[0].input.toString().contains("OLDER_REPORT_V1059"))
        assertTrue("Older report must remain after Codex encrypted reasoning", sent[1].input.toString().contains("OLDER_REPORT_V1059"))
        assertTrue(sent[1].input.toString().contains("NEWER_REPORT_V1059"))
        assertEquals("Prefix must stay identical across tool step", sent[0].input, sent[1].input.take(sent[0].input.size))
    }

    @Test fun `v1059 fresh attempt or next followup turn with same session starts without prior turn state`() = withFixture(
        completed(1, call("a", 0)),
        completed(2, text("turn-0-done", 0)),
        completed(3, text("turn-1-done", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "turn-state-turn-0"),
            emptyMap(),
            mapOf("x-codex-turn-state" to "turn-state-turn-1"),
        ),
    ) {
        val pin = me.rerere.ai.provider.CodexAgentAccountPin()
        // Turn 0 / attempt 1 captures turn-state-turn-0 and echoes it on step 2.
        generate(tools = listOf(tool("a")), maxSteps = 2, cache = CodexAgentCache("shared-session", "shared-thread", pin)).collect()
        // New attempt / follow-up turn creates a fresh CodexAgentCache with the SAME sessionId, threadId & pinned account;
        // its first physical POST stays on account "a" yet starts without prior turn-state.
        generate(tools = emptyList(), maxSteps = 1, cache = CodexAgentCache("shared-session", "shared-thread", pin)).collect()

        assertEquals(3, sent.size)
        assertEquals(listOf("a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf(null, "turn-state-turn-0", null), sent.map { it.turnState })
    }

    @Test fun `v1059 delete and relogin same codex identity clears prior turn state`() = withFixture(
        completed(1, call("a", 0)),
        completed(2, call("b", 0)),
        completed(3, text("done", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "ts-before-delete"),
            mapOf("x-codex-turn-state" to "ts-after-relogin"),
            emptyMap(),
        ),
    ) {
        val idPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"email":"relogin@fixture.test","name":"Relogin","https://api.openai.com/auth":{"chatgpt_account_id":"fixture-workspace-a","chatgpt_user_id":"user-a"}}""".toByteArray()
        )
        val tokenJson = """{"access_token":"fixture-access-a","refresh_token":"fixture-refresh-a","id_token":"eyJhbGciOiJub25lIn0.$idPayload.sig","expires_in":3600}"""
        repository.delete("a")
        repository.delete("b")
        val firstLogin = repository.saveLogin(tokenJson)

        generate(
            tools = listOf(
                tool("a") {
                    repository.delete(firstLogin.id)
                    val secondLogin = repository.saveLogin(tokenJson)
                    assertEquals("Delete + relogin reuses exact same row id", firstLogin.id, secondLogin.id)
                },
                tool("b"),
            ),
        ).collect()

        assertEquals(listOf("a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf(null, null, "ts-after-relogin"), sent.map { it.turnState })
    }

    @Test fun `v1059 missing content type non-sse 200 response through CodexProvider cannot lock turn state`() = withFixture(
        { """{"not_sse":true}""".toResponseBody(null) },
        completed(2, text("ok", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "poison-missing-ct"),
            emptyMap(),
        ),
        omitContentTypeAt = setOf(0),
    ) {
        val pin = me.rerere.ai.provider.CodexAgentAccountPin()
        val meter = CodexAgentCache("missing-ct", "missing-ct", pin)
        runCatching { generate(maxSteps = 1, cache = meter).collect() }
        generate(maxSteps = 1, cache = meter).collect()

        assertEquals(2, sent.size)
        assertEquals(listOf(null, null), sent.map { it.turnState })
    }

    @Test fun `v1059 switching from A to B in bounded third turn followup keeps older report across B steps`() = withFixture(
        completed(1, reasoningWith(0, "rs_big_a", "A".repeat(4000)) + serverWebSearch(1, "ws_a_1") + call("a", 2)),
        completed(2, call("b", 0)),
        completed(3, text("done", 0)),
    ) {
        val previous = listOf(
            me.rerere.rikkahub.agent.model.AgentFollowUpTurn(1, "one", "OLDER_REPORT_SWITCH_B", "two"),
            me.rerere.rikkahub.agent.model.AgentFollowUpTurn(2, "two", "NEWER_REPORT_SWITCH_B", "three"),
        )
        val base = me.rerere.rikkahub.agent.runtime.withFollowUpReports(listOf(UIMessage.user("three")), previous)
        val frame = me.rerere.rikkahub.agent.runtime.FollowUpRequestFrame(base, previous)
        val meter = CodexAgentCache("switch-followup").apply {
            refineFollowUpMessages = { wireMsgs, owner ->
                frame.outgoingForCodexOwner(wireMsgs, modelWindow = 8192, outputReserve = 1024, owner = owner)
            }
        }
        generate(
            tools = listOf(
                tool("a") { repository.setEnabled("a", false) },
                tool("b"),
            ),
            input = base,
            transform = listOf(frame),
            reserve = 1024,
            cache = meter,
        ).collect()

        assertEquals(listOf("a", "b", "b"), sent.map { it.owner })
        assertFalse("B step 1 must not receive A ciphertext", "AAAA" in sent[1].body.toString())
        assertFalse("B step 2 must not receive A ciphertext", "AAAA" in sent[2].body.toString())
        assertFalse("B step 1 must not receive A server tool", "ws_a_1" in sent[1].body.toString())
        assertFalse("B step 2 must not receive A server tool", "ws_a_1" in sent[2].body.toString())
        assertTrue("B step 1 must keep older report when A ciphertext and server tool are stripped", sent[1].input.toString().contains("OLDER_REPORT_SWITCH_B"))
        assertTrue("B step 2 must keep older report and preserve B cache prefix", sent[2].input.toString().contains("OLDER_REPORT_SWITCH_B"))
        assertEquals("B step 1 must remain an exact prefix of B step 2", sent[1].input, sent[2].input.take(sent[1].input.size))
    }

    @Test fun `v1059 text start only disconnect does not lock turn state on auto retry`() = withFixture(
        { sse("""{"type":"response.content_part.added","item_id":"msg_empty","output_index":0,"content_index":0,"part":{"type":"output_text","text":""}}""").toResponseBody(SSE_TYPE) },
        completed(2, call("a", 0)),
        completed(3, text("done", 0)),
        context = RetryContext(),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "poison-text-start-only"),
            mapOf("x-codex-turn-state" to "real-after-retry"),
            emptyMap(),
        ),
    ) {
        generate(tools = listOf(tool("a")), autoRetry = true, maxSteps = 2).collect()

        assertEquals(3, sent.size)
        assertEquals(listOf("a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf(null, null, "real-after-retry"), sent.map { it.turnState })
    }

    @Test fun `v1059 delete and relogin after credential selection before send blocks stale turn state`() = withFixture(
        completed(1, call("a", 0)),
        completed(2, call("b", 0)),
        completed(3, call("c", 0)),
        completed(4, text("done", 0)),
        responseHeaders = listOf(
            mapOf("x-codex-turn-state" to "ts-before-midflight-delete"),
            mapOf("x-codex-turn-state" to "ts-from-deleted-inflight"),
            mapOf("x-codex-turn-state" to "ts-after-relogin-fresh"),
            emptyMap(),
        ),
    ) {
        val idPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"email":"midflight@fixture.test","name":"Midflight","https://api.openai.com/auth":{"chatgpt_account_id":"fixture-workspace-a","chatgpt_user_id":"user-a"}}""".toByteArray()
        )
        val tokenJson = """{"access_token":"fixture-access-a","refresh_token":"fixture-refresh-a","id_token":"eyJhbGciOiJub25lIn0.$idPayload.sig","expires_in":3600}"""
        repository.delete("a")
        repository.delete("b")
        val firstLogin = repository.saveLogin(tokenJson)

        val pin = me.rerere.ai.provider.CodexAgentAccountPin()
        var stepCalls = 0
        var stateBeforeStep3: String? = "unset"
        val meter = CodexAgentCache("midflight-delete", "midflight-delete", pin).apply {
            refineFollowUpMessages = { wireMsgs, _ ->
                stepCalls++
                if (stepCalls == 2) {
                    runBlocking {
                        repository.delete(firstLogin.id)
                        val secondLogin = repository.saveLogin(tokenJson)
                        assertEquals("Delete + relogin reuses exact same row id", firstLogin.id, secondLogin.id)
                    }
                } else if (stepCalls == 3) {
                    stateBeforeStep3 = currentTurnStateFor("${firstLogin.agentAffinityFingerprint()}#1")
                }
                wireMsgs
            }
        }

        generate(
            tools = listOf(tool("a"), tool("b"), tool("c")),
            maxSteps = 4,
            cache = meter,
        ).collect()

        assertNull("Deleted in-flight step 2 response must not lock old turn-state before step 3", stateBeforeStep3)
        assertEquals(4, sent.size)
        assertEquals(listOf("a", "a", "a", "a"), sent.map { it.owner })
        assertEquals(listOf(null, null, null, "ts-after-relogin-fresh"), sent.map { it.turnState })
    }

    @Test fun `v1059 delete retires login lifetime before publishing updated accounts and preserves it on write failure`() = runBlocking {
        var failNextWrite = false
        val store = object : CodexAccountPersistence {
            private var current = CodexAccountState()
            override fun read() = current
            override fun write(state: CodexAccountState) {
                if (failNextWrite) {
                    failNextWrite = false
                    throw java.io.IOException("simulated disk write failure")
                }
                current = state
            }
        }
        val repo = CodexAccountRepository(store, OkHttpClient(), Json)
        val idPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"email":"order@fixture.test","name":"Order","https://api.openai.com/auth":{"chatgpt_account_id":"fixture-workspace-order","chatgpt_user_id":"user-order"}}""".toByteArray()
        )
        val tokenJson = """{"access_token":"fixture-access-order","refresh_token":"fixture-refresh-order","id_token":"eyJhbGciOiJub25lIn0.$idPayload.sig","expires_in":3600}"""
        val saved = repo.saveLogin(tokenJson)

        val pin = me.rerere.ai.provider.CodexAgentAccountPin()
        val creds = CodexAgentRequestCredentials(repo, pin, this)
        creds.getCredential(ProviderSetting.ChatGPT(), null)
        assertTrue(creds.isTurnStateOwnerActive())

        // 1. Disk write failure must leave both published accounts and issued login lifetime untouched.
        failNextWrite = true
        assertNotNull(runCatching { repo.delete(saved.id) }.exceptionOrNull())
        assertTrue("Write failure must keep issued login lifetime active", creds.isTurnStateOwnerActive())
        assertTrue(repo.accounts.value.any { it.id == saved.id })

        // 2. On successful delete, the very moment _accounts publishes removal, isTurnStateOwnerActive() must ALREADY be false.
        val observedActiveAtPublish = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        val sawRemoval = java.util.concurrent.CountDownLatch(1)
        val collector = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            repo.accounts.collect { list ->
                if (list.none { it.id == saved.id } && observedActiveAtPublish.get() == null) {
                    observedActiveAtPublish.set(creds.isTurnStateOwnerActive())
                    sawRemoval.countDown()
                }
            }
        }
        try {
            repo.delete(saved.id)
            assertTrue(sawRemoval.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(
                "Issued LoginLifetime must already be inactive before updated accounts StateFlow is published",
                false,
                observedActiveAtPublish.get(),
            )
        } finally {
            collector.cancel()
        }
    }

    @Test fun `v1059 real loopback requestHeadersStart delete blocks stale turn state and post-header delete blocks capture`() = runBlocking {
        val idPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"email":"loop@fixture.test","name":"Loop","https://api.openai.com/auth":{"chatgpt_account_id":"fixture-workspace-loop","chatgpt_user_id":"user-loop"}}""".toByteArray()
        )
        val tokenJson = """{"access_token":"fixture-access-loop","refresh_token":"fixture-refresh-loop","id_token":"eyJhbGciOiJub25lIn0.$idPayload.sig","expires_in":3600}"""
        val store = MemoryStore(CodexAccountState())
        val repo = CodexAccountRepository(store, OkHttpClient(), Json)
        val firstLogin = repo.saveLogin(tokenJson)

        val serverReceived = java.util.Collections.synchronizedList(mutableListOf<Pair<String, List<String>>>())
        val a2AtHeadersStart = java.util.concurrent.CountDownLatch(1)
        val releaseA2HeadersStart = java.util.concurrent.CountDownLatch(1)
        val a4AtHeadersEnd = java.util.concurrent.CountDownLatch(1)
        val releaseA4HeadersEnd = java.util.concurrent.CountDownLatch(1)
        val a7BeforeRead = CountDownLatch(1)
        val releaseA7Body = CountDownLatch(1)
        val pausedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val pausedHeadersEndOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val completedSse = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toByteArray()

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}/backend-api/codex/responses"
        server.createContext("/backend-api/codex/responses") { ex ->
            val tsList = ex.requestHeaders["X-Codex-Turn-State"] ?: emptyList()
            val bodyStr = ex.requestBody.readBytes().decodeToString()
            val tag = when {
                "loop-a1" in bodyStr -> "a1"
                "loop-a2" in bodyStr -> "a2"
                "loop-a3" in bodyStr -> "a3"
                "loop-a4" in bodyStr -> "a4"
                "loop-a5" in bodyStr -> "a5"
                "loop-a6" in bodyStr -> "a6"
                else -> "a7"
            }
            serverReceived += tag to tsList
            val replyToken = when (tag) {
                "a1" -> "ts-loop-1"
                "a2" -> "ts-loop-2-deleted"
                "a3" -> "ts-loop-3-armed-seed"
                "a4" -> "ts-loop-4-post-headers-end"
                "a5" -> "ts-loop-5-fresh"
                "a6" -> "ts-loop-6-ignored"
                else -> "ts-loop-7-awaiting-first-event"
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

        val client = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val body = response.body
                if (response.header("x-codex-turn-state") != "ts-loop-7-awaiting-first-event") response else {
                    val paused = AtomicBoolean(false)
                    val source = object : ForwardingSource(body.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (paused.compareAndSet(false, true)) {
                                // SSE onOpen already ran; the client has not read the first event yet.
                                a7BeforeRead.countDown()
                                if (!releaseA7Body.await(15, TimeUnit.SECONDS)) throw IOException("fixture body wait expired")
                            }
                            return super.read(sink, byteCount)
                        }
                    }.buffer()
                    response.newBuilder().body(source.asResponseBody(body.contentType(), body.contentLength())).build()
                }
            }
            .eventListenerFactory {
                object : okhttp3.EventListener() {
                    override fun requestHeadersStart(call: okhttp3.Call) {
                        if (call.request().header("x-codex-turn-state") == "ts-loop-1" && pausedOnce.compareAndSet(false, true)) {
                            a2AtHeadersStart.countDown()
                            releaseA2HeadersStart.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                    override fun requestHeadersEnd(call: okhttp3.Call, request: okhttp3.Request) {
                        if (request.header("x-codex-turn-state") == "ts-loop-3-armed-seed" && pausedHeadersEndOnce.compareAndSet(false, true)) {
                            a4AtHeadersEnd.countDown()
                            releaseA4HeadersEnd.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                }
            }
            .build()
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val pin = me.rerere.ai.provider.CodexAgentAccountPin()
                val meter = CodexAgentCache("real-loopback-delete", "real-loopback-delete", pin)
                val provider = me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                    requestUrlRewriter = { baseUrl }
                    agentCredentialsFor = { CodexAgentRequestCredentials(repo, it.accountPin, scope) }
                }
                val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)

                // 1. A1 locks ts-loop-1 on firstLogin (#1).
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a1")), params).toList()
                assertEquals("ts-loop-1", meter.currentTurnStateFor("${firstLogin.agentAffinityFingerprint()}#1"))

                // 2. Start A2; pause inside requestHeadersStart AFTER network interceptor selected ts-loop-1 and BEFORE bytes hit the wire.
                val a2Job = async(Dispatchers.IO) {
                    provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a2")), params).toList()
                }
                assertTrue(a2AtHeadersStart.await(5, java.util.concurrent.TimeUnit.SECONDS))
                repo.delete(firstLogin.id)
                val secondLogin = repo.saveLogin(tokenJson)
                assertEquals(firstLogin.id, secondLogin.id)
                releaseA2HeadersStart.countDown()
                a2Job.await()

                // Real loopback server must have received EXACTLY 1 POST for A2 (the clean retry with NO x-codex-turn-state), and A2's reply must NOT lock.
                val a2Hits = serverReceived.filter { it.first == "a2" }
                assertEquals("Cancelled pre-header A2 must not reach server; clean retry must arrive exactly once", 1, a2Hits.size)
                assertEquals(emptyList<String>(), a2Hits.single().second)
                assertNull(meter.currentTurnStateFor("${firstLogin.agentAffinityFingerprint()}#1"))
                assertNull(meter.currentTurnStateFor("${secondLogin.agentAffinityFingerprint()}#2"))

                // 3. A3 on secondLogin (#2) establishes ts-loop-3-armed-seed so A4 IS ARMED with a real x-codex-turn-state header!
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a3")), params).toList()
                assertEquals("ts-loop-3-armed-seed", meter.currentTurnStateFor("${secondLogin.agentAffinityFingerprint()}#2"))

                // 4. Start armed A4 carrying ts-loop-3-armed-seed; pause inside delegate requestHeadersEnd AFTER headers were written;
                //    delete secondLogin + relogin -> must NOT retroactively cancel the already-sent A4 (exactly 1 POST), must preserve no capture!
                val a4Job = async(Dispatchers.IO) {
                    provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a4")), params).toList()
                }
                assertTrue(a4AtHeadersEnd.await(5, java.util.concurrent.TimeUnit.SECONDS))
                repo.delete(secondLogin.id)
                val thirdLogin = repo.saveLogin(tokenJson)
                assertEquals(firstLogin.id, thirdLogin.id)
                releaseA4HeadersEnd.countDown()
                a4Job.await()
                val a4Hits = serverReceived.filter { it.first == "a4" }
                assertEquals("Armed A4 deleted during delegate requestHeadersEnd must NOT be retroactively cancelled or duplicated", 1, a4Hits.size)
                assertEquals(listOf("ts-loop-3-armed-seed"), a4Hits.single().second)

                // 5. A5 on thirdLogin (#3) starts fresh (no old header), locks ts-loop-5-fresh, and A6 replays ts-loop-5-fresh.
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a5")), params).toList()
                provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a6")), params).toList()
                assertEquals(emptyList<String>(), serverReceived.last { it.first == "a5" }.second)
                assertEquals(listOf("ts-loop-5-fresh"), serverReceived.last { it.first == "a6" }.second)

                // 6. A7 is a new turn: receive response headers, then delete before SSE confirms their candidate.
                val freshTurn = CodexAgentCache("real-loopback-delete-a7")
                val a7Params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(freshTurn)
                val a7Job = async(Dispatchers.IO) {
                    provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("loop-a7")), a7Params).toList()
                }
                assertTrue(a7BeforeRead.await(5, TimeUnit.SECONDS))
                try { repo.delete(thirdLogin.id) } finally { releaseA7Body.countDown() }
                a7Job.await()
                assertEquals(listOf("a7" to emptyList<String>()), serverReceived.filter { it.first == "a7" })
                assertNull("Retired login's pending response header must not be captured by a later SSE event",
                    freshTurn.currentTurnStateFor("${thirdLogin.agentAffinityFingerprint()}#3"))
            } finally {
                scope.cancel()
            }
        } finally {
            releaseA2HeadersStart.countDown()
            releaseA4HeadersEnd.countDown()
            releaseA7Body.countDown()
            server.stop(0)
            serverExecutor.shutdownNow()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test fun `v1059 streamed retry must not repeat a handed off step after its login is removed`() =
        verifyNoAppReplayAfterRetiredRedirect(stream = true)

    @Test fun `v1059 whole reply retry must not repeat a handed off step after its login is removed`() =
        verifyNoAppReplayAfterRetiredRedirect(stream = false)

    private fun verifyNoAppReplayAfterRetiredRedirect(stream: Boolean): Unit = runBlocking {
        val accounts = listOf("a", "b").map {
            CodexAccount(id = it, name = "Fixture", chatgptAccountId = "retired-routing-$it",
                accessToken = "fixture-redirect-$it", refreshToken = "fixture-refresh-$it", expiresAt = Long.MAX_VALUE)
        }
        val seen = CopyOnWriteArrayList<Pair<String, String?>>()
        val firstPost = CountDownLatch(1)
        val releaseRedirect = CountDownLatch(1)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = executor
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            try {
                exchange.requestBody.readBytes()
                val target = exchange.requestURI.path
                val owner = accounts.firstOrNull {
                    exchange.requestHeaders.getFirst("Authorization") == "Bearer ${it.accessToken}" &&
                        exchange.requestHeaders.getFirst("ChatGPT-Account-ID") == it.chatgptAccountId
                }?.id
                seen += target to owner
                if (seen.size == 1 && target == "/responses") {
                    firstPost.countDown()
                    if (!releaseRedirect.await(12, TimeUnit.SECONDS)) throw IOException("fixture redirect wait expired")
                    exchange.responseHeaders.set("Location", "$base/unexpected-redirect")
                    exchange.sendResponseHeaders(307, -1)
                } else {
                    val body = completed(1, text("unexpected repeated generation", 0))().string().toByteArray()
                    exchange.responseHeaders.set("Content-Type", "text/event-stream")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            } finally { exchange.close() }
        }
        server.start()
        val client = OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build()
        val repository = CodexAccountRepository(MemoryStore(CodexAccountState(accounts = accounts)), client, Json)
        val scope = AppScope().apply {
            val shared = AppScope::class.java.declaredFields
                .single { CoroutineScope::class.java.isAssignableFrom(it.type) }.apply { isAccessible = true }
            (shared.get(this) as CoroutineScope).cancel()
            shared.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        try {
            val provider = CodexProvider(client, repository, Json, scope)
            // Point only the synthetic instance at loopback. The real provider and retry path remain in use.
            val delegate = CodexProvider::class.java.getDeclaredField("chatGpt\$delegate").apply { isAccessible = true }
            val chat = (delegate.get(provider) as Lazy<*>).value as me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
            chat.requestUrlRewriter = { "$base/responses" }
            val loop = GenerationLoop(RetryContext(), providerManager(provider), Json)
            val model = Model(modelId = "fixture-redirect")
            val cfg = ProviderSetting.Codex(enabled = true, models = listOf(model))
            val result = async(Dispatchers.IO) {
                runCatching {
                    loop.generateText(settings = Settings(providers = listOf(cfg), networkSetting = NetworkSetting(enableAutoRetry = true)),
                        model = model, messages = listOf(UIMessage.user("one real physical handoff")), assistant = Assistant(streamOutput = stream),
                        tools = emptyList(), maxSteps = 1, truncationAutoResumeMax = 0, agentCodexCache = CodexAgentCache("retired-no-replay"))
                        .toList()
                }
            }
            try {
                assertTrue("Initial authenticated POST must reach the loopback server", firstPost.await(5, TimeUnit.SECONDS))
                assertEquals(listOf("/responses" to "a"), seen.toList())
                repository.delete("a")
            } finally { releaseRedirect.countDown() }
            val stopped = withTimeout(15_000) { result.await() }
            assertEquals("Application retry must not repeat the already handed-off physical step",
                listOf("/responses" to "a"), seen.toList())
            assertTrue("Unknown delivery after login retirement must be reported, not successful", stopped.isFailure)
            assertFalse("A real refusal is not a user stop", stopped.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        } finally {
            releaseRedirect.countDown()
            scope.cancel()
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun serverWebSearch(index: Int, id: String) = itemEvent(
        "done", index,
        """{"type":"web_search_call","id":"$id","status":"completed","action":{"type":"search","query":"synthetic"}}""",
    )

    private fun reasoningWith(index: Int, id: String, ciphertext: String) = itemEvent(
        "done", index,
        """{"type":"reasoning","id":"$id","summary":[{"type":"summary_text","text":"s"}],"encrypted_content":"$ciphertext"}""",
    )

    private fun List<JsonObject>.assertToolBatch(vararg names: String) {
        val items = filter { it.field("call_id") != null }
        assertEquals(
            "All calls in one step must precede its outputs",
            names.map { "function_call" to "call_$it" } + names.map { "function_call_output" to "call_$it" },
            items.map { it.field("type") to it.field("call_id") },
        )
        assertEquals(
            names.map { "local-$it" },
            items.filter { it.field("type") == "function_call_output" }.map { it.field("output") },
        )
    }

    private fun List<JsonObject>.assistantText() = filter { it.field("role") == "assistant" }.joinToString("") {
        when (val content = it["content"]) {
            is JsonPrimitive -> content.content
            is JsonArray -> content.joinToString("") { part -> part.jsonObject.field("text").orEmpty() }
            else -> ""
        }
    }

    private fun completed(step: Int, events: String): () -> ResponseBody = {
        (events + sse("""{"type":"response.completed","response":{"id":"resp_fixture_$step","status":"completed"}}"""))
            .toResponseBody(SSE_TYPE)
    }

    private fun interrupted(published: CountDownLatch, cut: AtomicBoolean): ResponseBody {
        val source = object : ForwardingSource(Buffer().writeUtf8(text(PARTIAL, 0))) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val count = super.read(sink, byteCount)
                if (count != -1L) return count
                check(published.await(30, TimeUnit.SECONDS)) { "No partial GenerationChunk.Messages collected" }
                cut.set(true)
                throw IOException(CUT_ERROR)
            }
        }
        return source.buffer().asResponseBody(SSE_TYPE)
    }

    @Test fun agentPhotosReachTheCodexRequestAsImagesOnlyWhenRequested() = withFixture(
        completed(1,call("read_conversation_images",0).replace("\"arguments\":\"{}\"", "\"arguments\":\"{\\\"image_ids\\\":[\\\"latest\\\"]}\"")),
        completed(2,text("ok",0)),
    ) {
        val pixels = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg=="
        val stable = UIMessage.user("not forwarded").copy(parts=listOf(UIMessagePart.Text("parent-private-text"),UIMessagePart.Image(pixels)))
        val book = me.rerere.rikkahub.agent.tools.AgentPictures(emptyList()) { listOf(stable) }
        val frame=me.rerere.rikkahub.agent.runtime.agentImageFrame(emptyList(),ProviderSetting.Codex())
        generate(tools=listOf(book.readTool()),transform=listOf(frame)).collect()
        assertEquals(2,sent.size)
        assertFalse(sent[0].body.toString().contains(pixels))
        val item=sent.last().input.single { it.field("type")=="function_call_output" }
        val chunks=item.getValue("output").jsonArray.map { it.jsonObject }
        assertEquals(pixels,chunks.single { it.field("type")=="input_image" }.field("image_url"))
        assertTrue(chunks.filter { it.field("type")=="input_text" }.none { pixels in it.toString() })
        assertFalse(sent.last().body.toString().contains("parent-private-text"))
    }

    @Test fun agentSuppliedPicturePrecedesAnyToolAndSurvivesLaterGeneration() = withFixture(
        completed(1,call("a",0)),completed(2,text("ok",0)),
    ) {
        val pixels="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC"
        val original=UIMessage.user("photo").copy(parts=listOf(UIMessagePart.Image(pixels)))
        val book=me.rerere.rikkahub.agent.tools.AgentPictures(emptyList()) { listOf(original) }
        val keys=book.select(Json.parseToJsonElement("""{"image_ids":["all"]}""").jsonObject)!!
        val base=book.attach(listOf(UIMessage.user("check attached")),keys)
        val frame=me.rerere.rikkahub.agent.runtime.agentImageFrame(base,ProviderSetting.Codex())
        generate(tools=listOf(tool("a")),input=base,transform=listOf(frame)).collect()
        assertEquals(2,sent.size)
        for (req in sent) {
            val user=req.input.single { it.field("role")=="user" }
            val chunks=user.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals(pixels,chunks.single { it.field("type")=="input_image" }.field("image_url"))
            assertEquals("check attached",chunks.first().field("text"))
        }
        assertEquals(sent.first().input, sent.last().input.take(sent.first().input.size))
    }

    private fun text(value: String, index: Int) = sse(
        """{"type":"response.output_text.delta","item_id":"msg_$value","output_index":$index,"delta":"$value"}""",
    )

    private fun reasoning(index: Int) = itemEvent(
        "done", index,
        """{"type":"reasoning","id":"$REASONING_ID","summary":[],"encrypted_content":"$CIPHERTEXT"}""",
    )

    private fun call(name: String, index: Int): String {
        val item = """{"type":"function_call","id":"fc_$name","call_id":"call_$name","name":"$name","arguments":"{}"}"""
        return itemEvent("added", index, item) + itemEvent("done", index, item)
    }

    private fun itemEvent(phase: String, index: Int, item: String) =
        sse("""{"type":"response.output_item.$phase","output_index":$index,"item":$item}""")

    private fun sse(event: String) = "data: $event\n\n"

    private fun withFixture(
        vararg replies: () -> ResponseBody,
        context: Context = ContextWrapper(null),
        responseHeaders: List<Map<String, String>> = emptyList(),
        omitContentTypeAt: Set<Int> = emptySet(),
        test: suspend Fixture.() -> Unit,
    ): Unit = runBlocking {
        Fixture(context, replies.toList(), responseHeaders, omitContentTypeAt).use { fixture ->
            withTimeout(65_000L) { fixture.test() }
        }
    }

    // The JVM's mockable Android jar removes final and otherwise returns null from getString.
    // Non-null stubs let the real retry branch run instead of masking a replay with a stub NPE.
    @Suppress("OVERRIDING_FINAL_MEMBER")
    private class RetryContext : ContextWrapper(null) {
        override fun getString(resId: Int): String = "Synthetic network error"
        override fun getString(resId: Int, vararg formatArgs: Any?): String = "Synthetic retry status"
    }

    private class Fixture(
        context: Context,
        private val replies: List<() -> ResponseBody>,
        private val responseHeaders: List<Map<String, String>> = emptyList(),
        private val omitContentTypeAt: Set<Int> = emptySet(),
    ) : Closeable {
        val sent = CopyOnWriteArrayList<SentRequest>()
        val executed = mutableListOf<String>()
        private val accounts = listOf("a", "b").map { id ->
            CodexAccount(
                id = id,
                name = "Fixture $id",
                chatgptAccountId = "fixture-workspace-$id",
                accessToken = "fixture-access-$id",
                refreshToken = "fixture-refresh-$id",
                expiresAt = Long.MAX_VALUE,
            )
        }
        private val client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor { chain ->
            val request = chain.request()
            // Never proceed: even unexpected refreshes or extra requests stay inside the fixture.
            if (request.method != "POST" || !request.url.encodedPath.endsWith("/responses")) {
                throw IOException("Unexpected non-generation request")
            }
            val owner = accounts.firstOrNull {
                request.headers.values("Authorization") == listOf("Bearer ${it.accessToken}") &&
                    request.headers.values("ChatGPT-Account-ID") == listOf(it.chatgptAccountId)
            }?.id
            val body = Buffer().also { checkNotNull(request.body).writeTo(it) }
            val tsValues = request.headers.values("x-codex-turn-state")
            sent += SentRequest(owner, Json.parseToJsonElement(body.readUtf8()).jsonObject, tsValues.lastOrNull(), tsValues)
            val reply = replies.getOrNull(sent.lastIndex) ?: throw IOException("Unexpected extra generation POST")
            val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
            if (sent.lastIndex !in omitContentTypeAt) builder.header("Content-Type", "text/event-stream")
            responseHeaders.getOrNull(sent.lastIndex)?.forEach { (k, v) -> builder.addHeader(k, v) }
            builder.body(reply()).build()
        }.build()
        private val scope = AppScope().apply {
            val delegate = AppScope::class.java.declaredFields
                .single { CoroutineScope::class.java.isAssignableFrom(it.type) }.apply { isAccessible = true }
            (delegate.get(this) as CoroutineScope).cancel()
            delegate.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        val repository = CodexAccountRepository(MemoryStore(CodexAccountState(accounts = accounts)), client, Json)
        private val loop = GenerationLoop(context, providerManager(CodexProvider(client, repository, Json, scope)), Json)
        private val model = Model(modelId = "fixture-model", contextLength=8192, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))
        private val setting = ProviderSetting.Codex(enabled = true, models = listOf(model))

        fun generate(tools: List<Tool> = emptyList(), autoRetry: Boolean = false, maxSteps: Int = replies.size, stream: Boolean = true, onStep: (String?,Boolean,Boolean,Boolean?,String?)->Unit = {_,_,_,_,_->}, input:List<UIMessage> = listOf(UIMessage.user("Synthetic request")), transform:List<me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer> = emptyList(), reserve:Int? = null, cache: CodexAgentCache? = CodexAgentCache("fixture-agent")) =
            loop.generateText(
                settings = Settings(
                    providers = listOf(setting),
                    networkSetting = NetworkSetting(enableAutoRetry = autoRetry),
                ),
                model = model,
                messages = input, inputTransformers = transform,
                assistant = Assistant(streamOutput = stream,maxTokens=reserve),
                tools = tools,
                maxSteps = maxSteps,
                truncationAutoResumeMax = 0,
                agentCodexCache = cache,
                onAgentStepEnd = onStep,
            )

        fun tool(name: String, duringExecution: suspend () -> Unit = {}) = Tool(
            name = name,
            description = "Synthetic tool $name",
            parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = {
                executed += name
                duringExecution()
                listOf(UIMessagePart.Text("local-$name"))
            },
        )

        override fun close() {
            scope.cancel()
            client.dispatcher.cancelAll()
            client.dispatcher.executorService.shutdown()
        }

    }

    private class SentRequest(
        val owner: String?,
        val body: JsonObject,
        val turnState: String? = null,
        val turnStateValues: List<String> = listOfNotNull(turnState),
    ) {
        val input get() = checkNotNull(body["input"]).jsonArray.map { it.jsonObject }
    }

    private class MemoryStore(private var state: CodexAccountState) : CodexAccountPersistence {
        override fun read() = state
        override fun write(state: CodexAccountState) {
            this.state = state
        }
    }

    private companion object {
        private fun providerManager(codex: CodexProvider): ProviderManager {
            // Only the registry is needed, not the Context cache directory or the other providers.
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            return (unsafe.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
                    .set(this, mutableMapOf<String, Provider<*>>())
                registerProvider("codex", codex)
            }
        }

        const val REASONING_ID = "rs_fixture_a"
        const val CIPHERTEXT = "synthetic-suite-ciphertext"
        const val PARTIAL = "partial-output"
        const val CUT_ERROR = "Synthetic SSE body disconnected"
        val SSE_TYPE = "text/event-stream".toMediaType()

        fun JsonObject.field(key: String): String? = (get(key) as? JsonPrimitive)?.content
    }
}
