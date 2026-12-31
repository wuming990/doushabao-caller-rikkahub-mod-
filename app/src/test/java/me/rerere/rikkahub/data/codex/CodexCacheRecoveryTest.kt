package me.rerere.rikkahub.data.codex

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CodexCacheRecoveryTest {
    // v1080: exercise the real Codex provider. Both model and usage requests terminate here.
    private class Wire(vararg results: Boolean) : Closeable {
        val outcomes = results.toList()
        var ending = "data: {\"type\":\"response.completed\",\"response\":{}}\n\n"
        suspend fun settled() = withTimeout(8000) {
            val root = scope.coroutineContext[Job]!!
            while (true) {
                val pending = root.children.toList()
                if (pending.isEmpty()) break
                pending.joinAll()
            }
        }
        val generations = CopyOnWriteArrayList<String>()
        val queries = CopyOnWriteArrayList<String>()
        val count = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        @Volatile var hold = false
        var status = 200
        @Volatile var body = quota(24, 37)
        var beforeSend: (Int) -> Unit = {}
        val scope = AppScope().apply {
            val field = AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            field.isAccessible = true
            (field.get(this) as CoroutineScope).cancel()
            field.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val id = req.header("ChatGPT-Account-Id")?.removePrefix("demo-").orEmpty()
            fun answer(code: Int, type: String, data: String) = Response.Builder().request(req)
                .protocol(Protocol.HTTP_1_1).code(code).message("fixture").header("Content-Type", type)
                .body(data.toResponseBody(type.toMediaType())).build()
            when {
                req.url.encodedPath.endsWith("/responses") -> {
                    val i = count.getAndIncrement()
                    generations.add(id)
                    beforeSend(i)
                    if (outcomes.getOrNull(i) == false) throw IOException("stream was reset: CANCEL")
                    val event = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"ok\"}\n\n" + ending
                    answer(200, "text/event-stream", event)
                }
                req.url.encodedPath.endsWith("/wham/usage") -> {
                    check(req.method == "GET" && req.body == null && req.header("Authorization") == "Bearer fake-$id")
                    val waitForRelease = hold
                    val prepared = answer(status, "application/json", body)
                    queries.add(id); started.complete(Unit)
                    if (waitForRelease) check(release.await(15, TimeUnit.SECONDS))
                    returned.complete(Unit)
                    prepared
                }
                else -> error("unexpected fixture path")
            }
        }.build()
        val store = object : CodexAccountPersistence {
            var state = CodexAccountState(accounts = listOf("a", "b", "c").map {
                CodexAccount(id=it, name=it, chatgptAccountId="demo-$it", accessToken="fake-$it",
                    userId="user-$it", refreshToken="rt-$it", expiresAt=Long.MAX_VALUE)
            })
            override fun read() = state
            override fun write(state: CodexAccountState) { this.state = state }
        }
        val repo = CodexAccountRepository(store, client, Json).apply { cacheRoute.setEnabled(true) }
        val provider = CodexProvider(client, repo, Json, scope)
        val params = TextGenerationParams(model = Model(modelId="demo"))
        val input = listOf(UIMessage.user("test"))
        val setting = ProviderSetting.Codex()
        suspend fun stream() = provider.streamText(setting, input, params)
        suspend fun send(whole: Boolean = false, agent: Boolean = false): Boolean {
            val p = if (agent) params.withCodexAgentCache(CodexAgentCache("test")) else params
            return try {
                if (whole) provider.generateText(setting, input, p) else provider.streamText(setting, input, p).toList()
                true
            } catch (e: IOException) { assertEquals("stream was reset: CANCEL", e.message); false }
        }
        suspend fun awaitStart() = assertTrue("only the failing account should be queried", withTimeoutOrNull(3500) { started.await(); true } == true)
        suspend fun waitUsage(id: String = "a") {
            assertTrue("no usage receipt", withTimeoutOrNull(3500) {
                repo.accounts.first { rows -> rows.any { it.id == id && it.usage != null } }; true
            } == true)
        }
        fun select(id: String) = assertTrue(repo.cacheRoute.selectStart(id, listOf("a","b","c")) { true })
        override fun close() { release.countDown(); scope.cancel(); client.dispatcher.cancelAll();client.dispatcher.executorService.shutdown() }
    }

    private fun trial(vararg results: Boolean, test: suspend Wire.() -> Unit): Unit = runBlocking {
        Wire(*results).use { wire -> withTimeout(60_000) { wire.test() } }
    }

    @Test fun singleResetCanKeepLoginAcrossStreamAndWhole() = trial(false,true,true) {
        assertFalse(send()); assertTrue(send(whole=true)); assertTrue(send(agent=true))
        assertEquals(listOf("a","a","a"), generations)
    }
    @Test fun thirdFailureMovesOnceAndNeverReplaysAnyRequest() = trial(false,false,false,true,true) {
        assertFalse(send(whole=true)); assertFalse(send()); assertFalse(send(agent=true));assertEquals(3,count.get())
        assertTrue(send());assertTrue(send());assertEquals(listOf("a","a","a","b","b"),generations)
    }
    @Test fun successfulGenerationResetsButSuccessfulQuotaReadsDoNot() = trial(false,false,true,false,false,false,true) {
        assertFalse(send());waitUsage();assertFalse(send());assertTrue(send(whole=true));assertFalse(send())
        assertFalse(send());assertFalse(send());assertTrue(send());assertEquals(List(6){"a"}+"b",generations)
    }
    @Test fun slowCheckCannotDelayRetryOrSwitchAccountAfterSuccess() = trial(false,true,true) {
        hold=true;body=quota(100,18)
        assertFalse(send());awaitStart()
        assertTrue("next model call must finish before releasing usage", withTimeoutOrNull(3000) { send() } == true)
        release.countDown();returned.await();settled();assertTrue(send());assertEquals(List(3){"a"},generations)
        assertEquals(listOf("a"),queries);assertNull(repo.accounts.value.first().usage)
    }
    @Test fun onlyManuallySelectedFailingAccountIsQueried() = trial(false,true) {
        select("b");assertFalse(send());waitUsage("b");assertEquals(listOf("b"),queries)
        val usage=repo.accounts.value[1].usage!!
        assertEquals(24.0,usage.primary!!.usedPercent,0.0);assertEquals(37.0,usage.secondary!!.usedPercent,0.0)
        assertTrue(send());assertEquals(listOf("b","b"),generations)
    }
    @Test fun exhaustedFiveHoursLeavesBeforeThirdFailure() = trial(false,true) {
        body=quota(100,2);assertFalse(send());waitUsage();assertTrue(send());assertEquals(listOf("a","b"),generations)
    }
    @Test fun exhaustedWeekLeavesBeforeThirdFailure() = trial(false,true) {
        body=quota(1,100);assertFalse(send(whole=true));waitUsage();assertTrue(send());assertEquals(listOf("a","b"),generations)
    }
    @Test fun expiredExhaustedWindowIsNotCurrent() = trial(false,true) {
        body=quota(100,20).replaceFirst("4102444800", "1234")
        assertFalse(send());waitUsage();assertTrue(send());assertEquals(listOf("a","a"),generations)
        assertNull(repo.accounts.value.first().usage!!.primary)
        assertEquals(20.0,repo.accounts.value.first().usage!!.secondary!!.usedPercent,0.0)
    }
    @Test fun twoExpiredWindowsDoNotPoisonFutureSelection() = trial(false,true) {
        body=quota(100,100,1234);assertFalse(send());awaitStart();returned.await();settled();assertTrue(send())
        assertEquals(listOf("a","a"),generations);assertTrue(repo.accounts.value.first().isAvailable());assertNull(repo.accounts.value.first().usage)
    }
    @Test fun overlappingThirdFailureCannotSkipAnotherLogin() = trial(false,false,false,false,true,true) {
        val gate = CountDownLatch(1)
        val here = CompletableDeferred<Unit>()
        beforeSend = { if (it == 0) { here.complete(Unit);check(gate.await(20,TimeUnit.SECONDS)) } }
        coroutineScope {
            val late = async(Dispatchers.IO) { send() }
            try {
                here.await();repeat(3) { assertFalse(send()) };assertTrue(send());gate.countDown();assertFalse(late.await());assertTrue(send())
                assertEquals(List(4){"a"}+listOf("b","b"),generations)
            } finally { gate.countDown() }
        }
    }
    @Test fun togglingOffAndOnClearsTheSeries() = trial(false,false,false,true) {
        assertFalse(send());assertFalse(send());repo.cacheRoute.setEnabled(false);repo.cacheRoute.setEnabled(true)
        assertFalse(send());assertTrue(send());assertEquals(List(4){"a"},generations)
    }
    @Test fun aStatusFailureIsNotASecondGenerationError() = trial(false,false,false,true) {
        status=503;assertFalse(send());awaitStart();returned.await();settled();assertFalse(send());assertFalse(send());assertTrue(send())
        assertEquals(listOf("a","a","a","b"),generations)
    }
    @Test fun aStatusOnlyDenialDoesNotInvalidateModelAccess() = trial(false,true) {
        status=401;assertFalse(send());awaitStart();returned.await();settled();assertTrue(send());assertEquals(listOf("a","a"),generations)
        assertTrue(repo.accounts.value.first().isAvailable())
    }
    @Test fun malformedStatusCannotForceASwitch() = trial(false,true) {
        body="not json";assertFalse(send());awaitStart();returned.await();settled();assertTrue(send());assertEquals(listOf("a","a"),generations)
    }
    @Test fun thirdFailureDoesNotIssueAnotherProbe() = trial(false,false,false,true) {
        assertFalse(send());waitUsage();assertFalse(send());assertTrue(withTimeoutOrNull(3000){while(queries.size<2) delay(10);true}==true)
        assertFalse(send());settled();assertEquals(2,queries.size);assertTrue(send());assertEquals(listOf("a","a"),queries);assertEquals(listOf("a","a","a","b"),generations)
    }
    @Test fun statusWaitingDuringUserSelectionCannotOverrideIt() = trial(false,true,true) {
        hold=true;body=quota(100,7);assertFalse(send());awaitStart();select("c");assertTrue(send());release.countDown();returned.await();settled()
        assertTrue(send());assertEquals(listOf("a","c","c"),generations);assertNull(repo.accounts.value.first().usage)
    }
    @Test fun sameAccountReselectedStartsAFreshFailureSeries() = trial(false,false,false,true) {
        assertFalse(send());assertFalse(send());select("a");assertFalse(send());assertTrue(send());assertEquals(List(4){"a"},generations)
    }
    @Test fun consumerFailureNeitherCountsNorClears() = trial(false,false,true,false,true) {
        assertFalse(send());assertFalse(send());val failure=IOException("local view")
        val caught = runCatching { stream().collect { throw failure } }.exceptionOrNull()
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
        assertFalse(send());assertTrue(send());assertEquals(List(4){"a"}+"b",generations)
    }
    @Test fun localStopNeverProbesOrAdvances() = trial(true,true) {
        assertTrue(runCatching{stream().collect {throw CancellationException("stop")}}.exceptionOrNull() is CancellationException)
        assertTrue(send());assertTrue(queries.isEmpty());assertEquals(listOf("a","a"),generations)
    }
    @Test fun healthyChatNeverQueriesUsage() = trial(true,true,true) {
        assertTrue(send());assertTrue(send(whole=true));assertTrue(send(agent=true));assertTrue(queries.isEmpty())
    }
    @Test fun disabledModeDoesNotStartProbes() = trial(false,true) {
        repo.cacheRoute.setEnabled(false);assertFalse(send());assertTrue(send());assertTrue(queries.isEmpty());assertEquals(listOf("a","b"),generations)
    }
    @Test fun incompleteWholeResponseIsNotASuccessOrAModelReplay() = trial(false,false,true,true) {
        assertFalse(send());assertFalse(send());ending=""
        val result=provider.generateText(setting,input,params)
        assertTrue(result.message.truncatedWithoutSentinel)
        assertTrue(send());assertEquals(listOf("a","a","a","b"),generations)
    }
    @Test fun incompleteStreamAlsoCountsOnce() = trial(false,false,true,true) {
        assertFalse(send());assertFalse(send());ending="";assertTrue(send());assertTrue(send())
        assertEquals(listOf("a","a","a","b"),generations)
    }
    @Test fun normalDoneResetsEvenWithNullReason() = trial(false,false,true,false,true) {
        assertFalse(send());assertFalse(send());ending="data: [DONE]\n\n";assertTrue(send(whole=true))
        assertFalse(send());assertTrue(send());assertEquals(List(5){"a"},generations)
    }
    @Test fun invalidLocalHeadersNeverChargeAnAccountFailure() = trial(true) {
        val bad = params.copy(customHeaders=listOf(CustomHeader("invalid header", "anything")))
        repeat(3) { i ->
            val e=runCatching {
                if (i==0) provider.generateText(setting,input,bad) else provider.streamText(setting,input,
                    if (i==1) bad else bad.withCodexAgentCache(CodexAgentCache("child"))).toList()
            }.exceptionOrNull()
            assertTrue("invalid local input must not reach the wire",e is IllegalArgumentException)
            settled()
        }
        assertEquals(0,count.get());assertTrue(queries.isEmpty());assertTrue(send());assertEquals(listOf("a"),generations)
    }
    @Test fun aLocalBuildFailureAfterTwoErrorsCannotResetOrAdvance() = trial(false,false,false,true) {
        assertFalse(send());assertFalse(send());val bad=params.copy(customHeaders=listOf(CustomHeader("bad header","x")))
        assertTrue(runCatching {provider.streamText(setting,input,bad).toList()}.isFailure)
        assertFalse(send());assertTrue(send());assertEquals(listOf("a","a","a","b"),generations)
    }
    @Test fun statusCannotReopenUnexpiredFullWindowDueToClockSkew() = trial(false,true) {
        hold=true;assertFalse(send());awaitStart()
        repo.updateUsage("a",CodexUsageSnapshot(primary=CodexUsageWindow(100.0,300,4102444799L)))
        release.countDown();settled();assertTrue(send());assertEquals(listOf("a","b"),generations)
    }
    @Test fun olderLowObservationCannotHideNewExhaustionDueToClockSkew() = trial(false,true) {
        repo.updateUsage("a",CodexUsageSnapshot(primary=CodexUsageWindow(12.0,300,4102444801L)))
        body=quota(100,26);assertFalse(send());awaitStart();settled();assertTrue(send())
        assertEquals(listOf("a","b"),generations)
    }
    @Test fun manualQuotaRefreshWinsOverDelayedStatus() = trial(false,true) {
        hold=true;body=quota(100,100);assertFalse(send());awaitStart()
        hold=false;body=quota(5,8);repo.refreshAccount("a");body=quota(100,100);release.countDown();settled()
        assertTrue(send());assertEquals(listOf("a","a"),generations)
        assertEquals(5.0,repo.accounts.value.first().usage!!.primary!!.usedPercent,0.0)
    }
    @Test fun lateProbeCannotMarkADeletedLogin() = trial(false,true) {
        hold=true;body=quota(100,100);assertFalse(send());awaitStart();repo.delete("a");release.countDown();settled()
        assertTrue(send());assertEquals(listOf("a","b"),generations);assertTrue(repo.accounts.value.none { it.id=="a" || it.usage!=null })
    }
    @Test fun noResetInProbeKeepsExistingResetAndDuration() = trial(false) {
        val reset=System.currentTimeMillis()/1000+3600
        repo.updateUsage("a",CodexUsageSnapshot(primary=CodexUsageWindow(95.0,300,reset)))
        body="""{"rate_limit":{"primary_window":{"used_percent":100}}}"""
        assertFalse(send());awaitStart();settled()
        val login=repo.accounts.value.first()
        assertEquals(CodexUsageWindow(100.0,300,reset),login.usage!!.primary)
        assertFalse(login.isAvailable(reset*1000-1));assertTrue(login.isAvailable(reset*1000+1))
    }
    @Test fun partialReceiptKeepsTheKnownResetInBothOrdersAndBothWindows() = trial {
        val reset=System.currentTimeMillis()/1000+3600
        val partial=CodexUsageSnapshot(CodexUsageWindow(100.0),CodexUsageWindow(100.0))
        val clocks=CodexUsageSnapshot(CodexUsageWindow(20.0,300,reset),CodexUsageWindow(25.0,10080,reset+7))
        for ((a,b) in listOf(partial to clocks,clocks to partial)) {
            val usage=mergeCodexCacheUsage(a,b)!!
            assertEquals(CodexUsageWindow(100.0,300,reset),usage.primary)
            assertEquals(CodexUsageWindow(100.0,10080,reset+7),usage.secondary)
            val login=repo.accounts.value.first().copy(usage=usage)
            assertFalse(login.isAvailable((reset+6)*1000));assertTrue(login.isAvailable((reset+7)*1000))
        }
    }
    @Test fun expiredResetIsNotCopiedOntoNewExhaustion() = trial {
        val old=CodexUsageSnapshot(CodexUsageWindow(2.0,300,1234),updatedAt=1234000L)
        val usage=mergeCodexCacheUsage(old,CodexUsageSnapshot(CodexUsageWindow(100.0)))!!
        assertNull(usage.primary!!.resetsAt);assertFalse(repo.accounts.value.first().copy(usage=usage).isAvailable())
    }
    @Test fun staleHeaderOnLateFailureMustNotSuppressFreshUsageCheck() = trial {
        body=quota(1,100)
        val binding=CodexAgentRequestCredentials(repo,CodexAgentAccountPin(),scope,repo.cacheRoute.begin()!!)
        binding.getCredential(ProviderSetting.ChatGPT(),null)
        binding.submittedGeneration()
        val reset=System.currentTimeMillis()/1000+2
        binding.observe("fake-a","demo-a",200,CodexUsageSnapshot(CodexUsageWindow(100.0,300,reset)),repo.nextObservation())
        assertTrue(System.currentTimeMillis()/1000<reset)
        delay((reset*1000-System.currentTimeMillis()+15).coerceAtLeast(1))
        binding.settleGeneration(true);settled()
        assertEquals(listOf("a"),queries);assertEquals(100.0,repo.accounts.value.first().usage!!.secondary!!.usedPercent,0.0)
        assertTrue(send());assertEquals(listOf("b"),generations)
    }
    @Test fun delayedOldFullReceiptCannotReinstateAnExpiredLimit() = trial {
        val reset=System.currentTimeMillis()/1000-3
        val anchor=CodexUsageSnapshot(CodexUsageWindow(14.0,300,reset),CodexUsageWindow(25.0,10080,reset),updatedAt=(reset-15)*1000)
        val oldFull=CodexUsageSnapshot(CodexUsageWindow(100.0),CodexUsageWindow(100.0),updatedAt=(reset-1)*1000)
        for ((left,right) in listOf(anchor to oldFull,oldFull to anchor)) {
            val usage=mergeCodexCacheUsage(left,right)!!
            assertEquals(reset, usage.primary!!.resetsAt);assertEquals(reset,usage.secondary!!.resetsAt)
            assertTrue(repo.accounts.value.first().copy(usage=usage).isAvailable())
        }
        val after=oldFull.copy(updatedAt=(reset+1)*1000)
        for ((left,right) in listOf(anchor to after,after to anchor)) {
            val usage=mergeCodexCacheUsage(left,right)!!
            assertNull(usage.primary!!.resetsAt);assertNull(usage.secondary!!.resetsAt)
            assertFalse(repo.accounts.value.first().copy(usage=usage).isAvailable())
        }
    }
    @Test fun partialHeaderUsesKnownDeadlineAtFailureWithoutFillingMissingWindow() = trial {
        body=quota(4,100)
        val reset=System.currentTimeMillis()/1000-3
        repo.updateUsage("a",CodexUsageSnapshot(CodexUsageWindow(13.0,300,reset),updatedAt=(reset-15)*1000))
        val binding=CodexAgentRequestCredentials(repo,CodexAgentAccountPin(),scope,repo.cacheRoute.begin()!!)
        binding.getCredential(ProviderSetting.ChatGPT(),null);binding.submittedGeneration()
        binding.observe("fake-a","demo-a",200,CodexUsageSnapshot(CodexUsageWindow(100.0),updatedAt=(reset-1)*1000),repo.nextObservation())
        settled();binding.settleGeneration(true);settled()
        assertEquals(listOf("a"),queries);assertEquals(100.0,repo.accounts.value.first().usage!!.secondary!!.usedPercent,0.0)
        assertTrue(send());assertEquals(listOf("b"),generations)
    }
    @Test fun oldSecondaryWindowIsNotFreshQuotaInformation() = trial {
        body=quota(25,100)
        repo.updateUsage("a",CodexUsageSnapshot(secondary=CodexUsageWindow(7.0,10080,4102444800)))
        val binding=CodexAgentRequestCredentials(repo,CodexAgentAccountPin(),scope,repo.cacheRoute.begin()!!)
        binding.getCredential(ProviderSetting.ChatGPT(),null);binding.submittedGeneration()
        binding.observe("fake-a","demo-a",200,CodexUsageSnapshot(CodexUsageWindow(25.0)),repo.nextObservation())
        settled();binding.settleGeneration(true);settled()
        assertEquals(listOf("a"),queries);assertTrue(send());assertEquals(listOf("b"),generations)
    }
    @Test fun lateOldReceiptCannotBorrowTheNextWindowsResetAfterAProbe() = trial {
        val reset=System.currentTimeMillis()/1000-3
        repo.updateUsage("a",CodexUsageSnapshot(CodexUsageWindow(13.0,300,reset),updatedAt=(reset-15)*1000))
        val binding=CodexAgentRequestCredentials(repo,CodexAgentAccountPin(),scope,repo.cacheRoute.begin()!!)
        binding.getCredential(ProviderSetting.ChatGPT(),null);binding.submittedGeneration()
        val gate=CompletableDeferred<Unit>()
        repo.queueAgentReceipt(scope) { gate.await() }
        try {
            body=quota(4,30)
            binding.observe("fake-a","demo-a",200,CodexUsageSnapshot(CodexUsageWindow(100.0),updatedAt=(reset-1)*1000),repo.nextObservation())
            binding.settleGeneration(true)
            withTimeout(10000) { repo.accounts.first { it.first().usage?.primary?.usedPercent == 4.0 } }
        } finally { gate.complete(Unit) }
        settled()
        assertEquals(listOf("a"),queries)
        assertEquals(CodexUsageWindow(4.0,300,4102444800L),repo.accounts.value.first().usage!!.primary)
        assertEquals(CodexUsageWindow(30.0,10080,4102444800L),repo.accounts.value.first().usage!!.secondary)
        assertTrue(send());assertEquals(listOf("a"),generations)
    }
    private companion object {
        fun quota(five: Int, week: Int, reset: Long=4102444800L) = """{"rate_limit":{"primary_window":{"used_percent":$five,"limit_window_seconds":18000,"reset_at":$reset},"secondary_window":{"used_percent":$week,"limit_window_seconds":604800,"reset_at":$reset}}}"""
    }
}
