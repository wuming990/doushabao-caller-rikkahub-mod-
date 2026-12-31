package me.rerere.rikkahub.data.codex

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DeltaCompatibilityTest {
    private fun obj(raw:String) = Json.parseToJsonElement(raw).jsonObject
    private val initial=obj("""{"role":"user","content":"read A"}""")
    private val fc=obj("""{"type":"function_call","name":"read","call_id":"call1","arguments":"{}"}""")
    private val result=obj("""{"type":"function_call_output","call_id":"call1","output":"A content"}""")
    private val a=obj("""{"role":"assistant","content":"line 1 line 2"}""")
    private val split=obj("""{"type":"message","role":"assistant","content":[{"type":"output_text","text":"line 1 "},{"type":"output_text","text":"line 2"}]}""")
    private val reason=obj("""{"type":"reasoning","id":"rid1","summary":[{"type":"summary_text","text":"brief"}]}""")
    private val search=obj("""{"type":"web_search_call","id":"s1","status":"completed","action":{"type":"search","query":"test"}}""")
    private fun request(vararg rows:JsonObject) = CodexDelta(buildJsonObject {put("input",JsonArray(listOf(initial)+rows));put("model","test")})
    private fun event(rows:List<JsonObject>, extra:String="") = obj("""{"type":"response.completed","response":{"id":"id1","output":${JsonArray(rows)}$extra}}""")
    private fun verify(out:List<JsonObject>, next:List<JsonObject>,success:Boolean=true) {
        val anchor=request().complete(event(out+fc,",\"status\":\"completed\""))
        val pkt=request(*(next+fc+result).toTypedArray()).packet(anchor)
        if(success){ assertEquals(JsonPrimitive("id1"),pkt["previous_response_id"]);assertEquals(JsonArray(listOf(result)),pkt["input"]) }
        else { assertFalse("previous_response_id" in pkt);assertEquals(JsonArray(listOf(initial)+next+fc+result),pkt["input"]) }
    }
    @Test fun oneCompletionCanContainMultipleParts() {verify(listOf(split),listOf(a))}
    @Test fun orderedTextArrayAndTwoMessagesMatch() {
        val parts=split.getValue("content").jsonArray
        val pair=parts.map { JsonObject(split+("content" to JsonArray(listOf(it)))) }
        verify(pair,listOf(a));verify(pair,listOf(JsonObject(a+("content" to parts))))
        verify(pair.reversed(),listOf(a),false)
    }
    @Test fun changedPrefixNeverConnects(){verify(listOf(split),listOf(JsonObject(a+("content" to JsonPrimitive("line 1line 2")))),false)}
    @Test fun summaryOnlyReasonCanContinueExactly(){verify(listOf(reason),listOf(reason));verify(listOf(reason),listOf(JsonObject(reason+("id" to JsonPrimitive("rid2")))),false)}
    @Test fun searchNeedsExactReplayView(){verify(listOf(search),listOf(search));verify(listOf(search),listOf(JsonObject(search - "action")),false)}
    @Test fun completedEnvelopeCanSupplyOmittedStatus(){assertNotNull(request().complete(event(listOf(fc))))}
    @Test fun unconfirmedOutputNeverAuthorizesContinuation(){
        for (extra in listOf(",\"status\":\"incomplete\"",",\"status\":\"failed\"",",\"error\":{}",",\"incomplete_details\":{}",",\"status\":false")) assertNull(request().complete(event(listOf(fc),extra)))
        assertNull(request().complete(event(listOf(obj("""{"type":"unknown"}"""),fc))))
        assertNull(request().complete(event(listOf(fc,fc))))
    }
    @Test fun oneSparseEndingUsesMatchingFullEarlierItem(){
        val encrypted=JsonObject(reason+("encrypted_content" to JsonPrimitive("abc")))
        val old=request().complete(event(listOf(reason,fc),",\"status\":\"completed\""),listOf(encrypted,fc))
        assertEquals(JsonPrimitive("id1"),request(encrypted,fc,result).packet(old)["previous_response_id"])
        assertFalse("previous_response_id" in request(reason,fc,result).packet(old))
    }
    @Test fun rejectsChangedToolOrUnrelatedOutputs(){verify(listOf(search),listOf(search,a),false);verify(listOf(reason,split),listOf(a,reason),false)}
    @Test fun emptyRedundantStatusesAreNotFailures() {
        val item = JsonObject(split + ("status" to JsonNull))
        val call = JsonObject(fc + ("status" to JsonNull))
        val done = event(listOf(item, call), ",\"status\":\"completed\"")
        val old = request().complete(JsonObject(done + ("status" to JsonNull)), listOf(item, call))
        assertEquals(JsonPrimitive("id1"),request(a,fc,result).packet(old)["previous_response_id"])
        assertNull(request().complete(done, listOf(JsonObject(call + ("status" to JsonPrimitive("failed"))))))
    }
    @Test fun blankOrContradictoryResultsNeverContinue() {
        for (state in listOf("", "in_progress", "incomplete", "failed", "cancelled")) {
            val bad = JsonObject(fc + ("status" to JsonPrimitive(state)))
            assertNull(request().complete(event(listOf(bad), ",\"status\":\"completed\"")))
        }
    }
}
