package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatServiceTest {
    @Test fun failedForkOnlyDiscardsTheNewPartialCopies() = kotlinx.coroutines.runBlocking {
        val copied=mutableListOf<String>()
        val discarded=mutableListOf<String>()
        val fail=runCatching { stageForkCopies(listOf("a","a","b"), copy={ url ->
            if (url=="b") throw java.io.IOException("missing")
            "copy-$url".also(copied::add)
        }, rollback={discarded.addAll(it)}) }
        assertTrue(fail.isFailure);assertEquals(listOf("copy-a"),copied);assertEquals(copied,discarded)
        val done=stageForkCopies(listOf("a","a"),copy={"new-$it"},rollback={error("success must retain copies")})
        assertEquals(mapOf("a" to "new-a"),done)
    }

    @Test fun nestedFilesHaveIndependentLifetimesInActualForkPath() {
        val original=me.rerere.ai.ui.UIMessagePart.Tool("key","workspace_publish_file","{}",output=listOf(
            me.rerere.ai.ui.UIMessagePart.Image("file:///upload/original.png"),
            me.rerere.ai.ui.UIMessagePart.Image("https://example.org/demo.png")))
        var copies=0
        val branch=original.copyForkAttachment { copies++; "file:///upload/copy.png" } as me.rerere.ai.ui.UIMessagePart.Tool
        assertEquals(1,copies)
        assertEquals("file:///upload/original.png",(original.output[0] as me.rerere.ai.ui.UIMessagePart.Image).url)
        assertEquals("file:///upload/copy.png",(branch.output[0] as me.rerere.ai.ui.UIMessagePart.Image).url)
        assertEquals(original.output[1],branch.output[1])
        assertTrue(runCatching { original.copyForkAttachment { null } }.isFailure)
        assertTrue(runCatching { original.copyForkAttachment { it } }.isFailure)
    }
    @Test
    fun `custom auto compression threshold is the direct trigger value`() {
        val assistant = Assistant(
            enableAutoCompress = true,
            autoCompressTriggerTokens = 100_000,
        )

        assertFalse(shouldAutoCompressAtTokenCount(assistant, 99_999))
        assertTrue(shouldAutoCompressAtTokenCount(assistant, 100_000))
        assertTrue(shouldAutoCompressAtTokenCount(assistant, 120_000))
    }

    @Test
    fun `fork title increments existing numeric suffix instead of stacking`() {
        assertEquals("Chat(2)", forkConversationTitle("Chat(1)", emptySet()))
        assertEquals("Chat(4)", forkConversationTitle("Chat(1)", setOf("Chat(2)", "Chat(3)")))
        assertEquals("Chat(1)", forkConversationTitle("Chat", emptySet()))
        assertEquals("Chat(2)", forkConversationTitle("Chat", setOf("Chat(1)")))
        assertEquals("Chat(abc)(1)", forkConversationTitle("Chat(abc)", emptySet()))
    }

    @Test
    fun `background generation params include model custom request configuration`() {
        val headers = listOf(CustomHeader(name = "X-Gateway-Token", value = "test-token"))
        val bodies = listOf(CustomBody(key = "gateway_mode", value = JsonPrimitive("strict")))
        val model = Model(
            modelId = "custom-chat-model",
            customHeaders = headers,
            customBodies = bodies,
        )

        val conversationId = Uuid.random()
        val params = backgroundTextGenerationParams(model, conversationId)

        assertEquals(model, params.model)
        assertEquals(ReasoningLevel.AUTO, params.reasoningLevel)
        assertEquals(headers, params.customHeaders)
        assertEquals(bodies, params.customBody)
        assertEquals(conversationId.toString(), params.sessionId)
    }

    @Test
    fun `compaction inherits assistant MAX and does not cap summary output`() {
        val model = Model(modelId = "deepseek-v4-flash")
        val assistant = Assistant(reasoningLevel = ReasoningLevel.MAX)

        val params = compressionTextGenerationParams(model, assistant)

        assertEquals(ReasoningLevel.MAX, params.reasoningLevel)
        assertNull(params.maxTokens)
    }

    @Test
    fun `compaction inherits non-MAX assistant level untouched`() {
        val params = compressionTextGenerationParams(
            model = Model(modelId = "test"),
            assistant = Assistant(reasoningLevel = ReasoningLevel.MEDIUM),
        )

        assertEquals(ReasoningLevel.MEDIUM, params.reasoningLevel)
        assertNull(params.maxTokens)
    }

    @Test
    fun `external web search is disabled when assistant preference is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model()

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `external web search is enabled when assistant preference is enabled`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model()

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search suppresses enabled external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `built-in search remains exclusive when external web search is disabled`() {
        val assistant = Assistant(enableWebSearch = false)
        val model = Model(tools = setOf(BuiltInTools.Search))

        assertFalse(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `unrelated built-in tools do not suppress external web search`() {
        val assistant = Assistant(enableWebSearch = true)
        val model = Model(tools = setOf(BuiltInTools.UrlContext))

        assertTrue(shouldUseExternalWebSearch(assistant, model))
    }

    @Test
    fun `fork conversation inherits folder and workspace context`() {
        val source = Conversation(
            assistantId = Uuid.random(),
            title = "Source conversation",
            messageNodes = emptyList(),
            workspaceCwd = "/workspace/project",
            folderId = Uuid.random(),
        )

        val fork = createForkConversation(source, emptyList())

        assertNotEquals(source.id, fork.id)
        assertEquals(source.assistantId, fork.assistantId)
        assertEquals(source.workspaceCwd, fork.workspaceCwd)
        assertEquals(source.folderId, fork.folderId)
        assertEquals("Source conversation(1)", fork.title)
        assertFalse(fork.isPinned)
    }
}
