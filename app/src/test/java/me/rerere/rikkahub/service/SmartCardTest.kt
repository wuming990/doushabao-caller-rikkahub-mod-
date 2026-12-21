package me.rerere.rikkahub.service

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.rerere.ai.provider.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.ai.GenerationChunk
import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.*
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class SmartCardTest {
    private val first = UIMessage.user("预算 5000").copy(parts = listOf(UIMessagePart.Text("预算 5000"),UIMessagePart.Image("file:///a.png")))
    private val answer = UIMessage.assistant("old").copy(parts=listOf(UIMessagePart.Text("old"),UIMessagePart.Reasoning("history"),
        UIMessagePart.Tool("id","read","{}",listOf(UIMessagePart.Text("long tool reply"),UIMessagePart.Image("file:///w.png")))),usage=TokenUsage(50000,100))
    private val root = Conversation(assistantId=Uuid.random(),messageNodes=listOf(first.toMessageNode(),answer.toMessageNode()))
    private fun Conversation.plusMessage(m:UIMessage) = copy(messageNodes=messageNodes+m.toMessageNode())
    private fun Conversation.compact(title:String="summary") = withSmartCard(UIMessage.user(CodexCompaction.withSummaryPrefix(title)).copy(isSmartCompressionSummary=true))
    private fun Conversation.lastCard()=currentMessages.last { it.isSmartCard() }
    private fun Conversation.undo()=applySmartDelete(smartDeletePlan(lastCard().id)!!)!!
    private val later = UIMessage.user("new")
    private fun measuredWindow(messages:List<UIMessage>,limit:Int) = messages.limitedWithSummary(limit)
    private fun Conversation.text()=smartCompressionHistory(this).map{it.toText()}
    private fun titles()=root.compact("1").plusMessage(later).plusMessage(UIMessage.assistant("ok")).compact("2")
    @Test fun localOriginalIsIdenticalAndNotSentWithSummary() {
        val c=root.compact();assertEquals(root.messageNodes,c.messageNodes.dropLast(1)); assertEquals(3,c.messageNodes.size)
        assertEquals(listOf("预算 5000",CodexCompaction.withSummaryPrefix("summary")),c.text())
        assertTrue(c.currentMessages.forSmartRequest().all { it.parts.all { p->p is UIMessagePart.Text } })
    }
    @Test fun laterConversationSurvivesUndo() {
        val c=root.compact().plusMessage(later);assertEquals(root.currentMessages+later,c.undo().currentMessages)
        assertEquals(root.messageNodes,c.undo().messageNodes.take(2))
    }
    @Test fun twoSeparateUndosKeepLaterWords() {
        val c=titles();assertEquals(2,c.currentMessages.count{it.isSmartCard()});val firstUndo=c.undo()
        assertEquals(listOf("预算 5000",CodexCompaction.withSummaryPrefix("1"),"new","ok"),firstUndo.text())
        assertEquals(root.currentMessages+listOf(later,c.currentMessages[c.currentMessages.lastIndex-1]),firstUndo.undo().currentMessages)
    }
    @Test fun twoSummariesDoNotDoubleTheQuote() {
        val c=titles();assertEquals(listOf("预算 5000","new",CodexCompaction.withSummaryPrefix("2")),c.text())
        val sent=c.currentMessages.forSmartRequest();assertEquals(sent,sent.forSmartRequest())
    }
    @Test fun retainedBudgetIsUnchanged() {
        val c=root.plusMessage(UIMessage.user("X".repeat(120000)));val expected=CodexCompaction.retainedUserMessages(c.currentMessages)
        assertEquals(expected,c.compact().text().dropLast(1));assertEquals(1,expected.size)
    }
    @Test fun attachmentReasoningToolAndBranchSurviveDiskRoundTrip() {
        val alt=answer.copy(id=Uuid.random()); val c=root.copy(messageNodes=listOf(root.messageNodes.first(),MessageNode(messages=listOf(alt,answer),selectIndex=1)))
        val copy=JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(c.compact()))
        assertEquals(c.messageNodes,copy.undo().messageNodes);assertEquals(setOf("file:///w.png"),copy.undo().currentMessages.last().parts.localFileUrls())
    }
    @Test fun cancelDeleteIsPureAndConfirmDropsDescendantsOnly() {
        val c=titles().plusMessage(UIMessage.user("next")); val action=c.smartDeletePlan(first.id)!!
        assertTrue(action.confirm);assertEquals(2,action.dependent.size);assertEquals(2,c.currentMessages.count{it.isSmartCard()})
        val after=c.applySmartDelete(action)!!
        assertEquals(listOf(answer,later,c.currentMessages[4],c.currentMessages.last()),after.currentMessages)
        assertEquals(listOf("ok","next"),after.currentMessages.takeLast(2).map{it.toText()})
        assertTrue(after.compact("again").text().none {it.contains("5000")})
    }
    @Test fun laterOriginalDoesNotRemoveEarlierCard() {
        val c=titles();val p=c.smartDeletePlan(later.id)!!;assertTrue(p.confirm);assertEquals(1,p.dependent.size)
        val after=c.applySmartDelete(p)!!;assertEquals(1,after.currentMessages.count{it.isSmartCard()});assertFalse(after.text().contains("new"))
    }
    @Test fun staleDialogNeverDropsNewCard() {
        val one=root.compact();val two=one.plusMessage(later).compact("2")
        assertNull(two.applySmartDelete(one.smartDeletePlan(first.id)!!))
        assertNull(two.applySmartDelete(one.smartDeletePlan(one.lastCard().id)!!))
    }
    @Test fun staleDialogCannotCrossConversationOrBranch() {
        val c=root.compact();val p=c.smartDeletePlan(first.id)!!
        assertNull(c.copy(id=Uuid.random()).applySmartDelete(p));assertNull(c.copy(messageNodes=c.messageNodes.drop(1)).applySmartDelete(p))
        val changed=c.upsertMessage(c.messageNodes.first().id,UIMessage.user("switched"));assertNull(changed.applySmartDelete(p))
    }
    @Test fun unrelatedMessagesNeedNoConfirmation() {
        assertNull(root.smartDeletePlan(first.id));assertNull(root.compact().plusMessage(later).smartDeletePlan(later.id))
        assertNull(root.compact().smartDeletePlan(answer.id))
    }
    @Test fun oldTextOrOldSmartLabelAloneCannotClaimUndo() {
        val old=UIMessage.user(CodexCompaction.withSummaryPrefix("old")).copy(isSmartCompressionSummary=true)
        val c=root.plusMessage(old);assertNull(c.smartDeletePlan(old.id));assertFalse(old.isSmartCard());assertSame(c.messageNodes.first().currentMessage,c.currentMessages.forSmartRequest().first())
    }
    @Test fun classicCardRemainsTheBoundaryAfterUndo() {
        val old=root.insertContextCheckpoint(root.messageNodes.last().id,"classic")!!;val c=old.plusMessage(later).compact()
        assertEquals(listOf("new",CodexCompaction.withSummaryPrefix("summary")),c.text());assertEquals(listOf("classic","new"),c.undo().text())
        assertTrue(c.undo().currentMessages[2].isContextCheckpoint)
    }
    @Test fun editsToSummaryCannotRemoveTheBoundary() {
        val c=root.compact();val nodes=editMessageNodes(c.messageNodes,c.lastCard().id,listOf(UIMessagePart.Text("corrected")))!!
        val edited=c.copy(messageNodes=nodes);assertEquals(listOf("预算 5000","corrected"),edited.text());assertEquals(root.messageNodes,edited.undo().messageNodes)
        assertEquals(listOf("预算 5000"),edited.compact().text().dropLast(1))
    }
    @Test fun sameWordsFromAnotherMessageAreNotDeleted() {
        val c=root.plusMessage(UIMessage.user("预算 5000")).compact();val changed=c.applySmartDelete(c.smartDeletePlan(first.id)!!)!!
        assertEquals(1,changed.currentMessages.count{it.toText().trim()=="预算 5000"})
    }
    @Test fun noSmartCardDoesNotChangeAnything() {
        val list=root.currentMessages;assertSame(list,list.forSmartRequest());val old=root.insertContextCheckpoint(root.messageNodes.last().id,"classic")!!.currentMessages
        assertSame(old,old.forSmartRequest())
    }
    @Test fun rollBackOldSmartOnceWithExplicitConfirmationOnly() {
        val c=titles();val action=c.smartDeletePlan(c.currentMessages.first{it.isSmartCard()}.id)!!
        assertTrue(action.confirm);assertEquals(1,action.dependent.size);val after=c.applySmartDelete(action)!!
        assertEquals(0,after.currentMessages.count{it.isSmartCard()});assertEquals(root.currentMessages+later, after.currentMessages.take(3))
    }
    @Test fun repeatedTapDoesNotUndoAnotherSummary() {
        val c=titles();val p=c.smartDeletePlan(c.lastCard().id)!!;assertFalse(p.confirm);val after=c.applySmartDelete(p)!!
        assertNull(after.applySmartDelete(p));assertEquals(1,after.currentMessages.count{it.isSmartCard()})
    }
    private suspend fun exercise(block:suspend (ConversationSession)->Unit){
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val store=object:ConversationStore{override suspend fun prepareWrite():(Conversation)->Conversation={it};override suspend fun write(previous:Conversation?,current:Conversation){if(current.title=="fail")throw java.io.IOException("storage")}}
        val session=ConversationSession(root.id,root,scope,store,{});try {session.initialize(load={root});block(session)}finally{scope.cancel()}
    }
    @Test fun savePreservesNewTailAndFavorite()=runBlocking {exercise { s->
        s.update { it.copy(messageNodes=listOf(it.messageNodes[0].copy(isFavorite=true),it.messageNodes[1])).plusMessage(later) }
        s.commitSmartCard(root,root.compact().lastCard(),0){true};assertTrue(s.state.value.messageNodes.first().isFavorite)
        assertEquals(later,s.state.value.currentMessages.last());assertEquals(root.currentMessages+later,s.state.value.undo().currentMessages)
    }}
    @Test fun storageFailureDoesNotHideAnything()=runBlocking {exercise { s->
        s.update { it.copy(title="fail") };try{s.commitSmartCard(root,root.compact().lastCard(),0){true};fail()}catch(_:java.io.IOException){}
        assertEquals(root.messageNodes,s.state.value.messageNodes)
    }}
    @Test fun changedOriginalDoesNotGetCoveredByLateSummary()=runBlocking {exercise { s->
        s.update { it.deleteMessage(first.id)!! };try{s.commitSmartCard(root,root.compact().lastCard(),0){true};fail()}catch(_:IllegalStateException){}
        assertEquals(listOf(answer),s.state.value.currentMessages)
    }}
    @Test fun actualConfirmedDeleteCommitsTheMessageAndCardsTogether()=runBlocking {exercise { s->
        val c=titles();s.update {c};val p=c.smartDeletePlan(first.id)!!
        var checked=false;s.commitSmartDelete(p,{true}) { current, previous->
            assertEquals(c,previous);assertEquals(listOf(answer,later,c.currentMessages[4]),current.currentMessages);checked=true
        };assertTrue(checked);assertEquals(s.flush(),s.state.value)
    }}
    @Test fun failedDeleteRestoresOriginalAndDoesNotRemoveFiles()=runBlocking {exercise { s->
        val c=root.compact().copy(title="fail");s.update {c};val p=c.smartDeletePlan(first.id)!!
        try{s.commitSmartDelete(p,{true}) {_,_->fail("file cleanup on failure")};fail()}catch(_:java.io.IOException){}
        assertEquals(c,s.state.value)
    }}
    @Test fun failedLastRequestDoesNotTakeAnOlderCount() {
        val c=root.plusMessage(later).plusMessage(UIMessage.assistant("answer without usage"))
        assertNull(c.inlineUsage(BriefWindow()));assertEquals(50100,root.inlineUsage(BriefWindow()))
    }
    @Test fun previousReceiptCannotTriggerAfterNewCard() {assertNull(root.compact().inlineUsage(BriefWindow()))}
    @Test fun smartSpansOnlyTheMostRecentClassicRange() {
        val c=root.insertContextCheckpoint(root.messageNodes.last().id,"first")!!.plusMessage(later).compact().compact("end")
        assertEquals(listOf("new",CodexCompaction.withSummaryPrefix("end")),c.text())
    }
    @Test fun classicForkHasNoCopiedAttachmentOrFalseUndo() {
        val branch=classicForkResult("condensed",root.currentMessages,true)
        val result=branch.last().currentMessage
        assertTrue(result.isForkSummary());assertFalse(result.isSmartCard());assertFalse(result.isContextCheckpoint)
        assertEquals(listOf("预算 5000","condensed"),branch.map {it.currentMessage.toText()})
        assertTrue(branch.all { it.currentMessage.parts.localFileUrls().isEmpty() })
        assertEquals("condensed",classicForkResult("condensed",root.currentMessages,false).single().currentMessage.toText())
    }
    @Test fun archivedBranchCannotBypassConfirmation() {
        val old=root.compact();val now=old.upsertMessage(old.messageNodes.first().id,UIMessage.user("changed"))
        assertTrue(now.smartDeletePlan(first.id)?.confirm == true)
        val p=now.smartDeletePlan(first.id)!!;val after=now.applySmartDelete(p)!!
        assertTrue(after.currentMessages.none {it.isSmartCard()});assertEquals("changed",after.currentMessages.first().toText())
    }
    @Test fun selectedQuoteBranchChangeInvalidatesReceipt() {
        val c=root.compact().plusMessage(later); val win=BriefWindow()
        val reported=UIMessage.assistant("reported").copy(usage=TokenUsage(123455,1),briefReceiptKey=c.currentMessages.forSmartRequest().boundReplyKey(win))
        val a=c.plusMessage(reported);assertEquals(123456L,a.latestReplyTokens(win))
        val b=a.upsertMessage(a.messageNodes.first().id,UIMessage.user("different"))
        assertNull(b.latestReplyTokens(win));assertNull(b.inlineUsage(win))
    }
    @Test fun classicForkDoesNotLabelItsSummaryAsUserSpeech() {
        val msgs=classicForkResult("not spoken",root.currentMessages,true).map {it.currentMessage}
        val fresh=classicVerbatimUserAppendix(msgs+later)
        assertFalse(fresh.contains("not spoken"));assertEquals(1,Regex("5000").findAll(fresh).count());assertTrue(fresh.contains("2. new"))
    }
    @Test fun failedWriteDuringFavoriteAndAppendMustKeepBothAndOriginal()=runBlocking {
        val c=root.compact();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        lateinit var session:ConversationSession
        var failNext=true;var saved=c
        val store=object:ConversationStore {
            override suspend fun prepareWrite():(Conversation)->Conversation={it}
            override suspend fun write(previous:Conversation?,current:Conversation) {
                if(failNext){
                    failNext=false
                    session.update { state -> state.withNodeFavorite(c.messageNodes[1].id,true).plusMessage(later) }
                    throw java.io.IOException("test-failure")
                }
                saved=current
            }
        }
        session=ConversationSession(c.id,c,scope,store,{});session.initialize(load={c})
        try {
            try { session.commitSmartDelete(c.smartDeletePlan(first.id)!!,{true}) {_,_->fail()} ;fail() }
            catch(_:java.io.IOException){}
            session.flush()
            assertEquals(c.currentMessages+later,saved.currentMessages);assertTrue(saved.messageNodes[1].isFavorite)
        } finally {scope.cancel()}
    }
    @Test fun sameConversationMayNotLaunchTwoCompressionRequests()=runBlocking {exercise { s->
        var starts=0
        s.oneSummary {
            starts++
            try { s.oneSummary { starts++ }; fail("second start") } catch (_:IllegalStateException) {}
        }
        assertEquals(1,starts)
        try { s.oneSummary { throw CancellationException("stop") } } catch(_:CancellationException){}
        s.oneSummary {starts++};assertEquals(2,starts)
    }}
    @Test fun ongoingSmartCutCanBeUndoneAndOriginalDeletionCoversBoth()=runBlocking {exercise { s->
        val middle=root.compact().plusMessage(later).plusMessage(UIMessage.assistant("tool result"));s.update{middle}
        val job=Job();s.setJob(job)
        s.commitSmartCard(middle,UIMessage.user(CodexCompaction.withSummaryPrefix("mid")),0,during=true){true}
        job.complete();val saved=s.state.value
        assertEquals(2,saved.smartDeletePlan(first.id)!!.dependent.size);assertEquals(middle.currentMessages,saved.undo().currentMessages)
        val after=saved.applySmartDelete(saved.smartDeletePlan(first.id)!!)!!;assertTrue(after.compact().text().none {it.contains("5000")})
    }}
    @Test fun removedArchiveNeverEscapesIntoSuggestionsOrTitles() {
        val c=root.compact().plusMessage(later)
        for(n in listOf(4,8))assertFalse(c.currentMessages.forSmartRequest().takeLast(n).joinToString{it.summaryAsText()}.contains("old"))
    }
    @Test fun savedDeleteKeepsParallelFavoriteAndTail()=runBlocking {
        val c=root.compact();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined);lateinit var session:ConversationSession
        var saved=c;var once=true
        val store=object:ConversationStore {
            override suspend fun prepareWrite():(Conversation)->Conversation={it}
            override suspend fun write(previous:Conversation?, current:Conversation){
                if(once){once=false;assertEquals(c.currentMessages,session.state.value.currentMessages)
                    session.update{it.withNodeFavorite(c.messageNodes[1].id,true).plusMessage(later)}}
                saved=current
            }
        }
        session=ConversationSession(c.id,c,scope,store,{});session.initialize(load={c})
        try {session.commitSmartDelete(c.smartDeletePlan(first.id)!!,{true}) {_,_->};session.flush()
            assertEquals(listOf(answer,later),saved.currentMessages);assertTrue(saved.messageNodes.first().isFavorite)
        } finally {scope.cancel()}
    }
    @Test fun simultaneousNewCardMustNotSurviveConfirmedDelete()=runBlocking {
        val c=root.compact().plusMessage(later);val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val start=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>();var stored=c
        val store=object:ConversationStore {
            override suspend fun prepareWrite():(Conversation)->Conversation={it}
            override suspend fun write(previous:Conversation?,current:Conversation){start.complete(Unit);resume.await();stored=current}
        }
        val s=ConversationSession(c.id,c,scope,store,{});s.initialize(load={c})
        try {
            val deleting=async(start=CoroutineStart.UNDISPATCHED){s.commitSmartDelete(c.smartDeletePlan(first.id)!!,{true}){_,_->}}
            start.await()
            val second=async(start=CoroutineStart.UNDISPATCHED){runCatching{s.commitSmartCard(c,c.compact("contains 5000").lastCard(),0){true}}}
            resume.complete(Unit);deleting.await();val rejected=second.await();s.flush()
            assertEquals(listOf(answer,later),stored.currentMessages);assertTrue(rejected.isFailure)
            assertTrue(JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(stored)).text().none {it.contains("5000")})
        } finally {resume.complete(Unit);scope.cancel()}
    }
    @Test fun classicAfterSmartCannotPutArchivedContentBackIntoTitles() {
        val c=root.compact().plusMessage(later)
        val next=c.insertContextCheckpoint(c.messageNodes.last().id,"classic")!!.plusMessage(UIMessage.user("today"))
        val preview=next.currentMessages.forSmartRequest().takeLast(8)
        assertFalse(preview.contains(answer));assertFalse(preview.contains(first));assertEquals("today",preview.last().toText())
    }
    @Test fun shortLimitCannotDropSmartTaskWhileItContinues() {
        val c=root.compact().plusMessage(answer.copy(id=Uuid.random()));val view=c.currentMessages.forSmartRequest()
        val sent=measuredWindow(view,2)
        assertEquals(listOf("预算 5000",CodexCompaction.withSummaryPrefix("summary")),sent.take(2).map{it.toText()});assertEquals(c.currentMessages.last(),sent.last())
    }
    @Test fun classicForkRetainsRealWordsWhenAssistantWindowIsShort() {
        val items=classicForkResult("short",root.currentMessages,true).map{it.currentMessage}+later
        for (n in listOf(1,2,3,8,0))assertEquals(listOf("预算 5000","short","new"),measuredWindow(items,n).map{it.toText()})
    }
    @Test fun classicToSmartCarriesOnlyRealUserText() {
        for (protect in listOf(false,true)) {
            val text="old classic"+if(protect)classicVerbatimUserAppendix(root.currentMessages) else ""
            val c=root.insertContextCheckpoint(root.messageNodes.last().id,text)!!.plusMessage(later)
            val sent=smartCompressionHistory(c);assertEquals(text,sent.first().toText());assertEquals(listOf("new"),sent.smartUserWords())
        }
    }
    @Test fun nonSummaryLimitsRemainIdentical() {
        val msgs=root.currentMessages+later+answer
        for(n in listOf(0,1,2,3,5))assertEquals(msgs.limitContext(n),msgs.limitedWithSummary(n))
    }
    @Test fun noOldInputResentAfterDeletion() {
        val orig=titles();val changed=orig.applySmartDelete(orig.smartDeletePlan(first.id)!!)!!
        assertFalse(changed.acceptsSummarySource(orig));assertTrue(orig.plusMessage(later).acceptsSummarySource(orig))
    }
    @Test fun fixedModelFailureNeverUsesAnotherForegroundAssistant() {
        val a=me.rerere.ai.provider.Model(modelId="A");val b=me.rerere.ai.provider.Model(modelId="B")
        val alice=Assistant(id=root.assistantId,chatModelId=a.id);val bob=Assistant(chatModelId=b.id)
        val settings=me.rerere.rikkahub.data.datastore.Settings(assistants=listOf(alice,bob),assistantId=bob.id,
            providers=listOf(me.rerere.ai.provider.ProviderSetting.OpenAI(models=listOf(a,b))),compressModelId=Uuid.random())
        assertNull(settings.compressionModel(CompressionModelSource.FIXED,root))
        assertEquals(a,settings.compressionModel(CompressionModelSource.CURRENT_CHAT,root))
    }
    @Test fun noArchivedPrefixMayCrossClassicCutWithinAFork() {
        val classic=UIMessage.user("C").copy(isContextCheckpoint=true)
        val smart=UIMessage.user("S").copy(isSmartCompressionSummary=true)
        for (fork in listOf(smart,classicForkResult("S",root.currentMessages,true).last().currentMessage)) {
            for(n in listOf(0,1,2,10)) {
                val input=listOf(first,classic,fork,later).forSmartRequest().limitedWithSummary(n)
                assertEquals(listOf(classic,fork,later),input)
            }
        }
    }
    @Test fun latestReceiptIsForTheSentRequestNotANewWindowAfterTheAnswer() {
        for ((limit,rounds) in listOf(2 to 1,10 to 9)) {
            val w=BriefWindow(limit);var c=root.compact();repeat(rounds) { c=c.plusMessage(UIMessage.user("turn $it")).plusMessage(UIMessage.assistant("done $it")) }
            val ask=c.plusMessage(later);val key=ask.currentMessages.forSmartRequest().boundReplyKey(w)
            val result=UIMessage.assistant("ok").copy(usage=TokenUsage(80000,11),briefReceiptKey=key)
            val done=ask.plusMessage(result)
            assertEquals(80011L,done.latestReplyTokens(w));assertEquals(80011,done.inlineUsage(w))
            assertNull(done.latestReplyTokens(BriefWindow(limit+1)))
            val next=result.copy(parts=listOf(UIMessagePart.Text("step"),UIMessagePart.Tool("id","read","{}",listOf(UIMessagePart.Text("read")))))
            val step=ask.plusMessage(next);val key2=step.currentMessages.forSmartRequest().boundReplyKey(w)
            val after=ask.plusMessage(next.copy(briefReceiptKey=key2,usage=TokenUsage(80200,7)))
            assertEquals(80207L,after.latestReplyTokens(w))
        }
    }
    @Test fun smartReceiptsUseRealOrderNotWallClock() {
        val c=root.compact().plusMessage(later);val w=BriefWindow();val key=c.currentMessages.forSmartRequest().boundReplyKey(w)
        val response=UIMessage.assistant("ok").copy(createdAt=kotlinx.datetime.LocalDateTime.parse("2019-01-01T00:00:00"),usage=TokenUsage(80000,5),briefReceiptKey=key)
        assertEquals(80005,c.plusMessage(response).inlineUsage(w))
    }
    @Test fun finishedClassicCannotHideADeletionBeingCommitted()=runBlocking {
        val c=root.compact().plusMessage(later);val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var saved=c
        val store=object:ConversationStore{
            override suspend fun prepareWrite():(Conversation)->Conversation={it}
            override suspend fun write(previous:Conversation?,current:Conversation){started.complete(Unit);release.await();saved=current}
        }
        val s=ConversationSession(c.id,c,scope,store,{});s.initialize(load={c})
        try {
            val removing=async(start=CoroutineStart.UNDISPATCHED){s.commitSmartDelete(c.smartDeletePlan(first.id)!!,{true}) {_,_->}}
            started.await();val attempt=async(start=CoroutineStart.UNDISPATCHED){runCatching{s.compressClassicHistory { _,_->"copied deleted data" }}}
            release.complete(Unit);removing.await();val check=attempt.await();s.flush()
            assertEquals(listOf(answer,later),saved.currentMessages);assertTrue(check.isFailure)
        }finally{release.complete(Unit);scope.cancel()}
    }
    @Test fun realRequestAfterUndoOrConfirmedDeletionKeepsRecognizingNewUsage()=runBlocking {
  val u=sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply{isAccessible=true}.get(null) as sun.misc.Unsafe
  val mgr=u.allocateInstance(ProviderManager::class.java) as ProviderManager
  ProviderManager::class.java.getDeclaredField("providers").apply{ isAccessible=true }.set(mgr,mutableMapOf<String,Provider<*>>())
  val submitted=mutableListOf<List<UIMessage>>()
  val usage=TokenUsage(80000,15)
  mgr.registerProvider("openai",object:Provider<ProviderSetting.OpenAI>{
   override suspend fun listModels(providerSetting:ProviderSetting.OpenAI)=emptyList<Model>()
   override suspend fun generateText(providerSetting:ProviderSetting.OpenAI,messages:List<UIMessage>,params:TextGenerationParams):TextGenerationResult {
    submitted.add(messages);return TextGenerationResult("mock","fake",UIMessage.assistant("reply"),"stop",usage)
   }
   override suspend fun streamText(providerSetting:ProviderSetting.OpenAI,messages:List<UIMessage>,params:TextGenerationParams):Flow<StreamChunk> {
    submitted.add(messages);return flowOf(StreamChunk.TextDelta("t","reply"),StreamChunk.Usage(usage),StreamChunk.Finish("stop"))
   }
  })
  val model=Model(modelId="local-probe");val provider=ProviderSetting.OpenAI(models=listOf(model),baseUrl="https://local.invalid")
  val settings=Settings(providers=listOf(provider));val loop=me.rerere.rikkahub.data.ai.GenerationLoop(u.allocateInstance(android.content.ContextWrapper::class.java) as android.content.ContextWrapper,mgr,kotlinx.serialization.json.Json)
        for (window in listOf(2,10,0)) for (stream in listOf(true,false)) for(delete in listOf(true,false)) {
            val assistant=Assistant(id=root.assistantId,streamOutput=stream,contextMessageLimit=window,systemPrompt="")
            suspend fun reply(c:Conversation):Conversation {
                submitted.clear()
                val all=loop.generateText(settings,model,c.currentMessages,assistant=assistant,useReplyBriefs=true)
                    .toList().filterIsInstance<GenerationChunk.Messages>()
                val last=all.last().messages.last();assertEquals(1,submitted.size);assertEquals("reply",last.toText())
                assertNotNull("missing receipt after undo, limit=$window",last.briefReceiptKey)
                val done=c.plusMessage(last);assertEquals(80015,done.inlineUsage(BriefWindow(window)));return done
            }
            val original=root.copy(messageNodes=listOf(root.messageNodes.first(),root.messageNodes.last().copy(messages=listOf(answer,answer.copy(id=Uuid.random())))))
            val once=reply(original.compact().plusMessage(later))
            assertFalse(submitted.single().contains(answer));assertTrue(submitted.single().any{it.toText().contains("summary")})
            val restored=if(delete)once.applySmartDelete(once.smartDeletePlan(first.id)!!)!! else once.undo()
            assertNull(restored.inlineUsage(BriefWindow(window)))
            val twice=reply(restored.plusMessage(UIMessage.user("continue")))
            reply(twice.plusMessage(UIMessage.user("more")))
            if(delete) assertFalse(submitted.single().any{it.toText().contains("5000")})
        }
    }
    @Test fun invalidatedSessionCannotAcceptSmartCard()=runBlocking {exercise { s->
        try{s.commitSmartCard(root,root.compact().lastCard(),1){true};fail()}catch(_:IllegalStateException){}
        assertEquals(root,s.state.value)
    }}
}
