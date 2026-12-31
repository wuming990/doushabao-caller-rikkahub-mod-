package me.rerere.rikkahub.service

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ReplyCompressionTest {
    private val end = LocalDateTime.parse("2026-12-01T10:00:00")
    private val query = UIMessage.user("最早的决定：保留文档")
    private val other = UIMessage.user("现在回答")
    private val ask = UIMessagePart.Tool("q", "ask_user", "选项A：不要上传", listOf(UIMessagePart.Text("duplicate")), ToolApprovalState.Answered("A".repeat(4300)))
    private fun raw(n: Int = 8000) = UIMessage.assistant("x").copy(
        parts = listOf(UIMessagePart.Text("开头"), UIMessagePart.Reasoning("process"),
            UIMessagePart.Tool("s", "search_web", "xyz".repeat(n), listOf(UIMessagePart.Text("secret".repeat(n)),UIMessagePart.Image("file:///internal"))),
            ask, UIMessagePart.Notice("工作完成", "notice"), UIMessagePart.Text("最后的代码"), UIMessagePart.Image("file:///final")),
        usage = TokenUsage(90000,300), cumulativeUsage = TokenUsage(200000,900), finishedAt = end, finishReason = "stop",
    )
    private fun chat(vararg msgs: UIMessage) = Conversation(assistantId=Uuid.random(), messageNodes=msgs.map { it.toMessageNode() })
    private val raw = raw()
    private val local = raw.copy(replyBrief = raw.createBrief())
    private val ctx = chat(query, local, other)

    @Test fun onlySelectedReplyChangesOnWireNotInStorage() {
        val source = ctx.currentMessages
        val sent = source.replyRequestView(keepWorkingTail=true)
        assertSame(query, sent.first());assertSame(other, sent.last())
        val compact = sent[1]
        assertTrue(compact.getTools().isEmpty());assertSame(raw.parts, source[1].parts)
        assertTrue(source[1].getTools().all { it.isExecuted });assertTrue(compact.parts.none { it is UIMessagePart.Reasoning })
        assertEquals(listOf("file:///final"),compact.parts.filterIsInstance<UIMessagePart.Image>().map { it.url })
        assertEquals(raw.cumulativeUsage, local.cumulativeUsage);assertEquals(raw.usage,local.usage)
        val wire = JsonInstant.encodeToString(sent)
        assertFalse(wire.contains("secret"));assertFalse(wire.contains("xyzxyz"));assertFalse(wire.contains("internal"))
    }
    @Test fun oldConversationAndUnselectedBranchAreReallyUnchanged() {
        val messages=listOf(query,raw,other)
        assertSame(messages,messages.replyRequestView());assertSame(raw,raw.forRequest())
        assertEquals(raw, JsonInstant.decodeFromString<UIMessage>(JsonInstant.encodeToString(raw)))
    }
    @Test fun fullQuestionAndOverThreeThousandAnswerStayExactlyOnce() {
        val text=local.forRequest().toText()
        assertTrue(text.contains(ask.input));assertTrue(text.contains("A".repeat(4300)))
        assertEquals(1,text.split("A".repeat(4300)).size-1);assertFalse(text.contains("duplicate"))
        assertTrue(text.indexOf("开头") < text.indexOf(ask.input) && text.indexOf(ask.input) < text.indexOf("最后的代码"))
    }
    @Test fun noticeSplitSendsOneSummaryAndKeepsNoticeInPlace() {
        val m=raw.copy(replyBrief=raw.createBrief(note="one-note"))
        val sent=listOf(m).replyRequestView().expandNotices()
        assertEquals(listOf(MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT),sent.map{it.role})
        assertEquals("notice",sent[1].toText());assertEquals(1,sent.sumOf { it.toText().split("one-note").size-1 })
    }
    @Test fun includingBodyDoesNotDeleteQAPairOrAttachment() {
        val msg=raw.copy(replyBrief=raw.createBrief("核心结论",replaceBody=true)).forRequest()
        assertFalse(msg.toText().contains("开头"));assertTrue(msg.toText().contains("核心结论"));assertTrue(msg.toText().contains(ask.input))
        assertTrue(msg.parts.contains(UIMessagePart.Image("file:///final")))
    }
    @Test fun staleSummaryDoesNotReplaceAnEditOrRegen() {
        val edited=local.copy(parts=listOf(UIMessagePart.Text("edited")))
        assertFalse(edited.isBriefActive());assertEquals("edited",edited.forRequest().toText())
        assertFalse(local.copy(id=Uuid.random()).isBriefActive())
    }
    @Test fun originalPartObjectsSurviveBackupAndRestore() {
        val restored=JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(ctx))
        val msg=restored.currentMessages[1];assertTrue(msg.isBriefActive());assertEquals(raw.parts,msg.parts)
        assertEquals(local.forRequest().parts,msg.forRequest().parts)
        val full=msg.copy(replyBrief=msg.createBrief(enabled=false));assertEquals(raw.parts,full.forRequest().parts)
    }
    @Test fun streamingToolOrPendingUserIsNeverReduced() {
        for (m in listOf(raw.copy(finishedAt=null), raw.copy(parts=listOf(ask.copy(output=emptyList(),approvalState=ToolApprovalState.Pending()))),raw.copy(parts=listOf(ask.copy(output=emptyList()))),raw.copy(finishReason="length"),raw.copy(fromGroupChat=true),raw.copy(fromRoundTable=true),query)) assertFalse(m.canBrief())
        assertSame(local,listOf(query,local).replyRequestView(keepWorkingTail=true).last())
    }
    @Test fun disabledAutomaticPolicyDoesNotChangeAByte() {
        val c=chat(query,raw,other);assertSame(c,c.planReplyTrims(1000,enabled=false))
    }
    @Test fun automaticChoosesLargestFirstThenStops() {
        val small=raw(400);val c=chat(query,small,other,raw)
        val result=c.planReplyTrims(8000,enabled=true)
        assertTrue(result.currentMessages.last().isBriefActive());assertSame(small,result.currentMessages[1]);assertSame(query,result.currentMessages.first())
        assertEquals(4,result.messageNodes.size);assertFalse(result.currentMessages.any{it.isContextCheckpoint})
        assertTrue(result.effectiveReplyTokens()<8000)
    }
    @Test fun autoLeavesWorkingReplyAndRestoredReplyAlone() {
        val restored=raw.copy(replyBrief=raw.createBrief(enabled=false));val working=raw(6000)
        val c=chat(query,restored,other,working);assertSame(c,c.planReplyTrims(1000,true,working.id))
    }
    @Test fun autoSkipsPreCheckpointAndReasoningOnly() {
        val body=raw.copy(parts=listOf(UIMessagePart.Reasoning("Reason".repeat(2000)),UIMessagePart.Text("ok")))
        val c=chat(query,raw,other.copy(isContextCheckpoint=true),body);assertSame(c,c.planReplyTrims(1000,true))
    }
    @Test fun autoCanReduceSeveralButDoNotRepeat() {
        val c=chat(query,raw,other,raw(5000));val a=c.planReplyTrims(80,true)
        assertEquals(2,a.currentMessages.count{it.isBriefActive()});assertSame(a,a.planReplyTrims(80,true))
        assertTrue(a.effectiveReplyTokens()>80)
    }
    @Test fun olderReceiptBecomesStaleAndNewReceiptIsUsable() {
        val c=chat(query,local,other,raw(1));assertNull(reportedConversationTokens(c))
        val reply=raw(2).copy(briefReceiptKey=c.currentMessages.briefContextKey())
        assertEquals(90300L, reportedConversationTokens(chat(query,local,other,reply)));assertNull(reportedConversationTokens(chat(query,raw,other,reply)))
    }
    @Test fun rawToolAndInputAreCountedButReplacedContentsAreNot() {
        assertTrue(raw.replyEstimate().total > 17_000);assertTrue(local.forRequest().replyEstimate().total < 4000)
        assertTrue(raw.replyEstimate().mediaUnknown);assertTrue(raw.replyEstimate().tools>15000)
    }
    @Test fun revisionsAreBoundToSelectedAnswerAndFork() {
        val sibling=raw(90);val n=MessageNode(messages=listOf(sibling,raw),selectIndex=1)
        val c=ctx.copy(messageNodes=listOf(n));val updated=c.replaceReplyBrief(n.id,raw,local.replyBrief!!)!!
        assertSame(sibling,updated.messageNodes.first().messages.first());assertEquals(raw.parts,updated.currentMessages.first().parts)
        assertFalse(c.currentMessages.single().isBriefActive());assertTrue(updated.currentMessages.single().isBriefActive())
        assertNull(updated.replaceReplyBrief(n.id,raw,raw.createBrief()))
        assertNull(c.copy(messageNodes=listOf(n.copy(selectIndex=0))).replaceReplyBrief(n.id,raw,raw.createBrief()))
        val fork=updated.copy(id=Uuid.random(),messageNodes=listOf(updated.messageNodes.single().copy(id=Uuid.random())))
        assertTrue(fork.currentMessages.single().isBriefActive())
        assertFalse(fork.replaceReplyBrief(fork.messageNodes.single().id,local,local.createBrief(enabled=false))!!.currentMessages.single().isBriefActive())
        assertTrue(updated.currentMessages.single().isBriefActive())
    }
    @Test fun onlyExplicitConfirmedStateIsRecorded() {
        val op=UIMessagePart.Tool("op","spawn_agent","{}",listOf(UIMessagePart.Text("""{"thread_id":"aabb-1122","status":"QUEUED"}""")))
        val m=raw.copy(parts=listOf(op));val note=m.copy(replyBrief=m.createBrief()).forRequest().toText()
        assertTrue(note.contains("aabb-1122"));assertTrue(note.contains("QUEUED"));assertFalse(note.contains("成功"))
    }
    @Test fun noToolNetworkReplayOrEmptyAssistantWhenOnlyToolsExisted() {
        val m=raw.copy(parts=raw.parts.filterIsInstance<UIMessagePart.Tool>().take(1));val result=m.copy(replyBrief=m.createBrief()).forRequest()
        assertTrue(result.isValidToUpload());assertTrue(result.getTools().isEmpty());assertTrue(result.toText().isNotBlank())
    }
    private suspend fun withSession(test: suspend (ConversationSession,Store) -> Unit) {
        val store=Store(ctx)
        val session=ConversationSession(ctx.id,ctx,kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),store,{})
        session.initialize(load={ ctx });test(session,store)
    }
    private class Store(var data:Conversation):ConversationStore {
        var hook: () -> Unit = {}
        override suspend fun prepareWrite(): (Conversation)->Conversation = {it}
        override suspend fun write(previous:Conversation?,current:Conversation) { hook();data=current }
    }
    @Test fun failedSaveRollsBackOnlyTheBriefEvenIfAnotherMessageArrives() = kotlinx.coroutines.runBlocking {
        withSession { session,store ->
            val n=ctx.messageNodes[1]
            val update=ctx.replaceReplyBrief(n.id,local,local.createBrief(enabled=false))!!
            store.hook={ session.update { it.copy(messageNodes=it.messageNodes+UIMessage.user("new").toMessageNode()) };error("disk") }
            assertTrue(runCatching{session.commitBriefChanges(ctx,update,null)}.isFailure)
            assertEquals("new",session.state.value.currentMessages.last().toText());assertEquals(local,session.state.value.currentMessages[1])
        }
    }
    @Test fun bothOverallSummariesSeeTheSameBriefWithoutWritingItBack() = kotlinx.coroutines.runBlocking {
        withSession {session,store ->
            val smart=smartCompressionHistory(ctx)
            assertTrue(smart[1].getTools().isEmpty());assertTrue(smart[1].toText().contains(ask.input))
            session.compressClassicHistory { _, sent -> assertEquals(smart,sent); "整体摘要" }
            assertEquals(local,store.data.currentMessages[1]);assertTrue(store.data.currentMessages.last().isContextCheckpoint)
            assertFalse(store.data.containsBriefSource(ctx.messageNodes[1]))
        }
    }
    @Test fun recoveryDoesNotChangeOtherNodesOrTheirReceipts() = kotlinx.coroutines.runBlocking {
        withSession {session,store ->
            val updated=ctx.replaceReplyBrief(ctx.messageNodes[1].id,local,local.createBrief(enabled=false))!!
            assertTrue(session.commitBriefChanges(ctx,updated,null));assertFalse(session.commitBriefChanges(ctx,updated,null))
            assertEquals(raw.parts,store.data.currentMessages[1].parts);assertEquals(local.usage,store.data.currentMessages[1].usage)
            assertSame(other,store.data.currentMessages.last());assertEquals(raw.parts,store.data.currentMessages[1].forRequest().parts)
        }
    }
    @Test fun changedReplyInvalidatesBothAutoThresholdAndVisibleCount() {
        val m=raw(100).copy(usage=TokenUsage(98000,500));val c=chat(query,local,other,m)
        assertNull(reportedConversationTokens(c));assertEquals(c.effectiveReplyTokens(),estimateConversationTokensOf(c))
        assertEquals(c.effectiveReplyTokens(),c.endThresholdTokens()!!.toLong())
        val fresh=m.copy(briefReceiptKey=c.currentMessages.briefContextKey(), lastUsage=TokenUsage(1800,50))
        val renewed=chat(query,local,other,fresh)
        assertEquals(1850L,reportedConversationTokens(renewed));assertEquals(1850,renewed.endThresholdTokens())
    }
    @Test fun automaticMustNotDropUnknownOverheadFromServerReceipt() {
        val c=chat(query, raw, other,raw(3000))
        val projected=c.planReplyTrims(95000,true,currentTokens=130000)
        assertEquals(2,projected.currentMessages.count { it.isBriefActive() })
    }
    @Test fun noticeOnlyOrUnfinishedLastToolBatchIsNotAnAnswer() {
        assertFalse(raw.copy(finishReason="tool_calls").canBrief())
        assertFalse(raw.copy(finishReason="tool_use").canBrief())
        assertFalse(raw.copy(parts=listOf(UIMessagePart.Notice("job","done"))).canBrief())
    }
    @Test fun answeredToolPreservesRefusalAndLegitimateUserFormatting() {
        val denied=ask.copy(approvalState=ToolApprovalState.Denied("不同意\n不许上传"))
        val m=raw.copy(parts=listOf(denied));assertTrue(m.copy(replyBrief=m.createBrief()).forRequest().toText().contains("不同意\n不许上传"))
    }
    @Test fun staleReceiptsDoNotReviveWhenSwitchingToAnUnmarkedVersion() {
        val later=raw(1).copy(briefReceiptKey=ctx.currentMessages.briefContextKey())
        assertNull(reportedConversationTokens(chat(query,raw,other,later)))
    }
    @Test fun actualWindowExcludesOldLongToolRowsAndDetachedGroupTools() {
        val group=raw(40000).copy(fromGroupChat=true)
        val c=chat(query,raw(14000),other,group,UIMessage.user("next"),raw)
        // Six bubbles expand into twelve segments. Limit 4 starts at 10: only notice + final text.
        val narrow=BriefWindow(limit=4,cleanGroup=true,cleanRound=true)
        val narrowSent=c.currentMessages.expandNotices().limitContext(4)
        assertEquals(listOf("notice","最后的代码"),narrowSent.map { it.toText().trim() })
        assertTrue(c.effectiveReplyTokens(narrow)<100)
        assertSame(c,c.planReplyTrims(8000,true,window=narrow))
        val window=BriefWindow(limit=8,cleanGroup=true,cleanRound=true)
        assertTrue(c.effectiveReplyTokens(window)>17000)
        assertTrue(c.effectiveReplyTokens(window)<30000)
        val result=c.planReplyTrims(8000,true,window=window)
        assertTrue(result.currentMessages.last().isBriefActive())
        assertNull(result.currentMessages[1].replyBrief);assertNull(result.currentMessages[3].replyBrief)
        assertTrue(result.effectiveReplyTokens(window)<8000)
        val inWindow=chat(query,group,other,raw)
        val filtered=BriefWindow(cleanGroup=true,cleanRound=true)
        assertTrue(inWindow.effectiveReplyTokens(filtered)<30000)
        assertTrue(inWindow.planReplyTrims(8000,true,window=filtered).effectiveReplyTokens(filtered)<8000)
    }
    @Test fun firstSendWithNoServerReportIncludesToolsWhenOptedIn() {
        val c=chat(query,raw.copy(usage=null))
        assertNull(reportedConversationTokens(c));assertTrue(c.beforeReplyTokens(BriefWindow())>17000)
        assertTrue(c.planReplyTrims(12000,true).currentMessages.last().isBriefActive())
    }
    @Test fun refusalIncludesWhichQuestionWasRefused() {
        val denied=ask.copy(approvalState=ToolApprovalState.Denied("不允许"))
        assertTrue(denied.protectedAnswer()!!.contains(ask.input))
        assertTrue(denied.protectedAnswer()!!.contains("不允许"))
    }
    @Test fun metadataArrivingBeforeAndAfterACommitNeverReplacesTheReply() = kotlinx.coroutines.runBlocking {
        withSession {session,store ->
            val next=ctx.replaceReplyBrief(ctx.messageNodes[1].id,local,local.createBrief(enabled=false))!!
            session.updateMetadata({it.copy(title="new title")},{store.data=store.data.copy(title=it.title)})
            assertTrue(session.commitBriefChanges(ctx,next,null))
            session.updateMetadata({it.copy(chatSuggestions=listOf("suggestion"))},{store.data=store.data.copy(chatSuggestions=it.chatSuggestions)})
            assertEquals("new title",store.data.title);assertEquals(listOf("suggestion"),store.data.chatSuggestions)
            assertFalse(store.data.currentMessages[1].isBriefActive());assertEquals(local.parts,store.data.currentMessages[1].parts)
        }
    }
    @Test fun interruptedLocalSendIsHeldExactlyOnceIncludingAttachment() {
        val inbox=ConversationInbox()
        val content=listOf(UIMessagePart.Text("unsent"),UIMessagePart.Document("file:///myfile","myfile"))
        inbox.holdAfterBriefFailure(content)
        assertNull(inbox.takeNext());assertEquals(content,inbox.state.value.messages.single().parts)
        inbox.resume();assertEquals(content,(inbox.takeNext() as InboxTurn.Message).message.parts)
        assertNull(inbox.takeNext())
    }
    @Test fun conflictMustNotSendOrFallBackToPaidCompression() {
        assertEquals(BriefDecision.HOLD,briefDecision(false,true))
        assertEquals(BriefDecision.HOLD,briefDecision(false,false))
        assertEquals(BriefDecision.READY,briefDecision(true,true))
        assertEquals(BriefDecision.OVER,briefDecision(true,false))
    }
    @Test fun oneEstimateIsUsedUntilAllEligibleToolsHaveBeenTried() {
        val c=chat(query,raw,other,raw(8000).copy(usage=TokenUsage(20000,0)))
        val view=BriefWindow();val current=c.beforeReplyTokens(view)
        assertEquals(20000L,current)
        val result=c.planReplyTrims(12000,true,currentTokens=current,window=view)
        assertEquals(2,result.currentMessages.count{it.isBriefActive()})
        assertEquals(BriefDecision.READY,briefDecision(true,result.effectiveReplyTokens(view)<12000))
    }
    @Test fun missingLastReportMustNotReuseEarlySmallReceipt() {
        val old=UIMessage.assistant("ok").copy(usage=TokenUsage(95,5))
        val c=chat(query,old,other,raw.copy(usage=null))
        assertTrue(c.beforeReplyTokens(BriefWindow())>17000)
    }
    @Test fun previousUnmeasuredOverheadExpiresOnNewUsageAndWindowChanges() {
        val first=local.copy(replyBrief=local.replyBrief!!.copy(automatic=true,unmeasuredTokens=50000))
        val fresh=raw(8000).copy(usage=TokenUsage(20000,0),briefReceiptKey=listOf(first).briefContextKey())
        val c=chat(query,first,other,fresh);val window=BriefWindow()
        val result=c.planReplyTrims(12000,true,currentTokens=c.beforeReplyTokens(window),window=window)
        assertTrue(result.effectiveReplyTokens(window)<12000)
        assertTrue(c.effectiveReplyTokens(BriefWindow(limit=2))<1000)
    }
    @Test fun smallWindowCannotUseEarlierUnlimitedReceipt() {
        val c=chat(query,raw(9000),other,raw)
        assertTrue(c.beforeReplyTokens(BriefWindow(limit=2))<1000)
    }
    @Test fun lateTranslationAndClearKeepLatestBriefAndSibling() {
        val translated=ctx.withReplyTranslation(local.id,"late")
        assertEquals(local.replyBrief,translated.currentMessages[1].replyBrief)
        assertEquals("late",translated.currentMessages[1].translation)
        assertEquals(ctx,translated.withReplyTranslation(local.id,null))
        assertSame(query,translated.currentMessages.first())
    }
    @Test fun freshWindowReportIsAcceptedOnlyByItsOwnWindow() {
        val window=BriefWindow(limit=8);val c=chat(query,raw.copy(briefReceiptKey=listOf(query).briefContextKey(window)))
        assertEquals(90300L,c.latestReplyTokens(window));assertNull(c.latestReplyTokens(BriefWindow(limit=12)))
    }
    @Test fun naturalWindowMovementDropsThePreviousTwentyThousandTokenBill() {
        val big=raw.copy(parts=raw.parts.take(3))
        val sent=listOf(query, UIMessage.assistant("a"), other, big, UIMessage.user("next"))
        val w=BriefWindow(limit=4)
        assertTrue(sent.limitContext(4).contains(big))
        val reply=UIMessage.assistant("done").copy(usage=TokenUsage(20000,10),briefReceiptKey=sent.briefContextKey(w))
        val c=chat(*(sent+reply).toTypedArray())
        assertFalse(c.currentMessages.limitContext(4).contains(big))
        assertNull(c.latestReplyTokens(w));assertTrue(c.beforeReplyTokens(w)<12000)
        assertTrue(c.beforeReplyTokens(BriefWindow(limit=2))<12000)
        assertNull(c.latestReplyTokens(BriefWindow()))
    }
    @Test fun toolResultAfterLowReceiptCanTriggerOnlyFreeCleanupOfEarlierReplies() {
        val earlier=raw(3800)
        val latest=raw(3900).copy(finishReason="tool_calls",usage=TokenUsage(8000,0))
        val before=chat(query,earlier,other)
        val w=BriefWindow()
        val check=before.afterToolPressure(latest,w,12000)
        assertTrue(check.local);assertFalse(check.paid)
        val missing=before.afterToolPressure(latest.copy(usage=null),w,12000)
        assertTrue(missing.local);assertFalse(missing.paid)
        val onlyCurrent=chat(query).afterToolPressure(latest.copy(usage=null),w,2000)
        assertFalse(onlyCurrent.local);assertFalse(onlyCurrent.paid)
    }
    @Test fun oldAutomaticMarkCannotAuthorizeAnUnreportedOrIncompleteReply() {
        val auto=raw.copy(replyBrief=raw.createBrief(automatic=true))
        for (tail in listOf(raw(1000).copy(fromGroupChat=true), raw(5000).copy(fromRoundTable=true),raw.copy(finishReason="length"))) {
            assertFalse(chat(query,auto,other,tail.copy(usage=null)).allowReplyFallback(BriefWindow(),1200))
        }
        assertTrue(chat(query,raw).allowReplyFallback(BriefWindow(),12000))
    }
    @Test fun onlyNewToolOutputIsAddedToTheReceiptForLocalPressure() {
        val previous=raw(1450).copy(parts=raw(1450).parts.take(3))
        val batch=UIMessagePart.Tool("n","web","q",listOf(UIMessagePart.Text("x".repeat(20000))))
        val old=batch.copy(toolCallId="old",output=listOf(UIMessagePart.Text("y".repeat(900))))
        val active=raw.copy(parts=listOf(old,batch),finishReason="tool_calls",usage=TokenUsage(8000,0))
        val check=chat(query,previous,other).afterToolPressure(active,BriefWindow(),12000,listOf(batch))
        assertEquals(13000L,check.tokens);assertTrue(check.local);assertFalse(check.paid)
    }
    @Test fun checkpointOrZeroGainCannotCauseAnEmptyToolPause() {
        val working=raw(9000).copy(usage=null)
        val small=raw.copy(parts=listOf(UIMessagePart.Tool("tiny","search","",listOf(UIMessagePart.Text("x")))))
        for(c in listOf(chat(query,raw,other.copy(isContextCheckpoint=true)),chat(query,small))) {
            assertFalse(c.afterToolPressure(working,BriefWindow(),12000).local)
        }
    }
    @Test fun changedSelectionWhileFlushingCannotReauthorizeAnotherAnswer()=kotlinx.coroutines.runBlocking {
        withSession { session,store ->
            val earlier=ctx.messageNodes.first().copy(messages=listOf(query,UIMessage.user("other")))
            val source=ctx.copy(messageNodes=listOf(earlier)+ctx.messageNodes.drop(1))
            session.update { source }
            val changed=source.replaceReplyBrief(ctx.messageNodes[1].id,local,local.createBrief(enabled=false))!!
            store.hook={ session.update{it.copy(messageNodes=listOf(earlier.copy(selectIndex=1))+it.messageNodes.drop(1))} }
            assertFalse(session.commitBriefChanges(source,changed,null))
            assertEquals("other",session.state.value.currentMessages.first().toText())
        }
    }
    @Test fun toolPhaseRechecksBothSwitchesAndThresholdBeforeActing() {
        val phase=BriefPhase(true,true,12000)
        assertTrue(phase.accepts(phase))
        assertFalse(phase.accepts(phase.copy(enabled=false)))
        assertFalse(phase.accepts(phase.copy(prefer=false)))
        assertFalse(phase.accepts(phase.copy(threshold=20000)))
    }
    @Test fun roundTableAndGroupNeverEnterOrdinaryTrimming() {
        assertTrue(raw.specialBriefContext().not())
        assertTrue(raw.copy(fromGroupChat=true).specialBriefContext())
        assertTrue(raw.copy(fromRoundTable=true).specialBriefContext())
        assertTrue(raw.copy(parts=listOf(UIMessagePart.Text("older",kotlinx.serialization.json.buildJsonObject {
            put("rt_role",kotlinx.serialization.json.JsonPrimitive("speaker"))
        }))).specialBriefContext())
    }
    @Test fun ordinaryHistoryVersionChangesEvenIfAnUnrelatedBriefIsStable() {
        val w = BriefWindow()
        for (prefix in listOf(listOf(query), listOf(query, local, other))) {
            val big = UIMessage.assistant("x".repeat(80000))
            val small = UIMessage.assistant("ok")
            val chosen = MessageNode(messages=listOf(big,small))
            val tail = UIMessage.user("go")
            val sent = prefix + big + tail
            val final = UIMessage.assistant("done").copy(finishedAt=end,usage=TokenUsage(20000,20),
                briefReceiptKey=sent.boundReplyKey(w))
            val before=chat(*prefix.toTypedArray()).let { c -> c.copy(messageNodes = c.messageNodes + chosen + tail.toMessageNode() + final.toMessageNode()) }
            val after=before.copy(messageNodes=before.messageNodes.map { if (it.id==chosen.id) chosen.copy(selectIndex=1) else it })
            assertEquals(20020L,before.latestReplyTokens(w))
            assertNull(after.latestReplyTokens(w));assertFalse(after.allowReplyFallback(w,12000))
            assertTrue(after.beforeReplyTokens(w)<12000)
            assertFalse(after.sameBriefSelection(before))
        }
    }
    @Test fun oldUnboundReceiptWithSeveralVersionsMustBeReestimated() {
        val c=chat(query,UIMessage.assistant("ok"),other,UIMessage.assistant("done").copy(usage=TokenUsage(20000,90)))
        val variant=c.copy(messageNodes=c.messageNodes.mapIndexed { n,v -> if(n==1) v.copy(messages=v.messages+raw) else v })
        assertNull(variant.latestReplyTokens(BriefWindow()))
        assertTrue(variant.beforeReplyTokens(BriefWindow())<12000)
    }
    @Test fun manualRestoreAlreadyWrittenIsNotReportedAsFailedWhenAnotherRowChanges()=kotlinx.coroutines.runBlocking {
        withSession { session,store ->
            val earlier=ctx.messageNodes.first().copy(messages=listOf(query,UIMessage.user("other")))
            val source=ctx.copy(messageNodes=listOf(earlier)+ctx.messageNodes.drop(1))
            session.update { source }
            val changed=source.replaceReplyBrief(ctx.messageNodes[1].id,local,local.createBrief(enabled=false))!!
            store.hook={ session.update{it.copy(messageNodes=listOf(earlier.copy(selectIndex=1))+it.messageNodes.drop(1))} }
            val applied=session.commitManualBrief(source,changed)
            assertFalse(store.data.currentMessages[1].replyBrief!!.enabled)
            assertFalse(session.state.value.currentMessages[1].replyBrief!!.enabled)
            assertTrue(applied);assertFalse(session.state.value.sameBriefSelection(changed))
        }
    }
    @Test fun changedModelWindowOrSwitchCannotReuseAnOldThreshold() {
        val off=BriefPhase(true,false,12000)
        val on=BriefPhase(true,true,12000)
        assertTrue(off.canContinue(off));assertFalse(off.canContinue(on))
        assertFalse(on.canContinue(off));assertFalse(on.canContinue(on.copy(enabled=false)))
        assertFalse(on.canContinue(on.copy(threshold=24000)))
    }
    @Test fun selectedSourceIsFrozenForAutomaticForkAndNeverReloaded() = kotlinx.coroutines.runBlocking {
        var reads=0
        val otherView=chat(query,raw,other)
        val safe = verifiedForkSource(ctx, { true }) { reads++; otherView }
        assertSame(ctx,safe);assertEquals(0,reads)
        assertTrue(runCatching { verifiedForkSource(ctx,{ false }) { reads++;otherView } }.isFailure)
        assertEquals(0,reads)
        assertSame(otherView,verifiedForkSource(ctx,null) { reads++;otherView });assertEquals(1,reads)
    }
    @Test fun disabledPreferenceKeepsWindowAwareCountForExistingSelectionReceipt() {
        val small=UIMessage.assistant("x")
        val long=UIMessage.assistant("x".repeat(80000))
        val initial=listOf(query,small,other,UIMessage.assistant("short"),UIMessage.user("tail"))
        val last=UIMessage.assistant("reply").copy(usage=TokenUsage(90,20),briefReceiptKey=initial.boundReplyKey(BriefWindow()))
        val c=chat(*(initial+last).toTypedArray())
        val switched=c.copy(messageNodes=c.messageNodes.mapIndexed { i,n -> if (i==1) n.copy(messages=listOf(small,long),selectIndex=1) else n })
        val window=BriefWindow(limit=4)
        val active=switched.usesReplyWindow(false)
        val tokens=if(active) switched.beforeReplyTokens(window) else estimateConversationTokensOf(switched)
        assertTrue("only last two messages are visible: $tokens",tokens<12000)
        assertTrue(active);assertFalse(chat(query,raw).usesReplyWindow(false))
        assertTrue(chat(query,raw).usesReplyWindow(true))
    }
    @Test fun thirdCheckRefusedDoesNotSaveAnyForkOrRequestAnything()=kotlinx.coroutines.runBlocking {
        var checks=0;var requests=0;val saved=mutableListOf<Conversation>()
        val approved={ ++checks<3 }
        val checked=verifiedForkSource(ctx,approved) { error("must not reread") }
        val stopped=runCatching { stageReplyFork(checked,approved, { confirm ->
            check(confirm());requests++;listOf(UIMessage.user("summary").toMessageNode())
        }) { saved.add(it) } }
        assertTrue(stopped.isFailure);assertEquals(0,requests);assertTrue(saved.isEmpty())
    }
    @Test fun forkPersistsOnlyFinishedSummaryNeverACopyOfOriginalAttachments()=kotlinx.coroutines.runBlocking {
        val saved=mutableListOf<Conversation>()
        val summary=listOf(UIMessage.user("summary").toMessageNode())
        stageReplyFork(ctx,{true},{ confirm -> check(confirm());summary }) { saved.add(it) }
        assertEquals(summary,saved.single().messageNodes)
        assertEquals(local,ctx.currentMessages[1])
    }
    @Test fun cancelledFailedOrObsoleteForkNeverCommits()=kotlinx.coroutines.runBlocking {
        for (mode in 0..2) {
            var live=true;var writes=0
            val failure=runCatching { stageReplyFork(ctx,{live},{ confirm ->
                check(confirm());when(mode) {
                    0 -> throw kotlinx.coroutines.CancellationException("stopped")
                    1 -> error("simulated failure")
                    else -> { live=false;listOf(UIMessage.user("summary").toMessageNode()) }
                }
            }) { writes++ } }
            assertTrue(failure.isFailure);assertEquals(0,writes)
            if(mode==0)assertTrue(failure.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        }
    }
}
