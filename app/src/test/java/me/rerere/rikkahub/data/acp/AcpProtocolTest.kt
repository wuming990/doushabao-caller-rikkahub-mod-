package me.rerere.rikkahub.data.acp

import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AcpProtocolTest {
    private fun obj(body: String) = Json.parseToJsonElement(body).jsonObject
    private fun user(text: String) = UIMessage(role=MessageRole.USER,parts=listOf(UIMessagePart.Text(text)))
    @Test fun dynamicModelUsesIdNotNameOrFirst() {
        val cfg = obj("""{"configOptions":[{"id":"model","type":"select","options":[{"value":"id-a","name":"同名"},{"value":"id-b","name":"同名"}]}]}""")
        assertEquals(listOf("id-a","id-b"), acpModels(cfg).map { it.modelId })
        assertTrue(runCatching { selectAcpModel(cfg,"not-present") }.isFailure)
        assertEquals("id-b", selectAcpModel(cfg,"id-b"))
    }
    @Test fun groupedAndLegacyChoices() {
        val cfg = obj("""{"configOptions":[{"id":"model","options":[{"name":"group","options":[{"value":"b","name":"B"}]}]}]}""")
        assertEquals("B",acpModels(cfg).single().displayName)
        assertEquals("x",acpModels(obj("""{"models":{"availableModels":[{"modelId":"x","name":"Y"}]}}""")).single().modelId)
    }
    @Test fun doNotPretendUnsupportedMaxIsEnabled() {
        val cfg = obj("""{"configOptions":[{"id":"thought_level","options":[{"value":"LEVEL_HIGH","name":"High"}]}]}""")
        assertEquals("LEVEL_HIGH",acpEffort(cfg,ReasoningLevel.HIGH))
        assertNull(acpEffort(cfg,ReasoningLevel.AUTO))
        assertTrue(runCatching { acpEffort(cfg,ReasoningLevel.MAX) }.isFailure)
    }
    @Test fun rejectsMissingUsageAndDoesNotBillContextWindow() {
        assertNull(acpUsage(obj("""{"used":331,"size":400000}""")))
        val u=acpUsage(obj("""{"usage":{"inputTokens":30,"outputTokens":11,"totalTokens":41,"cachedReadTokens":19,"thoughtTokens":3}}"""))!!
        assertEquals(30,u.promptTokens); assertEquals(11,u.completionTokens);assertEquals(41,u.totalTokens);assertEquals(19,u.cachedTokens)
    }
    @Test fun historyReuseRequiresIdenticalPrefixAndAnswer() {
        val first=user("before"); val reply=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Text("A")))
        val next=user("after");val all=listOf(first,reply,next)
        val checkpoint=AcpSaved("id",acpHash(listOf(first)),"A".fingerprint())
        assertTrue(checkpoint.matches(all))
        assertFalse(checkpoint.matches(listOf(first.copy(parts=user("compacted").parts),reply,next)))
        assertFalse(checkpoint.matches(listOf(first,reply.copy(parts=user("edited").parts),next)))
        assertFalse(checkpoint.matches(listOf(next)))
        assertFalse(checkpoint.matches(listOf(first,user("A"),next)))
    }
    @Test fun neverMakeCodexPrivateVideoOrFilesOutsideUploadsAvailable() {
        val root=Files.createTempDirectory("media").toFile();val hidden=File.createTempFile("private",".mp4",root.parentFile)
        val allowed=File(root,"file.mp4").apply { writeText("vid") }
        val video=UIMessagePart.Video(allowed.toURI().toString(),buildJsonObject {put("codexVideoOwner","opaque")})
        assertTrue(runCatching { acpMedia(video,listOf(root)) }.isFailure)
        assertTrue(runCatching { acpMedia(UIMessagePart.Video(hidden.toURI().toString()),listOf(root)) }.isFailure)
        val body=acpMedia(video.copy(metadata=null),listOf(root))!!
        assertEquals("dmlk",body["resource"]!!.jsonObject["blob"]!!.jsonPrimitive.content)
    }
    @Test fun noReasoningInVisibleHistoryAndNoRemoteDownloads() {
        val a=user("hi").copy(parts=listOf(UIMessagePart.Text("hi"),UIMessagePart.Reasoning("not history")))
        assertFalse(acpPrompt(listOf(a),emptyList(),false).toString().contains("not history"))
        assertTrue(runCatching { acpMedia(UIMessagePart.Image("https://example.invalid/"),emptyList()) }.isFailure)
        val image=acpMedia(UIMessagePart.Image("data:image/png;base64,AQID"),emptyList())!!
        assertEquals("AQID",image["data"]!!.jsonPrimitive.content)
    }
    @Test fun toolsReportedByGoogleAreNotClientRequests() {
        val events=AcpEvents("test")
        val call=events.read(obj("""{"sessionUpdate":"tool_call","toolCallId":"id","title":"inspect","status":"in_progress"}"""))
        assertTrue(call.first() is StreamChunk.ServerToolStart)
        val done=events.read(obj("""{"sessionUpdate":"tool_call_update","toolCallId":"id","status":"completed"}"""))
        assertTrue(done.last() is StreamChunk.ServerToolEnd)
        assertFalse((call+done).any { it is StreamChunk.ToolCallStart })
    }
    @Test fun differentConversationsNeverReceiveOneAnothersApproval() = kotlinx.coroutines.runBlocking {
        val answer=kotlinx.coroutines.CompletableDeferred<JsonObject?>()
        val item=AcpQuestion("first","title","details", emptyList(),answer)
        AcpQuestions.add(item);try { assertNull(AcpQuestions.forChat("other"));assertSame(item,AcpQuestions.forChat("first")) } finally { AcpQuestions.remove(item) }
        assertNull(AcpQuestions.forChat("first"))
    }
}
