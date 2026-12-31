package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.core.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test

class CodexHistoryReceiptTest {
    private fun reader() = ResponseApiStreamDecoder().apply { codexReceipt = true; codexReplay = true; trace = CodexInputTrace() }
    private fun ResponseApiStreamDecoder.decode(s:String) = accept(SseEvent(data=s)).chunks
    private fun close(output:String, status:String="completed") =
        """{"type":"response.completed","response":{"id":"ok","status":"$status","output":[$output]}}"""
    private fun merged(parts:List<StreamChunk>, prior:UIMessage=UIMessage.user("go")):UIMessage {
        val h=StreamChunkHandler(); return parts.fold(listOf(prior)){list,c->h.handle(list,c)}.last()
    }
    @Test fun doneWithoutSummaryCanReceiveCipherInTerminalOnlyForItsOwnBatch() {
        val d=reader()
        val hist=UIMessage.assistant("").copy(parts=listOf(UIMessagePart.Reasoning("",metadata=OpenAIReasoningMetadata("r","old").toMetadata())))
        val chunks=d.decode("""{"type":"response.output_item.done","item":{"type":"reasoning","id":"r"}}""") +
            d.decode(close("""{"type":"reasoning","id":"r","encrypted_content":"new"}"""))
        val m=merged(chunks,hist)
        assertEquals(listOf("old","new"),m.parts.map{it.metadataAs<OpenAIReasoningMetadata>()?.encryptedContent})
    }
    @Test fun addedCipherIsNotErasedBySparseDoneOrConflictingTerminal() {
        val d=reader(); val chunks=d.decode("""{"type":"response.output_item.added","item":{"type":"reasoning","id":"r","encrypted_content":"first"}}""") +
            d.decode("""{"type":"response.output_item.done","item":{"type":"reasoning","id":"r"}}""")+
            d.decode(close("""{"type":"reasoning","id":"r","encrypted_content":"conflict"}"""))
        assertEquals("first",merged(chunks).parts.single().metadataAs<OpenAIReasoningMetadata>()?.encryptedContent)
    }
    @Test fun unrelatedTerminalOutputCannotRewritePreviouslyExecutedCalls() {
        val d=reader()
        val prior=UIMessage.assistant("a").copy(parts=listOf(UIMessagePart.Tool("c","test","{}",listOf(UIMessagePart.Text("original")))))
        val chunks=d.decode(close("""{"type":"function_call_output","call_id":"c","output":"new"}"""))
        assertEquals(prior.parts,merged(chunks,prior).parts)
    }
    @Test fun toolResultNeverAuthorizesAnythingFromAnIncompleteBatch() {
        val d=reader();d.decode("""{"type":"response.output_item.added","item":{"type":"function_call","id":"f","call_id":"c","name":"file"}}""")
        val r=runCatching { d.decode(close("""{"type":"function_call_output","call_id":"c","output":"bad"}""","failed")) }
        assertTrue(r.isFailure)
    }
    @Test fun droppedReasoningOnlyReportedOnExplicitEvidence() {
        val t=CodexInputTrace()
        t.prepared(Json.parseToJsonElement("""{"input":[{"role":"user"},{"type":"function_call_output"},{"type":"reasoning"}]}""").jsonObject,210L)
        val d=reader().apply { trace = t }
        d.decode("""{"type":"response.completed","response":{"status":"completed","input_transformations":[{"action":"removed","type":"reasoning","reason":"prefix_mismatch","id":"hidden"},{"action":"removed","type":"reasoning","reason":"prefix_mismatch","id":"hidden"},{"action":"removed","type":"reasoning","reason":"new-private-message","id":"another"},{"action":"kept","type":"reasoning"},null]}}""")
        val receipt=t.snapshot()!!
        assertEquals(3,receipt.items);assertEquals(1,receipt.tools);assertEquals(1,receipt.reasoning);assertEquals(210L,receipt.bytes)
        assertEquals(mapOf("prefix_mismatch" to 1,"other" to 1),receipt.removed)
        assertFalse(Json.encodeToString(receipt).contains("private"));assertFalse(Json.encodeToString(receipt).contains("hidden"))
        assertNull(Json.decodeFromString<BillingRequest>("""{"i":14,"c":3}""").contextEvidence)
    }
    @Test fun omittedBadAndEmptyReportsAreNotRemoval() {
        for (extra in listOf("",",\"input_transformations\":[]",",\"input_transformations\":false",",\"input_transformations\":[{\"type\":\"reasoning\",\"reason\":{}}]")) {
            val meter=CodexInputTrace();meter.prepared(buildJsonObject { putJsonArray("input"){} },40L)
            val d=reader().apply { trace=meter }
            val result=d.decode("""{"type":"response.completed","response":{"status":"completed"$extra}}""")
            assertTrue(result.last() is StreamChunk.Finish)
            assertTrue(meter.snapshot()!!.removed.isEmpty())
        }
    }
}
