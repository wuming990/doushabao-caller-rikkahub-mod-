package me.rerere.rikkahub.data.ai.account

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.gemini.*
import me.rerere.rikkahub.data.grok.*
import me.rerere.rikkahub.ui.pages.setting.components.DisplayPool
import me.rerere.rikkahub.ui.pages.setting.components.displayKey
import org.junit.Assert.*
import org.junit.Test

class AccountCacheChannelTest {
    private val ids = listOf("a", "b", "c")
    private val route = AccountCacheRoute().also { it.setEnabled(true) }
    private val google = ids.map { GeminiAccount(it, it, projectId = it, accessToken = "fixture", refreshToken = "fixture", expiresAt = Long.MAX_VALUE) }
    private val grok = ids.map { GrokAccount(it, name = it, accessToken = "fixture", refreshToken = "fixture", expiresAt = Long.MAX_VALUE) }

    @Test fun oneGroupExhaustedDoesNotExhaustOtherGoogleModels() = runBlocking {
        val usage = GeminiUsageSnapshot(groups = listOf(GeminiQuotaGroup(buckets = listOf(
            GeminiQuotaBucket(bucketId = "gemini_weekly", remainingFraction = 0.0, resetsAt = Long.MAX_VALUE),
            GeminiQuotaBucket(bucketId = "3p_5h", remainingFraction = 0.9),
        ))))
        val rows = listOf(google[0].copy(usage = usage)) + google.drop(1)
        suspend fun choose(model: String) = route.begin()!!.selectGemini(rows, model) { it }.id
        assertEquals("a",choose("claude-opus"));assertEquals("a",choose("gpt-test"))
        assertEquals("b",choose("gemini-4-argon-high"));assertEquals("b",choose("claude-opus"))
    }

    @Test fun minimumAcrossUnrelatedGoogleModelsIsNotEvidenceToSkipThisLogin() = runBlocking {
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"models":{"gemini-flash":{"weeklyQuotaInfo":{"remainingFraction":0.9}},"claude":{"weeklyQuotaInfo":{"remainingFraction":0.0}}}}"""
        ) as kotlinx.serialization.json.JsonObject
        val snapshot = requireNotNull(parseGeminiQuotaUsage(parsed))
        assertEquals(0.0, snapshot.weekly!!.remainingFraction, 0.0)
        val rows = listOf(google.first().copy(usage = snapshot)) + google.drop(1)
        assertEquals("a", route.begin()!!.selectGemini(rows, "gemini-flash") { it }.id)
    }

    @Test fun exhaustedSeparateModelBucketDoesNotSkipOtherGeminiModels() = runBlocking {
        val quota = GeminiUsageSnapshot(groups = listOf(GeminiQuotaGroup(buckets = listOf(
            GeminiQuotaBucket(bucketId = "gemini-images-weekly", remainingFraction = 0.0),
        ))))
        val rows = listOf(google.first().copy(usage = quota)) + google.drop(1)
        assertEquals("a", route.begin()!!.selectGemini(rows, "gemini-flash") { it }.id)
    }

    @Test fun expiredWindowAndUnknownGroupAreNotPermanentRestrictions() = runBlocking {
        val usage = GeminiUsageSnapshot(groups = listOf(GeminiQuotaGroup(buckets = listOf(
            GeminiQuotaBucket(bucketId = "gemini_5h", remainingFraction = 0.0, resetsAt = 1),
            GeminiQuotaBucket(bucketId = "unknown", remainingFraction = 0.0),
        ))))
        val rows = listOf(google[0].copy(usage = usage)) + google.drop(1)
        assertEquals("a",route.begin()!!.selectGemini(rows, "gemini-flash") { it }.id)
    }

    @Test fun grokSkipsCooldownAndExpiredWeeklyCreditsUnlessThereIsAFallback() = runBlocking {
        val locked = GrokUsageSnapshot(weekly = GrokUsageWindow(100.0))
        val accounts = listOf(grok[0].copy(cooldownUntil = Long.MAX_VALUE), grok[1].copy(usage = locked),
            grok[2].copy(usage = locked.copy(onDemandCap = 1.0)))
        assertEquals("c",route.begin()!!.selectGrok(accounts) { it }.id)
        assertEquals("c",route.begin()!!.selectGrok(grok) { it }.id)
    }

    @Test fun grokAllCoolingRetainsSingleAccountRecoveryAndDoesNotTouchDisabled() = runBlocking {
        val accounts = listOf(grok[0].copy(enabled = false), grok[1].copy(cooldownUntil = Long.MAX_VALUE))
        assertEquals("b",route.begin()!!.selectGrok(accounts) { it }.id)
    }

    @Test fun failedLoginRefreshContinuesToNextWithoutModelReplay() = runBlocking {
        val observed = mutableListOf<String>()
        val selected = route.begin()!!.selectGemini(google, "gemini-flash") {
            observed += it.id
            if (it.id == "a") throw IOException("not available")
            it
        }
        assertEquals(listOf("a", "b"),observed);assertEquals("b",selected.id)
        assertEquals("b",route.begin()!!.selectGemini(google, "gemini-flash") { it }.id)
    }

    @Test fun cancellationDuringRefreshDoesNotAdvanceOrTouchOtherAccounts() = runBlocking {
        val stop = CancellationException("stop")
        val observed = mutableListOf<String>()
        val error = runCatching { route.begin()!!.selectGrok(grok) { observed += it.id; throw stop } }.exceptionOrNull()
        assertSame(stop,error);assertEquals(listOf("a"),observed);assertEquals("a",route.begin()!!.selectGrok(grok) { it }.id)
    }

    @Test fun inspectingAModelListDoesNotConsumeAFailedPosition() = runBlocking {
        val failed = route.begin()!!; failed.selectGrok(grok) { it }; failed.failed()
        val preview = route.begin(preview = true)!!
        assertEquals("c",preview.selectGrok(grok.map { if (it.id == "b") it.copy(enabled = false) else it }) { it }.id)
        preview.failed();assertEquals("b",route.begin()!!.selectGrok(grok) { it }.id)
    }

    @Test fun scopedGrokLoginIsSetOnlyForTheExpectedChatEndpoint() {
        val account = grok.first()
        val endpoint = GrokCliClient.BASE_URL + "/responses"
        fun request(url: String, post: Boolean = true) = okhttp3.Request.Builder().url(url).apply {
            if (post) post(okhttp3.FormBody.Builder().build())
        }.build()
        val own = request(endpoint).forGrokChat(account)
        assertTrue(own.headers.values("Authorization") == listOf("Bearer fixture"))
        for (other in listOf(request("https://other.invalid/v1/responses"), request(endpoint + "-other"),
            request(endpoint.replace("https:", "http:")), request(endpoint, post = false))) {
            assertNull(other.forGrokChat(account).header("Authorization"))
        }
    }

    @Test fun actualCardHashesSelectTheVisibleOrderForAllThreePools() {
        for (pool in DisplayPool.entries) {
            val key = { id: String -> displayKey("test-install", pool, id) }
            val local = AccountCacheRoute(keyFor = key)
            local.reordered(listOf("c", "b", "a").joinToString("\n", transform = key)); local.setEnabled(true)
            val current = local.begin()!!; assertEquals(2,current.pick(ids){true}); current.failed()
            assertEquals(1,local.begin()!!.pick(ids){true})
            local.reordered(listOf("a", "c", "b").joinToString("\n", transform = key))
            assertEquals(0,local.begin()!!.pick(ids){true})
        }
    }
}
