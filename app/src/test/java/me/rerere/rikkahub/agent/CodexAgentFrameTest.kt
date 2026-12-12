package me.rerere.rikkahub.agent

import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class CodexAgentFrameTest {
    private val repo = InMemoryAgentThreadRepository()
    private val background = "Identical explicit history\n" + "Z".repeat(30000)
    private fun child(id: String, task: String, parent: String = "parent", role: AgentRole = AgentRole.EXPLORER, context: String? = background) =
        AgentThread(id = id, task = task, role = role, conversationId = parent, workspaceId = "local", contextSummary = context, createdAt = Instant.EPOCH)
    private fun frame(t: AgentThread, turns: List<AgentFollowUpTurn>) = codexPromptForThread(t, turns,
        buildIsolatedAssistant(Assistant(), t, rulesOnly = true).systemPrompt)
    private data class Sent(val input: JsonArray, val group: String?, val child: String?, val bodyKey: String?) {
        fun text(i: Int) = input[i].jsonObject.getValue("content").jsonPrimitive.content
        fun role(i: Int) = input[i].jsonObject.getValue("role").jsonPrimitive.content
    }
    private suspend fun send(t: AgentThread, turns: List<AgentFollowUpTurn> = emptyList(), suffix: String = ""): Sent {
        val frame = frame(t, turns); val meter = codexCacheForThread(t, frame, repo)
        var actual: Sent? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request(); val body = Json.parseToJsonElement(Buffer().also { req.body!!.writeTo(it) }.readUtf8()).jsonObject
            actual = Sent(body.getValue("input").jsonArray, req.header("session-id"), req.header("thread-id"), body["prompt_cache_key"]?.jsonPrimitive?.content)
            Response.Builder().request(req).protocol(Protocol.HTTP_2).code(200).message("OK")
                .body("data: {\"type\":\"response.completed\",\"response\":{}}\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val p = ChatGPTProvider(client) { _, _ -> OAuthCredential("fixture") }
            val input = withFollowUpReports(buildAgentInputMessages(t, emptyList(), false), turns)
            val params = TextGenerationParams(model = Model(modelId = "fake"), customBody = listOf(CustomBody("prompt_cache_key", JsonPrimitive("other")))).withCodexAgentCache(meter)
            p.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.system(frame.localText + suffix)) + input, params).toList()
            return checkNotNull(actual)
        } finally { client.dispatcher.executorService.shutdown() }
    }
    @Test fun siblingRolesShareRoutingAndLongUserDataButNeverEachOthersTask() = runBlocking {
        val a = send(child("child-a", "private-A"));val b = send(child("child-b", "private-B", role = AgentRole.REVIEWER))
        assertEquals("parent", a.group); assertEquals(a.group, b.group);assertEquals(a.group, a.bodyKey);assertEquals(b.group, b.bodyKey)
        assertEquals("child-a", a.child); assertEquals("child-b", b.child)
        assertEquals(a.input.take(2), b.input.take(2));assertEquals("user", a.role(1));assertEquals(background, a.text(1))
        assertEquals(1, b.input.count { it.jsonObject["content"]?.jsonPrimitive?.content?.contains(background) == true })
        assertFalse(a.input.toString().contains("private-B"));assertFalse(b.input.toString().contains("private-A"));assertEquals("private-B", b.text(b.input.lastIndex))
        assertTrue(b.text(2).contains("reviewer"));assertEquals("developer",b.role(2))
    }
    @Test fun sameChildFollowupKeepsStableInstructionsAndAddsSavedAnswerAndNewQuestionAfterwards() = runBlocking {
        val t = child("c", "original"); val a = send(t, suffix = "\ntool note"); val next = t.copy(task = "follow up", observedTurn = 1)
        val b = send(next, listOf(AgentFollowUpTurn(1, "original", "saved answer", "follow up")), "\ntool note")
        assertEquals(a.input.take(3), b.input.take(3));assertTrue(b.text(2).endsWith("tool note"));assertEquals("follow up", b.text(b.input.lastIndex));assertTrue(b.text(3).contains("saved answer"));assertEquals(a.child,b.child)
    }
    @Test fun blankContextDoesNotFetchParentHistoryAndDifferentParentsDoNotShareRoutes() = runBlocking {
        val a = send(child("a", "ask", context = null));val b = send(child("b", "other", parent="other-parent", context=null))
        assertNotEquals(a.group,b.group); assertEquals(listOf("developer", "user"),a.input.indices.map(a::role));assertFalse(a.input.toString().contains(background))
    }
    @Test fun savedAccountMarkersArePrivateToEachChildAndSurviveANewMeter() = runBlocking {
        val c=child("A","ask");val d=child("B","other");repo.insertThread(c);repo.insertThread(d)
        fun m(t: AgentThread) = codexCacheForThread(t, frame(t, emptyList()), repo)
        val one=m(c);val two=m(d);one.accountPin.write("a".repeat(64));assertNull(two.accountPin.read());assertEquals("a".repeat(64),m(c).accountPin.read())
        assertTrue(repo.eventsFlow(c.id).first().isEmpty());assertTrue(repo.tokenUsageEventsFlow(c.conversationId).first().isEmpty());assertTrue(repo.messages(c.id).isEmpty())
    }
    @Test fun localStepBookkeepingDoesNotDropOlderAnswersButNativeMetadataStillUsesTheSafeBudget() = runBlocking {
        val prior=listOf(AgentFollowUpTurn(1,"initial","OLDER_CANARY","second"),AgentFollowUpTurn(2,"second","recent","third"))
        val request=withFollowUpReports(listOf(UIMessage.system("role"),UIMessage.user("third")),prior)
        val f=FollowUpRequestFrame(request,prior);val model=Model(modelId="test",contextLength=8192)
        val ctx=me.rerere.rikkahub.data.ai.transformers.TransformerContext(android.content.ContextWrapper(null),model,Assistant(maxTokens=1024),
            me.rerere.rikkahub.data.datastore.Settings(providers=listOf(ProviderSetting.Codex(models=listOf(model)))))
        val local=buildJsonObject { put("_local_codex_child_step","55847dd5-1e21-43ac-9cc4-6a62cd829630");put("_local_codex_child_owner","a".repeat(64)) }
        suspend fun keeps(meta:JsonObject?) = f.transform(ctx,request+ UIMessage.assistant("").copy(parts=listOf(me.rerere.ai.ui.UIMessagePart.Text("short reply",meta)))).any{"OLDER_CANARY" in it.toText()}
        assertTrue(keeps(null));assertTrue("Local-only bookkeeping is never provider input",keeps(local));assertFalse(keeps(JsonObject(local+("native" to JsonPrimitive("opaque")))))
    }

    @Test fun v1059CodexReasoningMetadataCountsWireBytesInsteadOfDroppingOlderAnswers() = runBlocking {
        val prior = listOf(AgentFollowUpTurn(1, "initial", "OLDER_CANARY", "second"), AgentFollowUpTurn(2, "second", "recent", "third"))
        val request = withFollowUpReports(listOf(UIMessage.system("role"), UIMessage.user("third")), prior)
        val frame = FollowUpRequestFrame(request, prior)
        val model = Model(modelId = "test", contextLength = 8192)
        val ctx = me.rerere.rikkahub.data.ai.transformers.TransformerContext(
            android.content.ContextWrapper(null), model, Assistant(maxTokens = 1024),
            me.rerere.rikkahub.data.datastore.Settings(providers = listOf(ProviderSetting.Codex(models = listOf(model)))),
        )
        val local = mapOf(
            "_local_codex_child_step" to JsonPrimitive("55847dd5-1e21-43ac-9cc4-6a62cd829630"),
            "_local_codex_child_owner" to JsonPrimitive("a".repeat(64)),
        )
        suspend fun keepsReasoning(meta: JsonObject?): Boolean {
            val part = me.rerere.ai.ui.UIMessagePart.Reasoning("summary", metadata = meta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT)
            return frame.transform(ctx, request + UIMessage.assistant("").copy(parts = listOf(part))).any { "OLDER_CANARY" in it.toText() }
        }
        val normalCodex = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_1"), "encrypted_content" to JsonPrimitive("gAAAA_short")))
        val oversizedCodex = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_2"), "encrypted_content" to JsonPrimitive("E".repeat(4000))))
        val escapedOversized = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_3"), "encrypted_content" to JsonPrimitive("\u0000".repeat(700))))
        val unknownExtra = JsonObject(normalCodex + ("native" to JsonPrimitive("opaque")))
        assertTrue("Known Codex reasoning metadata within budget keeps older report", keepsReasoning(normalCodex))
        assertFalse("Oversized encrypted_content still respects safety budget", keepsReasoning(oversizedCodex))
        assertFalse("JSON-escaped control chars cannot bypass safety budget", keepsReasoning(escapedOversized))
        assertFalse("Unknown provider key on Reasoning stays conservative", keepsReasoning(unknownExtra))

        // Two SUMMARY_TEXT fragments sharing one reasoning_id + 2000B ciphertext serialize ciphertext ONCE on the wire.
        val sharedMeta = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_shared"), "encrypted_content" to JsonPrimitive("C".repeat(2000))))
        val multiPartAssistant = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 1", metadata = sharedMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 2", metadata = sharedMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
            me.rerere.ai.ui.UIMessagePart.Reasoning("X".repeat(3000), metadata = sharedMeta, reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT),
        ))
        assertTrue(
            "Shared reasoning_id ciphertext is counted once and unsent REASONING_TEXT does not overcharge budget",
            frame.transform(ctx, request + multiPartAssistant).any { "OLDER_CANARY" in it.toText() },
        )

        // Inserting a part with a different step splits the serialized groups into TWO reasoning items (2 x 2000B > 3584B budget).
        val splitByGapAssistant = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 1", metadata = sharedMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
            me.rerere.ai.ui.UIMessagePart.Text("gap"),
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 2", metadata = sharedMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
        ))
        assertFalse(
            "Different step gap splits serialized reasoning into two wire items and must respect budget",
            frame.transform(ctx, request + splitByGapAssistant).any { "OLDER_CANARY" in it.toText() },
        )

        // Same step & group with same reasoning_id: ResponseAPI sends ONLY the first fragment's ciphertext.
        val firstShortMeta = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_asym"), "encrypted_content" to JsonPrimitive("short")))
        val secondLongMeta = JsonObject(local + mapOf("reasoning_id" to JsonPrimitive("rs_asym"), "encrypted_content" to JsonPrimitive("L".repeat(4000))))
        val asymAssistant = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 1", metadata = firstShortMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
            me.rerere.ai.ui.UIMessagePart.Reasoning("part 2", metadata = secondLongMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
        ))
        assertTrue(
            "Duplicate reasoning_id in same group uses first fragment's wire ciphertext and must not overcharge",
            frame.transform(ctx, request + asymAssistant).any { "OLDER_CANARY" in it.toText() },
        )

        // Non-Codex provider (ordinary OpenAI API key) must retain its original conservative behavior unchanged.
        val openAiCtx = me.rerere.rikkahub.data.ai.transformers.TransformerContext(
            android.content.ContextWrapper(null), model, Assistant(maxTokens = 1024),
            me.rerere.rikkahub.data.datastore.Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(model)))),
        )
        val nonCodexMeta = buildJsonObject {
            put("reasoning_id", JsonPrimitive("rs_1"))
            put("encrypted_content", JsonPrimitive("short"))
        }
        val openAiAssistant = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("summary", metadata = nonCodexMeta, reasoningType = me.rerere.ai.ui.ReasoningType.SUMMARY_TEXT),
        ))
        assertFalse(
            "Non-Codex provider must keep conservative fallback for provider reasoning metadata",
            frame.transform(openAiCtx, request + openAiAssistant).any { "OLDER_CANARY" in it.toText() },
        )
    }

    @Test fun v1059MultipleCodexReasoningItemsNeverUnderestimateSerializedWireBytes() = runBlocking {
        val prior = listOf(AgentFollowUpTurn(1, "initial", "OLDER_CANARY", "second"), AgentFollowUpTurn(2, "second", "recent", "third"))
        val request = withFollowUpReports(listOf(UIMessage.system("role"), UIMessage.user("third")), prior)
        val frame = FollowUpRequestFrame(request, prior)
        val local = mapOf(
            "_local_codex_child_step" to JsonPrimitive("step-multi-reasoning"),
            "_local_codex_child_owner" to JsonPrimitive("a".repeat(64)),
        )
        val threeReasoningParts = listOf("1", "2", "3").map { idx ->
            val meta = JsonObject(local + mapOf(
                "reasoning_id" to JsonPrimitive("r$idx"),
                "encrypted_content" to JsonPrimitive("e$idx"),
            ))
            me.rerere.ai.ui.UIMessagePart.Reasoning("", metadata = meta, reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT)
        }
        val multiReasoningAssistant = UIMessage.assistant("").copy(parts = threeReasoningParts)

        // 1. Measure actual UTF-8 bytes serialized on the wire by ResponseAPI for those 3 reasoning items.
        var capturedReasoningBytes = 0L
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = Json.parseToJsonElement(Buffer().also { req.body!!.writeTo(it) }.readUtf8()).jsonObject
            val reasoningItems = body.getValue("input").jsonArray.filter {
                it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning"
            }
            assertEquals(3, reasoningItems.size)
            capturedReasoningBytes = reasoningItems.joinToString(",") { it.toString() }.toByteArray(Charsets.UTF_8).size.toLong()
            Response.Builder().request(req).protocol(Protocol.HTTP_2).code(200).message("OK")
                .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("fixture") }
            provider.streamText(
                ProviderSetting.ChatGPT(),
                request + multiReasoningAssistant,
                TextGenerationParams(model = Model(modelId = "fake")),
            ).toList()
        } finally {
            client.dispatcher.executorService.shutdown()
        }
        // 3 * {"type":"reasoning","id":"r1","summary":[],"encrypted_content":"e1"} (68B each) + 2 commas = 206B.
        assertEquals(206L, capturedReasoningBytes)

        // 2. Construct the exact critical window where allowance for the assistant message is 200B:
        // strictly below the real 206B wire JSON (must omit OLDER_CANARY), yet above the buggy 196B estimate.
        val checkpointText = (request.first { it.isContextCheckpoint }.parts.single() as me.rerere.ai.ui.UIMessagePart.Text).text
        val basePrefixCost = (16L + 8L + 4L) + (16L + 8L + checkpointText.toByteArray(Charsets.UTF_8).size) + (16L + 8L + 5L)
        val olderJson = buildJsonObject {
            put("question", JsonPrimitive("initial"))
            put("answer", JsonPrimitive("OLDER_CANARY"))
            put("outcome", JsonPrimitive("已答完"))
        }.toString()
        val olderCost = olderJson.toByteArray(Charsets.UTF_8).size.toLong() + 1L

        suspend fun keepsAtAssistantAllowance(allowance: Long): Boolean {
            val outputReserve = 100
            val targetRemaining = basePrefixCost + olderCost + allowance
            val model = Model(modelId = "test", contextLength = (targetRemaining * 2L + outputReserve).toInt())
            val ctx = me.rerere.rikkahub.data.ai.transformers.TransformerContext(
                android.content.ContextWrapper(null), model, Assistant(maxTokens = outputReserve),
                me.rerere.rikkahub.data.datastore.Settings(providers = listOf(ProviderSetting.Codex(models = listOf(model)))),
            )
            return frame.transform(ctx, request + multiReasoningAssistant).any { "OLDER_CANARY" in it.toText() }
        }

        assertFalse(
            "Allowance (200B) < actual serialized reasoning JSON ($capturedReasoningBytes B) must not admit older report",
            keepsAtAssistantAllowance(200L),
        )
        assertTrue(
            "Generous allowance (400B) still retains older report",
            keepsAtAssistantAllowance(400L),
        )
    }

    @Test fun v1059DuplicateUnsentReasoningTextFragmentsAddZeroWireCostOnScopedCodexPath() = runBlocking {
        val owner = "a".repeat(64)
        val prior = listOf(AgentFollowUpTurn(1, "initial", "OLDER_CANARY", "second"), AgentFollowUpTurn(2, "second", "recent", "third"))
        val request = withFollowUpReports(listOf(UIMessage.system("role"), UIMessage.user("third")), prior)
        val frame = FollowUpRequestFrame(request, prior)
        val meta = buildJsonObject {
            put("_local_codex_child_step", JsonPrimitive("step-dup-reasoning"))
            put("_local_codex_child_owner", JsonPrimitive(owner))
            put("reasoning_id", JsonPrimitive("r1"))
            put("encrypted_content", JsonPrimitive("e1"))
        }
        val singleFragment = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("", metadata = meta, reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT),
        ))
        val twoFragments = UIMessage.assistant("").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Reasoning("", metadata = meta, reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT),
            me.rerere.ai.ui.UIMessagePart.Reasoning("unsent duplicate thought body", metadata = meta, reasoningType = me.rerere.ai.ui.ReasoningType.REASONING_TEXT),
        ))

        val checkpointText = (request.first { it.isContextCheckpoint }.parts.single() as me.rerere.ai.ui.UIMessagePart.Text).text
        val basePrefixCost = (16L + 8L + 4L) + (16L + 8L + checkpointText.toByteArray(Charsets.UTF_8).size) + (16L + 8L + 5L)
        val olderJson = buildJsonObject {
            put("question", JsonPrimitive("initial"))
            put("answer", JsonPrimitive("OLDER_CANARY"))
            put("outcome", JsonPrimitive("已答完"))
        }.toString()
        val olderCost = olderJson.toByteArray(Charsets.UTF_8).size.toLong() + 1L

        // Allowance 114B sits strictly between single-fragment cost (102B/110B) and buggy two-fragment cost (118B).
        val outputReserve = 100
        val modelWindow = ((basePrefixCost + olderCost + 114L) * 2L + outputReserve).toInt()

        suspend fun runScoped(assistant: UIMessage): Pair<String, Boolean> {
            var capturedReasoningJson = ""
            var capturedHasOlder = false
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val req = chain.request()
                val body = Json.parseToJsonElement(Buffer().also { req.body!!.writeTo(it) }.readUtf8()).jsonObject
                val input = body.getValue("input").jsonArray
                capturedReasoningJson = input
                    .filter { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }
                    .joinToString(",") { it.toString() }
                capturedHasOlder = input.toString().contains("OLDER_CANARY")
                Response.Builder().request(req).protocol(Protocol.HTTP_2).code(200).message("OK")
                    .body("data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n".toResponseBody("text/event-stream".toMediaType())).build()
            }.build()
            try {
                val meter = CodexAgentCache("scoped-dup-reasoning").apply {
                    refineFollowUpMessages = { msgs, selectedOwner ->
                        frame.outgoingForCodexOwner(msgs, modelWindow = modelWindow, outputReserve = outputReserve, owner = selectedOwner)
                    }
                }
                val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential("unused") }.apply {
                    agentCredentialsFor = {
                        object : CodexRequestCredentialSource {
                            override val ownerKey = owner
                            override suspend fun finish() {}
                            override suspend fun getCredential(setting: ProviderSetting.Account, rejectedAccessToken: String?) =
                                OAuthCredential("tok-a", accountId = "acct-a")
                        }
                    }
                }
                val params = TextGenerationParams(model = Model(modelId = "fake")).withCodexAgentCache(meter)
                provider.streamText(ProviderSetting.ChatGPT(), request + assistant, params).toList()
                return capturedReasoningJson to capturedHasOlder
            } finally {
                client.dispatcher.executorService.shutdown()
            }
        }

        val (singleJson, singleHasOlder) = runScoped(singleFragment)
        val (doubleJson, doubleHasOlder) = runScoped(twoFragments)
        assertEquals(68, singleJson.toByteArray(Charsets.UTF_8).size)
        assertEquals("Duplicate unsent REASONING_TEXT must not change serialized reasoning JSON", singleJson, doubleJson)
        assertTrue("Single fragment within 114B allowance keeps older report", singleHasOlder)
        assertTrue("Adding an unsent duplicate REASONING_TEXT fragment must keep older report identically", doubleHasOlder)
    }

}
