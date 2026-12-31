package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.CodexInputTrace
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.codex.CodexSocketTest.Endpoint
import me.rerere.rikkahub.data.codex.CodexSocketTest.Step
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SmartCompressionCodexTest {
    private val read = Tool("local_read", "read a block", parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
        execute = { error("Unexpected execution") })
    private fun Endpoint.summary(custom: List<CustomBody> = emptyList()) = opts.copy(
        model = model.copy(modelId = "gpt-6.3-astra"), tools = listOf(read), customBody = custom,
    ).apply { codexInputTrace = CodexInputTrace(summary = true) }
    private fun Endpoint.httpPayload() = Json.parseToJsonElement(Buffer().also { posts.single().body!!.writeTo(it) }.readUtf8()).jsonObject

    @Test fun summaryRetainsHistoryButRequestsOnlyTextOverBothTransports() = runBlocking {
        for (ws in listOf(true, false)) for (cache in listOf(true, false)) {
            val e = Endpoint(emptyList(), cache)
            try {
                val params = e.summary(listOf(CustomBody("tool_choice", JsonPrimitive("required")), CustomBody("keep", JsonPrimitive(true))))
                val text = e.provider.streamText(e.prefs.copy(incrementalTransfer = ws), e.afterTool + UIMessage.user("summary"), params)
                    .readSmartSummary(params.model)
                assertTrue(text.isNotBlank())
                val packet = if (ws) e.sent.single() else e.httpPayload()
                assertEquals(JsonPrimitive("none"),packet["tool_choice"])
                assertEquals(JsonPrimitive(true),packet["keep"])
                assertEquals("gpt-6.3-astra",packet["model"]!!.jsonPrimitive.content)
                val input = packet.getValue("input").jsonArray
                assertEquals("function_call_output",input[2].jsonObject.getValue("type").jsonPrimitive.content)
                assertEquals("data",input[2].jsonObject.getValue("output").jsonPrimitive.content)
                assertEquals("summary",input.last().jsonObject.getValue("content").jsonPrimitive.content)
                assertEquals(1,e.handshakes.size+e.posts.size)
                assertEquals("0.177.3",(e.handshakes+e.posts).single().header("version"))
            } finally { e.close() }
        }
    }

    @Test fun fixedCodexNativeSearchIsNotAnInstructionToStartASearch() = runBlocking {
        val e = Endpoint(emptyList(),true)
        try {
            val params=e.opts.copy(model=e.model.copy(tools=setOf(BuiltInTools.Search))).apply {
                codexInputTrace=CodexInputTrace(summary=true)
            }
            e.provider.streamText(e.prefs,e.first,params).readSmartSummary(e.model)
            assertEquals(JsonPrimitive("none"), e.sent.single()["tool_choice"])
            assertEquals("web_search",e.sent.single().getValue("tools").jsonArray.single().jsonObject.getValue("type").jsonPrimitive.content)
        } finally { e.close() }
    }

    @Test fun emptyToolListDoesNotRetainCustomForcedInvocationOrOverwriteExplicitVersion() = runBlocking {
        val e=Endpoint(emptyList(),true)
        try {
            val p=e.opts.copy(customBody=listOf(CustomBody("tool_choice",JsonPrimitive("required"))),
                customHeaders=listOf(CustomHeader("Version","custom"))).apply { codexInputTrace=CodexInputTrace(summary=true) }
            e.provider.streamText(e.prefs,e.first,p).readSmartSummary(e.model)
            assertEquals(listOf("custom"), e.handshakes.single().headers("version"))
            assertFalse(e.sent.single().containsKey("tools"))
            assertFalse(e.sent.single().containsKey("tool_choice"))
        } finally {e.close()}
    }

    @Test fun manualRequestHeadersOverrideTheCompatibilityDefaultEvenAtProviderLevel()=runBlocking {
        val e=Endpoint(emptyList(),true)
        try {
            val p=e.summary()
            e.provider.streamText(e.prefs.copy(customHeaders=listOf(CustomHeader("VERSION","test-provider"))),e.first,p).readSmartSummary(p.model)
            assertEquals(listOf("test-provider"),e.handshakes.single().headers("version"))
        } finally {e.close()}
    }

    @Test fun ordinaryChatsRemainFreeToChooseTools()=runBlocking {
        val e=Endpoint(listOf(Step.TOOL),true)
        try {
            val ordinary=e.opts.copy(tools=listOf(read),customBody=listOf(CustomBody("tool_choice",JsonPrimitive("auto"))))
                .apply { codexInputTrace=CodexInputTrace() }
            assertEquals("read",e.run(p=ordinary).message.getTools().single().toolName)
            assertNull(e.handshakes.single().header("version"))
            assertEquals(JsonPrimitive("auto"),e.sent.single()["tool_choice"])
        } finally {e.close()}
    }

    @Test fun evenCompletedUnexpectedActionIsNotASummaryOrAnUnconfirmedChatBatch()=runBlocking {
        val e=Endpoint(listOf(Step.TOOL),true)
        try {
            val err=runCatching {e.provider.streamText(e.prefs,e.first,e.summary()).readSmartSummary(e.model)}.exceptionOrNull()
            assertNotNull(err)
            assertTrue(err!!.message.orEmpty().contains("摘要"))
            assertEquals(1,e.sent.size); assertTrue(e.posts.isEmpty())
        } finally {e.close()}
    }

    @Test fun terminalNativeToolWithProgressTextNeverReplacesHistory()=runBlocking {
        val e=Endpoint(emptyList(),true) {
            listOf("""{"type":"response.output_text.delta","item_id":"m","delta":"one moment"}""",
                """{"type":"response.completed","response":{"status":"completed","id":"r","output":[{"type":"web_search_call","id":"w","status":"completed"}]}}""")
        }
        try {
            val err=runCatching {e.provider.streamText(e.prefs,e.first,e.summary()).readSmartSummary(e.model)}.exceptionOrNull()
            assertNotNull(err); assertEquals(1,e.sent.size)
        } finally {e.close()}
    }

    @Test fun customRequestBodyCannotSilentlyReplaceSmartTargetOrHistory() = runBlocking {
        val e=Endpoint(emptyList(),true)
        try {
            val p=e.summary(listOf(CustomBody("model",JsonPrimitive("wrong")), CustomBody("input",JsonArray(emptyList())),
                CustomBody("previous_response_id",JsonPrimitive("stale")),CustomBody("store",JsonPrimitive(true)),CustomBody("stream",JsonPrimitive(false))))
            e.provider.streamText(e.prefs,e.first+UIMessage.user("finish"),p).readSmartSummary(p.model)
            val packet=if(e.sent.isEmpty()) e.httpPayload() else e.sent.single()
            assertEquals(JsonPrimitive("gpt-6.3-astra"),packet["model"])
            assertEquals(2,packet.getValue("input").jsonArray.size)
            assertEquals(JsonPrimitive(true),packet["stream"]);assertEquals(JsonPrimitive(false),packet["store"])
            assertFalse(packet.containsKey("previous_response_id"))
        } finally {e.close()}
    }

    private fun delta(id: String, text: String) =
        """{"type":"response.output_text.delta","item_id":"$id","delta":"$text"}"""
    private fun message(id: String, stage: String, text: String) =
        """{"type":"message","id":"$id","role":"assistant","status":"completed","phase":"$stage","content":[{"type":"output_text","text":"$text"}]}"""
    private fun done(vararg outputs: String) =
        """{"type":"response.completed","response":{"status":"completed","id":"r","output":[${outputs.joinToString()}]}}"""
    private val note = message("a", "commentary", "preparing")
    private val final = message("b", "final_answer", "real summary")
    private suspend fun resolve(vararg frames: String): Result<String> {
        val e = Endpoint(emptyList(),true) { frames.toList() }
        return try {
            val result = runCatching { e.provider.streamText(e.prefs,e.first,e.summary()).readSmartSummary(e.model) }
            assertEquals(1,e.sent.size);assertTrue(e.posts.isEmpty())
            result
        } finally { e.close() }
    }
    @Test fun neverSaveCommentaryEvenWhenMarkedComplete() = runBlocking {
        assertTrue(resolve(delta("a","preparing"),done(note)).isFailure)
    }
    @Test fun completedFrameMayContainTheEntireAnswer() = runBlocking {
        assertEquals("real summary",resolve(delta("a","preparing"),done(note,final)).getOrThrow())
    }
    @Test fun finalFrameRepairsShortDeltaOnce() = runBlocking {
        assertEquals("real summary",resolve(delta("b","real"),done(final)).getOrThrow())
        assertEquals("real summary",resolve(delta("b","real summary"),done(final)).getOrThrow())
    }
    @Test fun preludeAlongsideAStreamedFinalIsNotPartOfSummary() = runBlocking {
        assertEquals("real summary",resolve(delta("a","preparing"),delta("b","real summary"),done(note,final)).getOrThrow())
    }
    @Test fun phaseAtStartAndSparseTerminalFrame() = runBlocking {
        val intro="""{"type":"response.output_item.added","item":{"id":"a","type":"message","phase":"commentary"}}"""
        assertTrue(resolve(intro,delta("a","preparing"),done()).isFailure)
        assertEquals("real summary",resolve(intro,delta("a","preparing"),
            """{"type":"response.output_item.done","item":$final}""",done()).getOrThrow())
    }
    @Test fun explicitRefusalAndToolEnumerationCannotLookLikeASummary() = runBlocking {
        for (out in listOf("""{"type":"mcp_list_tools","id":"c","tools":[]}""",
            """{"type":"message","id":"m","role":"assistant","content":[{"type":"refusal","refusal":"no"}]}""")) {
            assertTrue(resolve(delta("m","one moment"),done(out)).isFailure)
        }
    }
    @Test fun noPhaseAndOnlyStreamedTextStillWorks() = runBlocking {
        assertEquals("safe text",resolve(delta("m","safe"),delta("m"," text"),done()).getOrThrow())
    }
    @Test fun smartSummaryNeverReturnsPartialFromContradictoryOrTruncatedMessage() = runBlocking {
        assertTrue(resolve(delta("b","whole text"),done(final)).isFailure)
        assertTrue(resolve(delta("b","real"),done(final.replace("completed","incomplete"))).isFailure)
    }

    @Test fun aFinalTextCannotShrinkToAnExplicitlyEmptyMessage() = runBlocking {
        val empty = """{"id":"a","type":"message","phase":"final_answer","role":"assistant","content":[]}"""
        assertTrue(resolve(delta("a","partial"),done(empty)).isFailure)
    }
    @Test fun sparseCompletionMustNotDropAnotherCompletedPartOfTheAnswer() = runBlocking {
        val first = message("a","final_answer","first part")
        val delivered = """{"type":"response.output_item.done","item":$first}"""
        val result = resolve(delivered,done(final))
        assertTrue(result.isFailure || (result.getOrThrow().contains("first part") && result.getOrThrow().contains("real summary")))
    }
    @Test fun toolRefusalIsDistinguishedFromAPlainTransportInterruption()=runBlocking {
        val task="""{"type":"function_call","name":"shell","call_id":"danger","arguments":"{}"}"""
        val result=resolve(delta("a","about to run"),done(task))
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("工具"))
    }
    @Test fun addedTextAndContentSnapshotsAreNotAppendedTwice()=runBlocking {
        val content="""{"type":"response.content_part.done","item_id":"b","content_index":0,"part":{"type":"output_text","text":"real summary"}}"""
        assertEquals("real summary",resolve(delta("b","real"),content,done(final)).getOrThrow())
    }
    @Test fun conventionalUnphasedReplyWithReasoningAndMultipleBlocks()=runBlocking {
        val item="""{"id":"x","type":"message","role":"assistant","content":[{"type":"output_text","text":"part a"},{"type":"output_text","text":"part b"}]}"""
        assertEquals("part apart b",resolve(done("""{"type":"reasoning","id":"rs1"}""",item)).getOrThrow())
    }

    @Test fun refusalOnlyInPartHeaderCannotPassAsText()=runBlocking {
        val refusal="""{"type":"response.content_part.added","item_id":"m","content_index":1,"part":{"type":"refusal","refusal":"no"}}"""
        assertTrue(resolve(delta("m","one moment"),refusal,done()).isFailure)
    }
    @Test fun refusalAlreadyInAddedItemCannotPassAsText()=runBlocking {
        val refusal="""{"type":"response.output_item.added","item":{"type":"message","id":"m","role":"assistant","content":[{"type":"refusal","refusal":"no"}]}}"""
        assertTrue(resolve(refusal,delta("m","one moment"),done()).isFailure)
    }
    @Test fun mcpListEventAloneIsEvidenceOfWorkNotASummary()=runBlocking {
        assertTrue(resolve(delta("m","one moment"),"""{"type":"response.mcp_list_tools.completed","item_id":"w","output_index":1}""",done()).isFailure)
    }
    @Test fun standaloneToolSignalsCannotLoseTheirMeaningAtCompletion()=runBlocking {
        for (name in listOf("custom_tool_call_input.done","mcp_call_arguments.delta","image_generation_call.in_progress",
                "function_call_arguments.done", "code_interpreter_call_code.done","file_search_call.searching","tool_search_call.completed")) {
            val frame="""{"type":"response.$name","item_id":"x","input":"read","output_index":1}"""
            assertTrue(name,resolve(delta("m","preparing"),frame,done()).isFailure)
        }
    }
    @Test fun emptyAddedMessageWithFinalTextAndEarlierReasoningIsAllowed()=runBlocking {
        val events=listOf("""{"type":"response.created","response":{"status":"in_progress","output":[]}}""",
            """{"type":"response.output_item.added","item":{"id":"rs","type":"reasoning","summary":[]}}""",
            """{"type":"response.reasoning_summary_text.delta","item_id":"rs","delta":"not summary text"}""",
            """{"type":"response.output_item.done","item":{"id":"rs","type":"reasoning","status":"completed"}}""",
            """{"type":"response.output_item.added","item":{"id":"b","phase":"final_answer","type":"message","content":[]}}""",
            """{"type":"response.content_part.added","item_id":"b","part":{"type":"output_text","text":""}}""",
            delta("b","real "),delta("b","summary"),done(final))
        assertEquals("real summary",resolve(*events.toTypedArray()).getOrThrow())
    }
    @Test fun explicitFinalButPartialSnapshotsCannotCommitShortText()=runBlocking {
        val sparse="""{"type":"response.output_item.added","item":{"type":"message","id":"b","phase":"final_answer"}}"""
        val declared="""{"type":"response.content_part.added","item_id":"b","content_index":1,"part":{"type":"output_text","text":""}}"""
        assertTrue(resolve(sparse,delta("b","partial"),declared,done()).isFailure)
    }
    @Test fun missingOrMisleadingRemoteEndCannotBecomeASummary()=runBlocking {
        assertTrue(resolve(delta("b","half"), """{"type":"response.incomplete","response":{"status":"incomplete"}}""").isFailure)
        assertTrue(resolve(delta("b","half"), """{"type":"response.completed","response":{"status":"completed","output":"not an array"}}""").isFailure)
        assertTrue(resolve(delta("b","half"), """{"type":"response.failed","response":{"error":{"message":"upstream unavailable"}}}""").isFailure)
    }

    private fun progress(vararg items:String) =
        """{"type":"response.in_progress","response":{"id":"r","status":"in_progress","output":[${items.joinToString()}]}}"""

    @Test fun intermediateSnapshotCanDisqualifyWhatLookedLikeACompletedMessage()=runBlocking {
        assertTrue(resolve(delta("a","preparing"),progress(note),done()).isFailure)
    }
    @Test fun intermediateSnapshotCannotConcealAnActionOrRefusal()=runBlocking {
        for(item in listOf("""{"type":"web_search_call","id":"w","status":"in_progress"}""",
            """{"type":"message","id":"x","content":[{"type":"refusal"}]}""")) {
            assertTrue(resolve(delta("a","preparing"),progress(item),done()).isFailure)
        }
    }
    @Test fun doneSignalsWithoutTextStillDeclareThePartIndex()=runBlocking {
        for (event in listOf("""{"type":"response.output_text.done","item_id":"b","content_index":1}""",
            """{"type":"response.content_part.done","item_id":"b","content_index":1,"part":{"type":"output_text"}}""")) {
            assertTrue(resolve(delta("b","partial"),event,done()).isFailure)
            val whole=message("b","final_answer","partial").replace("]}",""",{"type":"output_text","text":" repaired"}]}""")
            assertEquals("partial repaired",resolve(delta("b","partial"),event,done(whole)).getOrThrow())
        }
    }
    @Test fun intermediateSnapshotsNeverAppendAgainOrReplaceFinalText()=runBlocking {
        assertEquals("real summary",resolve(progress(),delta("b","real"),progress(message("b","final_answer","real")),
            delta("b"," summary"),done(final)).getOrThrow())
        assertEquals("real summary",resolve(progress(note),delta("b","real summary"),done(final)).getOrThrow())
    }
    @Test fun aReportedLongerPartMustNotSilentlyShrinkInSparseCompletion()=runBlocking {
        assertTrue(resolve(delta("b","real"),progress(final),done()).isFailure)
    }
}
