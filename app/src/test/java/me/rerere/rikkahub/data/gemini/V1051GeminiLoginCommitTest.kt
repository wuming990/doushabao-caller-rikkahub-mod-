package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.*
import org.junit.Test

class V1051GeminiLoginCommitTest {
    // v1060：旧配置没有试用字段也能打开；测试通过设置序列化边界进入，无真实登录信息。
    private val trialJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun trialDraft(value: Boolean? = null): ProviderSetting.GeminiWeb {
        val flag = value?.let { ",\"useNewWebRequest\":$it" }.orEmpty()
        return trialJson.decodeFromString(
            ProviderSetting.GeminiWeb.serializer(), """{"name":"test","cookie":"fake-old"$flag}""",
        )
    }

    private fun trialSaved(value: ProviderSetting.GeminiWeb): Boolean {
        val format = trialJson
        val encoded = format.encodeToString(ProviderSetting.serializer(), value)
        val decoded = format.decodeFromString(ProviderSetting.serializer(), encoded) as ProviderSetting.GeminiWeb
        val result = format.encodeToJsonElement(ProviderSetting.GeminiWeb.serializer(), decoded) as kotlinx.serialization.json.JsonObject
        return (result["useNewWebRequest"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
    }

    @Test fun `v1060 old settings default off and model edits preserve an enabled trial`() {
        assertFalse(trialSaved(trialDraft()))
        assertFalse(trialSaved(trialDraft(false)))
        val edited = trialDraft(true).copyProvider(name = "renamed") as ProviderSetting.GeminiWeb
        assertTrue(trialSaved(edited))
    }

    @Test fun `v1060 login saves only the account and preserves enabled and disabled drafts independently`() {
        for (saved in listOf(false, true)) {
            val previous = trialDraft(saved)
            val edited = trialDraft(!saved).copy(id = previous.id)
            val verified = edited.copy(cookie = "fake-new")
            val active = mergeVerifiedGeminiWebLogin(listOf(previous), verified).single() as ProviderSetting.GeminiWeb
            assertEquals(saved, trialSaved(active))
            val draft = rebaseGeminiWebLoginDraft(edited, previous, active)
            assertEquals(!saved, trialSaved(draft)); assertEquals("fake-new", draft.cookie)
            assertEquals(!saved, trialSaved(rebaseGeminiWebLoginDraft(previous, previous, edited)))
        }
    }

    private fun candidate() = ProviderSetting.GeminiWeb(
        cookie = "__Secure-1PSID=FAKE_NEW_SESSION; OSID=FAKE_NEW_HOST_SESSION",
        userAgent = "FAKE_NEW_BROWSER",
    )

    @Test fun `successful validation awaits actual commit before reporting completion`() = runBlocking {
        val candidate = candidate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val work = async {
            verifyAndCommitGeminiWebLogin(candidate,
                verify = { assertSame(candidate, it); events += "verified" },
                commit = { assertSame(candidate, it); events += "commit-start"; entered.complete(Unit); release.await(); events += "persisted" },
            )
            events += "completed"
        }
        yield()
        assertTrue("Persistence must actually be called", entered.isCompleted)
        assertFalse("Success must await persistence", work.isCompleted)
        assertEquals(listOf("verified", "commit-start"), events)
        release.complete(Unit)
        work.await()
        assertEquals(listOf("verified", "commit-start", "persisted", "completed"), events)
    }

    @Test fun `homepage rejection leaves old saved credential unchanged`() = runBlocking {
        val candidate = candidate()
        var saved = "FAKE_OLD_SESSION"
        val problem = IllegalStateException("fixture homepage rejection")
        val failure = runCatching {
            verifyAndCommitGeminiWebLogin(candidate,
                verify = { throw problem },
                commit = { saved = it.cookie },
            )
        }.exceptionOrNull()
        assertSame(problem, failure)
        assertEquals("FAKE_OLD_SESSION", saved)
    }

    @Test fun `cancelled validation never commits candidate`() = runBlocking {
        var commits = 0
        val failure = runCatching {
            verifyAndCommitGeminiWebLogin(candidate(),
                verify = { throw CancellationException("fixture cancellation") },
                commit = { commits++ },
            )
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(0, commits)
    }

    @Test fun `persistence failure is not converted into login success`() = runBlocking {
        val problem = IllegalStateException("fixture persistence failure")
        val failure = runCatching {
            verifyAndCommitGeminiWebLogin(candidate(), verify = {}, commit = { throw problem })
        }.exceptionOrNull()
        assertSame(problem, failure)
    }

    @Test fun `commit merges only login fields into latest matching supplier`() {
        val candidate = candidate()
        val latest = candidate.copy(name = "RECENT_NAME", cookie = "FAKE_OLD_SESSION", userAgent = "FAKE_OLD_BROWSER", buildLabel = "RECENT_BUILD")
        val other = ProviderSetting.GeminiWeb(cookie = "FAKE_OTHER_ACCOUNT")
        val result = mergeVerifiedGeminiWebLogin(listOf(other, latest), candidate)
        assertSame(other, result[0])
        val saved = result[1] as ProviderSetting.GeminiWeb
        assertEquals("RECENT_NAME", saved.name)
        assertEquals("RECENT_BUILD", saved.buildLabel)
        assertEquals(candidate.cookie, saved.cookie)
        assertEquals(candidate.userAgent, saved.userAgent)
        assertSame(latest.models, saved.models)
    }

    @Test fun `deleted supplier is never recreated by a late login callback`() {
        val candidate = candidate()
        val other = ProviderSetting.GeminiWeb(cookie = "FAKE_OTHER_ACCOUNT")
        assertNotNull(runCatching { mergeVerifiedGeminiWebLogin(listOf(other), candidate) }.exceptionOrNull())
        assertEquals("FAKE_OTHER_ACCOUNT", other.cookie)
    }

    @Test fun `successful login keeps unsaved name and build edits in the form`() {
        val previous = candidate().copy(name = "BEFORE", buildLabel = "BEFORE_BUILD", cookie = "FAKE_OLD_SESSION")
        val draft = previous.copy(name = "UNSAVED_NAME", buildLabel = "UNSAVED_BUILD")
        val savedLogin = previous.copy(cookie = "FAKE_NEW_SESSION", userAgent = "FAKE_NEW_BROWSER")
        val result = rebaseGeminiWebLoginDraft(draft, previous, savedLogin)
        assertEquals("UNSAVED_NAME", result.name)
        assertEquals("UNSAVED_BUILD", result.buildLabel)
        assertEquals(savedLogin.cookie, result.cookie)
        assertEquals(savedLogin.userAgent, result.userAgent)
    }

    @Test fun `unmodified form fields follow the latest persisted settings`() {
        val previous = candidate().copy(name = "BEFORE")
        val latest = previous.copy(name = "LATEST_NAME", enabled = false)
        val result = rebaseGeminiWebLoginDraft(previous, previous, latest)
        assertEquals("LATEST_NAME", result.name)
        assertFalse(result.enabled)
    }

    @Test fun `manual cookie edits made during validation are not overwritten in the form`() {
        val previous = candidate().copy(cookie = "FAKE_OLD_SESSION")
        val draft = previous.copy(cookie = "FAKE_MANUAL_DRAFT", userAgent = "FAKE_MANUAL_BROWSER")
        val latest = previous.copy(cookie = "FAKE_SERVER_RESULT", userAgent = "FAKE_SERVER_BROWSER")
        val result = rebaseGeminiWebLoginDraft(draft, previous, latest)
        assertEquals("FAKE_MANUAL_DRAFT", result.cookie)
        assertEquals("FAKE_MANUAL_BROWSER", result.userAgent)
    }

    @Test fun `supplier type changed during validation is not replaced with Gemini`() {
        val candidate = candidate()
        val changedType = ProviderSetting.OpenAI(id = candidate.id)
        assertNotNull(runCatching { mergeVerifiedGeminiWebLogin(listOf(changedType), candidate) }.exceptionOrNull())
    }
}
