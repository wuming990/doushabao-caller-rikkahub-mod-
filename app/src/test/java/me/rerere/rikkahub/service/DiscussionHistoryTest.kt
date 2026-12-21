package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prompts.buildGroupTranscript
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GroupChatConfig
import me.rerere.rikkahub.data.model.GroupSpeakerMode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test

// v1079: capture the real engine's member, moderator and answer-resume requests before delivery.
class DiscussionHistoryTest {
    private val a = Model(modelId = "alice")
    private val b = Model(modelId = "bob")
    private val first = UIMessage.user("keep-first")
    private val task = UIMessage.user("keep-task")
    private val rawText = "RAW_START" + "查".repeat(144000) + "RAW_END"
    private val tool = UIMessagePart.Tool("r", "search_web", "{}", listOf(UIMessagePart.Text(rawText)))
    private fun source(vararg parts: UIMessagePart) = UIMessage.assistant("unused").copy(
        parts = parts.toList(), modelId = a.id, finishedAt = LocalDateTime.parse("2026-12-20T10:00:00"), finishReason = "stop",
    )
    private val raw = source(tool, UIMessagePart.Text("original-body"))
    private val ai = raw.copy(replyBrief = raw.createBrief("kept-note", replaceBody = true))
    private val local = raw.copy(replyBrief = raw.createBrief())
    private fun List<UIMessage>.plain() = joinToString("|") { it.toText() }
    private fun List<UIMessage>.hasRaw() = plain().contains("RAW_START") || any { m -> m.getTools().any { it.toolCallId == "r" } }
    private fun discussion(
        history: List<UIMessage>, clean: Boolean = false, limit: Int = 0,
        moderator: Boolean = false, answering: Boolean = false,
    ): List<List<UIMessage>> = runBlocking {
        val owner = Assistant()
        val chat = Conversation(assistantId = owner.id, messageNodes = history.map { it.toMessageNode() })
        val config = GroupChatConfig(memberModelIds = listOf(a.id,b.id), moderatorModelId = b.id,
            speakerMode = if (moderator) GroupSpeakerMode.MODERATED else GroupSpeakerMode.ROUND_ROBIN,
            transcriptCharLimit = limit, allowTools = false)
        val setting = Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(a,b), baseUrl = "https://local.invalid")),
            groupChatConfigs = mapOf(chat.id to config), groupChatCleanContext = clean)
        val calls = mutableListOf<List<UIMessage>>()
        val run = GroupChatRun(chat.id, if (answering || moderator) 1 else 2)
        val engine = GroupChatEngine(run, object : GroupChatEngine.Host {
            override suspend fun settings() = setting
            override suspend fun conversation() = chat
            override suspend fun assistantFor(conversation: Conversation) = owner
            override suspend fun toolsFor(model: Model, assistant: Assistant, conversation: Conversation): List<Tool> = error("disabled")
            override suspend fun speak(model: Model, assistant: Assistant, messages: List<UIMessage>, tools: List<Tool>,
                overwriteMessageId: Uuid?, persist: Boolean, onActivity: (Int) -> Unit): UIMessage {
                calls.add(messages)
                return UIMessage.assistant(if (persist) "answered" else "alice").copy(modelId = model.id)
            }
            override fun displayName(modelId: Uuid?) = if (modelId == a.id) "alice" else "bob"
            override fun reportError(error: Throwable, speakerName: String) { throw error }
            override fun setStatus(text: String?) = Unit
        })
        if (answering) {
            run.markSpeaking(a.id,"alice"); run.markWaitingForUser(a.id)
            engine.resumeAfterUserAnswer()
        } else engine.advanceTurns()
        assertEquals(if (answering) 1 else 2, calls.size)
        assertEquals(history, chat.currentMessages)
        calls
    }

    @Test fun oversizeOldQuoteIsNotTodaysInputWhenGroupStartsAtSummary() {
        val old = UIMessage.user("ARCHIVED-QUOTE"+"u".repeat(4500))
        val marker = UIMessage.user("KEEP-SUMMARY").copy(isContextCheckpoint=true,isSmartCompressionSummary=true)
        for (m in discussion(listOf(old,raw,marker),limit=1024)) {
            assertTrue(m.plain().contains("KEEP-SUMMARY"));assertFalse(m.plain().contains("ARCHIVED-QUOTE"));assertFalse(m.hasRaw())
        }
    }
    @Test fun newChatClassicSummaryIsNotAUserCommandToDisplaceItsLaterTurns() {
        val marker=classicForkResult("OLD-FORK"+"q".repeat(5000),listOf(first),false).single().currentMessage
        val answer=source(UIMessagePart.Text("ACTIVE-UPDATE")).copy(fromGroupChat=true)
        for (m in discussion(listOf(marker,answer),limit=1024)) {
            assertTrue(m.plain().contains("ACTIVE-UPDATE"));assertFalse(m.plain().contains("OLD-FORK"))
        }
    }
    @Test fun formerMemberSearchMustNotEvictTheirAnswerForCurrentParticipants() {
        val member=source(tool, UIMessagePart.Text("final-vote"), UIMessagePart.Tool("q", "ask_user", "{}",
            listOf(UIMessagePart.Text("vote")),ToolApprovalState.Answered("CONFIRMED-YES")))
            .copy(modelId=Uuid.random(),fromGroupChat=true)
        for (moderator in listOf(true,false)) for (m in discussion(listOf(first,member,task),limit=1024,moderator=moderator)) {
            assertTrue(m.plain().contains("final-vote"));assertTrue(m.plain().contains("CONFIRMED-YES"));assertFalse(m.hasRaw())
        }
    }
    @Test fun workInProgressIsNotReplacedByItsCleanHistoryWhenResumingAQuestion() {
        val thought=UIMessagePart.Reasoning("retained-thought")
        val ask=UIMessagePart.Tool("q","ask_user","{}",approvalState=ToolApprovalState.Answered("USER-VOTE"))
        val entry=source(thought,tool,ask).copy(fromGroupChat=true,finishedAt=null)
        val sent = discussion(listOf(first,ai,entry,task),clean=true,limit=1024,answering=true).single()
        assertSame(entry,sent.last());assertTrue(sent.plain().contains("keep-task"))
        val finished=sent.last().copy(parts=sent.last().parts.map { if(it==ask) ask.copy(output=listOf(UIMessagePart.Text("USER-VOTE"))) else it }+UIMessagePart.Text("completed"))
        val saved=upsertGroupUtterance(Conversation(assistantId=Uuid.random(),messageNodes=listOf(entry.toMessageNode())),finished,entry.id)
        val row=saved.currentMessages.single();assertSame(tool,row.parts[1]);assertSame(thought,row.parts.first())
        val next=discussion(listOf(first,row,task),clean=true,limit=1024).last()
        assertFalse(next.hasRaw());assertEquals(1,Regex("USER-VOTE").findAll(next.plain()).count())
    }

    @Test fun originalSpeakerDoesNotReviveCompressedSearch() {
        val messages = discussion(listOf(first,ai,task)).first()
        assertFalse(messages.hasRaw()); assertTrue(messages.plain().contains("kept-note"))
        assertFalse(messages.plain().contains("original-body")); assertSame(tool,ai.parts.first())
    }
    @Test fun aPeerCannotBakeRawSearchIntoQuotedSpeech() {
        val messages = discussion(listOf(first,ai,task)).last()
        assertFalse(messages.hasRaw()); assertTrue(messages.plain().contains("kept-note"))
        assertFalse(messages.plain().contains("original-body")); assertTrue(messages.plain().contains("alice"))
    }
    @Test fun localTrimDoesNotDiscardBodyWithSpeechOnlyOnOrOff() {
        for (clean in listOf(false,true)) for (m in discussion(listOf(first,local,task),clean)) {
            assertFalse(m.hasRaw()); assertTrue(m.plain().contains("original-body"))
        }
    }
    @Test fun moderatorAndSelectedSpeakerUseTheSameBrief() {
        for (m in discussion(listOf(first,ai,task),moderator=true)) {
            assertFalse(m.hasRaw()); assertTrue(m.plain().contains("kept-note"))
        }
    }
    @Test fun briefBeforeLastMessageIsAlsoAppliedWhenStartingWithoutNewText() {
        for (m in discussion(listOf(first,ai))) {
            assertFalse(m.hasRaw()); assertTrue(m.plain().contains("kept-note"))
        }
    }
    @Test fun latestQuestionSurvivesInterjectionAndOversizedEarlierTool() {
        val ask = source(tool,UIMessagePart.Tool("q","ask_user","{}",approvalState=ToolApprovalState.Answered("my-answer")))
            .copy(fromGroupChat=true,finishedAt=null)
        val sent = discussion(listOf(first,ai,ask,task),limit=1024,answering=true).single()
        assertEquals(ask.id,sent.last().id); assertTrue(sent.plain().contains("keep-task"))
        assertEquals(ToolApprovalState.Answered("my-answer"),sent.last().getTools().last().approvalState)
        assertFalse(sent.takeWhile { it.id != ask.id }.hasRaw())
    }
    @Test fun submittedQuestionRetainsUserAnswerAfterResume() {
        val ask = source(UIMessagePart.Tool("q","ask_user","{}",approvalState=ToolApprovalState.Answered("yes")))
            .copy(fromGroupChat=true,finishedAt=null)
        val sent=discussion(listOf(first,ai,ask,task),clean=true,answering=true).single()
        assertSame(ask,sent.last());assertTrue(sent.plain().contains("kept-note"));assertFalse(sent.hasRaw())
    }
    @Test fun manualCapMeasuresToolsBeforeSelectingHistoryForBothSpeakers() {
        for (m in discussion(listOf(first,raw,task),limit=1024)) {
            assertFalse(m.hasRaw()); assertTrue(m.plain().contains("keep-task"))
        }
    }
    @Test fun manualCapIsAppliedAfterCompressionRatherThanBeforeIt() {
        for (m in discussion(listOf(first,ai,task),limit=1024)) {
            assertTrue(m.plain().contains("keep-first")); assertTrue(m.plain().contains("kept-note"));assertFalse(m.hasRaw())
        }
    }
    @Test fun hugeToolAtHistoryTailDoesNotDefeatExplicitLimitOrEraseTheQuestion() {
        for (m in discussion(listOf(first,raw),limit=1024)) {
            assertTrue(m.plain().contains("keep-first")); assertFalse(m.hasRaw())
        }
    }
    @Test fun positiveBudgetCountsInputReasoningNoticeAndServerOutput() {
        val big = "z".repeat(5000)
        val parts = listOf(tool.copy(input=big,output=listOf(UIMessagePart.Text("ok"))),
            UIMessagePart.Reasoning(big),UIMessagePart.Notice("title",big),
            UIMessagePart.ServerTool("server","web",output=JsonPrimitive(big),status=ServerToolStatus.COMPLETED))
        for (part in parts) {
            val m=source(part,UIMessagePart.Text("older"))
            val limited=buildGroupTranscript(listOf(m,task),a.id,{"a"},1024)
            assertEquals(listOf(task),limited)
        }
    }
    @Test fun zeroDoesNotStartAnAutomaticTrimOrDropUnmarkedSearch() {
        for (m in discussion(listOf(first,raw,task),clean=true)) {
            assertTrue(m.hasRaw());assertTrue(m.plain().contains("keep-first"))
        }
    }
    @Test fun explicitRestoreAndStaleEditDoNotUseTheOldBrief() {
        val restored=ai.copy(replyBrief=ai.replyBrief!!.copy(enabled=false))
        val edited=ai.copy(parts=ai.parts+UIMessagePart.Text("edited"))
        for (r in listOf(restored,edited)) for (m in discussion(listOf(first,r,task))) {
            assertTrue(m.hasRaw());assertFalse(m.plain().contains("kept-note"))
        }
    }
    @Test fun protectedQuoteAndSmartSummaryButNotArchivedSearchGoToEverySpeaker() {
        val marker=UIMessage.user("smart-summary").copy(isContextCheckpoint=true,isSmartCompressionSummary=true)
        for (m in discussion(listOf(first,raw,marker,task))) {
            assertFalse(m.hasRaw());assertTrue(m.plain().contains("keep-first"));assertTrue(m.plain().contains("smart-summary"))
        }
    }
    @Test fun latestClassicCutDoesNotBringBackOlderQuotesOrSearch() {
        val smart=UIMessage.user("older-summary").copy(isContextCheckpoint=true,isSmartCompressionSummary=true)
        val marker=UIMessage.user("classic-latest").copy(isContextCheckpoint=true)
        for (m in discussion(listOf(first,raw,smart,marker,task))) {
            assertFalse(m.hasRaw());assertFalse(m.plain().contains("keep-first"));assertFalse(m.plain().contains("older-summary"))
            assertTrue(m.plain().contains("classic-latest"))
        }
    }
    @Test fun longLocalReplyKeepsTheExplicitNoteAndAnswerForPeers() {
        val original = source(UIMessagePart.Text("x".repeat(21000)),tool,
            UIMessagePart.Tool("q","ask_user","{}",listOf(UIMessagePart.Text("not-a-second-answer")),ToolApprovalState.Answered("MY-VOTE")))
        val saved = original.copy(replyBrief=original.createBrief("END-OF-NOTE"))
        val peer=discussion(listOf(first,saved,task)).last().plain()
        assertTrue(peer.contains("END-OF-NOTE"));assertEquals(1,Regex("MY-VOTE").findAll(peer).count())
        assertFalse(peer.contains("RAW_START"));assertFalse(peer.contains("not-a-second-answer"))
    }
}
