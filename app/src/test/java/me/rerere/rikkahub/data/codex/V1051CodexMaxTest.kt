package me.rerere.rikkahub.data.codex

import me.rerere.ai.core.ReasoningLevel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class V1051CodexMaxTest {
    @Test
    fun `Codex preserves MAX as native max effort and keeps XHIGH distinct`() {
        val max = codexSafeReasoningLevel(ReasoningLevel.MAX)
        val xhigh = codexSafeReasoningLevel(ReasoningLevel.XHIGH)

        assertEquals(ReasoningLevel.MAX, max)
        assertEquals("max", max.effort)
        assertEquals(ReasoningLevel.XHIGH, xhigh)
        assertEquals("xhigh", xhigh.effort)
    }

    @Test
    fun `Codex and ChatGPT serialization keep max distinct from xhigh without network`() = runBlocking {
        for ((level, expected) in listOf(ReasoningLevel.MAX to "max", ReasoningLevel.XHIGH to "xhigh")) {
            var outgoing: JsonObject? = null
            val client = OkHttpClient.Builder().addInterceptor { throw IOException("fixture network disabled") }.build()
            val provider = ChatGPTProvider(client) { _, _ -> OAuthCredential(accessToken = "FAKE_TEST_TOKEN") }
            provider.requestBodyRewriter = { body ->
                outgoing = body
                throw IOException("fixture intercepted serialized request")
            }
            runCatching {
                provider.streamText(
                    ProviderSetting.ChatGPT(),
                    listOf(UIMessage.user("fixture request")),
                    TextGenerationParams(
                        model = Model(modelId = "fixture-model", abilities = listOf(ModelAbility.REASONING)),
                        reasoningLevel = codexSafeReasoningLevel(level),
                    ),
                ).collect {}
            }
            assertEquals(expected, outgoing?.get("reasoning")?.jsonObject?.get("effort")?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `Codex leaves every other reasoning level unchanged`() {
        ReasoningLevel.entries
            .filterNot { it == ReasoningLevel.MAX }
            .forEach { level ->
                assertEquals("Unexpected Codex remapping for $level", level, codexSafeReasoningLevel(level))
            }
    }
}
