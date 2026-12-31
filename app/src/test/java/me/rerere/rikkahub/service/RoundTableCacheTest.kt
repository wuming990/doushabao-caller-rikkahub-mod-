package me.rerere.rikkahub.service

import android.content.ContextWrapper
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import me.rerere.ai.core.BillingRequest
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.ai.prompts.RoundTableMaterial
import me.rerere.rikkahub.data.ai.prompts.RoundTableRole
import me.rerere.rikkahub.data.codex.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import me.rerere.rikkahub.ui.components.message.replyUsageReadout
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe

class RoundTableCacheTest {
    private val model = Model(modelId = "offline", abilities = listOf(ModelAbility.TOOL))
    private val assistant = Assistant()
    private val chat = Conversation(assistantId = assistant.id, messageNodes = emptyList())
    private val channel = ProviderSetting.Codex(models = listOf(model), enabled = true)

    // Exercise the real generation loop and Codex serializer. No live storage or network.
    private class Wire(val events: List<String>, val brokenFirst: Boolean = false, val cutFirst: Boolean = false, val cutAt: Int = -1, val hold: java.util.concurrent.CountDownLatch? = null) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JsonObject>()
        val headers = CopyOnWriteArrayList<String?>()
        private val http = OkHttpClient.Builder().dns { error("offline only") }.addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath.endsWith("/responses"))
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            headers += request.header("session-id")
            requests += Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val body = events[requests.lastIndex] + if ((cutFirst && requests.size==1) || requests.size==cutAt) "" else
                """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":4096,"output_tokens":10,"input_tokens_details":{"cached_tokens":1024}}}}""" + "\n\n"
            val broken = if (brokenFirst && requests.size == 1) object : ResponseBody() {
                private val src = object : okio.ForwardingSource(Buffer().writeUtf8(events.first())) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n < 0) {
                            hold?.await(10,java.util.concurrent.TimeUnit.SECONDS)
                            throw java.io.IOException("lost after progress")
                        }
                        return n
                    }
                }.buffer()
                override fun contentLength() = -1L
                override fun contentType() = "text/event-stream".toMediaType()
                override fun source() = src
            } else null
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .header("Content-Type", "text/event-stream").body(broken ?: body.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        private val store = object : CodexAccountPersistence {
            private var state = CodexAccountState(accounts = listOf(CodexAccount(
                id = "demo", name = "demo", chatgptAccountId = "demo", accessToken = "example",
                refreshToken = "example", expiresAt = Long.MAX_VALUE, tokenStatus = CodexTokenStatus.AVAILABLE,
            )))
            override fun read() = state
            override fun write(state: CodexAccountState) { this.state = state }
        }
        private val scope = AppScope().apply {
            val delegate = AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            delegate.isAccessible = true
            (delegate.get(this) as CoroutineScope).cancel()
            delegate.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        private val manager = run {
            // Like CodexAgentGenerationTest, avoid initializing unrelated Android providers.
            val u = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val repo = CodexAccountRepository(store, http, Json).apply { cacheRoute.setEnabled(true) }
            (u.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
                    .set(this, mutableMapOf<String, Provider<*>>())
                registerProvider("codex", CodexProvider(http, repo, Json, scope))
            }
        }
        @Suppress("OVERRIDING_FINAL_MEMBER")
        val loop = GenerationLoop(object : ContextWrapper(null) {
            override fun getString(resId: Int) = "Retry"
            override fun getString(resId: Int, vararg formatArgs: Any?) = "Retry"
        }, manager, Json)
        val keys get() = requests.map { it.getValue("prompt_cache_key").jsonPrimitive.content }
        fun input(i: Int) = requests[i].getValue("input").jsonArray
        override fun close() { scope.cancel(); http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown() }
    }

    private fun call(name: String, index: Int = 0) = listOf("added", "done").joinToString("") { phase ->
        """data: {"type":"response.output_item.$phase","output_index":$index,"item":{"type":"function_call","id":"fc_$name","call_id":"call_$name","name":"$name","arguments":"{}"}}""" + "\n\n"
    }
    private val text = """data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"demo"}""" + "\n\n"
    private val tools = listOf("a", "b", "c").map { name ->
        Tool(name = name, description = "local", parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = { listOf(UIMessagePart.Text("local-$name")) })
    }
    private suspend fun Wire.send(
        owner: Conversation = chat, chosen: Model = model, via: ProviderSetting.Codex = channel,
        task: String = "draft", stream: Boolean = true,
    ): UIMessage = loop.roundTableText(
        settings = Settings(providers = listOf(via.copy(models = listOf(chosen)))), model = chosen,
        conversation = owner, assistant = assistant.copy(streamOutput = stream), tools = tools,
        messages = listOf(UIMessage.user("stable history ".repeat(400)), UIMessage.user(task)),
        inputTransformers = emptyList(), outputTransformers = emptyList(),
    ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last()

    // v1079: inspect actual Codex input, not the stored conversation or process page.
    private fun historicalReply(replace: Boolean): UIMessage {
        val source = UIMessage.assistant("unused").copy(modelId = model.id,
            parts = listOf(UIMessagePart.Tool("search-id", "search_web", "{}",
                listOf(UIMessagePart.Text("PRIVATE_OLD_SEARCH" + "z".repeat(144000)))), UIMessagePart.Text("ORIGINAL_BODY")),
            finishedAt = kotlinx.datetime.LocalDateTime.parse("2026-12-20T10:00:00"), finishReason = "stop")
        return source.copy(replyBrief = source.createBrief(if (replace) "CONFIRMED_BRIEF" else "", replace))
    }

    private suspend fun Wire.captureTable(history: List<UIMessage>, window: Int = 0) {
        loop.roundTableText(Settings(providers = listOf(channel)), model, chat,
            assistant.copy(contextMessageLimit = window), history, tools, emptyList(), emptyList()).toList()
    }

    @Test fun repeatedSynthesisDoesNotIncludeLiveStoppedOrFinishedSummaryPages() = runBlocking {
        val proposal=UIMessage.assistant("VALID_DRAFT").copy(fromRoundTable=true,parts=listOf(
            UIMessagePart.Text("VALID_DRAFT", buildJsonObject {put("rt_role","MAIN_DRAFT");put("rt_usable",true)})))
        val legacy=UIMessage.assistant("LEGACY_DRAFT")
        val row=MessageNode(messages=listOf(proposal,legacy))
        val writer=RoundTableWriteSlot()
        var page=chat.copy(messageNodes=listOf(row))
        val summary=UIMessage.assistant("OLD_SYNTHESIS").copy(fromRoundTable=true)
        Wire(listOf(text,text)).use { wire ->
            for ((i,body) in listOf("INCOMPLETE_SUMMARY","FINISHED_SUMMARY").withIndex()) {
                val message=summary.copy(parts=listOf(UIMessagePart.Text(body))).asTableConclusion()
                page=checkNotNull(writer.publishPage(page,row.id,message,true){true})
                val data=page.messageNodes.single().messages
                val actual=(data + UIMessage.assistant("UNTAGGED_MODERN").copy(fromRoundTable=true)).filter { it.isTableProposal() }
                val candidates=actual.map { me.rerere.rikkahub.data.ai.prompts.RoundTableProposal("draft",it.toText()) }
                val prompt=me.rerere.rikkahub.data.ai.prompts.buildRoundTableSummaryMessage("",candidates)
                wire.captureTable(listOf(UIMessage.user("task"),UIMessage.user(prompt)))
                val sent=wire.input(i).toString()
                assertTrue(sent.contains("VALID_DRAFT"));assertTrue(sent.contains("LEGACY_DRAFT"))
                assertFalse(sent.contains(body));assertFalse(sent.contains("UNTAGGED_MODERN"))
                assertEquals("FINAL",message.parts.first().metadata?.get("rt_role")?.jsonPrimitive?.content)
                assertEquals(body,page.currentMessages.single().toText())
            }
        }
    }

    @Test fun manualSynthesisExcludesUnfinishedAndSkippedPreviewsButKeepsLegacyAndFinal() {
        val inputs = listOf("prior" to true,"new-preview" to null,"skipped" to false,"late" to true)
        val kept = inputs.filter { tableProposalEligible(RoundTableRole.EXPLORATION.name,it.second) }.map { it.first }
        assertEquals(listOf("prior","late"),kept)
        assertTrue(tableProposalEligible(null,null));assertTrue(tableProposalEligible(RoundTableRole.MAIN_DRAFT.name,true))
        assertFalse(tableProposalEligible(RoundTableRole.MAIN_DRAFT.name,null))
        assertFalse(tableProposalEligible(RoundTableRole.FINAL.name,true))
    }

    @Test fun unfinishedGroupQuestionAfterInterjectionPreservesPriorRowsAndNeverLeaksTheRequest() = runBlocking {
        val asked=UIMessagePart.Tool("unanswered","ask_user","{\"question\":\"NEVER_ASK_TABLE\"}",approvalState=ToolApprovalState.Pending())
        val answered=UIMessagePart.Tool("answered","ask_user","{}",listOf(UIMessagePart.Text("ANSWER_RETAINED")),ToolApprovalState.Answered("ANSWER_RETAINED"))
        val search=UIMessagePart.Tool("inside","search_web","{}",listOf(UIMessagePart.Text("SAVED_SEARCH")))
        val msg=UIMessage.assistant("working").copy(parts=listOf(search,answered,UIMessagePart.Text("SAVED_BODY"),asked),fromGroupChat=true)
        val alt=UIMessage.assistant("other branch")
        val row=MessageNode(messages=listOf(alt,msg),selectIndex=1)
        val interject=MessageNode.of(UIMessage.user("LATEST_INPUT"))
        val before=chat.copy(messageNodes=listOf(MessageNode.of(UIMessage.user("root")),row,interject))
        var persisted=before
        val store=object : ConversationStore {
            override suspend fun prepareWrite(): (Conversation)->Conversation = {it}
            override suspend fun write(previous: Conversation?,current: Conversation) {persisted=current}
        }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        try {
            val session=ConversationSession(chat.id,before,scope,store,{})
            session.initialize(load={before})
            session.changeReplyHistory({true},{_,_->}) { it.settleTableQuestions() }
            session.flush()
            assertEquals(3,persisted.messageNodes.size);assertEquals(row.id,persisted.messageNodes[1].id)
            val saved=persisted.currentMessages[1]
            assertEquals(msg.id,saved.id);assertEquals(1,persisted.messageNodes[1].selectIndex)
            assertEquals(alt,persisted.messageNodes[1].messages.first());assertEquals(msg.parts.take(3),saved.parts.take(3))
            assertFalse(saved.getTools().any{ it.isPending || it.canResumeExecution })
            assertEquals(interject,persisted.messageNodes.last());assertNull(persisted.settleTableQuestions())
            Wire(listOf(text)).use { wire ->
                wire.captureTable(persisted.currentMessages+UIMessage.user("new stage"))
                val sent=wire.input(0).toString();assertTrue(sent.contains("SAVED_BODY"));assertTrue(sent.contains("LATEST_INPUT"))
                assertTrue(sent.contains("ANSWER_RETAINED"));assertFalse(sent.contains("NEVER_ASK_TABLE"));assertFalse(sent.contains("SAVED_SEARCH"))
                assertEquals(1,wire.requests.size)
            }
        } finally {scope.cancel()}
    }

    @Test fun tableDoesNotReimportDisbandedGroupToolsOrDiscardEarlierOrdinarySearch() = runBlocking {
        val plain=UIMessage.assistant("old").copy(parts=listOf(UIMessagePart.Tool("plain","search_web","{}",
            listOf(UIMessagePart.Text("EARLIER_NORMAL_SEARCH")))))
        val group=UIMessage.assistant("member").copy(fromGroupChat=true, parts=listOf(
            UIMessagePart.Tool("inside","search_web","{}",listOf(UIMessagePart.Text("GROUP_PRIVATE_SEARCH"))),
            UIMessagePart.Tool("vote","ask_user","{}",listOf(UIMessagePart.Text("KEEP_REPLY")),ToolApprovalState.Answered("KEEP_REPLY")),
            UIMessagePart.Text("GROUP_BODY")))
        Wire(List(3){text}).use { wire ->
            for ((i,stage) in listOf("draft","continue","summary").withIndex()) {
                wire.captureTable(listOf(UIMessage.user("task"),plain,group,historicalReply(true),UIMessage.user(stage)))
                val sent=wire.input(i).toString()
                assertFalse(sent.contains("GROUP_PRIVATE_SEARCH"));assertFalse(sent.contains("PRIVATE_OLD_SEARCH"))
                assertTrue(sent.contains("EARLIER_NORMAL_SEARCH"));assertTrue(sent.contains("KEEP_REPLY"))
                assertTrue(sent.contains("GROUP_BODY"));assertTrue(sent.contains("CONFIRMED_BRIEF"))
            }
        }
        assertEquals(2,group.getTools().size)
    }

    @Test fun deferredSwapNeverErasesPreviousProposalOnAnAbsentNewAnswerOrLateEdit() {
        val old=UIMessage.assistant("prior");val sibling=UIMessage.assistant("sibling");val next=UIMessage.assistant("new")
        val row=MessageNode(messages=listOf(old,sibling),selectIndex=0)
        val base=chat.copy(messageNodes=listOf(row));val previous=mapOf(old.id to old)
        assertEquals(base,base.swapTablePages(row.id,next.id,previous))
        val added=base.copy(messageNodes=listOf(row.copy(messages=row.messages+next)))
        val swapped=added.swapTablePages(row.id,next.id,previous)
        assertEquals(listOf(sibling,next),swapped.messageNodes.single().messages);assertEquals(next,swapped.currentMessages.single())
        val edited=old.copy(parts=listOf(UIMessagePart.Text("user edit")))
        val changed=added.copy(messageNodes=listOf(row.copy(messages=listOf(edited,sibling,next))))
        assertEquals(changed,changed.swapTablePages(row.id,next.id,previous))
    }

    @Test fun reopenedSeatRefreshesBriefButNeverCopiesTheNextConversationTurn() = runBlocking {
        val brief = historicalReply(true)
        val initial = brief.copy(replyBrief=null)
        val entry = MessageNode.of(initial)
        val original = chat.copy(messageNodes=listOf(MessageNode.of(UIMessage.user("opening")),entry))
        val seat = MessageNode.of(UIMessage.assistant("OLD_SEAT"))
        val tail = MessageNode.of(UIMessage.user("UNRELATED_NEW_TOPIC"))
        val now = original.copy(messageNodes=listOf(original.messageNodes.first(),entry.copy(messages=listOf(brief)),seat,tail))
        val restored=now.copy(messageNodes=listOf(original.messageNodes.first(),entry,seat,tail))
        Wire(listOf(text,text)).use { wire ->
            for ((index,live) in listOf(now,restored).withIndex()) {
                val view=original.refreshTableBriefs(original.currentMessages,live,seat.id)
                wire.captureTable(view + listOf(UIMessage.user("stage"),UIMessage.assistant("partial"),UIMessage.user("continue")))
                val sent=wire.input(index).toString()
                assertFalse(sent.contains("UNRELATED_NEW_TOPIC"));assertFalse(sent.contains("OLD_SEAT"));assertTrue(sent.contains("partial"))
                assertEquals(index==0,sent.contains("CONFIRMED_BRIEF"));assertEquals(index==1,sent.contains("PRIVATE_OLD_SEARCH"))
            }
        }
    }
    @Test fun refreshedHistoryDoesNotReplayOldBranchAfterAnEditOrDeletion() {
        val msg=historicalReply(true);val node=MessageNode.of(msg)
        val initial=chat.copy(messageNodes=listOf(node));val seat=MessageNode.of(UIMessage.assistant("page"))
        val other=UIMessage.assistant("other")
        for (nodes in listOf(listOf(seat),listOf(node.copy(messages=listOf(msg,other),selectIndex=1),seat),
            listOf(node.copy(messages=listOf(msg.copy(parts=other.parts))),seat))) {
            val live=initial.copy(messageNodes=nodes)
            assertTrue(runCatching { initial.refreshTableBriefs(initial.currentMessages,live,seat.id) }.isFailure)
        }
    }

    @Test fun confirmedSingleReplyIsUsedByDraftSummaryAndContinuation() = runBlocking {
        val stored = historicalReply(true)
        Wire(List(3) { text }).use { wire ->
            for ((index, suffix) in listOf(listOf(UIMessage.user("draft")),listOf(UIMessage.user("summary")),
                listOf(UIMessage.user("draft"),UIMessage.assistant("partial"),UIMessage.user("continue"))).withIndex()) {
                wire.captureTable(listOf(UIMessage.user("ROOT_TASK"), stored) + suffix)
                val input = wire.input(index).toString()
                assertFalse(input.contains("PRIVATE_OLD_SEARCH"));assertFalse(input.contains("ORIGINAL_BODY"))
                assertEquals(1, Regex("CONFIRMED_BRIEF").findAll(input).count())
                assertTrue(input.contains("ROOT_TASK")); assertTrue(input.contains(suffix.last().toText()))
                if (index == 2) assertTrue(input.contains("partial"))
            }
        }
        assertTrue(stored.getTools().single().isExecuted); assertTrue(stored.isBriefActive())
    }

    @Test fun localBriefOnlyAffectsSelectedHistoryNotCurrentTableTools() = runBlocking {
        val stored = historicalReply(false)
        Wire(listOf(call("a"),text)).use { wire ->
            wire.captureTable(listOf(UIMessage.user("question"),stored,UIMessage.user("draft")))
            for (i in 0..1) {
                val input = wire.input(i).toString()
                assertFalse(input.contains("PRIVATE_OLD_SEARCH"));assertTrue(input.contains("ORIGINAL_BODY"))
            }
            assertTrue(wire.input(1).toString().contains("local-a"))
        }
    }

    @Test fun tableKeepsProtectedSmartQuotesOutsideRecentMessageWindow() = runBlocking {
        val marker = UIMessage.user("SMART_CARD").copy(isSmartCompressionSummary=true,isContextCheckpoint=true)
        Wire(listOf(text)).use { wire ->
            wire.captureTable(listOf(UIMessage.user("PROTECTED_WORDS"),historicalReply(false),marker,
                UIMessage.user("step"),UIMessage.assistant("notes"),UIMessage.user("draft")),window=1)
            val input = wire.input(0).toString()
            assertTrue(input.contains("SMART_CARD")); assertTrue(input.contains("PROTECTED_WORDS"))
            assertTrue(input.contains("draft")); assertFalse(input.contains("PRIVATE_OLD_SEARCH"))
        }
    }

    @Test fun adjacentRegenerationUsesBriefOfPreviousAssistantWithoutRewritingIt() = runBlocking {
        val stored = historicalReply(true)
        Wire(listOf(text)).use { wire ->
            val result = wire.loop.generateText(settings=Settings(providers=listOf(channel)),model=model,
                messages=listOf(UIMessage.user("question"),stored),assistant=assistant,
                useReplyBriefs=true, freshRetryAnswer=true).toList().filterIsInstance<GenerationChunk.Messages>().last().messages
            val input=wire.input(0).toString()
            assertFalse(input.contains("PRIVATE_OLD_SEARCH"));assertTrue(input.contains("CONFIRMED_BRIEF"))
            assertFalse(input.contains("ORIGINAL_BODY"));assertEquals(stored,result.first { it.id == stored.id })
            assertNotEquals(stored.id,result.last().id);assertEquals("demo",result.last().toText())
        }
    }

    @Test fun stableAcrossToolsAndSummaryWithoutMainChatOrOtherRoutesSharingIt() = runBlocking {
        Wire(listOf(call("a"), text, text, text, text, text)).use { wire ->
            wire.send(); wire.send(task = "summary")
            wire.send(owner = chat.copy(id = Uuid.random())); wire.send(chosen = model.copy(id = Uuid.random()))
            wire.send(via = channel.copy(id = Uuid.random()))
            assertEquals(6, wire.requests.size)
            assertEquals(wire.keys, wire.headers)
            assertEquals(1, wire.keys.take(3).distinct().size)
            assertEquals(4, wire.keys.distinct().size)
            assertFalse(wire.keys.contains(chat.id.toString()))
            assertFalse(wire.input(2).toString().contains("local-a"))
        }
    }

    @Test fun sequentialSearchCannotDisplaceAnEarlierResult() = runBlocking {
        Wire(listOf(call("a"), call("b"), text)).use { wire ->
            val result = wire.send()
            assertEquals(listOf("a", "b"), result.getTools().map { it.toolName })
            assertEquals(12288, result.cumulativeUsage?.promptTokens)
            assertEquals(3072, result.cumulativeUsage?.cachedTokens)
            assertTrue(wire.input(1) == wire.input(2).take(wire.input(1).size))
            assertEquals(listOf("call_a", "call_a", "call_b", "call_b"), wire.callOrder(2))
        }
    }

    private fun Wire.callOrder(i: Int) = input(i).mapNotNull { it.jsonObject["call_id"]?.jsonPrimitive?.content }

    @Test fun parallelCallsStayTogetherAndNextBatchAppends() = runBlocking {
        Wire(listOf(call("a") + call("b", 1), call("c"), text)).use { wire ->
            wire.send()
            assertEquals(listOf("call_a", "call_b", "call_a", "call_b"), wire.callOrder(1))
            assertEquals(listOf("call_a", "call_b", "call_a", "call_b", "call_c", "call_c"), wire.callOrder(2))
        }
    }

    @Test fun nonStreamingStaysOnOneRouteAndRetainsOrder() = runBlocking {
        Wire(listOf(call("a"), call("b"), text)).use { wire ->
            wire.send(stream = false)
            assertEquals(3, wire.requests.size)
            assertEquals(1, wire.keys.toSet().size)
            assertTrue(wire.input(1) == wire.input(2).take(wire.input(1).size))
        }
    }

    private fun receipt(input: Int, hits: Int, count: Int = 1): UIMessage {
        val row = TokenUsage(input, 10, hits, input + 10, 3)
        return UIMessage.assistant("body").copy(modelId = model.id, cumulativeUsage = row, usage = row,
            cumulativeRequestCount = count, stepCount = count, cumulativeResponseMs = 400L,
            cumulativeGenerationMs = 200L, billingRequests = List(count) { BillingRequest(input / count, hits / count, 10 / count, model.id.toString()) })
    }

    @Test fun continuationShowsAllReceiptsOnceAndTheProcessChatKeepsSeparateAttempts() {
        val ledger = RoundTablePageLedger()
        val old = receipt(15360, 12288, 3)
        val next = receipt(5120, 1024).copy(id = old.id)
        ledger.begin(old.id, 0, null)
        assertEquals(old, ledger.display(old))
        ledger.begin(old.id, 1, old)
        val total = ledger.display(next)
        assertEquals(20480, total.cumulativeUsage?.promptTokens)
        assertEquals(13312, total.cumulativeUsage?.cachedTokens)
        assertEquals(20, total.cumulativeUsage?.completionTokens)
        assertEquals(6, total.cumulativeUsage?.reasoningTokens)
        assertEquals(4, total.cumulativeRequestCount)
        assertEquals(4, total.stepCount)
        assertEquals(800L, total.cumulativeResponseMs)
        assertEquals(400L, total.cumulativeGenerationMs)
        assertEquals(4, total.billingRequests.size)
        val readout = replyUsageReadout(total, total.cumulativeUsage!!) { ModelPrice(perRequest = 0.5) }
        assertEquals("65%", readout.cacheRate)
        assertEquals("2", readout.cost)
        assertEquals(5120, total.lastRequestUsage()?.promptTokens)
        assertEquals(1, next.cumulativeRequestCount)
        assertEquals(1, next.billingRequests.size)
        assertEquals(next.parts, total.parts)
        assertEquals(total, ledger.display(next))
    }

    @Test fun repeatedUpdatesAndStopSequenceGapsNeverChargeAReceiptTwice() {
        val ledger = RoundTablePageLedger()
        val a = receipt(4000, 3000)
        val b = receipt(6200, 2000).copy(id = a.id)
        val c = receipt(12, 0).copy(id = a.id)
        ledger.begin(a.id, 1, null)
        assertEquals(1, ledger.attemptOf(a.id))
        ledger.begin(a.id, 3, a)
        repeat(10) { assertEquals(10200, ledger.display(b).cumulativeUsage?.promptTokens) }
        ledger.begin(a.id, 4, b)
        ledger.begin(a.id, 4, b)
        ledger.begin(a.id, 3, a)
        assertEquals(10212, ledger.display(c).cumulativeUsage?.promptTokens)
        assertEquals(3, ledger.display(c).billingRequests.size)
        assertEquals(5000, ledger.display(c).cumulativeUsage?.cachedTokens)
    }

    @Test fun twoSeatsAndReplacementPageCannotInheritOneAnothersReceipts() {
        val ledger = RoundTablePageLedger()
        val a = receipt(500, 300)
        val b = receipt(1000, 0)
        val newPage = receipt(5, 0)
        ledger.begin(a.id, 2, a)
        ledger.begin(b.id, 2, b)
        ledger.begin(newPage.id, 3, a)
        assertEquals(505, ledger.display(newPage.copy(id = a.id)).cumulativeUsage?.promptTokens)
        assertEquals(1005, ledger.display(newPage.copy(id = b.id)).cumulativeUsage?.promptTokens)
        assertEquals(newPage, ledger.display(newPage))
    }

    @Test fun noReportAndEmptyAttemptDoNotEraseTheOriginalOrInventCharges() {
        val ledger = RoundTablePageLedger()
        val a = receipt(2048, 0)
        val b = UIMessage.assistant("unfinished").copy(id = a.id)
        ledger.begin(a.id, 2, a)
        ledger.begin(a.id, 3, null)
        val current = ledger.display(b)
        assertEquals(a.cumulativeUsage, current.cumulativeUsage)
        assertNull(current.lastRequestUsage())
        assertEquals(1, current.cumulativeRequestCount)
        assertEquals(a.billingRequests, current.billingRequests)
        assertEquals("—", replyUsageReadout(current, current.cumulativeUsage!!) { null }.cacheRate)
    }

    @Test fun unsavedReceiptAtHandoffIsDetectedButPlainTextDoesNotTriggerAWrite() {
        val page = receipt(400, 310, 1)
        val next = receipt(550, 311, 2).copy(id = page.id)
        val text = page.copy(parts = listOf(UIMessagePart.Text("more")))
        assertFalse(roundTableReceiptChanged(null, UIMessage.assistant("pending")))
        assertFalse(roundTableReceiptChanged(page, text))
        assertTrue(roundTableReceiptChanged(page, next))
        assertTrue(roundTableReceiptChanged(page, page.copy(cumulativeUsage = TokenUsage(410, 10, 310))))
        assertTrue(roundTableReceiptChanged(null, page))
        assertTrue(roundTableReceiptChanged(page, page.copy(cumulativeResponseMs = 900L)))
        assertTrue(roundTableReceiptChanged(null, UIMessage.assistant("unreported").copy(cumulativeRequestCount = 1)))
    }

    @Test fun noProgressOrFailureSettlesFinalReceiptWithoutAnyNextAttempt() = runBlocking {
        val ledger = RoundTablePageLedger()
        val one = receipt(15360, 12288, 3)
        val two = receipt(5120, 1024).copy(id = one.id)
        ledger.begin(one.id, 2, one)
        val first = MessageNode.of(one.copy(parts = listOf(UIMessagePart.Text("original")), fromRoundTable = true))
        val pending = MessageNode.of(UIMessage.assistant("partial").copy(id = one.id, modelId = model.id))
        var main = chat.copy(messageNodes = listOf(first))
        var process = chat.copy(id = Uuid.random(), messageNodes = listOf(pending))
        val late = RoundTableSnapshot(2, two)
        repeat(2) {
            late.settle(ledger, true, { main = main.withRoundTableReceipt(first.id, it) ?: main }, { owner, raw ->
                assertEquals(2, owner)
                process = process.withRoundTableReceipt(pending.id, raw) ?: process
            })
        }
        val stored = main.currentMessages.single()
        assertEquals(4, stored.cumulativeRequestCount)
        assertEquals("65%", replyUsageReadout(stored, stored.cumulativeUsage!!) { null }.cacheRate)
        assertEquals("original", stored.toText())
        assertEquals(one.usage, stored.usage)
        assertTrue(stored.fromRoundTable)
        assertEquals(1, process.currentMessages.single().cumulativeRequestCount)
        assertEquals(5120, process.currentMessages.single().cumulativeUsage?.promptTokens)
    }

    @Test fun suspendedStopNeverMovesAnOldReceiptToTheNewProcessNode() = runBlocking {
        val ledger = RoundTablePageLedger()
        val raw = receipt(3000, 1500).copy(parts = listOf(UIMessagePart.Text("stopped")))
        ledger.begin(raw.id, 1, null)
        val wait = CompletableDeferred<Unit>()
        val owners = mutableListOf<Int>()
        val stopped = RoundTableSnapshot(1, raw)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            stopped.settle(ledger, true, { wait.await() }, { owner, _ -> owners.add(owner) })
        }
        ledger.begin(raw.id, 3, raw)
        wait.complete(Unit)
        job.join()
        assertEquals(listOf(1), owners)
        val empty = UIMessage.assistant("waiting").copy(id = raw.id)
        assertEquals(3000, ledger.display(empty).cumulativeUsage?.promptTokens)
        var wroteLate = false
        stopped.settle(ledger, true, { wroteLate = true }, { _, _ -> })
        assertFalse(wroteLate)
    }

    @Test fun replacementOnlyReconcilesTheOldProcessAndPreservesEditedBranches() = runBlocking {
        val old = receipt(500, 120)
        val edited = UIMessage.assistant("user edit").copy(id = old.id, modelId = model.id)
        val other = UIMessage.assistant("keep selected")
        val node = MessageNode(messages = listOf(edited, other), selectIndex = 1, isFavorite = true)
        var process = chat.copy(messageNodes = listOf(node))
        var mainWrites = 0
        val ledger = RoundTablePageLedger().apply { begin(old.id, 1, null) }
        RoundTableSnapshot(1, old).settle(ledger, false, { mainWrites++ }, { owner, receipt ->
            assertEquals(1, owner)
            process = process.withRoundTableReceipt(node.id, receipt) ?: process
        })
        val after = process.messageNodes.single()
        assertEquals(0, mainWrites)
        assertEquals(2, after.messages.size)
        assertTrue(after.isFavorite)
        assertEquals(other, after.currentMessage)
        assertEquals("user edit", after.messages.first().toText())
        assertEquals(old.cumulativeUsage, after.messages.first().cumulativeUsage)
        assertNull(process.withRoundTableReceipt(node.id, old))
    }

    @Test fun receiptPatchCannotRestoreDeletedNodesOrAnswersOrReplaceAnotherModel() {
        val old = receipt(1024, 100)
        val node = MessageNode.of(UIMessage.assistant("other"))
        assertNull(chat.withRoundTableReceipt(node.id, old))
        val unrelated = chat.copy(messageNodes = listOf(node))
        assertNull(unrelated.withRoundTableReceipt(node.id, old))
        val changed = chat.copy(messageNodes = listOf(node.copy(messages = listOf(old.copy(modelId = Uuid.random())))))
        assertNull(changed.withRoundTableReceipt(node.id, old.copy(cumulativeRequestCount = 2)))
    }

    @Test fun coordinatorStopsOnNoProgressButRetainsTheReceiptAndTheOldProposal() = runBlocking {
        val id = "explore"
        val seat = RoundTableSeat(id, RoundTableRole.EXPLORATION, 100, modelId = model.id, modelName = "offline")
        val run = RoundTableRun(Uuid.random(), chat.id, Uuid.random(), true, listOf(seat), { 10L })
        val ledger = RoundTablePageLedger()
        val old = receipt(15360, 12288, 3).copy(
            parts = listOf(UIMessagePart.Text("结论有这些依据，具体方案按步骤验证。".repeat(40))), finishReason = "length",
        )
        val current = receipt(5120, 1024).copy(id = old.id, parts = old.parts, finishReason = "stop")
        var saved = chat
        val process = mutableMapOf<Int, UIMessage>()
        var snapshot: RoundTableSnapshot? = null
        val callbacks = object : RoundTableSeatCallbacks {
            override suspend fun generate(seat: RoundTableSeat, attempt: Int, materials: List<RoundTableMaterial>,
                continueFrom: String?, onActivity: (Int) -> Unit): UIMessage {
                ledger.begin(old.id, attempt, snapshot?.raw)
                val result = if (attempt == 1) old else {
                    check(continueFrom == old.toText())
                    current
                }
                snapshot = RoundTableSnapshot(attempt, result)
                return result
            }
            override suspend fun writeResult(seat: RoundTableSeat, attempt: Int, message: UIMessage,
                verdict: RoundTableContentVerdict, truncated: Boolean) {
                saved = saved.copy(messageNodes = listOf(MessageNode(id = run.nodeId, messages = listOf(ledger.display(message)))))
                process[attempt] = message
            }
            override suspend fun writeNotice(seat: RoundTableSeat, notice: RoundTableSeatNotice) {
                checkNotNull(snapshot).settle(ledger, true, {
                    saved = saved.withRoundTableReceipt(run.nodeId, it) ?: saved
                }, { owner, message -> process[owner] = message })
            }
            override suspend fun writePartialResult(seat: RoundTableSeat, notice: RoundTableSeatNotice) = null
            override fun partialTextOf(seat: RoundTableSeat) = snapshot?.raw?.toText().orEmpty()
            override fun resolveModelName(seat: RoundTableSeat) = "offline"
            override fun onStateChanged() = Unit
        }
        val coordinator = RoundTableCoordinator(run, callbacks, { 10L }, autoRetryDelayMillis = 1)
        try {
            withTimeout(5000L) { coordinator.runGroup(listOf(id)) { emptyList() } }
            assertEquals(RoundTableSeatStatus.FAILED, run.seat(id)?.status)
            assertEquals(1, run.seat(id)?.autoContinuations)
            assertEquals(old, coordinator.resultOf(id))
            assertEquals(4, saved.currentMessages.single().cumulativeRequestCount)
            assertEquals(20480, saved.currentMessages.single().cumulativeUsage?.promptTokens)
            assertEquals(13312, saved.currentMessages.single().cumulativeUsage?.cachedTokens)
            assertEquals(3, process[1]?.cumulativeRequestCount)
            assertEquals(1, process[2]?.cumulativeRequestCount)
        } finally { run.cleanup() }
    }

    @Test fun firstRoundInNewlySavedChatUsesCurrentNodesEvenIfSessionStartedAsDraft() = runBlocking {
        val pending = UIMessage.assistant("partial").copy(modelId = model.id)
        val node = MessageNode.of(pending)
        val initial = chat.copy(messageNodes = listOf(node))
        val writes = mutableListOf<Conversation>()
        val store = object : ConversationStore {
            override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }
            override suspend fun write(previous: Conversation?, current: Conversation) { writes.add(current) }
        }
        val target = ConversationSession(chat.id, chat, this, store, {})
        target.initialize(load = { null }, create = { initial })
        assertFalse(target.existsInDatabase)
        val next = receipt(1000, 200).copy(id = pending.id)
        target.patchRoundTableReceipt(node.id, next) { false }
        assertTrue(writes.isEmpty())
        target.patchRoundTableReceipt(node.id, next) { true }
        assertEquals(1, writes.size)
        assertEquals(1000, writes.single().currentMessages.single().cumulativeUsage?.promptTokens)
        assertEquals("partial", writes.single().currentMessages.single().toText())
        target.patchRoundTableReceipt(node.id, next) { true }
        assertEquals(1, writes.size)
    }

    @Test fun wholeStopInvalidatesEveryActiveAttemptAndKeepsCompletedSeats() = runBlocking {
        val a = RoundTableSeat("a", RoundTableRole.EXPLORATION, 100, modelId = model.id, status = RoundTableSeatStatus.RUNNING)
        val b = a.copy(seatId = "b", status = RoundTableSeatStatus.SUCCEEDED)
        val rt = RoundTableRun(Uuid.random(), chat.id, Uuid.random(), true, listOf(a,b), { 10L })
        val job = Job()
        rt.registerAttemptJob("a", job)
        try {
            rt.markAllActiveInterrupted()
            assertFalse(rt.isCurrentAttempt("a", a.attempt))
            assertTrue(job.isCancelled)
            assertEquals(b, rt.seat("b"))
            val after = rt.seat("a")
            rt.markAllActiveInterrupted()
            assertEquals(after, rt.seat("a"))
        } finally { rt.cleanup() }
    }

    @Test fun forceStopWhileReplacingNeverPublishesAnOldNoticeOrPartial() = runBlocking {
        for (hasPartial in listOf(false, true)) {
            val seat = RoundTableSeat("x", RoundTableRole.EXPLORATION, 100, modelId = model.id, status = RoundTableSeatStatus.STOPPED)
            val rt = RoundTableRun(Uuid.random(), chat.id, Uuid.random(), true, listOf(seat), { 1L })
            val gate = CompletableDeferred<Unit>()
            val notices = mutableListOf<RoundTableSeatNotice>()
            val callbacks = object : RoundTableSeatCallbacks {
                override suspend fun generate(seat: RoundTableSeat, attempt: Int, materials: List<RoundTableMaterial>,
                    continueFrom: String?, onActivity: (Int) -> Unit) = error("no inference")
                override suspend fun writeResult(seat: RoundTableSeat, attempt: Int, message: UIMessage,
                    verdict: RoundTableContentVerdict, truncated: Boolean) = Unit
                override suspend fun writeNotice(seat: RoundTableSeat, notice: RoundTableSeatNotice) { notices += notice }
                override suspend fun writePartialResult(seat: RoundTableSeat, notice: RoundTableSeatNotice): UIMessage? {
                    gate.await()
                    return if (hasPartial) receipt(520, 20) else null
                }
                override fun partialTextOf(seat: RoundTableSeat) = ""
                override fun resolveModelName(seat: RoundTableSeat) = "offline"
                override fun onStateChanged() = Unit
            }
            val coordinator = RoundTableCoordinator(rt, callbacks, { 1L })
            try {
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { coordinator.writeForcedSettleNotice("x", false) }
                assertTrue(rt.submitCommand("x", RoundTableSeatCommand.Replace(Uuid.random(), "replacement")))
                gate.complete(Unit)
                writing.join()
                assertTrue(notices.isEmpty())
                assertNull(coordinator.resultOf("x"))
            } finally { rt.cleanup() }
        }
    }

    @Test fun streamingAnOldAnswerTenCharactersAtATimeDoesNotOverwritePreviousPage() {
        val body = "0123456789".repeat(30)
        assertFalse(roundTablePreviewAllowed(body, body + "\n" + body.take(10)))
        assertFalse(roundTablePreviewAllowed(body, body + "\n" + body.take(50)))
        assertFalse(roundTablePreviewAllowed(body, body + "\n"))
        assertTrue(roundTablePreviewAllowed(body, body + "\n新段落"))
        assertTrue(roundTablePreviewAllowed(null, ""))
    }

    @Test fun gatewayResultMixedWithLocalBatchPreservesEarlierInputsAndDoesNotRewriteHistory() = runBlocking {
        val batches = RoundTableBatches()
        val ctx = TransformerContext(ContextWrapper(null), model, assistant, Settings())
        fun tool(name: String) = UIMessagePart.Tool(name, name, "{}", listOf(UIMessagePart.Text("result-$name")))
        val gateway = tool("gateway")
        val local = tool("local")
        val other = tool("other")
        val earlier = UIMessage.assistant("history").copy(parts = listOf(tool("old1"), tool("old2")))
        val first = UIMessage.assistant("first").copy(parts = listOf(gateway, local))
        val second = first.copy(parts = first.parts + other)
        batches.record(listOf(local))
        assertEquals(listOf(earlier, first), batches.transform(ctx, listOf(earlier, first)))
        batches.record(listOf(other))
        val sent = batches.transform(ctx, listOf(earlier, second))
        assertEquals(3, sent.size)
        assertSame(earlier, sent[0])
        assertEquals(listOf(gateway, local), sent[1].parts)
        assertEquals(listOf(other), sent[2].parts)
        assertEquals(3, second.parts.size)
    }

    @Test fun stoppingPreservesUneditedLatestProcessTextButNeverReplacesAnEditOrADeletion() {
        val first = UIMessage.assistant("early").copy(modelId = model.id)
        val partial = receipt(1200, 300).copy(id = first.id, parts = listOf(UIMessagePart.Text("late text")))
        val node = MessageNode.of(first)
        val original = chat.copy(messageNodes = listOf(node))
        val fresh = original.withRoundTableReceipt(node.id, partial, first)!!
        assertEquals("late text", fresh.currentMessages.single().toText())
        val userEdit = first.copy(parts = listOf(UIMessagePart.Text("my own text")))
        val branch = chat.copy(messageNodes = listOf(node.copy(messages = listOf(userEdit, UIMessage.assistant("alternate")), selectIndex = 1)))
        val fixed = branch.withRoundTableReceipt(node.id, partial, first)!!
        assertEquals("alternate", fixed.currentMessages.single().toText())
        assertEquals("my own text", fixed.messageNodes.single().messages.first().toText())
        assertEquals(300, fixed.messageNodes.single().messages.first().cumulativeUsage?.cachedTokens)
        assertNull(chat.withRoundTableReceipt(node.id, partial, first))
        assertNull(fresh.withRoundTableReceipt(node.id, first, first))
    }

    @Test fun stopWhileFirstFrameWaitsOnThePageLockWritesBothReceiptsExactlyOnce() = runBlocking {
        val raw = receipt(4096, 2048)
        for (main in listOf(true, false)) {
            val anchor = MessageNode.of(UIMessage.user("starting task"))
            val node = Uuid.random()
            val page = RoundTableWriteSlot()
            val empty = chat.copy(messageNodes = listOf(anchor))
            var state = empty
            val lock = kotlinx.coroutines.sync.Mutex(locked = true)
            val wait = launch(start = CoroutineStart.UNDISPATCHED) {
                lock.lock()
                try {
                    state = page.settle(state, node, raw, anchor.id, main) ?: state
                } finally { lock.unlock() }
            }
            assertTrue(wait.isActive)
            lock.unlock()
            wait.join()
            assertEquals(2, state.messageNodes.size)
            assertEquals(4096, state.currentMessages.last().cumulativeUsage?.promptTokens)
            assertEquals(main, state.currentMessages.last().fromRoundTable)
            assertNull(page.settle(state, node, raw, anchor.id, main))
            assertNull(page.settle(empty, node, raw, anchor.id, main))
            assertNull(RoundTableWriteSlot().settle(chat, node, raw, anchor.id, main))
        }
    }

    @Test fun whollyDeletedPageOrEditedProcessCannotBeResurrectedByFirstWriteRepair() {
        val user = MessageNode.of(UIMessage.user("original"))
        val a = receipt(4096, 1200)
        val slot = RoundTableWriteSlot()
        slot.published(a)
        val first = chat.copy(messageNodes = listOf(user))
        assertNull(slot.settle(first, Uuid.random(), a, user.id, false))
        val other = MessageNode.of(UIMessage.assistant("later"))
        assertNull(RoundTableWriteSlot().settle(first.copy(messageNodes = listOf(user, other)), Uuid.random(), a, user.id, true))
    }

    @Test fun evenALongReplayedSuffixCannotReplaceTheExistingProposalWhileItIsStillGrowing() {
        val tail = (1..130).joinToString("-") { "unique$it" }
        val prefix = "short opening " + tail
        for (n in listOf(10, 50, 60, 100, 250, tail.length - 1)) {
            assertFalse(roundTablePreviewAllowed(prefix, prefix + "\n" + tail.take(n)))
        }
        assertTrue(roundTablePreviewAllowed(prefix, prefix + "\nnew conclusion"))
    }

    @Test fun aForcedStopAfterReplaceDoesNotExposePreviousResultByItsNewModelName() = runBlocking {
        val seat = RoundTableSeat("x", RoundTableRole.EXPLORATION, 100, modelId = model.id, modelName = "old")
        val rt = RoundTableRun(Uuid.random(), chat.id, Uuid.random(), true, listOf(seat), { 1L })
        val callbacks = object : RoundTableSeatCallbacks {
            override suspend fun generate(seat: RoundTableSeat, attempt: Int, materials: List<RoundTableMaterial>,
                continueFrom: String?, onActivity: (Int) -> Unit) = receipt(510, 10).copy(
                    parts = listOf(UIMessagePart.Text("evidence and a real proposal. ".repeat(40))))
            override suspend fun writeResult(seat: RoundTableSeat, attempt: Int, message: UIMessage,
                verdict: RoundTableContentVerdict, truncated: Boolean) = Unit
            override suspend fun writeNotice(seat: RoundTableSeat, notice: RoundTableSeatNotice) = Unit
            override suspend fun writePartialResult(seat: RoundTableSeat, notice: RoundTableSeatNotice) = null
            override fun partialTextOf(seat: RoundTableSeat) = ""
            override fun resolveModelName(seat: RoundTableSeat) = seat.modelName
            override fun onStateChanged() = Unit
        }
        val coordinator = RoundTableCoordinator(rt, callbacks, { 1L })
        try {
            coordinator.runGroup(listOf("x")) { emptyList() }
            assertNotNull(coordinator.resultOf("x"))
            assertTrue(rt.submitCommand("x", RoundTableSeatCommand.Replace(Uuid.random(), "replacement")))
            rt.invalidateAttempt("x")
            rt.markStopped("x")
            coordinator.writeForcedSettleNotice("x", false)
            rt.setIncludeInSummary("x", true)
            assertTrue(coordinator.usableResults(listOf("x")).isEmpty())
            assertNull(coordinator.resultOf("x"))
            assertTrue(coordinator.seatIdsWithResults(listOf("x")).isEmpty())
        } finally { rt.cleanup() }
    }

    @Test fun sameReceiptAlreadyVisibleInMemoryMustReachStorageExactlyOnce() = runBlocking {
        val row = receipt(4096, 2300)
        val node = MessageNode.of(row)
        val written = mutableListOf<Conversation>()
        val store = object : ConversationStore {
            override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }
            override suspend fun write(previous: Conversation?, current: Conversation) { written.add(current) }
        }
        val target = ConversationSession(chat.id, chat, this, store, {})
        target.initialize(load = { chat })
        target.update { it.copy(messageNodes = listOf(node)) }
        repeat(2) { target.patchRoundTableReceipt(node.id, row) { true } }
        assertEquals(1, written.size)
        assertEquals(2300, written.single().currentMessages.single().cumulativeUsage?.cachedTokens)
    }

    @Test fun lateSeatRestoresTheOriginalOrderAndDoesNotMoveTheReadersSelection() {
        val task = MessageNode.of(UIMessage.user("question"))
        val b = receipt(8192, 6000)
        val a = receipt(2048, 1200)
        val main = MessageNode.of(b)
        val original = chat.copy(messageNodes = listOf(task, main))
        val slot = RoundTableWriteSlot(mapOf(b.id to 200, a.id to 100))
        val fresh = slot.settle(original, main.id, a, task.id, true)!!
        val updated = fresh.messageNodes.last()
        assertEquals(listOf(a.id, b.id), updated.messages.map { it.id })
        assertEquals(b, updated.currentMessage)
    }

    @Test fun emptySummaryWithBilledThinkingStillOwnsItsPageUntilNewOutput() {
        val old = receipt(6000, 4100).copy(parts = listOf(UIMessagePart.Reasoning("work")))
        val ledger = RoundTablePageLedger()
        ledger.begin(old.id, 1, null)
        val slot = RoundTableWriteSlot().apply { published(old) }
        val node = MessageNode.of(old)
        val question = MessageNode.of(UIMessage.user("work"))
        var state = chat.copy(messageNodes = listOf(question, node))
        ledger.begin(old.id, 2, old)
        if (shouldClearRoundTableSummary(old.id, setOf(old.id), null)) state = chat.copy(messageNodes = listOf(question))
        assertEquals(6000, state.currentMessages.last().cumulativeUsage?.promptTokens)
        val next = receipt(4400, 500).copy(id = old.id)
        val total = ledger.display(next)
        val updated = slot.settle(state, node.id, total, question.id, true)!!
        assertEquals(10400, updated.currentMessages.last().cumulativeUsage?.promptTokens)
        assertEquals(4600, updated.currentMessages.last().cumulativeUsage?.cachedTokens)
        assertTrue(shouldClearRoundTableSummary(Uuid.random(), setOf(old.id), null))
    }

    @Test fun stoppedMainWriteChecksCurrentAttemptAndDoesNotReplaceAnEditedPage() {
        val raw = receipt(500, 123)
        val node = MessageNode.of(raw)
        val task = MessageNode.of(UIMessage.user("question"))
        val state = chat.copy(messageNodes = listOf(task, node))
        val slot = RoundTableWriteSlot().apply { published(raw) }
        val changed = raw.copy(parts = listOf(UIMessagePart.Text("private edit")))
        val live = state.copy(messageNodes = listOf(task, node.copy(messages = listOf(changed))))
        val late = receipt(800, 140, 2).copy(id = raw.id)
        assertNull(slot.publishPage(live, node.id, late, false) { false })
        val updated = slot.publishPage(live, node.id, late, false) { true }!!
        assertEquals(changed.parts, updated.currentMessages.last().parts)
        assertEquals(800, updated.currentMessages.last().cumulativeUsage?.promptTokens)
        assertNull(slot.publishPage(chat, node.id, late, false) { true })
    }

    @Test fun systemCancellationThenContinueAdvancesTheAnswerButNeverAnEditedToolOrBody() {
        val tool = UIMessagePart.Tool("read", "search", "{}")
        val text = UIMessagePart.Text("half")
        val raw = receipt(1000, 200).copy(parts = listOf(text, UIMessagePart.Reasoning("pending", finishedAt = null), tool))
        val old = raw.finishPendingTools {
            it.copy(output = listOf(UIMessagePart.Text("""{"status":"cancelled","error":"Generation cancelled by user before tool execution completed."}""")))
        }
        val ledger = RoundTablePageLedger().apply { begin(raw.id, 2, raw) }
        val now = ledger.display(receipt(2048, 400).copy(id = raw.id, parts = listOf(UIMessagePart.Text("half + new"))))
        val row = MessageNode.of(old)
        fun publish(prior: UIMessage): UIMessage {
            val page = RoundTableWriteSlot().apply { published(raw) }
            val live = chat.copy(messageNodes = listOf(row.copy(messages = listOf(prior))))
            return page.publishPage(live, row.id, now, false) { true }!!.currentMessages.single()
        }
        val actual = publish(old)
        assertEquals("half + new", actual.toText())
        assertEquals(2048, actual.lastRequestUsage()?.promptTokens)
        assertEquals(3048, actual.cumulativeUsage?.promptTokens)
        assertEquals(600, actual.cumulativeUsage?.cachedTokens)
        val edited = old.copy(parts = listOf(UIMessagePart.Text("edited")) + old.parts.drop(1))
        assertEquals(edited.parts, publish(edited).parts)
        val changed = old.copy(parts = old.parts.dropLast(1) + tool.copy(output = listOf(UIMessagePart.Text("not a cancellation"))))
        assertEquals(changed.parts, publish(changed).parts)
    }

    @Test fun lateNoticeCannotRecreateTheDeletedNodeOrAppendAfterTheNextTask() {
        val task = MessageNode.of(UIMessage.user("start"))
        val holder = RoundTableNodeLife(task.id, task.currentMessage.id, false)
        val old = MessageNode.of(UIMessage.assistant("old response"))
        val current = chat.copy(messageNodes = listOf(task))
        assertTrue(holder.permits(current, old.id, true))
        val live = current.copy(messageNodes = listOf(task, old))
        holder.published()
        assertTrue(holder.permits(live, old.id, true))
        assertFalse(holder.permits(live, old.id, false))
        assertFalse(holder.permits(current, old.id, true))
        assertFalse(holder.permits(current.copy(messageNodes = listOf(task, MessageNode.of(UIMessage.user("next")))), old.id, false))
        val fresh = RoundTableNodeLife(task.id, task.currentMessage.id, false)
        assertFalse(fresh.permits(current.copy(messageNodes = listOf(task, MessageNode.of(UIMessage.user("other")))), old.id, true))
        assertFalse(fresh.permits(current.copy(messageNodes = listOf(task.copy(messages = listOf(UIMessage.user("another branch"))))), old.id, true))
        holder.removedForRetry()
        assertTrue(holder.permits(current, old.id, true))
    }

    // v1095: real round-table loop. Empty output after a tool is not a finished answer.
    @Test fun interruptedToolBatchKeepsEvidenceInsteadOfAcceptingAnEmptyEnding() = runBlocking {
        Wire(listOf(call("a"), "")).use { wire ->
            var previous: UIMessage? = null
            val failure = runCatching {
                wire.loop.roundTableText(Settings(providers = listOf(channel)),model,chat,assistant,
                    listOf(UIMessage.user("task")),tools,emptyList(),emptyList()).collect { frame ->
                    if (frame is GenerationChunk.Messages) previous = frame.messages.last()
                }
            }.exceptionOrNull()
            assertEquals(2, wire.requests.size)
            assertTrue(previous?.getTools()?.singleOrNull()?.isExecuted == true)
            assertNotNull("An empty last step after real tool work must signal the coordinator", failure)
        }
    }

    @Test fun roundTableDoesNotReplayAStreamWithVisibleTextBehindTheCoordinatorsBack() = runBlocking {
        Wire(listOf(text, text), brokenFirst = true).use { wire ->
            val seen = mutableListOf<String>()
            val failure = runCatching {
                wire.loop.roundTableText(Settings(providers = listOf(channel),networkSetting=
                    me.rerere.rikkahub.data.datastore.NetworkSetting(enableAutoRetry=true)),model,chat,assistant,
                    listOf(UIMessage.user("task")),tools,emptyList(),emptyList()).collect { frame ->
                    if (frame is GenerationChunk.Messages) seen += frame.messages.last().toText()
                }
            }.exceptionOrNull()
            assertEquals(1,wire.requests.size)
            assertTrue(seen.any { "demo" in it })
            assertTrue("handoff, not a hidden replay or a UI error: $failure", failure is java.io.IOException)
        }
    }

    @Test fun resumeRequestPreservesSequentialAndParallelCallsAcrossTwoFailures() = runBlocking {
        val a=UIMessagePart.Tool("t1","a","{}",listOf(UIMessagePart.Text("proof-a")))
        val b=UIMessagePart.Tool("t2","b","{}",listOf(UIMessagePart.Text("proof-b")))
        val c=UIMessagePart.Tool("t3","c","{}",listOf(UIMessagePart.Text("proof-c")))
        val pending=UIMessagePart.Tool("partial-id","a","{\"")
        val start=RoundTableProgress()
        start.record(listOf(a)); start.record(listOf(b,c))
        start.remember(UIMessage.assistant("").copy(parts=listOf(UIMessagePart.Text("opening"),a,b,c,pending)))
        val next=start.resume()
        assertTrue(next.hasTools())
        next.remember(UIMessage.assistant("extra line"))
        val again=next.resume().resume() // transport failed before the next frame
        val stage=UIMessage.user("DRAFT_INSTRUCTION")
        val old=listOf(UIMessage.user("USER_TASK"),stage)
        Wire(listOf(text)).use { wire ->
            wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,assistant.copy(contextMessageLimit=2),
                old+again.continuationMessages,tools,listOf(again),emptyList()).toList()
            val input=wire.input(0);val sent=input.toString()
            for (mark in listOf("USER_TASK","DRAFT_INSTRUCTION","opening","extra line","proof-a","proof-b","proof-c")) {
                assertTrue("$mark lost or duplicated",sent.indexOf(mark)>=0 && sent.indexOf(mark)==sent.lastIndexOf(mark))
            }
            assertFalse(sent.contains("partial-id"))
            assertEquals(listOf("t1","t1","t2","t3","t2","t3"),input.mapNotNull { it.jsonObject["call_id"]?.jsonPrimitive?.content })
        }
        assertTrue(RoundTableProgress().continuationMessages.isEmpty())
    }

    @Test fun pendingCallsAndBareThoughtsAreNotRunnableEvidence() {
        val progress=RoundTableProgress()
        progress.remember(UIMessage.assistant("").copy(parts=listOf(UIMessagePart.Tool("truncated","read","{"))))
        assertFalse(progress.hasTools());assertTrue(progress.resume().continuationMessages.isEmpty())
    }

    @Test fun slowIntermediateWritesCannotBlockNextModelStepAndNewestStillFlushes() = runBlocking {
        val seen=mutableListOf<Int>();val entered=CompletableDeferred<Unit>(); val release=CompletableDeferred<Unit>()
        withTimeout(5000) {
            withTablePreviews { writer ->
                writer.offer { entered.complete(Unit);release.await();seen.add(1) }
                entered.await()
                repeat(99){ i-> writer.offer { seen.add(i+2) } }
                release.complete(Unit)
            }
        }
        assertEquals(listOf(1,100),seen)
    }

    @Test fun hundredResultsSurviveSecondDisconnectWithoutBorrowingAnUnfinishedCall() = runBlocking {
        val task = listOf(UIMessage.user("original job"),UIMessage.user("original stage"))
        val progress = RoundTableProgress()
        val history = List(100) { n -> UIMessagePart.Tool("work$n", "a", "{}", listOf(UIMessagePart.Text("data[$n]"))) }
        history.forEach { progress.record(listOf(it)) }
        progress.remember(UIMessage.assistant("").copy(parts=history))
        val second=progress.resume()
        val result = UIMessagePart.Tool("new","b","{}",listOf(UIMessagePart.Text("data[100]")))
        second.observeBatch(UIMessage.assistant("").copy(parts=listOf(result,UIMessagePart.Tool("not-done","c","{"))))
        val third=second.resume()
        Wire(listOf(text)).use { wire ->
            wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,assistant,task+third.continuationMessages,
                tools,listOf(third),emptyList()).toList()
            assertEquals(1,wire.requests.size)
            assertEquals((history+result).flatMap { listOf(it.toolCallId,it.toolCallId) },wire.callOrder(0))
            val body=wire.input(0).toString()
            repeat(101) { val value="data[$it]";assertTrue(value in body && body.indexOf(value)==body.lastIndexOf(value)) }
        }
    }

    @Test fun interruptedSerialAndParallelRealCallsReachTheNextRequestExactlyOnce() = runBlocking {
        Wire(listOf(call("a"),call("b")+call("c",1),"",text)).use { wire ->
            val root = listOf(UIMessage.user("user task"),UIMessage.user("stage"))
            val state = RoundTableProgress()
            val steps=mutableListOf<String>()
            val actual=tools.map { tool -> tool.copy(execute={ steps.add(tool.name);listOf(UIMessagePart.Text("value-${tool.name}")) }) }
            suspend fun execute(p:RoundTableProgress)=wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,
                assistant,root+p.continuationMessages,actual,listOf(p),emptyList()).toList()
            assertTrue(runCatching { execute(state) }.isFailure)
            assertEquals(3,wire.requests.size)
            val recovered=state.resume();assertTrue(recovered.hasTools());execute(recovered)
            assertEquals(4,wire.requests.size);assertEquals(listOf("a","b","c"),steps)
            assertEquals(wire.callOrder(2),wire.callOrder(3));assertEquals(6,wire.callOrder(3).size)
            val sent=wire.input(3).toString()
            steps.forEach { val key="value-$it";assertTrue(key in sent && sent.indexOf(key)==sent.lastIndexOf(key)) }
        }
    }

    @Test fun repeatedOpeningDoesNotEnterTheNextCheckpointTwice() {
        val body="A long introduction with an exact opening. ".repeat(5)
        val first=RoundTableProgress();first.remember(UIMessage.assistant(body))
        val next=first.resume()
        next.remember(UIMessage.assistant(body+"new evidence"))
        val rows=next.resume().continuationMessages.filter { it.role==me.rerere.ai.core.MessageRole.ASSISTANT }
        assertEquals(listOf(body,"new evidence"),rows.map { it.toText() })
    }

    @Test fun preExecutedAndLocallyReadResultsRemainInTheirRealBatches() = runBlocking {
        val p=RoundTableProgress()
        fun t(id:String)=UIMessagePart.Tool(id,"a","{}",listOf(UIMessagePart.Text(id)))
        val pre=t("pre");val a=t("a");val b=t("b")
        val msg=UIMessage.assistant("").copy(parts=listOf(pre,a))
        p.record(listOf(a), msg); p.remember(msg)
        p.record(listOf(b), msg.copy(parts=listOf(pre,a,b))); p.remember(msg.copy(parts=listOf(pre,a,b)))
        val next=p.resume()
        val rows=next.transform(TransformerContext(ContextWrapper(null),model,assistant,Settings()),next.continuationMessages)
        assertEquals(listOf(listOf(pre,a),listOf(b)),rows.filter { it.role==me.rerere.ai.core.MessageRole.ASSISTANT }.map { it.getTools() })
    }

    @Test fun cutArgumentsNeverRunAndNeverMasqueradeAsACompletedRead() = runBlocking {
        Wire(listOf(call("a"),text), cutFirst=true).use { wire ->
            var reads=0
            val local=tools.first().copy(execute={ reads++;listOf(UIMessagePart.Text("must not be issued")) })
            val progress=RoundTableProgress()
            val result = runCatching {
                wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,assistant,
                    listOf(UIMessage.user("job")),listOf(local),listOf(progress),emptyList()).toList()
            }
            assertEquals(0,reads); assertEquals(1,wire.requests.size)
            assertTrue(result.isFailure); assertFalse(progress.resume().hasTools())
        }
    }

    @Test fun repeatedRoundTableInterruptionsDoNotLoseEvidenceOrRunAnotherSeatsTools() = runBlocking {
        val provider=Settings(providers=listOf(channel))
        val a=RoundTableProgress();val b=RoundTableProgress()
        val task=listOf(UIMessage.user("job"),UIMessage.user("proposal"))
        val actions=mutableListOf<String>()
        val fake=tools.map { tool -> tool.copy(execute={actions+=tool.name;listOf(UIMessagePart.Text("from-${tool.name}"))}) }
        Wire(listOf(call("a"),"",call("b"),"",text,text)).use { wire ->
            suspend fun send(p:RoundTableProgress)=wire.loop.roundTableText(provider,model,chat,assistant,
                task+p.continuationMessages,fake,listOf(p),emptyList()).toList()
            assertTrue(runCatching { send(a) }.isFailure)
            val a2=a.resume(); assertTrue(runCatching { send(a2) }.isFailure)
            send(a2.resume()); send(b)
            assertEquals(listOf("a","b"),actions)
            assertEquals(listOf("call_a","call_a","call_b","call_b"),wire.callOrder(4))
            assertTrue(wire.callOrder(5).isEmpty())
            assertFalse(wire.input(5).toString().contains("from-a"))
        }
    }

    @Test fun longReplayFollowedByNewTextIsNotAppendedAsMoreWork() {
        val body = "a".repeat(5100)
        for (extra in listOf("", "new material")) {
            val a=RoundTableProgress();a.remember(UIMessage.assistant(body))
            val b=a.resume();b.remember(UIMessage.assistant(body+extra))
            val out=b.resume().continuationMessages.filter { it.role==me.rerere.ai.core.MessageRole.ASSISTANT }
            assertEquals(body+extra, out.joinToString("") { it.toText() })
        }
    }

    @Test fun nonStreamingCodexHandoffRetainsPartialOnce() = runBlocking {
        Wire(listOf(text,text),brokenFirst=true).use { wire ->
            val state=RoundTableProgress()
            val problem=runCatching {
                wire.loop.roundTableText(Settings(providers=listOf(channel),networkSetting=
                    me.rerere.rikkahub.data.datastore.NetworkSetting(enableAutoRetry=true)),model,chat,
                    assistant.copy(streamOutput=false),listOf(UIMessage.user("task")),tools,listOf(state),emptyList()).toList()
            }.exceptionOrNull()
            assertEquals(1,wire.requests.size);assertNotNull(problem)
            assertEquals("demo",state.resume().priorParts.filterIsInstance<UIMessagePart.Text>().single().text)
        }
    }

    @Test fun secondNonStreamingCallCannotInheritFirstCompletion() = runBlocking {
        Wire(listOf(call("a"),call("b"),text),cutAt=2).use { wire ->
            val state=RoundTableProgress()
            val problem=runCatching {
                wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,
                    assistant.copy(streamOutput=false),listOf(UIMessage.user("task")),tools,listOf(state),emptyList()).toList()
            }.exceptionOrNull()
            assertEquals(2,wire.requests.size);assertNotNull(problem)
            assertEquals(listOf("a"),state.resume().priorParts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName })
        }
    }

    @Test fun partialSearchBatchIsRecoverableEvenWithoutAWorkspace() = runBlocking {
        Wire(listOf(call("a")+call("b",1))).use { wire ->
            val state=RoundTableProgress(); val started=CompletableDeferred<Unit>()
            val bundle=listOf(tools[0],tools[1].copy(execute={started.complete(Unit);awaitCancellation()}))
            val running=launch { wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,assistant,
                listOf(UIMessage.user("task")),bundle,listOf(state),emptyList()).toList() }
            withTimeout(8000){started.await()};running.cancelAndJoin()
            assertEquals(listOf("a"),state.resume().priorParts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName })
            assertEquals(1,wire.requests.size)
        }
    }

    @Test fun independentProcessRowsHaveDistinctIdentitiesAndSamePageReceipts() {
        val type=ChatService::class.java.declaredClasses.first { it.simpleName=="RoundTableSeatTurn" }
        fun processRow(m:UIMessage):UIMessage {
            val row=type.getDeclaredConstructor().apply { isAccessible=true }.newInstance()
            val method=type.declaredMethods.first { it.name=="currentOnly" }.apply { isAccessible=true }
            val out=method.invoke(row,m) as UIMessage
            assertEquals(out.id,(method.invoke(row,m.copy(parts=emptyList())) as UIMessage).id)
            return out
        }
        val page=receipt(17,5)
        val one=processRow(page);val two=processRow(page)
        assertNotEquals(one.id,two.id);assertEquals(page.billingRequests,two.billingRequests)
    }

    @Test fun longTailReplayWithAndWithoutNewTextIsRemovedFromTheNextAttempt() {
        val tail="second chapter:"+"x".repeat(5100)
        for (extra in listOf("", "new line")) {
            val a=RoundTableProgress();a.remember(UIMessage.assistant("first chapter:"+tail))
            val b=a.resume();b.remember(UIMessage.assistant(tail+extra))
            assertEquals("first chapter:"+tail+extra, b.resume().priorParts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text})
        }
    }

    @Test fun hiddenCodexChunksAreAvailableBeforeCancellationWithoutPublishingOrRetrying()=runBlocking {
        val hold=java.util.concurrent.CountDownLatch(1)
        Wire(listOf(text,text),brokenFirst=true,hold=hold).use { wire ->
            val root=listOf(UIMessage.user("task"));val seat=RoundTableProgress();var visible=0
            val job=launch { wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,
                assistant.copy(streamOutput=false),root,tools,listOf(seat),emptyList()).collect { visible++ } }
            try {
                withTimeoutOrNull(3200) { while (seat.body()!="demo") delay(5) }
                val next=seat.resume()
                job.cancelAndJoin()
                assertEquals("demo",next.body());assertEquals(0,visible);assertEquals(1,wire.requests.size)
                wire.loop.roundTableText(Settings(providers=listOf(channel)),model,chat,assistant.copy(streamOutput=false),
                    root+next.continuationMessages,tools,listOf(next),emptyList()).toList()
                val body=wire.input(1).toString();assertEquals(1,Regex("demo").findAll(body).count())
            } finally { hold.countDown();job.cancelAndJoin() }
        }
    }

    @Test fun sharedHeadingDoesNotHideALongerVerbatimTail() {
        val title="HEADER:".repeat(12)
        for (length in listOf(240,5100)) for (extra in listOf("","new evidence")) {
            val tail=title+"X".repeat(length)
            val original=title+"other"+tail
            val replay=tail+extra
            val a=RoundTableProgress();a.remember(UIMessage.assistant(original))
            val b=a.resume();b.remember(UIMessage.assistant(replay))
            val body=tableResumeText(original,replay,{ x,y -> me.rerere.rikkahub.data.ai.stripResumeDuplication(x,y) })
            assertEquals(extra,body)
            assertEquals(original+extra,b.resume().priorParts.filterIsInstance<UIMessagePart.Text>().joinToString(""){it.text})
        }
    }
    @Test fun afterTwoDisconnectsThePrefixForDisplayMatchesExactlyWhatTheRequestContains() {
        val tail="second:"+"z".repeat(5100)
        val a=RoundTableProgress();a.remember(UIMessage.assistant("first:"+tail))
        val b=a.resume();b.remember(UIMessage.assistant(tail+"new"))
        assertEquals("first:"+tail+"\nnew",b.body())
        val c=b.resume();assertEquals(c.body(),b.body()); c.remember(UIMessage.assistant(tail+"\nnew"))
        assertEquals(b.body(),c.body());assertEquals(c.body(),c.resume().body())
    }
}
