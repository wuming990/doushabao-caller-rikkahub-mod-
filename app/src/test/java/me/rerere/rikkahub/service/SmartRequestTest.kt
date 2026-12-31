package me.rerere.rikkahub.service

import android.content.ContextWrapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test
import sun.misc.Unsafe
import kotlin.uuid.Uuid

class SmartRequestTest {
    private val chat=Model(modelId="gpt-6.3-astra",abilities=listOf(ModelAbility.REASONING, ModelAbility.TOOL))
    private val fixed=chat.copy(id=Uuid.random(),customHeaders=listOf(CustomHeader("Fixed","1")))
    private val codex=ProviderSetting.Codex(models=listOf(chat),enabled=true)
    private val another=ProviderSetting.Codex(models=listOf(fixed),enabled=true)
    private val a=Assistant(chatModelId=chat.id,reasoningLevel=ReasoningLevel.LOW,contextMessageLimit=1,
        systemPrompt="only original chat",customHeaders=listOf(CustomHeader("X-App","ok")),
        customBodies=listOf(CustomBody("custom",JsonPrimitive(1)),CustomBody("excluded",JsonPrimitive(2),excludedProviderIds=setOf(codex.id))))
    private val s=Settings(assistants=listOf(a),providers=listOf(codex,another),compressModelId=fixed.id)
    private val c=Conversation(assistantId=a.id, config=ConversationConfig(chatModelId=chat.id,reasoningLevel=ReasoningLevel.HIGH),
        messageNodes=listOf(UIMessage.user("first").toMessageNode(),UIMessage.assistant("done").toMessageNode(),UIMessage.user("last").toMessageNode()))
    private val fake=Tool("read","fixture",execute={error("must not execute")})
    private val turn=ChatTurnContext(s,s.getAssistantOf(c),chat,codex,c.id,null,null,emptyList(),listOf(fake))
    private val factory=run {
        val cls=ChatRequestFactory::class.java
        val u=Unsafe::class.java.getDeclaredField("theUnsafe").apply{isAccessible=true}.get(null) as Unsafe
        (u.allocateInstance(cls) as ChatRequestFactory).also { f ->
            cls.getDeclaredField("context").apply { isAccessible=true }.set(f,ContextWrapper(null))
            cls.getDeclaredField("inputTransformers").apply { isAccessible=true }.set(f, emptyList<Any>())
        }
    }
    @Test fun sameCodexTargetUsesClassicAssemblyWithoutApplyingChatMessageLimit()=runBlocking {
        val target = s.smartRequestTarget(c,CompressionModelSource.CURRENT_CHAT)
        assertTrue(target.shareChatRequest)
        val step=factory.smartStep(target,smartCompressionHistory(c),"{smart}") { turn }
        val normal=factory.compressionStep(turn,c.currentMessages,true)
        assertEquals(normal.params.copy(maxTokens=null),step.params)
        assertEquals(normal.messages.map { it.toText() }+"{smart}",step.messages.map {it.toText()})
        assertEquals(listOf("first","done","last","{smart}"),step.messages.filterNot {it.isSynthetic}.map {it.toText()})
        assertEquals(ReasoningLevel.HIGH,step.params.reasoningLevel)
        assertEquals(listOf("custom"),step.params.customBody.map { it.key })
        assertEquals(listOf("X-App"),step.params.customHeaders.map { it.name })
        assertEquals(listOf("read"),step.params.tools.map {it.name}); assertEquals(c.id.toString(),step.params.sessionId)
    }
    @Test fun anotherFixedModelOfTheSameNameNeverReceivesAssistantToolsOrPrivateHeaders()=runBlocking {
        val target=s.smartRequestTarget(c,CompressionModelSource.FIXED)
        assertFalse(target.shareChatRequest)
        val step=factory.smartStep(target,smartCompressionHistory(c),"smart") { error("wrong route") }
        assertEquals(fixed.id,step.params.model.id);assertEquals(another.id,target.provider.id)
        assertEquals(ReasoningLevel.HIGH,step.params.reasoningLevel)
        assertEquals(listOf("Fixed"),step.params.customHeaders.map { it.name })
        assertTrue(step.params.tools.isEmpty() && step.params.customBody.isEmpty())
        assertEquals(listOf("first","done","last","smart"),step.messages.map {it.toText()})
    }
    @Test fun fixedSameIdStillUsesTheConversationSettings() {
        assertTrue(s.copy(compressModelId=chat.id).smartRequestTarget(c,CompressionModelSource.FIXED).shareChatRequest)
        assertEquals(ReasoningLevel.LOW,s.smartRequestTarget(c.copy(config=null),CompressionModelSource.CURRENT_CHAT).assistant.reasoningLevel)
        assertTrue(runCatching { s.copy(compressModelId=Uuid.random()).smartRequestTarget(c,CompressionModelSource.FIXED) }.isFailure)
    }
    @Test fun redirectOrReasoningEditInvalidatesPreparedRequest() {
        val t=s.smartRequestTarget(c,CompressionModelSource.CURRENT_CHAT)
        val switched=c.copy(config=c.config!!.copy(reasoningLevel=ReasoningLevel.OFF))
        assertFalse(t.matches(s.smartRequestTarget(switched,CompressionModelSource.CURRENT_CHAT)))
        val rerouted=s.copy(providers=listOf(codex.copy(models=listOf(chat.copy(providerOverwrite=another))),another))
        assertFalse(t.matches(rerouted.smartRequestTarget(c,CompressionModelSource.CURRENT_CHAT)))
    }
    @Test fun halfFinishedTextOrAnActionIsNotASummary()=runBlocking {
        for (reason in listOf(null,"incomplete:max_output_tokens","length","content_filter","failed","tool_calls","MAX_TOKENS")) {
            val result=runCatching {flowOf(StreamChunk.TextDelta("t","half"),StreamChunk.Finish(reason)).readSmartSummary(chat)}
            assertTrue(result.isFailure)
        }
        val tool=runCatching { flowOf(StreamChunk.TextDelta("t","starting"),StreamChunk.ToolCallStart("c","read"),StreamChunk.Finish("completed")).readSmartSummary(chat) }
        assertTrue(tool.isFailure)
        assertEquals("fresh",flowOf(StreamChunk.TextSnapshot("t","early"),StreamChunk.TextSnapshot("t","fresh"), StreamChunk.Finish("stop")).readSmartSummary(chat))
        assertEquals("ok",flowOf(StreamChunk.TextDelta("t","ok"),StreamChunk.Finish("STOP",terminatedWithoutSentinel=true)).readSmartSummary(chat))
    }
    @Test fun refusalIsNeverTreatedAsExcessHistoryAndARealLimitCannotEatLastInput() {
        assertFalse(IllegalStateException("model is not supported when using Codex with a ChatGPT account. context window 1m").canShortenSmartInput(4))
        assertFalse(CancellationException("context length").canShortenSmartInput(5))
        assertFalse(IllegalStateException("context length").canShortenSmartInput(1))
        assertTrue(IllegalStateException("maximum context length exceeded").canShortenSmartInput(2))
    }
    @Test fun missingFinalFrameKeepsFailureAndCancellation()=runBlocking {
        assertTrue(runCatching { flowOf(StreamChunk.TextDelta("t","bad")).readSmartSummary(chat) }.isFailure)
        val cancel=CancellationException("user")
        val result=runCatching { kotlinx.coroutines.flow.flow<StreamChunk> { throw cancel }.readSmartSummary(chat) }
        assertSame(cancel,result.exceptionOrNull())
    }

    @Test fun sourceChangeIncludesCustomPromptAndActiveDirectory() {
        assertFalse(c.copy(customSystemPrompt="new").acceptsSummarySource(c))
        assertFalse(c.copy(workspaceCwd="/new").acceptsSummarySource(c))
        assertFalse(c.copy(modeInjectionIds=setOf(Uuid.random())).acceptsSummarySource(c))
        assertFalse(c.copy(lorebookIds=setOf(Uuid.random())).acceptsSummarySource(c))
    }
    @Test fun completionCannotHideAnActionOrOverrideAnIncompleteEvent() = runBlocking {
        for (terminal in listOf(
            """{"type":"response.completed","response":{"status":"completed","id":"r","output":[{"type":"function_call","name":"read","call_id":"c","arguments":"{}"}]}}""",
            """{"type":"response.incomplete","response":{"status":"completed"}}""",
        )) {
            val ep=me.rerere.rikkahub.data.codex.CodexSocketTest.Endpoint(emptyList(),true) {
                listOf("""{"type":"response.output_text.delta","item_id":"m","delta":"let me check"}""",terminal)
            }
            try {
                val opts=ep.opts.copy().apply { codexInputTrace=CodexInputTrace(summary=true) }
                val result=runCatching { ep.provider.streamText(ep.prefs,ep.first,opts).readSmartSummary(ep.model) }
                assertTrue(result.isFailure); assertEquals(1,ep.sent.size)
            }finally {ep.close()}
        }
    }

    @Test fun finalCallOnlyInDoneAlsoCannotBeSavedAsASummary() = runBlocking {
        val ep=me.rerere.rikkahub.data.codex.CodexSocketTest.Endpoint(emptyList(),true) {
            listOf("""{"type":"response.output_text.delta","item_id":"m","delta":"one moment"}""",
                """{"type":"response.output_item.done","item":{"type":"function_call","call_id":"c","id":"f","name":"read","status":"completed"}}""",
                """{"type":"response.completed","response":{"status":"completed","id":"r"}}""")
        }
        try {
            val opts=ep.opts.copy().apply { codexInputTrace=CodexInputTrace(summary=true) }
            assertTrue(runCatching { ep.provider.streamText(ep.prefs,ep.first,opts).readSmartSummary(ep.model) }.isFailure)
            assertEquals(1,ep.sent.size)
        } finally { ep.close() }
    }
}
