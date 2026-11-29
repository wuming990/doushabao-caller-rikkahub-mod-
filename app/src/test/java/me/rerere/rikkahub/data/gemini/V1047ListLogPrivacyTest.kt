package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.ai.RequestLoggingInterceptor
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.*
import org.junit.Test

class V1047ListLogPrivacyTest {
    @Test fun `only model discovery omits shared request logging`() = runBlocking {
        val lines = mutableListOf<String>()
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(RequestLoggingInterceptor())
            .addInterceptor(HttpLoggingInterceptor { lines.add(it) }.apply { level = HttpLoggingInterceptor.Level.HEADERS })
            .addInterceptor { chain ->
                val req = chain.request(); paths += req.url.encodedPath
                val home = req.url.encodedPath == "/app"
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (home) 200 else 400)
                    .message("fixture").body((if (home) """{"SNlM0e":"fixture-at"}""" else "private-body").toResponseBody("text/plain".toMediaType())).build()
            }.build()
        val wasEnabled = Logging.isRequestLoggingEnabled()
        val before = Logging.getRequestLogs().map { it.id }.toSet()
        Logging.setRequestLoggingEnabled(true)
        try {
            val error = runCatching { GeminiWebProvider(client, Json.Default).listModels(ProviderSetting.GeminiWeb(cookie = "__Secure-1PSID=fake-private-session")) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("400"))
            assertEquals(listOf("/app", "/_/BardChatUi/data/batchexecute"), paths)
            assertTrue("Neither homepage nor catalog request should go through the shared HTTP logger", lines.isEmpty())
            assertFalse("No discovery request may enter the in-app request log", Logging.getRequestLogs().any { it.id !in before })
            // The original client's logger still runs. Even this reference request is intercepted locally.
            client.newCall(Request.Builder().url("https://example.invalid/control").build()).execute().use { }
            assertTrue(lines.any { "/control" in it })
            assertTrue(Logging.getRequestLogs().any { it.id !in before && it.url == "https://example.invalid/control" })
        } finally {
            Logging.setRequestLoggingEnabled(wasEnabled)
        }
    }
}
