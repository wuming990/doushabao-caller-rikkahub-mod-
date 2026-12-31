package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationConfig
import me.rerere.ai.ui.*
import me.rerere.ai.provider.*
import kotlinx.datetime.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class ReplySummaryTest {
    private val msg = UIMessage.assistant("body").copy(finishedAt=LocalDateTime.parse("2026-12-01T01:00:00"),parts=listOf(
        UIMessagePart.Text("body"),UIMessagePart.Reasoning("privateReason"),UIMessagePart.Tool("tool","search_web","q-data",listOf(UIMessagePart.Text("source-data"),UIMessagePart.Image("data:privateImage"))),
        UIMessagePart.Tool("q","ask_user","sensitiveQuestion", listOf(UIMessagePart.Text("sensitiveAnswer")),ToolApprovalState.Answered("sensitiveAnswer")),
    ))
    @Test fun summaryRequestContainsOnlyRequestedMaterialNoAnswersOrImages() {
        val view=msg.replySummarySource(false)
        assertTrue(view.contains("q-data"));assertTrue(view.contains("source-data"))
        for (s in listOf("body","privateImage","privateReason","sensitiveAnswer","sensitiveQuestion"))assertFalse(view.contains(s))
        assertTrue(msg.replySummarySource(true).contains("body"))
    }
    @Test fun tailOfLongToolResultIsNotSilentlyClipped() {
        val t=msg.getTools().first().copy(output=listOf(UIMessagePart.Text("x".repeat(125000)+"END-SOURCE")))
        assertTrue(msg.copy(parts=listOf(t)).replySummarySource(false).contains("END-SOURCE"))
    }
    @Test fun cannotCommitEmptyTruncatedOrToolCallingSummary() {
        fun result(m:UIMessage,reason:String?="stop")=TextGenerationResult("id","model",m,finishReason=reason)
        assertEquals("okay",result(UIMessage.assistant(" okay ")).validatedReplySummary())
        assertNull(result(UIMessage.assistant("  ")).validatedReplySummary());assertNull(result(msg).validatedReplySummary())
        for (r in listOf("length","max_tokens","incomplete:max_output_tokens","error","content_filter")) assertNull(result(UIMessage.assistant("half"),r).validatedReplySummary())
        assertNull(result(UIMessage.assistant("fragment").copy(truncatedWithoutSentinel=true),null).validatedReplySummary())
    }
    @Test fun summaryUsesOneFreshRequestWithoutToolsAndNoConversationPrefix() {
        val source = msg.replySummarySource(false)
        val request=replySummaryRequest(source,"保留文件名", Settings().replySummaryPrompt(false))
        assertEquals(1,request.size);assertTrue(request.single().toText().endsWith(source))
        assertTrue(request.single().toText().contains("保留文件名"))
        val target = SummarySelection().target(ReasoningLevel.HIGH, useFixed = false)
        val p = replySummaryParams(target)
        assertTrue(p.tools.isEmpty());assertTrue(p.model.tools.isEmpty())
        assertTrue(p.customBody.isEmpty());assertNotEquals(p.sessionId, replySummaryParams(target).sessionId)
    }
    private class SummarySelection {
        val chat = Model(modelId = "chat")
        val fixed = Model(modelId = "fixed")
        private val owner = Assistant(chatModelId = chat.id, reasoningLevel = ReasoningLevel.HIGH)
        private val other = Assistant(chatModelId = fixed.id, reasoningLevel = ReasoningLevel.LOW)
        private val settings = Settings(
            providers = listOf(ProviderSetting.Codex(enabled = true, models = listOf(chat, fixed))),
            assistantId = other.id, assistants = listOf(other, owner), compressModelId = fixed.id,
        )
        private val conversation = Conversation(assistantId = owner.id, messageNodes = emptyList())

        fun target(level: ReasoningLevel?, useFixed: Boolean): ReplySummaryTarget {
            val config = level?.let { ConversationConfig(chatModelId = chat.id, reasoningLevel = it) }
            return checkNotNull(settings.replySummaryTarget(conversation.copy(config = config), useFixed, includeBody = false))
        }
    }

    @Test fun singleReplyFollowsEveryConversationLevelForBothModelChoices() {
        val selection = SummarySelection()
        for (useFixed in listOf(false, true)) {
            for (level in ReasoningLevel.entries) {
                val target = selection.target(level, useFixed)
                val params = replySummaryParams(target)
                assertEquals(if (useFixed) selection.fixed.id else selection.chat.id, params.model.id)
                assertEquals(level, params.reasoningLevel)
            }
        }
    }

    @Test fun singleReplyWithoutPinnedConfigUsesTheOwningAssistantNotTheActiveOne() {
        val selection = SummarySelection()
        for (useFixed in listOf(false, true)) {
            val target = selection.target(null, useFixed)
            assertEquals(ReasoningLevel.HIGH, replySummaryParams(target).reasoningLevel)
        }
    }

    @Test fun changingOnlyTheLevelInvalidatesTheOldSummaryTarget() {
        val selection = SummarySelection()
        for (useFixed in listOf(false, true)) {
            val selected = selection.target(ReasoningLevel.MAX, useFixed)
            assertTrue(selected.matches(selection.target(ReasoningLevel.MAX, useFixed)))
            assertFalse(selected.matches(selection.target(ReasoningLevel.XHIGH, useFixed)))
        }
    }

    @Test fun emptySourceCannotTriggerASummaryCall() {
        assertTrue(runCatching { replySummaryRequest("  ","something", Settings().replySummaryPrompt(false)) }.isFailure)
    }
    @Test fun cancellationDoesNotBringBackAnOldPreviewOrRepeatARequest() = kotlinx.coroutines.runBlocking {
        val work=ReplyDrafts(this);val id=kotlin.uuid.Uuid.random();val node=kotlin.uuid.Uuid.random()
        val started=kotlinx.coroutines.CompletableDeferred<Unit>();var sends=0
        assertTrue(work.start(id,node,msg,false,false) {
            sends++;started.complete(Unit);kotlinx.coroutines.awaitCancellation()
        })
        started.await()
        assertFalse(work.start(id,node,msg,false,false) { error("duplicate") })
        val old=work.items.value.getValue(id);work.dismiss(id,old.key)
        assertTrue(work.start(id,node,msg,true,true) { ReplySummaryDraft("new","test",null) })
        val next=work.items.value.getValue(id);next.job?.join();old.job?.join();work.dismiss(id,old.key)
        assertEquals(1,sends);assertEquals("new",work.items.value[id]?.draft?.text)
        assertNull(work.items.value[id]?.job)
    }
    @Test fun failedSummaryNeverBecomesAnApplicableDraft() = kotlinx.coroutines.runBlocking {
        val work=ReplyDrafts(this);val id=kotlin.uuid.Uuid.random()
        work.start(id,id,msg,false,true){ error("raw exception containing private data") }
        work.items.value[id]?.job?.join()
        val state=work.items.value.getValue(id)
        assertNull(state.draft);assertFalse(state.problem.isNullOrBlank());assertFalse(state.problem!!.contains("private data"))
    }
    @Test fun noInlineImageDataFromTextToolPayloadsAndServerJson() {
        val text="before data:image/png;base64,TE9OR0RBTUE= after"
        val local=msg.getTools().first().copy(input=text,output=listOf(UIMessagePart.Text(text)))
        val remote=UIMessagePart.ServerTool("srv","browse",output=kotlinx.serialization.json.JsonPrimitive(text),status=ServerToolStatus.COMPLETED)
        val result=msg.copy(parts=listOf(local,remote)).replySummarySource(false)
        assertFalse(result.contains("TE9OR0RBTUE"));assertTrue(result.contains("before"));assertTrue(result.contains("after"))
    }
}
