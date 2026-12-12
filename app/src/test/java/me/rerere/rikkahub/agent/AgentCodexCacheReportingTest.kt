package me.rerere.rikkahub.agent

import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.ui.pages.chat.agentUsageSummaryText
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.UIMessage
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AgentCodexCacheReportingTest {
    private fun event(id: String, input: Int, cached: Int, coverage: String?, noUsage: Boolean = false) = AgentEvent(
        id = id, threadId = "t", type = AGENT_EVENT_TYPE_TOKEN_USAGE,
        detail = """{"modelId":"m","promptTokens":$input,"cachedTokens":$cached,"requests":${if (noUsage) 0 else 1},"cacheOnly":$noUsage${coverage?.let { ",\"cacheCoverage\":$it" }.orEmpty()}}""",
    )
    private fun c(input:Int, hit:Int, reported:Int, sent:Int) = """{"knownInput":$input,"hits":$hit,"reported":$reported,"sent":$sent}"""
    private fun stats(vararg es:AgentEvent) = agentThreadUsageOf(es.toList()).getValue("t")
    @Test fun missingRoundNeverDilutesReported80Percent() {
        val u=stats(event("a",1000,800,c(1000,800,1,1)),event("b",1000,0,c(0,0,0,1)))
        assertTrue(agentUsageSummaryText(u).contains("80%（仅已上报部分）"));assertEquals(2000L,u.promptTokens)
    }
    @Test fun reportedZeroIsNotADash() = assertTrue(agentUsageSummaryText(stats(event("a",1000,0,c(1000,0,1,1)))).contains("命中率 0%"))
    @Test fun absentIsNotZero() = assertTrue(agentUsageSummaryText(stats(event("a",1000,0,c(0,0,0,1)))).contains("未上报"))
    @Test fun providerWithNoUsageIsNotBilledButMarksIncompleteCoverage() {
        val u=stats(event("a",1000,800,c(1000,800,1,1)),event("b",0,0,c(0,0,0,1),true));assertEquals(1,u.attempts);assertEquals(1,u.requests);assertEquals(1,u.byModel.single().attempts);assertTrue(agentUsageSummaryText(u).contains("仅已上报部分"))
    }
    @Test fun oldEventIsNotReinterpretedAsExplicitZero() {
        val u=stats(event("a",1000,0,null));assertTrue(agentUsageSummaryText(u).contains("命中率 —"));assertFalse(agentUsageSummaryText(u).contains("命中率 0%"))
    }
    @Test fun mixedLegacyAndTrackedUsesKnownPartAndDoesNotChangeActualTotals() {
        val u=stats(event("a",1000,250,null),event("b",100,90,c(100,90,1,1)));assertEquals(340L,u.cachedTokens);assertTrue(agentUsageSummaryText(u).contains("90%（仅已上报部分）"))
    }
    @Test fun allMissingHasNoInventedPriceOrZeroTokenBill() {
        val u=stats(event("a",0,0,c(0,0,0,1),true));assertEquals(0,u.attempts);assertEquals(0,u.requests)
        assertTrue(agentUsageSummaryText(u).contains("无计费用量记录"));assertFalse(agentUsageSummaryText(u).contains("↑0"))
    }

    @Test fun zeroKnownInputStillShowsPartialCoverage() {
        val u=stats(event("a",0,0,c(0,0,1,1)),event("b",1000,0,c(0,0,0,1)))
        assertTrue(agentUsageSummaryText(u).contains("部分上报"));assertFalse(agentUsageSummaryText(u).contains("0%"))
    }
    @Test fun startMarkerAndReceiptAreOneRequestNotTwo() {
        val normal=event("a",1000,800,c(1000,800,1,1));val mark=event("a:cache-start",0,0,c(0,0,0,1),true)
        val u=stats(mark,normal);assertTrue(agentUsageSummaryText(u).contains("80%"));assertFalse(agentUsageSummaryText(u).contains("仅已上报部分"));assertEquals(1,u.requests)
    }
    @Test fun newestStartedStepIsNotLostIfStoppedBeforeAnyChunkThenResumed() {
        val sent=event("a:cache-start",0,0,c(0,0,0,1),true);val resumed=event("r",1000,800,c(1000,800,1,1));val u=stats(sent,resumed)
        assertTrue(agentUsageSummaryText(u).contains("80%（仅已上报部分）"));assertEquals(1,u.requests)
    }

    @Test fun failedFirstRequestWithCacheReceiptIsNotCalledUnreported() {
        val u=stats(event("a:cache-start",0,0,c(1000,0,1,1),true));val line=agentUsageSummaryText(u);assertTrue(line.contains("无计费用量记录"));assertTrue(line.contains("0%"));assertFalse(line.contains("未上报"));assertEquals(0,u.requests)
    }
    @Test fun interceptedRequestsKeepHeaderAndBodyTogetherAcrossStepsAndResume() = runBlocking {
        val sent = mutableListOf<Pair<String?,String?>>()
        val marked = java.util.concurrent.atomic.AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request(); val body=Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            sent += req.header("session-id") to Json.parseToJsonElement(body).jsonObject["prompt_cache_key"]?.jsonPrimitive?.content
            val frame="""{"type":"response.completed","response":{"usage":{"input_tokens":1000,"cached_tokens":400,"input_tokens_details":{"cached_tokens":400}}}}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_2).code(200).message("OK")
                .body("data: $frame\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val provider=ChatGPTProvider(client){ _, _ -> OAuthCredential(accessToken="fake",refreshToken="fake") }
        val onStart: (AgentCacheCoverage) -> Unit = { marked.incrementAndGet() }
        val a=CodexAgentCache("A",onStart); val resumed=CodexAgentCache("A",onStart); val b=CodexAgentCache("B",onStart)
        for (meter in listOf(a,a,resumed,b,null)) {
            val base=TextGenerationParams(model=Model(modelId="fake-model"),sessionId="parent",customBody=listOf(CustomBody("prompt_cache_key", kotlinx.serialization.json.JsonPrimitive("manual"))))
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("synthetic")), base.withCodexAgentCache(meter)).toList()
        }
        val expected=listOf("A","A","A","B").map { it to it } + ("parent" to "manual")
        assertTrue(marked.get() >= 4); assertEquals(expected,sent); assertEquals(800L,a.snapshot().hits);assertEquals(400L,resumed.snapshot().hits)
    }

    @Test fun lateReceiptCanStillReachStorageAfterTheAttemptStops() = runBlocking {
        val saved=kotlinx.coroutines.channels.Channel<AgentCacheCoverage>(2)
        val writer=me.rerere.rikkahub.agent.runtime.AgentCacheWriteQueue(this) { saved.send(it) }
        val inFlight=kotlinx.coroutines.CompletableDeferred<CodexAgentCache.Receipt>()
        val generating=launch {
            val receipt=CodexAgentCache("t",writer::submit).prepareRequest();receipt.submitted();inFlight.complete(receipt)
            kotlinx.coroutines.awaitCancellation()
        }
        val networkCallback=inFlight.await();assertEquals(0L,kotlinx.coroutines.withTimeout(3000) { saved.receive() }.reported)
        generating.cancelAndJoin();networkCallback.usage(100,0)
        assertEquals(1L,kotlinx.coroutines.withTimeout(3000) { saved.receive() }.reported);saved.close(); Unit
    }

    @Test fun roundingDoesNotTurnSomeHitsIntoZeroOrPartialHitsIntoPerfect() {
        fun label(hit:Int)=agentUsageSummaryText(stats(event("a",2560000,hit,c(2560000,hit,1,1))))
        assertTrue(label(1024).contains("<0.1%"));assertTrue(label(2559999).contains(">99.9%"));assertTrue(label(0).contains("命中率 0%"));assertTrue(label(2560000).contains("命中率 100%"))
    }
    @Test fun productionMarkerEnvelopeIsIgnoredByOldDecoderButRejoinsReceipt() {
        val start=event("t:cache-start",0,0,c(1000,800,1,2),true).let { it.copy(detail="cache-v1:"+it.detail) }
        assertNull(AgentUsageSnapshot.decode(start.detail)); val u=stats(start,event("t",2000,800,null));assertEquals(1,u.attempts);assertEquals(1,u.requests);assertTrue(agentUsageSummaryText(u).contains("80%（仅已上报部分）"))
    }

}
