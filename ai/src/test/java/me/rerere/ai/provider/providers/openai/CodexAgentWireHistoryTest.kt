package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CodexAgentCache
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
import me.rerere.ai.provider.withCodexAgentCache
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

/** Compare actual serialized requests, not an estimate of the server's hit rate. */
class CodexAgentWireHistoryTest {
    private val api = ResponseAPI(OkHttpClient())
    private val first = UIMessage.user("Synthetic task")
    private val a = call("A", "A".repeat(28000))
    private val b = call("B", "from B")
    private val c = call("C", "from C")
    private fun call(id: String, result: String) = UIMessagePart.Tool(id, "read_file", "{}", listOf(UIMessagePart.Text(result)))
    private fun wire(trace: CodexAgentCache?, vararg parts: UIMessagePart): JsonArray {
        val msg = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
        return api.buildRequestBody(CODEX_CAPABILITIES, listOf(first, msg),
            TextGenerationParams(model = Model(modelId = "synthetic"), sessionId = "parent").withCodexAgentCache(trace), true).getValue("input").jsonArray
    }
    private fun calls(input: JsonArray) = input.mapNotNull { it.jsonObject["type"]?.jsonPrimitive?.content?.let { type -> type + ":" + it.jsonObject.getValue("call_id").jsonPrimitive.content } }
    @Test fun sequentialToolOnlyStepsPreserveEveryPreviouslySentInputItem() {
        val m = CodexAgentCache("child")
        val one = wire(m, a)
        val two = wire(m, a, b)
        assertEquals(one.toList(), two.take(one.size))
        assertEquals(listOf("function_call:A", "function_call_output:A", "function_call:B", "function_call_output:B"), calls(two))
    }
    @Test fun realParallelBatchIsNotSplitAndItsResultsRemainAheadOfTheNextBatch() {
        val m = CodexAgentCache("child"); val parallel = wire(m, a, b)
        assertEquals(listOf("function_call:A", "function_call:B", "function_call_output:A", "function_call_output:B"), calls(parallel))
        val next = wire(m, a, b, c); assertEquals(parallel.toList(), next.take(parallel.size))
        assertEquals(listOf("function_call:C", "function_call_output:C"), calls(next).takeLast(2))
    }
    @Test fun replayOfTheSameRequestDoesNotCreateAnotherBatchOrDuplicateItems() {
        val m = CodexAgentCache("child"); wire(m, a); val firstSend = wire(m, a, b)
        assertEquals(firstSend, wire(m, a, b)); assertEquals(4, calls(firstSend).size)
    }
    @Test fun aNewSiblingDoesNotInheritAnotherAgentsToolIds() {
        val previous = CodexAgentCache("same-route"); wire(previous, a); wire(previous, a, b)
        assertEquals(listOf("function_call:A", "function_call:B", "function_call_output:A", "function_call_output:B"), calls(wire(CodexAgentCache("same-route"), a, b)))
    }
    @Test fun normalRequestsAndSeparatedTextKeepTheirOriginalBehavior() {
        wire(null, a); assertEquals(listOf("function_call:A", "function_call:B", "function_call_output:A", "function_call_output:B"), calls(wire(null, a, b)))
        val m = CodexAgentCache("child"); val one = wire(m, a); val separated = wire(m, a, UIMessagePart.Text("now B"), b)
        assertEquals(one.toList(), separated.take(one.size));assertTrue(separated.toString().contains("now B"))
    }
}
