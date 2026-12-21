package me.rerere.rikkahub.service

import kotlinx.coroutines.*
import java.io.IOException
import kotlin.time.Duration
import me.rerere.ai.agent.RetryPolicy
import me.rerere.rikkahub.data.ai.stepHistory
import me.rerere.rikkahub.data.ai.runCompressionAttempts
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.pages.chat.compactLabel
import me.rerere.rikkahub.ui.pages.chat.positionRows
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ClassicBoundaryTest {
    private fun user(text: String) = UIMessage.user(text).toMessageNode()
    private fun reply(text: String) = UIMessage.assistant(text).toMessageNode()
    private fun history(vararg nodes: MessageNode) = Conversation(assistantId = Uuid.random(), messageNodes = nodes.toList())
    private val basic = history(user("before"), reply("done"), user("must keep"), reply("kept"))
    private fun Conversation.changed(at: Int, change: (MessageNode) -> MessageNode) = copy(
        messageNodes = messageNodes.mapIndexed { i, n -> if (i == at) change(n) else n },
    )
    private fun Conversation.at(index: Int) = ClassicTimeline(this).pick(messageNodes[index].id)
    private fun Conversation.withTail(text: String) = copy(messageNodes = messageNodes + user(text))
    private class Store : ConversationStore {
        val saved = mutableListOf<Conversation>()
        override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }
        override suspend fun write(previous: Conversation?, current: Conversation) { saved.add(current) }
    }
    private fun session(c: Conversation, block: suspend (ConversationSession, Store) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val store = Store()
        val s = ConversationSession(c.id, c, scope, store, {})
        try {
            s.initialize(load = { c })
            block(s, store)
        } finally { scope.cancel() }
    }
    private suspend fun changed(block: suspend () -> Unit) {
        try { block(); fail("stale request was accepted") }
        catch (e: ClassicCompressionException) { assertEquals(ClassicCompressionIssue.CONVERSATION_CHANGED, e.issue) }
    }
    @Test fun lateArrivalBeforeJobNeverCompressesTheSelectedQuestion() = session(basic.withTail("later")) { s, store ->
        s.compressClassicHistory(boundary = checkNotNull(basic.at(3))) { _, sent ->
            assertEquals(listOf("before", "done"), sent.map { it.toText() }); "summary"
        }
        assertEquals(listOf("summary", "must keep", "kept", "later"), store.saved.single().currentMessages.limitContext(0).map { it.toText() })
    }
    @Test fun editBeforeJobNeverSendsAnyHistory() = session(basic.changed(2) { it.copy(messages = listOf(UIMessage.user("new"))) }) { s, store ->
        changed { s.compressClassicHistory(boundary = checkNotNull(basic.at(2))) { _, _ -> error("must not send") } }
        assertTrue(store.saved.isEmpty())
    }
    @Test fun branchChangeWhileWaitingNeverInstallsWrongCheckpoint() = session(basic) { s, store ->
        changed {
            s.compressClassicHistory(boundary = checkNotNull(basic.at(3))) { _, _ ->
                s.update { c -> c.changed(3) { it.copy(messages = it.messages + UIMessage.assistant("alt"), selectIndex = 1) } }
                "must not commit"
            }
        }
        assertTrue(store.saved.isEmpty()); assertEquals("alt", s.state.value.currentMessages.last().toText())
    }
    @Test fun lateArrivalDuringGenerationRemainsAfterTheSelection() = session(basic) { s, store ->
        s.compressClassicHistory(boundary = checkNotNull(basic.at(2))) { _, _ ->
            s.update { it.withTail("new") }; "summary"
        }
        val saved = store.saved.single()
        assertTrue(saved.currentMessages[2].isContextCheckpoint)
        assertEquals(basic.messageNodes.takeLast(2), saved.messageNodes.subList(3,5))
        assertEquals("new", saved.currentMessages.last().toText())
    }
    @Test fun countPreviewAndExecutionUseExactInternalNodesEvenWithNewMessages() = session(basic.withTail("new")) { s, store ->
        val b = ClassicBoundary.count(basic, 1)
        assertEquals(3, b.end); assertEquals(1, b.keep); assertFalse(b.byPosition)
        s.compressClassicHistory(keepRecentMessages = 1, boundary = b) { _, sent ->
            assertEquals(listOf("before", "done", "must keep"), sent.map { it.toText() }); "checkpoint"
        }
        assertEquals(listOf("checkpoint", "kept", "new"), store.saved.single().currentMessages.limitContext(0).map { it.toText() })
    }
    @Test fun countZeroDoesNotEatTheNextQuestion() = session(basic.withTail("new")) { s, store ->
        s.compressClassicHistory(boundary = ClassicBoundary.count(basic, 0)) { _, sent -> assertEquals(4, sent.size); "done" }
        assertEquals(listOf("done", "new"), store.saved.single().currentMessages.limitContext(0).map { it.toText() })
    }
    @Test fun repeatedPromptsUseNodeIdentityNotText() {
        val source = history(user("same"), reply("ok"), user("same"), reply("ok"), user("same"), reply("ok"))
        assertEquals(2, source.at(3)!!.end); assertEquals(4, source.at(5)!!.end)
        assertNull(ClassicTimeline(source).pick(Uuid.random()))
    }
    @Test fun noChoiceBeforeFirstOrAtOldCheckpoint() {
        val c = history(user("old"), UIMessage.user("summary").copy(isContextCheckpoint = true).toMessageNode(), user("first"), reply("done"), user("last"))
        for (i in 0..3) assertNull(c.at(i))
        assertEquals(4, c.at(4)!!.end); assertEquals(1, c.at(4)!!.compressedRounds); assertEquals(1, c.at(4)!!.keptRounds)
        assertFalse(ClassicBoundary.count(c, 3).canCompress); assertTrue(ClassicBoundary.count(c, 2).canCompress)
    }
    @Test fun smartCardsAreNotQuestionsAndOriginalMessagesRemain() {
        for (summary in listOf(UIMessage.user("real").copy(isSmartCompressionSummary = true), UIMessage.user(CodexCompaction.withSummaryPrefix("legacy")))) {
            val c = history(user("preserved"), summary.toMessageNode(), user("first"), reply("answer"), user("last"))
            assertNull(c.at(1)); assertNull(c.at(0)); assertEquals(1, c.at(4)!!.compressedRounds)
            assertEquals(5, c.currentMessages.limitContext(0).size)
        }
    }
    @Test fun selectionGroupsToolContinuationsAndSyntheticMessages() {
        val tool = UIMessagePart.Tool(toolCallId = "call", toolName = "lookup", input = "{}", output = listOf(UIMessagePart.Text("ok")))
        val c = history(user("earlier"), reply("older"), user("keep"), UIMessage.assistant("").copy(parts = listOf(tool)).toMessageNode(),
            UIMessage.user("internal").copy(isSynthetic = true).toMessageNode(), reply("end"), user("later"))
        assertEquals(listOf(0,2,6), ClassicTimeline(c).starts)
        for (index in 2..5) { val b = c.at(index)!!; assertEquals(2,b.end); assertEquals(5,b.keep); assertEquals(2,b.keptRounds) }
    }
    @Test fun emptyOrNoEarlierRoundCannotStartCompression() {
        assertTrue(ClassicTimeline(history()).starts.isEmpty()); assertNull(basic.at(0)); assertNull(basic.at(1))
        assertFalse(ClassicBoundary.count(basic, Int.MAX_VALUE).canCompress)
        assertFalse(ClassicBoundary.count(history(),0).canCompress)
    }
    @Test fun greetingAndConsecutiveQuestionsHaveClearPositions() {
        val c = history(reply("welcome"),user("first"), user("second"), reply("ok"))
        assertEquals(1, c.at(1)!!.end); assertEquals(2, c.at(3)!!.end)
    }
    @Test fun laterCheckpointOrDifferentThreadCannotReuseSelection() {
        val b = basic.at(2)!!
        assertFalse(b.matches(basic.copy(id = Uuid.random())))
        assertFalse(b.matches(basic.copy(messageNodes = basic.messageNodes + UIMessage.user("cp").copy(isContextCheckpoint = true).toMessageNode())))
        assertFalse(b.matches(basic.copy(messageNodes = basic.messageNodes.dropLast(1))))
        assertFalse(b.matches(basic.changed(1) { it.copy(id = Uuid.random()) }))
        assertTrue(b.matches(basic.changed(1) { it.copy(isFavorite = true) }))
    }
    @Test fun originalUserTextSurvivesAcrossCheckpoints() {
        val c = history(user("original"), reply("old"), UIMessage.user("checkpoint").copy(isContextCheckpoint = true).toMessageNode(),
            user("more"),reply("answer"),user("future"))
        session(c) { s, store ->
            s.compressClassicHistory(protectUserMessages = true, boundary = checkNotNull(c.at(5))) { _, _ -> "summary" }
            val cp = store.saved.single().currentMessages[5].toText()
            assertTrue(cp.contains("1. original")); assertTrue(cp.contains("2. more")); assertFalse(cp.contains("future"))
        }
    }
    @Test fun authenticatedContentChangesWithSameMessageIdAreNotAccepted() {
        val b = basic.at(3)!!
        val edited = basic.changed(2) { it.copy(messages = listOf(it.currentMessage.copy(parts = listOf(UIMessagePart.Text("edited"))))) }
        assertFalse(b.matches(edited))
    }
    @Test fun longHistoryBeyondFourDigitsCanUsePosition() {
        val c = history(*Array(12004) { i -> if (i % 2 == 0) user("topic $i") else reply("answer") })
        val b = c.at(3)!!; assertEquals(12002,b.keep); assertEquals(6001,b.keptRounds)
        assertEquals(6001,c.at(12003)!!.compressedRounds)
    }
    @Test fun searchRetainsRealIndicesAndMatchesTheMiddleReply() {
        val c = history(user("old"), UIMessage.user("cp").copy(isContextCheckpoint = true).toMessageNode(),
            user("a"), reply("ans"), user("next"), reply("x".repeat(20000) + "Needle"), reply("last"), user("after"))
        val t = ClassicTimeline(c)
        val rows = positionRows(t)
        assertEquals(listOf(2, 4, 7), rows.map { it.firstIndex })
        val hit = rows.single { it.matches("needle") }
        assertEquals(6, hit.lastIndex)
        val selected = t.pick(hit.id)!!
        assertEquals(4, selected.end); assertEquals(1,selected.compressedRounds); assertEquals(2,selected.keptRounds)
        assertEquals("你：next", selected.source.currentMessages[selected.end].compactLabel())
    }
    @Test fun imagesWithoutTextStillHaveAPreviewWithoutPaths() {
        val picture = UIMessage.user("").copy(parts=listOf(UIMessagePart.Image(url="file:///never-print.png")))
        assertEquals("你：[图片]",picture.compactLabel())
    }
    @Test fun checkpointRemovalReturnsExactlyTheOriginalContext() = session(basic) { s, store ->
        s.compressClassicHistory(boundary = checkNotNull(basic.at(2))) { _, _ -> "new" }
        val saved = store.saved.single()
        val one = saved.messageNodes.single { it.currentMessage.isContextCheckpoint }
        val restored = saved.copy(messageNodes = saved.messageNodes.filterNot { it.id == one.id })
        assertEquals(basic.messageNodes, restored.messageNodes)
        assertEquals(basic.currentMessages, restored.currentMessages.limitContext(0))
    }
    @Test fun textPreviewMatchesTheSubmittedCountEvenInTheMiddleOfAnAnswer() {
        val p = ClassicBoundary.count(basic,1)
        assertEquals("你：must keep",basic.currentMessages[p.end - 1].compactLabel())
        assertEquals("AI：kept",basic.currentMessages[p.end].compactLabel())
    }
    @Test fun windowAppliesToRegularChatButNotToExplicitTurns() {
        val four = basic.currentMessages
        assertEquals(listOf("kept"), four.stepHistory(2, false).map { it.toText() })
        assertEquals(listOf("before", "done", "must keep", "kept"), four.stepHistory(2, true).map { it.toText() })
    }
    @Test fun exactRangeStillRespectsThePreviousCheckpointAndTheToolChain() = runBlocking {
        val tool = UIMessagePart.Tool(toolCallId="one", toolName="search", input="{}", output=listOf(UIMessagePart.Text("result")))
        val messages = listOf(UIMessage.user("old"), UIMessage.user("summary").copy(isContextCheckpoint=true),
            UIMessage.user("question"), UIMessage.assistant("").copy(parts=listOf(tool)), UIMessage.assistant("answer"))
        var seen = emptyList<UIMessage>()
        val step = messages.stepHistory(1, true)
        runCompressionAttempts(RetryPolicy.NETWORK, null, {}) { seen = step }
        assertEquals(4, seen.size); assertEquals(messages.drop(1), seen); assertEquals(tool, seen[2].getTools().single())
    }
    @Test fun editDuringPreparationIssuesNoProviderRequest() = runBlocking {
        val cut = basic.at(2)!!; var calls=0
        val latest = basic.changed(0) { user("other") }
        changed { runCompressionAttempts(RetryPolicy.NETWORK, { cut.checkedEnd(latest) }, {}) { calls++; Unit } }
        assertEquals(0,calls)
    }
    @Test fun retryAfterSwitchingSelectedAnswerDoesNotSendStaleHistory() = runBlocking {
        var c = basic; val cut = basic.at(3)!!; var calls = 0
        changed {
            runCompressionAttempts(RetryPolicy(1, Duration.ZERO), { cut.checkedEnd(c) }, {
                c = basic.changed(3) { it.copy(messages=it.messages + UIMessage.assistant("alternative"), selectIndex=1) }
            }) { if (++calls == 1) throw IOException("first attempt"); Unit }
        }
        assertEquals(1, calls)
    }
    @Test fun retryWithOnlyNewTailStillWorks() = runBlocking {
        var c = basic; val cut = basic.at(3)!!; var calls = 0
        val final = runCompressionAttempts(RetryPolicy(1,Duration.ZERO), { cut.checkedEnd(c) }, { c = c.withTail("new") }) {
            if (++calls == 1) throw IOException("first attempt")
            c.currentMessages.take(cut.end).stepHistory(1, true).map { it.toText() }
        }
        assertEquals(2, calls); assertEquals(listOf("before","done"),final)
    }
    @Test fun translationBeforeAndAfterTheBoundaryDoesNotWasteTheSummary() = session(basic) { s, store ->
        s.compressClassicHistory(boundary=checkNotNull(basic.at(3))) { _, _ ->
            s.update { c -> c.copy(messageNodes=c.messageNodes.map { it.copy(messages=listOf(it.currentMessage.copy(translation="display"))) }) }; "summary"
        }
        val saved = store.saved.single();assertTrue(saved.currentMessages[2].isContextCheckpoint)
        assertEquals(4,saved.currentMessages.count { it.translation=="display" })
    }
    @Test fun bothSmartSummaryFormsIncludePreservedHistoryAndRespectProtection() {
        for (smart in listOf(UIMessage.user("smart").copy(isSmartCompressionSummary=true),UIMessage.user(CodexCompaction.withSummaryPrefix("old")))) {
            for (protect in listOf(true,false)) {
                val c = history(user("preserved"),smart.toMessageNode(),user("new"),reply("answer"),user("keep"))
                val cut=c.at(4)!!; assertEquals(1,cut.earlierActive)
                session(c) { s, store ->
                    s.compressClassicHistory(protectUserMessages=protect,boundary=cut) { _, input ->
                        assertEquals(c.currentMessages.take(4),input.stepHistory(2,true)); "latest"
                    }
                    val kept = store.saved.single().currentMessages.limitContext(0)
                    assertEquals(2,kept.size);assertEquals("keep",kept.last().toText())
                    assertEquals(protect,kept.first().toText().contains("preserved"))
                    assertEquals(protect,kept.first().toText().contains("new"))
                }
            }
        }
    }
    @Test fun narrowSearchShowsTheFirstHitWithoutCopyingTheFullReply() {
        val needle = "唯一标记"
        val label = me.rerere.rikkahub.ui.pages.chat.positionSnippet("长".repeat(4200) + needle + "尾".repeat(25000),4200)
        assertTrue(label.indexOf(needle) in 0..4); assertTrue(label.length < 310)
    }
    @Test fun actualRequestFactoryForwardsTheWholeSelectedPrefixWithoutChangingTheAssistant() = runBlocking {
        val model = me.rerere.ai.provider.Model(modelId = "fixture")
        val provider = me.rerere.ai.provider.ProviderSetting.OpenAI(id = Uuid.random(), models = listOf(model))
        val turn = me.rerere.rikkahub.data.ai.ChatTurnContext(
            me.rerere.rikkahub.data.datastore.Settings(providers=listOf(provider)),
            me.rerere.rikkahub.data.model.Assistant(contextMessageLimit=2,systemPrompt=""),
            model,provider,basic.id,null,null,emptyList(),emptyList(),
        )
        // Same Android-free fixture as ClassicCompressionRequestParamsTest. Use the real assembler.
        val type = me.rerere.rikkahub.data.ai.ChatRequestFactory::class.java
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible=true }.get(null) as sun.misc.Unsafe
        val factory = type.cast(unsafe.allocateInstance(type))!!
        type.getDeclaredField("context").apply { isAccessible=true }.set(factory,android.content.ContextWrapper(null))
        type.getDeclaredField("inputTransformers").apply { isAccessible=true }.set(factory, emptyList<Any>())
        val c = basic.withTail("stay")
        val step = factory.compressionStep(turn,c.currentMessages.take(c.at(4)!!.end),true)
        assertEquals(basic.currentMessages,step.messages.filterNot { it.isSynthetic })
        val normal = factory.compressionStep(turn,basic.currentMessages,false)
        assertEquals(listOf("kept"),normal.messages.filterNot { it.isSynthetic }.map { it.toText() })
        assertEquals(normal.params,step.params); assertEquals(2,turn.assistant.contextMessageLimit)
    }
    @Test fun filteredRowHasShortSnippetsEvenIfOnlyTheQuestionMatches() {
        val c=history(user("earlier"),user("a".repeat(3000)+"FIND"),reply("x".repeat(80000)))
        val original = positionRows(ClassicTimeline(c)).last()
        val compact = original.searchHit("find")!!
        assertTrue(compact.userText.contains("FIND"));assertTrue(compact.replyText.length <= 300)
        assertEquals(80000, original.replyText.length);assertEquals(original.id,compact.id)
        assertNull(original.searchHit("not here"))
    }
    @Test fun filteredReplyHitRetainsPositionAndEarlierQuestionsDoNotChangeRank() {
        val c=history(user("a"),user("问".repeat(1000)),reply("答".repeat(2300)+"查找"),user("b"))
        val timeline=ClassicTimeline(c)
        val hit=positionRows(timeline).mapNotNull { it.searchHit("查找") }.single()
        assertTrue(hit.userText.length <= 300);assertTrue(hit.replyText.indexOf("查找") in 0..4)
        assertEquals(1,timeline.pick(hit.id)!!.compressedRounds)
    }
}
