package me.rerere.rikkahub.data.codex

import android.content.ContextWrapper
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import me.rerere.ai.core.IncrementalUsage
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.codex.CodexSocketTest.Endpoint
import me.rerere.rikkahub.data.codex.CodexSocketTest.Step
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe

class CodexIncrementalFlowTest {
    private fun scenario(
        vararg steps: Step,
        cache: Boolean = true,
        firstReply: List<String>? = null,
        secondReply: List<String>? = null,
        body: suspend Endpoint.() -> Unit,
    ): Unit = runBlocking {
        val endpoint = Endpoint(steps.toList(), cache) { index ->
            when (index) {
                0 -> firstReply
                1 -> secondReply
                else -> null
            }
        }
        try { withTimeout(20_000) { endpoint.body() } } finally { endpoint.close() }
    }

    private suspend fun Endpoint.generate(
        executions: Int,
        messages: List<UIMessage> = first,
        conversationId: Uuid = Uuid.random(),
        incremental: Boolean = true,
        compression: Boolean = false,
        stream: Boolean = true,
        executionCount: AtomicInteger = AtomicInteger(),
        resumeLimit: Int = 0,
    ): List<UIMessage> {
        val memory = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        val manager = (memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
            ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
                .set(this, mutableMapOf<String, Provider<*>>())
            registerProvider("codex", provider)
        }
        val executed = executionCount
        val tool = Tool(name = "read", description = "fixture", parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = { listOf(UIMessagePart.Text("result-${executed.incrementAndGet()}")) })
        val target = model.copy(abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING), tools = setOf(BuiltInTools.Search))
        val settings = Settings(providers = listOf(prefs.copy(
            models = listOf(target), enabled = true, incrementalTransfer = incremental, uploadCompression = compression,
        )))
        @Suppress("OVERRIDING_FINAL_MEMBER")
        val last = GenerationLoop(object : ContextWrapper(null) {
            override fun getString(resId: Int, vararg formatArgs: Any?) = "Retry"
        }, manager, Json).generateText(
            settings = settings, model = target, assistant = Assistant(streamOutput = stream), messages = messages,
            tools = listOf(tool), conversationId = conversationId, useReplyBriefs = true, truncationAutoResumeMax = resumeLimit,
        ).last() as GenerationChunk.Messages
        assertEquals(executions, executed.get())
        assertEquals(MessageRole.ASSISTANT, last.messages.last().role)
        return last.messages
    }

    private fun UIMessage.assertUsage(requests: Int, hits: Int) {
        val usage = checkNotNull(incrementalUsage)
        assertEquals(requests, usage.requests)
        assertEquals(hits, usage.hits)
        if (hits > 0) assertTrue(usage.savedBytes > 0L) else assertEquals(0L, usage.savedBytes)
    }

    // Compare content as booleans: a failed assertion must not dump a transcript or a tool result.
    private fun Endpoint.assertResults(index: Int, vararg results: Pair<String, String>) {
        val packet = sent[index]
        assertTrue(packet.trafficText("previous_response_id") == "resp${index - 1}")
        val input = packet.getValue("input").jsonArray
        assertEquals(results.size, input.size)
        results.forEachIndexed { i, (id, result) ->
            val item = input[i].jsonObject
            assertTrue(item.trafficText("type") == "function_call_output")
            assertTrue(item.trafficText("call_id") == id)
            assertTrue(item.trafficText("output") == result)
        }
    }

    @Test fun threeToolRoundsCountOnlyThisAnswerAndNeverUploadTheOldTextAgain() =
        scenario(Step.TOOL, Step.TOOL, Step.TOOL, Step.OK) {
            val oldText = "earlier-text-".repeat(512)
            val previous = UIMessage.assistant(oldText).copy(
                incrementalUsage = IncrementalUsage(requests = 7, hits = 5, savedBytes = 987L),
            )
            val history = first + previous + UIMessage.user("new-question")
            val out = generate(3, messages = history, compression = true)
            assertEquals(4, sent.size)
            assertEquals(1, handshakes.size)
            assertTrue(posts.isEmpty())
            full(0)
            assertTrue(sent[0].getValue("input").toString().contains(oldText))
            for (i in 1..3) {
                assertResults(i, (if (i == 1) "x" else "x${i - 1}") to "result-$i")
                val packet = sent[i].toString()
                assertFalse(packet.contains("earlier-text-") || packet.contains("new-question") || packet.contains("hello"))
            }
            assertEquals(history.size + 1, out.size)
            assertEquals(previous.id, out[1].id)
            out[1].assertUsage(7, 5)
            assertEquals(987L, out[1].incrementalUsage!!.savedBytes)
            assertNull(out[2].incrementalUsage)
            assertEquals(3, out.last().getTools().count { it.isExecuted })
            assertTrue(out.last().parts.any { it is UIMessagePart.Text && it.text == "yes" })
            out.last().assertUsage(4, 3)
        }

    private fun message(id: String, vararg text: String, phase: String? = null) = buildJsonObject {
        put("type", "message"); put("role", "assistant"); put("id", id)
        if (phase != null) put("phase", phase)
        putJsonArray("content") {
            text.forEach { add(buildJsonObject { put("type", "output_text"); put("text", it) }) }
        }
    }

    // Supply both the stream consumed by the UI and the completed output used for the next turn.
    private fun toolTurn(
        vararg prefix: JsonObject,
        calls: Int = 1,
        status: Boolean = true,
        responseId: String = "resp0",
    ): List<String> = buildList {
        val output = prefix.toList() + (1..calls).map { i ->
            buildJsonObject {
                put("type", "function_call"); put("id", "f$i"); put("call_id", "c$i")
                put("name", "read"); put("arguments", "{}")
            }
        }
        output.forEachIndexed { index, item ->
            val id = item.getValue("id")
            add("""{"type":"response.output_item.added","output_index":$index,"item":$item}""")
            when (item.trafficText("type")) {
                "message" -> item.getValue("content").jsonArray.forEachIndexed { i, part ->
                    val text = part.jsonObject.getValue("text")
                    add("""{"type":"response.output_text.delta","item_id":$id,"content_index":$i,"delta":$text}""")
                    add("""{"type":"response.output_text.done","item_id":$id,"content_index":$i,"text":$text}""")
                }
                "reasoning" -> {
                    val summary = item.getValue("summary").jsonArray.single().jsonObject.getValue("text")
                    add("""{"type":"response.reasoning_summary_text.delta","item_id":$id,"summary_index":0,"delta":$summary}""")
                }
            }
            add("""{"type":"response.output_item.done","output_index":$index,"item":$item}""")
        }
        val response = buildJsonObject {
            put("id", responseId)
            if (status) put("status", "completed")
            put("output", JsonArray(output))
        }
        add("""{"type":"response.completed","response":$response}""")
    }

    private suspend fun Endpoint.continuedAnswer(stream: Boolean = true): UIMessage {
        val answer = generate(1, stream = stream).last()
        assertEquals(2, sent.size)
        assertEquals(1, handshakes.size)
        assertTrue(posts.isEmpty())
        full(0)
        assertResults(1, "c1" to "result-1")
        answer.assertUsage(2, 1)
        return answer
    }

    @Test fun twoOutputTextBlocksInOneMessageContinueWithOnlyTheResult() =
        scenario(firstReply = toolTurn(message("m0", "first-", "second"))) {
            val parts = continuedAnswer().parts.filterIsInstance<UIMessagePart.Text>()
            assertTrue(parts.joinToString("") { it.text } == "first-secondyes")
        }

    @Test fun adjacentAssistantMessagesContinueWithOnlyTheResult() =
        scenario(firstReply = toolTurn(message("m0", "first-"), message("m1", "second"))) {
            val parts = continuedAnswer().parts.filterIsInstance<UIMessagePart.Text>()
            assertTrue(parts.joinToString("") { it.text } == "first-secondyes")
        }

    @Test fun completedEventWithIdButWithoutStatusCanContinue() =
        scenario(firstReply = toolTurn(status = false)) { continuedAnswer() }

    @Test fun summaryWithoutEncryptedContentIsRetainedAndCanContinue() = scenario(firstReply = toolTurn(
        Json.parseToJsonElement("""{"type":"reasoning","id":"r0","summary":[{"type":"summary_text","text":"brief"}]}""").jsonObject,
    )) {
        val part = continuedAnswer().parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertTrue(part.reasoning == "brief")
    }

    @Test fun twoParallelCallsReturnBothResultsInOneDelta() = scenario(firstReply = toolTurn(calls = 2)) {
        val answer = generate(2).last()
        val tools = answer.getTools()
        assertEquals(2, tools.size)
        val results = tools.map { (it.output.single() as UIMessagePart.Text).text }
        assertTrue(results.toSet() == setOf("result-1", "result-2"))
        assertEquals(2, sent.size)
        assertTrue(posts.isEmpty())
        assertResults(1, "c1" to results[0], "c2" to results[1])
        answer.assertUsage(2, 1)
    }

    @Test fun completedWebSearchStaysInTheAnswerAndOnlyTheLocalCallNeedsAResult() = scenario(firstReply = toolTurn(
        Json.parseToJsonElement("""{"type":"web_search_call","id":"ws0","status":"completed","action":{"type":"search","query":"fixture"}}""").jsonObject,
    )) {
        val search = continuedAnswer().parts.filterIsInstance<UIMessagePart.ServerTool>().single()
        assertTrue(search.toolCallId == "ws0" && search.toolName == "web_search")
        assertEquals(ServerToolStatus.COMPLETED, search.status)
        assertTrue((search.input as? JsonObject)?.trafficText("query") == "fixture")
    }

    @Test fun wholeResponseDisplayAlsoCountsTheToolContinuation() = scenario(firstReply = toolTurn()) {
        continuedAnswer(stream = false)
    }

    @Test fun differentLoginUploadsTheWholeToolHistory() = scenario(Step.TOOL, Step.OK, cache = false) {
        val answer = generate(1).last()
        assertEquals(2, sent.size)
        assertTrue(handshakes.map { it.header("ChatGPT-Account-ID") } == listOf("group-a", "group-b"))
        full(1)
        val input = sent[1].getValue("input").jsonArray.map { it.jsonObject }
        assertTrue(input.any { it.trafficText("content") == "hello" })
        assertTrue(input.any { it.trafficText("type") == "function_call" && it.trafficText("call_id") == "x" })
        assertTrue(input.any { it.trafficText("type") == "function_call_output" && it.trafficText("output") == "result-1" })
        answer.assertUsage(2, 0)
    }

    @Test fun nextQuestionReusesTheConnectionButStartsSeparateUsage() = scenario {
        val chat = Uuid.random()
        val history = generate(0, conversationId = chat)
        val out = generate(0, messages = history + UIMessage.user("follow-up"), conversationId = chat)
        assertEquals(2, sent.size)
        assertEquals(1, handshakes.size)
        assertTrue(sent[1].trafficText("previous_response_id") == "resp0")
        assertTrue(sent[1].getValue("input").jsonArray.single().jsonObject.trafficText("content") == "follow-up")
        assertEquals(history.last().id, out[1].id)
        out[1].assertUsage(1, 0)
        out.last().assertUsage(1, 1)
    }

    private fun List<UIMessage>.roundTrip(): List<UIMessage> = Json.decodeFromString(Json.encodeToString(this))

    private fun Endpoint.assertSession(chat: Uuid) {
        assertTrue(posts.isEmpty())
        assertTrue(handshakes.all { it.header("session-id") == chat.toString() })
        assertTrue(sent.all { it.trafficText("model") == model.modelId && it.trafficText("prompt_cache_key") == chat.toString() })
    }

    private fun readId(index: Int) = if (index == 0) "x" else "x$index"

    private suspend fun Endpoint.sequentialReads(count: Int, chat: Uuid): List<UIMessage> {
        val history = generate(count, conversationId = chat).roundTrip()
        assertEquals(count + 1, sent.size)
        assertEquals(1, handshakes.size)
        full(0)
        repeat(count) { i -> assertResults(i + 1, readId(i) to "result-${i + 1}") }
        val answer = history.last()
        assertEquals(count, answer.getTools().count { it.isExecuted })
        assertTrue((answer.parts.last() as? UIMessagePart.Text)?.text == "yes")
        answer.assertUsage(count + 1, count)
        return history
    }

    @Test fun hundredReadsThenNextQuestionSendsOnlyTheNewUserMessage() =
        scenario(*Array(100) { Step.TOOL }, Step.OK, Step.OK) {
            val chat = Uuid.random()
            val history = sequentialReads(100, chat)
            val out = generate(0, messages = history + UIMessage.user("follow-up"), conversationId = chat)
            assertEquals(102, sent.size)
            assertEquals(1, handshakes.size)
            assertSession(chat)
            assertTrue(sent.last().trafficText("previous_response_id") == "resp100")
            val item = sent.last().getValue("input").jsonArray.single().jsonObject
            assertTrue(item.trafficText("role") == "user" && item.trafficText("content") == "follow-up")
            out.last().assertUsage(1, 1)
        }

    private fun Endpoint.disconnectIdleSocket() {
        val socket = sockets.single()
        socket.listener.onClosed(socket, 1000, "fixture")
    }

    // Check both user turns and return just the intervening assistant items, in wire order.
    private suspend fun Endpoint.fullFollowUp(chat: Uuid, history: List<UIMessage>): List<JsonObject> {
        val index = sent.size
        val out = generate(0, messages = history + UIMessage.user("follow-up"), conversationId = chat)
        assertEquals(index + 1, sent.size)
        assertEquals(2, handshakes.size)
        assertSession(chat)
        full(index)
        out.last().assertUsage(1, 0)
        val prefix = sent.first().getValue("input").jsonArray
        val input = sent[index].getValue("input").jsonArray
        assertTrue(prefix.last().jsonObject.trafficText("content") == "hello")
        assertTrue(input.take(prefix.size) == prefix)
        val question = input.last().jsonObject
        assertTrue(question.trafficText("role") == "user" && question.trafficText("content") == "follow-up")
        return input.drop(prefix.size).dropLast(1).map { it.jsonObject }
    }

    private fun assertRead(call: JsonObject, output: JsonObject, id: String, result: String) {
        assertTrue(call.trafficText("type") == "function_call" && call.trafficText("call_id") == id)
        assertTrue(call.trafficText("name") == "read" && call.trafficText("arguments") == "{}")
        assertTrue(output.trafficText("type") == "function_call_output" && output.trafficText("call_id") == id)
        assertTrue(output.trafficText("output") == result)
    }

    private fun JsonObject.assistantBlocks(): List<String> {
        assertTrue(trafficText("role") == "assistant")
        val content = getValue("content")
        if (content is JsonPrimitive) return listOf(content.content)
        return content.jsonArray.map {
            assertTrue(it.jsonObject.trafficText("type") == "output_text")
            it.jsonObject.getValue("text").jsonPrimitive.content
        }
    }

    private fun List<JsonObject>.assertSequentialHistory(count: Int) {
        assertEquals(2 * count + 1, size)
        repeat(count) { i -> assertRead(this[2 * i], this[2 * i + 1], readId(i), "result-${i + 1}") }
        assertTrue(last().assistantBlocks() == listOf("yes"))
    }

    @Test fun reconnectAfterTwentyReadsReplaysEachCallImmediatelyBeforeItsResult() =
        scenario(*Array(20) { Step.TOOL }, Step.OK, Step.OK) {
            val chat = Uuid.random()
            val history = sequentialReads(20, chat)
            disconnectIdleSocket()
            fullFollowUp(chat, history).assertSequentialHistory(20)
        }

    @Test fun reconnectAfterParallelReadsReplaysBothCallsBeforeEitherResult() = scenario(firstReply = toolTurn(calls = 2)) {
        val chat = Uuid.random()
        val history = generate(2, conversationId = chat).roundTrip()
        val results = history.last().getTools().map { (it.output.single() as UIMessagePart.Text).text }
        assertTrue(results.toSet() == setOf("result-1", "result-2"))
        assertResults(1, "c1" to results[0], "c2" to results[1])
        disconnectIdleSocket()
        val items = fullFollowUp(chat, history)
        assertEquals(5, items.size)
        assertRead(items[0], items[2], "c1", results[0])
        assertRead(items[1], items[3], "c2", results[1])
        assertTrue(items[4].assistantBlocks() == listOf("yes"))
    }

    @Test fun nextQuestionOnDifferentLoginReplaysHistoryWithoutChangingSession() =
        scenario(Step.TOOL, Step.TOOL, Step.OK, Step.OK) {
            val chat = Uuid.random()
            val history = sequentialReads(2, chat)
            repo.setEnabled("a", false)
            fullFollowUp(chat, history).assertSequentialHistory(2)
            assertTrue(handshakes.map { it.header("ChatGPT-Account-ID") } == listOf("group-a", "group-b"))
        }

    private fun phasedAnswer() = toolTurn(
        message("m0", "checking-", "files", phase = "commentary"),
        message("m1", "the-", "original", phase = "final_answer"),
        calls = 0, responseId = "resp1",
    )

    @Test fun reconnectPreservesPostToolMessagePhasesAndTextBlocks() =
        scenario(Step.TOOL, secondReply = phasedAnswer()) {
            val chat = Uuid.random()
            val history = generate(1, conversationId = chat).roundTrip()
            assertResults(1, "x" to "result-1")
            disconnectIdleSocket()
            val items = fullFollowUp(chat, history)
            assertEquals(4, items.size)
            assertRead(items[0], items[1], "x", "result-1")
            assertTrue(items[2].trafficText("phase") == "commentary")
            assertTrue(items[2].assistantBlocks() == listOf("checking-", "files"))
            assertTrue(items[3].trafficText("phase") == "final_answer")
            assertTrue(items[3].assistantBlocks() == listOf("the-", "original"))
        }

    @Test fun editingPostToolTextNeverRestoresTheOriginalPhasedAnswer() =
        scenario(Step.TOOL, secondReply = phasedAnswer()) {
            val chat = Uuid.random()
            val history = generate(1, conversationId = chat).roundTrip()
            val answer = history.last()
            val edited = answer.copy(parts = answer.parts.map { part ->
                if (part is UIMessagePart.Text) part.copy(text = part.text.replace("original", "revision")) else part
            })
            val items = fullFollowUp(chat, history.dropLast(1) + edited)
            assertRead(items[0], items[1], "x", "result-1")
            assertTrue(items.drop(2).flatMap { it.assistantBlocks() }.joinToString("") == "checking-filesthe-revision")
            assertFalse(sent.last().toString().contains("original"))
        }

    @Test fun changingAssistantTextWhileKeepingItsIdForcesFullUpload() = scenario {
        val chat = Uuid.random()
        val history = generate(0, conversationId = chat)
        val edited = history.last().copy(parts = listOf(UIMessagePart.Text("yet")))
        val out = generate(0, messages = history.dropLast(1) + edited + UIMessage.user("follow-up"), conversationId = chat)
        assertEquals(2, sent.size)
        full(1)
        val input = sent[1].getValue("input").toString()
        assertTrue(input.contains("hello") && input.contains("yet") && input.contains("follow-up"))
        out.last().assertUsage(1, 0)
    }

    @Test fun upgradeFailureCountsOneFullHttpRequestNotAHit() = scenario(Step.UPGRADE) {
        val answer = generate(0).last()
        assertTrue(sent.isEmpty())
        assertEquals(1, handshakes.size)
        val body = Buffer().also { posts.single().body!!.writeTo(it) }.readUtf8()
        assertTrue(body.contains("hello") && !body.contains("previous_response_id"))
        assertTrue(answer.toText() == "fallback")
        answer.assertUsage(1, 0)
    }

    @Test fun contradictoryTerminalMetadataDoesNotCreditASaving() = runBlocking {
        for (field in listOf("error", "incomplete_details", "status")) {
            val e = Endpoint(listOf(Step.TOOL, Step.OK), true) { index ->
                if (index != 1) null else listOf(
                    """{"type":"response.output_text.delta","item_id":"m","delta":"yes"}""",
                    """{"type":"response.completed","$field":"failed","response":{"status":"completed","id":"resp1","output":[{"role":"assistant","type":"message","content":[{"type":"output_text","text":"yes"}]}]}}"""
                )
            }
            try { e.generate(1).last().assertUsage(2,0) } finally { e.close() }
        }
    }

    @Test fun sparseTerminalUsesEarlierItemsForFailureAsWellAsSuccess() = runBlocking {
        for (status in listOf("failed", "completed")) {
            val e = Endpoint(listOf(Step.TOOL, Step.OK), true) { index ->
                if (index != 1) null else listOf(
                    """{"type":"response.output_text.delta","item_id":"m","delta":"yes"}""",
                    """{"type":"response.output_item.done","item":{"type":"message","id":"m","role":"assistant","status":"$status","content":[{"type":"output_text","text":"yes"}]}}""",
                    """{"type":"response.completed","response":{"id":"resp1","status":"completed"}}"""
                )
            }
            try { e.generate(1).last().assertUsage(2,if(status=="completed")1 else 0) } finally { e.close() }
        }
    }

    @Test fun disabledTransferLeavesUsageUnset() = scenario {
        val answer = generate(0, incremental = false).last()
        assertTrue(handshakes.isEmpty() && sent.isEmpty())
        assertEquals(1, posts.size)
        assertTrue(answer.toText() == "fallback")
        assertNull(answer.incrementalUsage)
    }
    private fun lastReceipt(field: String) = listOf(
        """{"type":"response.output_text.delta","item_id":"m","delta":"yes"}""",
        """{"type":"response.completed","response":{"id":"resp1","status":"completed","usage":{"input_tokens":120,"output_tokens":4,"input_tokens_details":{$field}},"output":[{"role":"assistant","type":"message","content":[{"type":"output_text","text":"yes"}]}]}}""",
    )

    @Test fun reportedZeroReplacesLastHitButNotTheCumulativeValue() = scenario(Step.TOOL,secondReply=lastReceipt("\"cached_tokens\":0")) {
        val value = generate(1).roundTrip().last()
        assertEquals(0, value.lastRequestUsage()?.cachedTokens)
        assertEquals(76, value.cumulativeUsage?.cachedTokens)
        assertEquals(220, value.cumulativeUsage?.promptTokens)
        assertEquals(124, value.contextTokens())
        assertEquals(2, value.billingRequests.size)
    }

    @Test fun missingReportIsNotIdenticalToZeroOnDisk() = runBlocking {
        suspend fun sample(field: String): UIMessage {
            val e = Endpoint(listOf(Step.TOOL), true) { if (it == 1) lastReceipt(field) else null }
            return try { e.generate(1, stream = false).roundTrip().last() } finally { e.close() }
        }
        val known = sample("\"cached_tokens\":0")
        val unknown = sample("")
        assertEquals(known.cumulativeUsage?.promptTokens, unknown.cumulativeUsage?.promptTokens)
        assertEquals(known.cumulativeUsage?.cachedTokens, unknown.cumulativeUsage?.cachedTokens)
        val a = known.billingRequests.last().copy(modelId=null)
        val b = unknown.billingRequests.last().copy(modelId=null)
        assertNotEquals(a,b)
        assertEquals(0,unknown.lastRequestUsage()?.cachedTokens)
        val summary = me.rerere.rikkahub.ui.components.message.replyUsageReadout(unknown,unknown.cumulativeUsage!!) { null }
        assertTrue(summary.cacheRate.contains("76%") && summary.cacheRate.contains("1/2"))
    }

    @Test fun zeroWhenProviderExplicitlyReportsNoCachedInput() = scenario(firstReply=lastReceipt("\"cached_tokens\":0")) {
        val value=generate(0).roundTrip().last()
        assertEquals("0%",me.rerere.rikkahub.ui.components.message.replyUsageReadout(value,value.cumulativeUsage!!) { null }.cacheRate)
    }

    @Test fun aDroppedSocketDoesNotCoolDownAnotherSeat() = scenario(Step.UNKNOWN,Step.OK) {
        val other = prefs.copy().apply { transferLane="run:other-seat" }
        rejected()
        run(s=other)
        assertEquals(2,sent.size)
        assertTrue(posts.isEmpty())
        full(1)
    }
    @Test fun explicitPredecessorRejectionIsOneBillButTwoTransmissions() = scenario(Step.TOOL,Step.GONE) {
        val answer = generate(1).roundTrip().last()
        answer.assertUsage(3,0)
        assertEquals(2,answer.billingRequests.size)
        assertEquals(listOf("F"),answer.billingRequests.first().transfers)
        assertEquals(listOf("P","R"),answer.billingRequests.last().transfers)
        assertEquals(false,answer.billingRequests.last().cacheReported)
    }
    @Test fun ledgerNumbersAndAttemptsSurviveWholeResponseMode() = scenario(Step.TOOL,Step.OK) {
        val answer = generate(1,stream=false).roundTrip().last()
        assertEquals(listOf("F","D"),answer.billingRequests.flatMap { it.transfers })
        assertTrue(answer.billingRequests.all { it.cacheReported==true && it.cached==76 })
        assertEquals(2,answer.cumulativeRequestCount)
    }
    @Test fun phaseFromTerminalOnlySurvivesNonStreamingAndDoesNotForceFullTransfer() = scenario(
        Step.TOOL,secondReply=phasedAnswer().map { line ->
            if (line.contains("response.completed")) line else line.replace(",\"phase\":\"commentary\"", "").replace(",\"phase\":\"final_answer\"", "")
        },
    ) {
        val chat=Uuid.random()
        val history=generate(1,conversationId=chat,stream=false).roundTrip()
        val out=generate(0,history+UIMessage.user("next"),chat,stream=false)
        out.last().assertUsage(1,1)
        assertEquals("resp1",sent.last().trafficText("previous_response_id"))
        assertEquals(1,handshakes.size)
    }
    @Test fun uncompressedOrdinaryTransportKeepsTheRecordedPhysicalOrder() = scenario(Step.TOOL,Step.TOOL,Step.OK) {
        val chat=Uuid.random()
        val history=sequentialReads(2, chat)
        val out=generate(0,history+UIMessage.user("next"),chat,incremental=false)
        assertEquals(listOf("N"),out.last().billingRequests.single().transfers)
        val post = Buffer().also { posts.single().body!!.writeTo(it) }.readUtf8()
        val input=Json.parseToJsonElement(post).jsonObject.getValue("input").jsonArray
        input.drop(sent.first().getValue("input").jsonArray.size).dropLast(1).map { it.jsonObject }.assertSequentialHistory(2)
        assertFalse(post.contains("_codexBatch") || post.contains("_codexMessage"))
    }
    @Test fun sameToolIdOnSeparateRequestsCannotChangeTheFirstResult() = runBlocking {
        for (stream in listOf(true,false)) {
            val first = toolTurn()
            val next = toolTurn(responseId="resp1")
            val e = Endpoint(emptyList(),true) { index -> listOf(first,next).getOrNull(index) }
            try {
                val out = e.generate(2,stream=stream).last().getTools()
                assertEquals(2,out.size)
                assertEquals(listOf("result-1","result-2"),out.map { (it.output.single() as UIMessagePart.Text).text })
                assertTrue(out.all { it.input == "{}" })
            } finally { e.close() }
        }
    }
    @Test fun commentaryBetweenParallelCallsStillPrecedesBothResults() = scenario(firstReply=toolTurn(
        buildJsonObject { put("type","function_call");put("id","f0");put("call_id","c0");put("name","read");put("arguments","{}") },
        message("status","checking",phase="commentary"),
    )) {
        val chat=Uuid.random()
        val history=generate(2,conversationId=chat).roundTrip()
        assertResults(1,"c0" to "result-1","c1" to "result-2")
        disconnectIdleSocket()
        val sequence=fullFollowUp(chat, history)
        assertRead(sequence[0],sequence[3],"c0","result-1")
        assertEquals("commentary",sequence[1].trafficText("phase"))
        assertRead(sequence[2],sequence[4],"c1","result-2")
    }
    @Test fun entireUsageUnavailableCannotLeaveEarlierCachedValue() = scenario(Step.TOOL, Step.GONE) {
        val answer=generate(1).last()
        assertEquals(0,answer.lastRequestUsage()?.cachedTokens)
        assertEquals(76,answer.cumulativeUsage?.cachedTokens)
        assertEquals(false,answer.billingRequests.last().cacheReported)
    }
    @Test fun failedToolItemInCompletedEnvelopeCannotExecute() = runBlocking {
        for (stream in listOf(true,false)) for (where in listOf("response.output_item.done","response.completed")) {
            val frames = toolTurn().map { if(it.contains(where)) it.replace("\"type\":\"function_call\"","\"status\":\"failed\",\"type\":\"function_call\"") else it }
            val e=Endpoint(emptyList(),true) { if (it==0) frames else null }
            val count=AtomicInteger()
            try {
                val failed=runCatching { e.generate(0,stream=stream, executionCount=count) }.exceptionOrNull()
                assertEquals(0,count.get())
                assertTrue(failed is Exception)
                assertEquals(1,e.sent.size)
            } finally { e.close() }
        }
    }
    @Test fun hiddenTableDisconnectAfterAReadKeepsTheSecondUpload() = scenario(Step.TOOL,Step.UNKNOWN) {
        val memory = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        val manager = (memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
            ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }.set(this, mutableMapOf<String, Provider<*>>())
            registerProvider("codex", provider)
        }
        val tool = Tool(name="read",description="fixture",parameters={InputSchema.Obj(JsonObject(emptyMap()))},execute={listOf(UIMessagePart.Text("ok"))})
        val target = model.copy(abilities = listOf(ModelAbility.TOOL))
        val settings = Settings(providers=listOf(prefs.copy(models=listOf(target), enabled=true)))
        var last: UIMessage? = null
        val error=runCatching {
            GenerationLoop(ContextWrapper(null),manager,Json).generateText(settings=settings,model=target,assistant=Assistant(streamOutput=false),
                messages=first,conversationId=Uuid.random(),tools=listOf(tool),inputTransformers=listOf(me.rerere.rikkahub.service.RoundTableProgress())).collect {
                if (it is GenerationChunk.Messages) last=it.messages.last()
            }
        }.exceptionOrNull()
        assertNotNull(error);assertEquals(2,sent.size)
        assertEquals(2,last?.incrementalUsage?.requests)
        assertEquals(2,last?.billingRequests?.size)
        assertTrue(last!!.getTools().single().isExecuted)
    }

    @Test fun lengthResumeKeepsBothPhasesAndDoesNotResendEditedText() = scenario(
        firstReply=toolTurn(message("m0", "work",phase="commentary"),calls=0).map { it.replace("response.completed", "response.incomplete").replace("completed", "incomplete") },
        secondReply=toolTurn(message("m1","answer",phase="final_answer"),calls=0,responseId="resp1"),
    ) {
        val chat=Uuid.random()
        val history=generate(0,conversationId=chat,resumeLimit=1).roundTrip()
        assertEquals(2,sent.size)
        assertEquals("commentary",sent[1]["input"]!!.jsonArray.first { it.jsonObject.trafficText("role")=="assistant" }.jsonObject.trafficText("phase"))
        generate(0,history+UIMessage.user("next"),chat)
        val parts=sent.last().getValue("input").jsonArray.map { it.jsonObject }.filter { it.trafficText("role")=="assistant" }
        assertEquals(listOf("commentary","final_answer"),parts.map { it.trafficText("phase") })
        assertEquals("workanswer",parts.flatMap { it.assistantBlocks() }.joinToString(""))
    }
    @Test fun assistantAfterLastCallPrecedesThatCallsResult() = scenario(firstReply=toolTurn(
        buildJsonObject { put("type","function_call");put("id","f1");put("call_id","c1");put("name","read");put("arguments","{}") },
        message("p","checking",phase="commentary"),calls=0,
    )) {
        val chat=Uuid.random()
        val history=generate(1,conversationId=chat).roundTrip()
        assertResults(1,"c1" to "result-1")
        disconnectIdleSocket()
        val sequence=fullFollowUp(chat, history)
        assertRead(sequence[0],sequence[2],"c1","result-1")
        assertEquals("commentary",sequence[1].trafficText("phase"))
        assertEquals(listOf("yes"),sequence[3].assistantBlocks())
    }
    @Test fun contradictoryTextIsPartialAndNotACompletedGeneration() = runBlocking {
        for (stream in listOf(true,false)) {
            val e=Endpoint(emptyList(),true) { listOf(
                """{"type":"response.output_text.delta","item_id":"m","delta":"partial"}""",
                """{"type":"response.output_item.done","item":{"type":"message","id":"m","status":"failed"}}""",
                """{"type":"response.completed","response":{"id":"r","status":"completed","usage":{"input_tokens":10,"input_tokens_details":{"cached_tokens":5}}}}""",
            ) }
            try {
                val answer=e.generate(0,stream=stream).last()
                assertEquals("partial",answer.toText())
                assertTrue(answer.finishReason?.startsWith("incomplete:")==true)
                assertEquals(5,answer.cumulativeUsage?.cachedTokens)
                answer.assertUsage(1,0)
            } finally { e.close() }
        }
    }

    @Test fun toolFollowedByContradictoryTextCannotKeepFirstCompletion() = scenario(Step.TOOL, secondReply=listOf(
        """{"type":"response.output_text.delta","item_id":"m","delta":"partial"}""",
        """{"type":"response.completed","response":{"id":"r","status":"failed","usage":{"input_tokens":10,"input_tokens_details":{"cached_tokens":5}}}}""",
    )) {
        val answer = generate(1,stream=false).roundTrip().last()
        assertEquals("partial",answer.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(2,sent.size); assertEquals(2,answer.billingRequests.size)
        assertEquals(81,answer.cumulativeUsage?.cachedTokens)
        assertTrue(answer.getTools().single().isExecuted)
        assertEquals("incomplete:transport",answer.finishReason)
        assertTrue(answer.truncatedWithoutSentinel)
    }

    @Test fun terminalOnlyReasoningCipherContinuesAndReplaysBeforeTheCall() {
        val reasoning = Json.parseToJsonElement(
            """{"type":"reasoning","id":"r0","summary":[{"type":"summary_text","text":"brief"}]}""",
        ).jsonObject
        val confirmed = JsonObject(reasoning + ("encrypted_content" to JsonPrimitive("confirmed-cipher")))
        val frames = toolTurn(reasoning).toMutableList()
        frames.add(frames.indexOfFirst { it.contains("response.output_item.done") },
            """{"type":"response.reasoning_text.delta","item_id":"r0","content_index":0,"delta":"private-thought"}""")
        frames[frames.lastIndex] = toolTurn(confirmed).last()
        scenario(firstReply = frames) {
            val chat = Uuid.random()
            val history = generate(1, conversationId = chat).roundTrip()
            assertEquals(2, sent.size)
            assertResults(1, "c1" to "result-1")
            disconnectIdleSocket()
            val items = fullFollowUp(chat, history)
            assertEquals(4, items.size)
            assertTrue(items[0] == confirmed)
            assertRead(items[1], items[2], "c1", "result-1")
            assertTrue(items[3].assistantBlocks() == listOf("yes"))
            assertFalse(sent.any { it.toString().contains("private-thought") })
        }
    }

    @Test fun toolAfterLengthResumeSendsOnlyItsResultWithoutSavingTheContinuePrompt() {
        val partial = message("m0", "before-cut", phase = "commentary")
        val interrupted = toolTurn(partial, calls = 0).dropLast(1) +
            """{"type":"response.incomplete","response":{"id":"resp0","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[$partial]}}"""
        scenario(firstReply = interrupted, secondReply = toolTurn(responseId = "resp1")) {
            val history = generate(1, resumeLimit = 1).roundTrip()
            assertEquals(3, sent.size)
            full(1)
            val resume = sent[1].getValue("input").jsonArray.map { it.jsonObject }
            val marker = resume.single { it.trafficText("role") == "assistant" }
            assertTrue(marker.trafficText("phase") == "commentary" && marker.assistantBlocks() == listOf("before-cut"))
            assertTrue(resume.last().trafficText("role") == "user" && resume.last().trafficText("content")?.contains("继续") == true)
            assertTrue(history.map { it.role } == listOf(MessageRole.USER, MessageRole.ASSISTANT))
            assertTrue(history.first().toText() == "hello")
            val answer = history.last()
            assertTrue(answer.parts.filterIsInstance<UIMessagePart.Text>().map { it.text } == listOf("before-cut", "yes"))
            assertTrue(answer.getTools().single().isExecuted)
            assertResults(2, "c1" to "result-1")
            answer.assertUsage(3, 1)
        }
    }

    @Test fun terminalOnlyOutputForStreamedCallSkipsLocalExecution() {
        val frames = toolTurn()
        val call = Json.parseToJsonElement(frames.first()).jsonObject.getValue("item")
        val output = """{"type":"function_call_output","call_id":"c1","output":"server-result"}"""
        val completed = """{"type":"response.completed","response":{"id":"resp0","status":"completed","output":[$call,$output]}}"""
        scenario(firstReply = frames.dropLast(1) + completed) {
            val tool = generate(0).roundTrip().last().getTools().single()
            assertTrue(tool.toolCallId == "c1" && tool.isExecuted)
            assertTrue((tool.output.single() as UIMessagePart.Text).text == "server-result")
            assertEquals(1, sent.size)
            assertTrue(posts.isEmpty())
        }
    }

    @Test fun aFailedReplyWithAReceiptIsCountedOnceAndStillThrows() = scenario(Step.FAIL_USAGE) {
        val chunks = mutableListOf<StreamChunk>()
        val error = runCatching { provider.streamText(prefs,first,opts.copy().apply { codexInputTrace=me.rerere.ai.core.CodexInputTrace() }).collect { chunks.add(it) } }.exceptionOrNull()
        assertNotNull(error)
        assertEquals(1, sent.size)
        assertEquals(0, posts.size)
        assertEquals(100, chunks.filterIsInstance<StreamChunk.Usage>().singleOrNull()?.usage?.promptTokens)
        assertTrue(chunks.none { it is StreamChunk.Finish })
    }
    @Test fun transformationNoticeContainsOnlyKnownCountsAndReasonsNotRawResponseFields() = scenario(
        firstReply=lastReceipt("\"cached_tokens\":10").map { it.replace("\"usage\":", "\"input_transformations\":[{\"id\":\"private-reference\",\"action\":\"removed\",\"type\":\"reasoning\",\"reason\":\"prefix_mismatch\"}],\"usage\":") },
    ) {
        val answer = generate(0).roundTrip().last()
        val body = Json.encodeToString(answer.billingRequests.single())
        assertTrue("prefix_mismatch" in body)
        assertFalse("private-reference" in body)
        assertEquals(120,answer.billingRequests.single().input)
        assertEquals(10,answer.billingRequests.single().cached)
    }

    @Test fun twoResumesAndToolsKeepTheEarlierInputsAndDoNotInsertAnythingIntoSavedChat() = runBlocking {
        fun cut(id:String, text:String) = toolTurn(message(id,text),calls=0).dropLast(1)+
            """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}"""
        val ep=Endpoint(emptyList(),true) { index->when(index){
            0 -> cut("m0","a"); 1 -> cut("m1","b"); 2 -> toolTurn(responseId="resp2"); else->null
        } }
        try {
            val final=ep.generate(1,resumeLimit=2).roundTrip()
            assertEquals(4,ep.sent.size)
            val before=ep.sent[2]["input"]!!.jsonArray.map { it.jsonObject.trafficText("content") }
            assertEquals(listOf("hello","a","继续","b","继续"), before.takeLast(5))
            ep.assertResults(3,"c1" to "result-1")
            assertEquals(1,final.count { it.role==MessageRole.USER })
            assertEquals(2,final.last().resumeCount)
            assertEquals(1,final.last().getTools().size)
        } finally { ep.close() }
    }
    @Test fun physicalRequestSizesDoNotReplaceTokenReceiptsOrLeakHistory() = scenario(Step.TOOL,Step.GONE) {
        val answer=generate(1).roundTrip().last()
        val rows=answer.billingRequests
        assertEquals(2,rows.size)
        assertEquals(listOf("P","R"),rows.last().transfers)
        val report=rows.last().contextEvidence!!
        assertEquals(1,report.tools);assertEquals(0,report.reasoning)
        assertEquals(posts.single().body!!.contentLength(),report.bytes)
        assertTrue(report.items > rows.first().contextEvidence!!.items)
        assertEquals(0,rows.last().input);assertEquals(100,answer.cumulativeUsage?.promptTokens)
        assertFalse(Json.encodeToString(rows).contains("result-1"))
    }
    @Test fun serverReportsAreScopedToAnAttemptEvenWithWholeReplyDisplay() = runBlocking {
        for (stream in listOf(true,false)) {
            val e=Endpoint(listOf(Step.TOOL),true) { i -> if (i==1) lastReceipt("\"cached_tokens\":0").map {
                it.replace("\"usage\":", "\"input_transformations\":[{\"id\":\"a\",\"type\":\"reasoning\",\"action\":\"removed\",\"reason\":\"turn_boundary\"}],\"usage\":")
            } else null }
            try {
                val rows=e.generate(1,stream=stream).roundTrip().last().billingRequests
                assertTrue(rows.first().contextEvidence!!.removed.isEmpty())
                assertEquals(mapOf("turn_boundary" to 1), rows.last().contextEvidence!!.removed)
                assertEquals(120,rows.last().input);assertEquals(0,rows.last().cached)
            }finally{ e.close() }
        }
    }

    @Test fun aResultBeforeItsCallCannotRewriteAnEarlierStepOrExecuteTwice() = runBlocking {
        for (early in listOf(true,false)) {
            val call=toolTurn().dropLast(1)
            val output="""{"type":"function_call_output","call_id":"c1","output":"remote"}"""
            val before="""{"type":"response.output_item.added","item":{"type":"function_call_output","call_id":"c1"}}"""
            val end="""{"type":"response.completed","response":{"id":"resp1","status":"completed","output":[$output]}}"""
            val frames=if (early) listOf(before)+call+end else call+listOf(before,end)
            val ep=Endpoint(emptyList(),true) { if (it==0) toolTurn() else if(it==1) frames else null }
            try {
                val list=ep.generate(1).last().getTools()
                assertEquals(listOf("result-1","remote"), list.map { (it.output.single() as UIMessagePart.Text).text })
                assertEquals(2,ep.sent.size)
            }finally {ep.close()}
        }
    }
    @Test fun emptyCompletedReasoningThenContinueAndToolStayInOrder() {
        val item="""{"type":"reasoning","id":"r0","status":"completed","summary":[],"encrypted_content":"final-value"}"""
        val frames=listOf(
            """{"type":"response.output_item.done","item":{"type":"reasoning","id":"r0","status":"completed"}}""",
            """{"type":"response.incomplete","response":{"id":"resp0","status":"incomplete","output":[$item],"incomplete_details":{"reason":"max_output_tokens"}}}""",
        )
        scenario(firstReply=frames,secondReply=toolTurn(responseId="resp1")) {
            val chat=Uuid.random();val answer=generate(1,conversationId=chat,resumeLimit=1)
            assertTrue(sent[1]["input"].toString().contains("final-value"))
            assertResults(2,"c1" to "result-1")
            assertEquals(2,answer.size);assertEquals(3,sent.size)
            assertEquals(2,sockets.size)
            val live = sockets.single { !it.canceled }
            live.listener.onClosed(live, 1000, "fixture")
            generate(0,answer+UIMessage.user("real"),chat)
            full(3)
            assertFalse(sent.last()["input"].toString().contains("继续"))
        }
    }
    @Test fun unconfirmedReasoningIsNotResurrectedByLocalFinishTime() = runBlocking {
        for (done in listOf(false,true)) {
            val item="""{"id":"r0","type":"reasoning","status":"failed","encrypted_content":"not-confirmed"}"""
            val frames=buildList {
                add("""{"type":"response.output_item.added","item":$item}""")
                if (done) add("""{"type":"response.output_item.done","item":$item}""")
                add("""{"type":"response.output_text.delta","item_id":"m","delta":"started"}""")
                add("""{"type":"response.incomplete","response":{"status":"incomplete"}}""")
            }
            val ep=Endpoint(emptyList(),true){ if(it==0) frames else null }
            try {
                ep.generate(0,resumeLimit=1)
                assertEquals(2,ep.sent.size)
                assertFalse(ep.sent[1].toString().contains("not-confirmed"))
            }finally{ep.close()}
        }
    }
    @Test fun failedLastStepKeepsEachReceiptInBothDisplayModes() = runBlocking {
        for (stream in listOf(false,true)) {
            val e=Endpoint(listOf(Step.TOOL,Step.FAIL_USAGE),true)
            try {
                val memory = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
                val mgr=(memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                    ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible=true }.set(this,mutableMapOf<String,Provider<*>>())
                    registerProvider("codex",e.provider)
                }
                val tools=listOf(Tool("read","test",execute={listOf(UIMessagePart.Text("result"))}))
                val prefs=Settings(providers=listOf(e.prefs.copy(enabled=true,models=listOf(e.model))))
                var latest:UIMessage?=null
                val err=runCatching { GenerationLoop(ContextWrapper(null),mgr,Json).generateText(settings=prefs,model=e.model,
                    assistant=Assistant(streamOutput=stream),messages=e.first,tools=tools,conversationId=Uuid.random(),useReplyBriefs=true).collect {
                        if (it is GenerationChunk.Messages) latest=it.messages.last()
                    } }.exceptionOrNull()
                assertNotNull(err);assertEquals(2,e.sent.size)
                val msg=listOf(checkNotNull(latest)).roundTrip().single()
                assertEquals(2,msg.billingRequests.size);assertNotNull(msg.billingRequests.last().contextEvidence)
                assertEquals(200,msg.cumulativeUsage?.promptTokens);assertEquals(152,msg.cumulativeUsage?.cachedTokens)
                assertEquals(1,msg.getTools().count { it.isExecuted })
            }finally {e.close()}
        }
    }

    @Test fun aPreflightFailureDoesNotBecomeAPaidAttemptOrAnEmptyAnswer() = runBlocking {
        for (stream in listOf(true,false)) {
            val e=Endpoint(emptyList(),false)
            try {
                for (user in listOf("a","b","c")) e.repo.setEnabled(user,false)
                val memory = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
                val mgr=(memory.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                    ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible=true }.set(this,mutableMapOf<String,Provider<*>>())
                    registerProvider("codex",e.provider)
                }
                val prefs=Settings(providers=listOf(e.prefs.copy(enabled=true,models=listOf(e.model),incrementalTransfer=false)))
                var counted=0
                val err=runCatching { GenerationLoop(ContextWrapper(null),mgr,Json).generateText(settings=prefs,model=e.model,
                    assistant=Assistant(streamOutput=stream),messages=e.first,conversationId=Uuid.random(),useReplyBriefs=true).collect {
                        if(it is GenerationChunk.Messages) counted+=it.messages.sumOf { m -> m.billingRequests.size }
                    } }.exceptionOrNull()
                assertNotNull(err);assertEquals(0,e.sent.size+e.posts.size);assertEquals(0,counted)
            }finally {e.close()}
        }
    }
    @Test fun confirmedOutputBeforeInterruptionIsIncludedInContinue() = runBlocking {
        for (first in listOf(false,true)) {
            val tool=toolTurn().dropLast(1)
            val result="""{"type":"response.output_item.done","item":{"type":"function_call_output","call_id":"c1","output":"done-first","status":"completed"}}"""
            val events=(if(first) listOf(result)+tool else tool+result) + listOf(
                """{"type":"response.output_text.delta","item_id":"m","delta":"partial"}""",
                """{"type":"response.failed","response":{"status":"failed","error":{"message":"lost"}}}""")
            val e=Endpoint(emptyList(),true){ if(it==0) events else null }
            try {
                val answer=e.generate(0,resumeLimit=1).last()
                assertEquals(2,e.sent.size);assertEquals(1,answer.getTools().count { it.isExecuted })
                val items=e.sent[1]["input"]!!.jsonArray.map {it.jsonObject}
                assertEquals("done-first",items.single { it.trafficText("type")=="function_call_output" }.trafficText("output"))
                assertEquals("继续",items.last().trafficText("content"))
            } finally {e.close()}
        }
    }

    @Test fun confirmedResultsRemainEvenWithoutInitialTextOrWithOnlyAnIncompleteTerminal() = runBlocking {
        for (early in listOf(true,false)) for (stream in listOf(true,false)) {
            val tool=toolTurn().dropLast(1)
            val output="""{"type":"function_call_output","call_id":"c1","output":"verified","status":"completed"}"""
            val events = if (early) tool + listOf(
                """{"type":"response.output_item.done","item":$output}""",
                """{"type":"response.failed","response":{"status":"failed","error":{"message":"interrupted"}}}"""
            ) else tool + listOf(
                """{"type":"response.output_text.delta","item_id":"m","delta":"partial"}""",
                """{"type":"response.incomplete","response":{"id":"r0","status":"incomplete","output":[$output]}}"""
            )
            val e=Endpoint(emptyList(),true) { if(it==0) events else null }
            try {
                val answer=e.generate(0,resumeLimit=1,stream=stream).last()
                assertEquals(2,e.sent.size)
                assertEquals(1,answer.getTools().count { it.isExecuted })
                val retried=e.sent[1]["input"]!!.jsonArray.map { it.jsonObject }
                assertEquals("verified",retried.single { it.trafficText("type")=="function_call_output" }.trafficText("output"))
                assertEquals(1,retried.count { it.trafficText("type")=="function_call" })
                assertEquals(2,answer.billingRequests.size)
            } finally {e.close()}
        }
    }
    @Test fun completedResultCannotReopenArgumentCollection() = scenario(firstReply=listOf(
        """{"type":"response.output_item.added","item":{"id":"f","type":"function_call","name":"read","call_id":"a"}}""",
        """{"type":"response.function_call_arguments.delta","item_id":"f","delta":"{}"}""",
        """{"type":"response.output_item.done","item":{"type":"function_call_output","call_id":"a","output":"ready","status":"completed"}}""",
        """{"type":"response.function_call_arguments.done","item_id":"f","arguments":"{}"}""",
        """{"type":"response.completed","response":{"id":"r","status":"completed"}}""",
    )) {
        val call=generate(0).last().getTools().single()
        assertEquals("{}",call.input)
        assertEquals("ready",(call.output.single() as UIMessagePart.Text).text)
        assertEquals(1,sent.size)
    }

    @Test fun rejectedBatchWithConfirmedComponentsPreservesBothWithoutAuthorizingItsOtherCalls() = runBlocking {
        for (stream in listOf(true,false)) {
            val think="""{"type":"reasoning","id":"r0","status":"completed","summary":[{"type":"summary_text","text":"summary"}]}"""
            val terminal=think.dropLast(1)+""","encrypted_content":"verified-cipher"}"""
            val output="""{"type":"function_call_output","call_id":"c1","output":"verified","status":"completed"}"""
            val events=toolTurn(Json.parseToJsonElement(think).jsonObject,message("m","part"),calls=2).dropLast(1)+
                """{"type":"response.incomplete","response":{"id":"r0","status":"incomplete","output":[$terminal,$output]}}"""
            val e=Endpoint(emptyList(),true){ if(it==0) events else null }
            try {
                val answer=e.generate(0,resumeLimit=1,stream=stream).last()
                val retried=e.sent[1]["input"]!!.jsonArray.map { it.jsonObject }
                assertEquals("verified-cipher",retried.single { it.trafficText("type")=="reasoning" }.trafficText("encrypted_content"))
                assertEquals("verified",retried.single { it.trafficText("type")=="function_call_output" }.trafficText("output"))
                assertEquals("c1",retried.single { it.trafficText("type")=="function_call" }.trafficText("call_id"))
                assertEquals(1,answer.getTools().count { it.isExecuted });assertEquals(2,e.sent.size)
            }finally {e.close()}
        }
    }
    @Test fun placeholderCannotBecomeAResultOrAnAuthorization() = runBlocking {
        val frames=toolTurn().dropLast(1)+listOf(
            """{"type":"response.output_item.added","item":{"type":"function_call_output","call_id":"c1"}}""",
            """{"type":"response.completed","response":{"id":"r0","status":"completed"}}"""
        )
        val e=Endpoint(emptyList(),true){ if(it==0) frames else null }
        try {
            val count=AtomicInteger();val error=runCatching {e.generate(0,executionCount=count)}.exceptionOrNull()
            assertNotNull(error);assertEquals(0,count.get());assertEquals(1,e.sent.size)
        } finally {e.close()}
    }
    @Test fun explicitlyEmptyResultWinsOverPreliminaryText() = scenario(firstReply=toolTurn().dropLast(1)+listOf(
        """{"type":"response.output_item.added","item":{"type":"function_call_output","call_id":"c1","output":"temporary"}}""",
        """{"type":"response.completed","response":{"id":"r0","status":"completed","output":[{"type":"function_call_output","call_id":"c1","output":""}]}}"""
    )) {
        val tool=generate(0).last().getTools().single()
        assertTrue(tool.isExecuted);assertEquals("",(tool.output.single() as UIMessagePart.Text).text)
    }

    @Test fun aBareReasoningStartWithNoDeltaOrDoneKeepsItsPositionInAMixedTerminal() = runBlocking {
        for (stream in listOf(true,false)) for (end in listOf("incomplete","failed")) {
            val item="""{"type":"reasoning","id":"r0","status":"completed","summary":[],"encrypted_content":"verified-alone"}"""
            val output="""{"type":"function_call_output","call_id":"c1","output":"verified","status":"completed"}"""
            val events=listOf("""{"type":"response.output_item.added","item":{"id":"r0","type":"reasoning","status":"in_progress"}}""") +
                toolTurn(message("m","part"),calls=2).dropLast(1)+
                """{"type":"response.$end","response":{"id":"r0","status":"$end","output":[$item,$output],"error":{"message":"lost"}}}"""
            val e=Endpoint(emptyList(),true){ if (it==0) events else null }
            try {
                val answer=e.generate(0,resumeLimit=1,stream=stream).last()
                val input=e.sent[1]["input"]!!.jsonArray.map { it.jsonObject }
                assertEquals("verified-alone",input.single { it.trafficText("type")=="reasoning" }.trafficText("encrypted_content"))
                assertTrue(input.indexOfFirst { it.trafficText("type")=="reasoning" } < input.indexOfFirst { it.trafficText("type")=="function_call" })
                assertEquals("verified",input.single { it.trafficText("type")=="function_call_output" }.trafficText("output"))
                assertEquals("c1",answer.getTools().single().toolCallId)
            }finally {e.close()}
        }
    }
    @Test fun completedTailWithOnlyAnIdSurvivesWithoutAnotherOutput() = runBlocking {
        for (stream in listOf(true,false)) for (end in listOf("incomplete","failed")) {
            val item="""{"type":"reasoning","id":"r0","status":"completed","summary":[],"encrypted_content":"verified-alone"}"""
            val output="""{"type":"function_call_output","call_id":"c1","output":"verified","status":"completed"}"""
            val events=toolTurn(message("m","part"),calls=2).dropLast(1)+listOf("""{"type":"response.output_item.added","item":{"id":"r0","type":"reasoning","status":"in_progress"}}""") +
                """{"type":"response.$end","response":{"id":"r0","status":"$end","output":[$output,$item],"error":{"message":"lost"}}}"""
            val e=Endpoint(emptyList(),true){ if (it==0) events else null }
            try {
                val answer=e.generate(0,resumeLimit=1,stream=stream).last()
                val input=e.sent[1]["input"]!!.jsonArray.map { it.jsonObject }
                assertEquals("verified-alone",input.single { it.trafficText("type")=="reasoning" }.trafficText("encrypted_content"))
                assertTrue(input.indexOfFirst { it.trafficText("type")=="reasoning" } > input.indexOfFirst { it.trafficText("type")=="function_call" })
                assertEquals("verified",input.single { it.trafficText("type")=="function_call_output" }.trafficText("output"))
                assertEquals("c1",answer.getTools().single().toolCallId)
            }finally {e.close()}
        }
    }
}
