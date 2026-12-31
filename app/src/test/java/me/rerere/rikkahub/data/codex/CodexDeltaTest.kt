package me.rerere.rikkahub.data.codex

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CodexDeltaTest {
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
    private val ask = obj("""{"role":"user","content":"old"}""")
    private val call = obj("""{"type":"function_call","call_id":"call1","name":"test","arguments":"{}"}""")
    private val result = obj("""{"type":"function_call_output","call_id":"call1","output":"done"}""")
    private val say = obj("""{"role":"assistant","content":"yes"}""")
    private val response = obj("""{"id":"m1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"yes","annotations":[]}]}""")
    private val user = obj("""{"role":"user","content":"more"}""")
    private fun request(vararg items:JsonObject) = buildJsonObject {
        put("model","demo");put("store",false);put("stream",true);put("prompt_cache_key","same");put("input",JsonArray(items.toList()))
    }
    private fun end(vararg items:JsonObject) = buildJsonObject {
        put("type","response.completed");putJsonObject("response") {
            put("status","completed");put("id","r1");put("output",JsonArray(items.toList()))
        }
    }
    private fun continuation(vararg items:JsonObject) = CodexDelta(request(ask)).complete(end(*items))!!
    @Test fun firstPacketIsFullAndHasNoReference() {
        val m=CodexDelta(request(ask)).packet(null)
        assertEquals("response.create",m["type"]?.jsonPrimitive?.content);assertEquals(JsonArray(listOf(ask)),m["input"]);assertFalse("previous_response_id" in m)
    }
    @Test fun sameChatSendsAddedMessageOnly() {
        val p=CodexDelta(request(ask,say,user)).packet(continuation(response))
        assertEquals(JsonPrimitive("r1"),p["previous_response_id"]);assertEquals(JsonArray(listOf(user)),p["input"])
        assertEquals(JsonPrimitive("same"),p["prompt_cache_key"]);assertEquals(JsonPrimitive(false),p["store"])
    }
    @Test fun onlyMatchedToolResultTravels() {
        val p=CodexDelta(request(ask,call,result)).packet(continuation(call))
        assertEquals(JsonArray(listOf(result)),p["input"])
    }
    @Test fun changedInputOrToolNameOrIdOrOrderForcesFull() {
        val old=continuation(call)
        for(l in listOf(listOf(user,call,result),listOf(ask,JsonObject(call+("name" to JsonPrimitive("another"))),result),
                listOf(ask,call,JsonObject(result+("call_id" to JsonPrimitive("other")))),listOf(call,ask,result),listOf(ask,call),listOf(ask,call,user))){
            val p=CodexDelta(request(*l.toTypedArray())).packet(old)
            assertFalse("previous_response_id" in p);assertEquals(JsonArray(l),p["input"])
        }
    }
    @Test fun changeModelToolsReasoningOrCacheKeyInvalidatesReference() {
        for(k in listOf("model","tools","reasoning","prompt_cache_key","instructions","temperature")){
            val b=JsonObject(request(ask,say,user)+(k to JsonPrimitive("different")))
            assertFalse("previous_response_id" in CodexDelta(b).packet(continuation(response)))
        }
    }
    @Test fun incompleteAndUnconfirmedRepliesNeverBecomeAnchors() {
        val plan=CodexDelta(request(ask));val f=end(call);val out=f.getValue("response").jsonObject
        for(b in listOf(JsonObject(out-"id"),JsonObject(out-"output"),JsonObject(out+("status" to JsonPrimitive("incomplete"))),JsonObject(out+("id" to JsonPrimitive("")))))
            assertNull(plan.complete(JsonObject(f+("response" to b))))
        assertNull(plan.complete(JsonObject(f+("type" to JsonPrimitive("response.incomplete")))))
    }
    @Test fun exactReasoningAndToolAreKeptOnServer() {
        val rs=obj("""{"id":"rs","type":"reasoning","encrypted_content":"encrypted","summary":[]}""")
        val previous=continuation(rs,call)
        assertEquals(JsonArray(listOf(result)),CodexDelta(request(ask,rs,call,result)).packet(previous)["input"])
        assertFalse("previous_response_id" in CodexDelta(request(ask,JsonObject(rs-"encrypted_content"),call,result)).packet(previous))
    }
    @Test fun hundredBatchesHaveNoHistoryLossOrRepeatedMedia() {
        val big=obj("""{"role":"user","content":[{"type":"input_image","image_url":"data:image/jpeg;base64,${"A".repeat(40000)}"}]}""")
        val seq=mutableListOf(big);var anchor:CodexAnchor?=null;var full=0L;var sent=0L
        for(i in 0..100){
            val b=request(*seq.toTypedArray());val plan=CodexDelta(b);val pkt=plan.packet(anchor);val input=pkt["input"]!!.jsonArray
            assertEquals(listOf(seq.last()),input.toList());if(i>0)assertEquals(JsonPrimitive("r1"),pkt["previous_response_id"])
            full+=b.toString().length;sent+=pkt.toString().length
            val next=JsonObject(call+("call_id" to JsonPrimitive("c$i")))
            anchor=plan.complete(end(next));seq+=next;seq+=JsonObject(result+("call_id" to JsonPrimitive("c$i")))
        }
        println("synthetic 100 tool batches: full=$full sent=$sent");assertTrue(sent*10 < full)
    }
    @Test fun parallelToolsRequireAllResultsOnce() {
        val b=JsonObject(call+("call_id" to JsonPrimitive("b")));val r=JsonObject(result+("call_id" to JsonPrimitive("b")))
        val anchor=continuation(call,b)
        assertEquals(JsonArray(listOf(result,r)),CodexDelta(request(ask,call,b,result,r)).packet(anchor)["input"])
        assertFalse("previous_response_id" in CodexDelta(request(ask,call,b,result,result)).packet(anchor))
        assertFalse("previous_response_id" in CodexDelta(request(ask,call,b,result)).packet(anchor))
    }
    @Test fun onlyAccountWideQuotaEventsCount() {
        val e=obj("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":60.5,"window_minutes":300,"reset_at":4102444800},"secondary":{"used_percent":7.5,"window_minutes":10080}}}""")
        val u=codexTrafficQuota(e)!!;assertEquals(CodexUsageWindow(60.5,300,4102444800),u.primary);assertEquals(7.5,u.secondary!!.usedPercent,0.001)
        assertNull(codexTrafficQuota(JsonObject(e+("metered_limit_name" to JsonPrimitive("images")))))
        assertNull(codexTrafficQuota(JsonObject(e+("type" to JsonPrimitive("not.usage")))))
        assertNull(codexTrafficQuota(obj("""{"type":"codex.rate_limits","rate_limits":{"secondary":{"used_percent":-2}}}""")))
    }
}
