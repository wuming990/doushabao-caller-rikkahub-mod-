package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ResponseKeyCycleTest {
    private val done = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"}}\n\n"
    private val quota = "data: {\"type\":\"error\",\"error\":{\"message\":\"inference tpm exhausted\"}}\n\n"
    private val part = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"yes\"}\n\n"
    private val full = """{"status":"completed","output":[{"type":"message","id":"m","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}"""
    private val input = listOf(UIMessage.user("test"))
    private val params = TextGenerationParams(model = Model(modelId = "unit"))
    private class First : KeyRoulette {
        val failed = CopyOnWriteArrayList<String>()
        override fun next(keys: String, providerId: String) = keys.split(Regex("[\\s,，、;；]+" )).first()
        override fun markFailed(providerId: String, key: String) { failed.add(key) }
    }
    private class Wire(val replies: List<Pair<Int,String>>, keys: String = "aa，bb cc,aa") {
        val setting = ProviderSetting.OpenAI(baseUrl="https://fixture.invalid/v1",apiKey=keys,useResponseApi=true)
        val auth = CopyOnWriteArrayList<String>()
        val roulette = First()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            auth += req.headers.values("Authorization").joinToString("|")
            val (code,body)=replies.getOrNull(auth.size-1) ?: (400 to "unexpected")
            val mime=if(body.startsWith("data:")) "text/event-stream" else "application/json"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
                .header("Content-Type",mime).body(body.toResponseBody(mime.toMediaType())).build()
        }.build()
        val api = ResponseAPI(client,roulette)
    }
    private fun checkWire(vararg replies:Pair<Int,String>,keys:String="aa，bb cc,aa", test:suspend Wire.()->Unit) {
        val wire=Wire(replies.toList(),keys)
        try { runBlocking { withTimeout(8000) { wire.test() } } }
        finally { wire.client.dispatcher.executorService.shutdown();wire.client.connectionPool.evictAll() }
    }
    private suspend fun Wire.collectOnce() = api.streamText(setting,input,params).toList()
    private val three = listOf("Bearer aa", "Bearer bb", "Bearer cc")

    @Test fun singleKeyReachesStream() = checkWire(200 to done, keys="aa") {
        assertTrue(collectOnce().isNotEmpty()); assertEquals(listOf("Bearer aa"),auth)
    }
    @Test fun streamingRotatesPhysicalHeaderOncePerDistinctKey() = checkWire(401 to "bad",429 to "busy",200 to done) {
        collectOnce();assertEquals(three,auth);assertEquals(listOf("aa","bb"),roulette.failed)
    }
    @Test fun nonStreamingRotatesOnlySentKeys() = checkWire(403 to "denied",402 to "quota",200 to full) {
        api.generateText(setting,input,params);assertEquals(three,auth);assertEquals(listOf("aa","bb"),roulette.failed)
    }
    @Test fun responseErrorInsideStreamReplacesListenerAndDecoder() = checkWire(200 to quota,200 to (part+done)) {
        val chunks=collectOnce();assertTrue(chunks.any { "yes" in it.toString() });assertEquals(three.take(2),auth)
    }
    @Test fun exhaustPoolThenNextCollectionGetsNewCycle() = checkWire(429 to "busy",403 to "denied",401 to "invalid",200 to done) {
        val flow=api.streamText(setting,input,params)
        assertNotNull(runCatching { flow.toList() }.exceptionOrNull());assertEquals(three,auth)
        assertEquals(listOf("aa","bb","cc"),roulette.failed)
        flow.toList();assertEquals(three+"Bearer aa",auth)
    }
    @Test fun noSwitchAfterPartial() = checkWire(200 to (part+quota),200 to done) {
        val parts=mutableListOf<String>();val failure=runCatching { api.streamText(setting,input,params).collect { parts+=it.toString() } }.exceptionOrNull()
        assertTrue(parts.any { "yes" in it });assertTrue(failure?.message.orEmpty().contains("exhausted"));assertEquals(listOf("Bearer aa"),auth)
    }
    @Test fun timeoutIsNotAKeyRejection() = checkWire(524 to "error code: 524",200 to done) {
        val e=runCatching { collectOnce() }.exceptionOrNull();assertTrue(e?.message.orEmpty().contains("524"));assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun timeoutBodyCannotBlameNonStreamingKey() = checkWire(524 to "upstream quota text",200 to full) {
        val e=runCatching { api.generateText(setting,input,params) }.exceptionOrNull();assertTrue(e?.message.orEmpty().contains("524"));assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun cancelledCollectorDoesNotRotate() = checkWire(200 to (part+quota),200 to done) {
        api.streamText(setting,input,params).first();assertEquals(listOf("Bearer aa"),auth)
    }
    @Test fun defaultRouletteDoesNotRepeatWhenEverythingCooledDown() = checkWire(401 to "a",401 to "b",401 to "c",200 to done) {
        val random=KeyRoulette.default();listOf("aa","bb","cc").forEach { random.markFailed(setting.id.toString(),it) }
        assertNotNull(runCatching { ResponseAPI(client,random).streamText(setting,input,params).toList() }.exceptionOrNull())
        assertEquals(three.sorted(),auth.sorted())
    }
    @Test fun noNewRequestAfterBadParameters() = checkWire(400 to "invalid argument",200 to done) {
        assertNotNull(runCatching { collectOnce() }.exceptionOrNull());assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun nonStreamSuccessEnvelopeCanCarryAQuotaRejection() = checkWire(
        200 to """{"status":"failed","error":{"message":"insufficient_quota"},"output":[]}""",200 to full) {
        val result=api.generateText(setting,input,params);assertEquals("completed",result.finishReason);assertEquals(three.take(2),auth)
    }
    @Test fun missingOutputWithMachineCodeUsesTheNextKey() = checkWire(
        200 to """{"error":{"code":"insufficient_quota","message":"not available"}}""",200 to full) {
        api.generateText(setting,input,params);assertEquals(three.take(2),auth)
    }
    @Test fun failedPayloadWithOutputDoesNotReplayWork() = checkWire(
        200 to """{"status":"failed","error":{"message":"insufficient_quota"},"output":[{"type":"message","content":[{"type":"output_text","text":"already"}]}]}""",200 to full) {
        val result=api.generateText(setting,input,params);assertEquals("already",result.message.toText());assertEquals(listOf("Bearer aa"),auth)
    }
    @Test fun parameterNamedQuotaIsNotARejectedKey() = checkWire(400 to "Unknown parameter: quota",200 to full) {
        val e=runCatching{ api.generateText(setting,input,params) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("400"));assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun streamErrorCodeWithoutQuotaKeywordRotates() = checkWire(
        200 to "data: {\"type\":\"response.failed\",\"response\":{\"error\":{\"code\":\"rate_limit_exceeded\",\"message\":\"blocked\"}}}\n\n",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun streamParameterErrorIsNotAKeyFailure() = checkWire(
        200 to "data: {\"type\":\"error\",\"message\":\"Unknown parameter: quota\"}\n\n",200 to done) {
        assertNotNull(runCatching{collectOnce()}.exceptionOrNull());assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    private val mixed = """{"error":{"message":"quota exceeded"},"output":[{"type":"message","content":[{"type":"output_text","text":"half"}]}]}"""
    private val nestedLimit = """{"error":{"code":429,"message":"busy"}}"""
    private val coded = """{"status":"failed","error":{"code":"quota_exceeded","message":"blocked"},"output":[]}"""
    @Test fun noReplayOfHttpErrorContainingPartialOutput() = checkWire(429 to mixed,200 to full) {
        val failure=runCatching { api.generateText(setting,input,params) }.exceptionOrNull()
        assertEquals(listOf("Bearer aa"),auth);assertNotNull(failure);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun noStreamReplayOfHttpErrorWithNestedOutput() = checkWire(429 to """{"response":$mixed}""",200 to done) {
        val failure=runCatching { collectOnce() }.exceptionOrNull();assertEquals(listOf("Bearer aa"),auth);assertNotNull(failure);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun nested429RotatesOnce() = checkWire(400 to nestedLimit,200 to full) {
        api.generateText(setting,input,params);assertEquals(three.take(2),auth)
    }
    @Test fun streamNested429RotatesOnce() = checkWire(400 to nestedLimit,200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun quotaMachineCodeWithoutEnglishMessage() = checkWire(200 to coded,200 to full) {
        api.generateText(setting,input,params);assertEquals(three.take(2),auth)
    }
    @Test fun streamQuotaMachineCodeWithoutEnglishMessage() = checkWire(200 to "data: {\"type\":\"response.failed\",\"response\":$coded}\n\n",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun nestedCodeNeverOverridesGatewayTimeout() = checkWire(524 to nestedLimit,200 to full) {
        val e=runCatching { api.generateText(setting,input,params) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("524"));assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun streamingServerMaySendPlainJsonTypeError() = checkWire(
        200 to """{"type":"error","code":"quota_exceeded","message":"blocked","output":[]}""",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun streamingServerMaySendPlainJsonResponseFailure() = checkWire(
        200 to """{"type":"response.failed","code":"insufficient_quota","message":"blocked"}""",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun plainJsonBadParameterDoesNotSwitch() = checkWire(
        200 to """{"type":"error","message":"Unknown parameter: quota"}""",200 to done) {
        val err=runCatching { collectOnce() }.exceptionOrNull();assertEquals(listOf("Bearer aa"),auth)
        assertTrue(err?.message.orEmpty().contains("Unknown parameter"));assertTrue(roulette.failed.isEmpty())
    }
    @Test fun nestedJsonTypeErrorWithOutputCannotReplay() = checkWire(
        200 to """{"type":"error","code":"quota_exceeded","response":$mixed}""",200 to done) {
        assertNotNull(runCatching {collectOnce()}.exceptionOrNull());assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    private val wrapped = """{"response":{"status_code":429,"code":"quota_exceeded","message":"blocked","output":[]}}"""
    @Test fun nestedBareRejectionWhenStreaming() = checkWire(200 to wrapped,200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun nestedBareRejectionWhenNotStreaming() = checkWire(200 to wrapped,200 to full) {
        api.generateText(setting,input,params);assertEquals(three.take(2),auth)
    }
    @Test fun bareQuotaMarkerIsEnoughWithoutHttpNumber() = checkWire(200 to """{"code":"quota_exceeded","message":"blocked"}""",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    @Test fun bareTimeoutStillDoesNotSwitch() = checkWire(200 to """{"response":{"status_code":524,"code":"quota_exceeded","message":"blocked"}}""",200 to done) {
        assertNotNull(runCatching {collectOnce()}.exceptionOrNull());assertEquals(listOf("Bearer aa"),auth);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun successfulOutputMentioningQuotaIsNotAnError() = checkWire(200 to full.replace("\"ok\"","\"quota_exceeded\""),200 to full) {
        assertEquals("quota_exceeded",api.generateText(setting,input,params).message.toText());assertEquals(listOf("Bearer aa"),auth)
    }
    private val badField = """{"status_code":400,"message":"Invalid parameter: rate_limit must be an integer","output":[]}"""
    @Test fun fieldNameIsNotLimitRejection() = checkWire(200 to badField,200 to full) {
        val e=runCatching { api.generateText(setting,input,params) }.exceptionOrNull();assertEquals(listOf("Bearer aa"),auth)
        assertTrue(e?.message.orEmpty().contains("parameter"));assertTrue(roulette.failed.isEmpty())
    }
    @Test fun streamFieldNameIsNotLimitRejection() = checkWire(200 to badField,200 to done) {
        val e=runCatching { collectOnce() }.exceptionOrNull();assertEquals(listOf("Bearer aa"),auth)
        assertTrue(e?.message.orEmpty().contains("parameter"));assertTrue(roulette.failed.isEmpty())
    }
    @Test fun malformedFieldWithMachineInvalidRequestDoesNotRotate() = checkWire(
        400 to """{"error":{"code":"invalid_request_error","message":"Invalid parameter: rate_limit must be an integer"}}""",200 to full) {
        val e=runCatching { api.generateText(setting,input,params) }.exceptionOrNull()
        assertEquals(listOf("Bearer aa"),auth);assertNotNull(e);assertTrue(roulette.failed.isEmpty())
    }
    @Test fun realRateLimitSentenceIsStillHandled() = checkWire(
        200 to "data: {\"type\":\"error\",\"message\":\"Rate limit exceeded for this model\"}\n\n",200 to done) {
        collectOnce();assertEquals(three.take(2),auth)
    }
    private fun rejectionInGenericError(stream: Boolean, message: String, status: Int) {
        val body = if (status == 400) {
            """{"error":{"type":"invalid_request_error","message":"$message"}}"""
        } else """{"type":"error","message":"$message"}"""
        checkWire(status to body, 200 to if (stream) done else full) {
            if (stream) collectOnce() else api.generateText(setting, input, params)
            assertEquals(three.take(2), auth)
            assertEquals(listOf("aa"), roulette.failed)
        }
    }
    @Test fun genericBalance() = rejectionInGenericError(false,"余额不足，请充值",400)
    @Test fun genericStreamBalance() = rejectionInGenericError(true,"余额不足，请充值",400)
    @Test fun genericTpm() = rejectionInGenericError(false,"inference tpm exhausted",400)
    @Test fun genericStreamTpm() = rejectionInGenericError(true,"inference tpm exhausted",400)
    @Test fun reverseLimit() = rejectionInGenericError(false,"You have exceeded your rate limit",200)
    @Test fun reverseStreamLimit() = rejectionInGenericError(true,"You have exceeded your rate limit",200)
    private val invalidChoice = """{"error":{"type":"invalid_request_error","code":"invalid_value","param":"tool_choice","message":"Invalid value: 'unauthorized'. Supported values are: 'auto', 'none', and 'required'."}}"""
    @Test fun invalidParameterValueCannotRotate() = checkWire(400 to invalidChoice,200 to full) {
        val e=runCatching { api.generateText(setting,input,params) }.exceptionOrNull()
        assertEquals(listOf("Bearer aa"),auth);assertTrue(e?.message.orEmpty().contains("Invalid value"));assertTrue(roulette.failed.isEmpty())
    }
    @Test fun invalidStreamParameterValueCannotRotate() = checkWire(400 to invalidChoice,200 to done) {
        val e=runCatching {collectOnce()}.exceptionOrNull()
        assertEquals(listOf("Bearer aa"),auth);assertTrue(e?.message.orEmpty().contains("Invalid value"));assertTrue(roulette.failed.isEmpty())
    }
}
