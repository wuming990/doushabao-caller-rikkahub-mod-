package me.rerere.rikkahub.data.gemini

import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** All web-list requests are intercepted; no real Google session or generation is used. */
class V1047GeminiWebListDiagnosticsTest {
    @Test
    fun `v1047 ServiceLogin is identified as a Google login page`() = runBlocking {
        val fixture = fixture(homeFinalUrl = "https://accounts.google.com/ServiceLogin?$PRIVATE_PAGE_PARAM")

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("A sign-in page must stop model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "打开首页时")
        assertContains(message, "Google 登录页")
        assertSafe(message)
        assertEquals("A sign-in page must not trigger a catalog request", 1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 account chooser takes precedence over generic signin path`() = runBlocking {
        val fixture = fixture(
            homeFinalUrl = "https://accounts.google.com/v3/signin/accountchooser?$PRIVATE_PAGE_PARAM",
        )

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("An account chooser must stop model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "打开首页时")
        assertContains(message, "Google 选账号页")
        assertSafe(message)
        assertEquals("An account chooser must not trigger a catalog request", 1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 unknown Google account path is not mislabeled as a known login page`() = runBlocking {
        val fixture = fixture(
            homeFinalUrl = "https://accounts.google.com/challenge/fixture?$PRIVATE_PAGE_PARAM",
        )

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("An unresolved Google account page must stop model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "打开首页时")
        assertContains(message, "Google 账号页面（类型未确认）")
        assertSafe(message)
        assertEquals("An unresolved account page must not trigger a catalog request", 1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 signin path on a similar non-Google domain is an unknown page`() = runBlocking {
        val fixture = fixture(
            homeFinalUrl = "https://accounts.google.invalid/signin/continue?$PRIVATE_PAGE_PARAM",
        )

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("A non-Google page must stop model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "打开首页时")
        assertContains(message, "其他页面（类型未确认）")
        assertSafe(message)
        assertEquals("An unknown page must not trigger a catalog request", 1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 catalog HTTP error reports its stage and status without response body`() = runBlocking {
        val fixture = fixture(catalogCode = 400, catalogBody = PRIVATE_BODY)

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("An unsuccessful catalog response must fail model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "读取模型名单时")
        assertContains(message, "Gemini 首页")
        assertContains(message, "400")
        assertSafe(message)
        assertEquals(2, fixture.requests.size)
        assertEquals(1, fixture.requests.count { it.url.encodedPath == "/app" })
        assertEquals(1, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 account chooser returned by catalog request is classified and fails`() = runBlocking {
        val fixture = fixture(
            catalogFinalUrl = "https://accounts.google.com/v3/signin/accountchooser?$PRIVATE_PAGE_PARAM",
        )

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("A catalog response ending at account selection must fail", failure)
        val message = diagnostic(failure)
        assertContains(message, "读取模型名单时")
        assertContains(message, "Google 选账号页")
        assertSafe(message)
        assertEquals(2, fixture.requests.size)
        assertEquals(1, fixture.requests.count { it.url.encodedPath == "/app" })
        assertEquals(1, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 homepage network failure reports missing response without private details`() = runBlocking {
        val fixture = fixture(homeFailure = IOException(PRIVATE_EMAIL))

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("A homepage network failure must be surfaced", failure)
        val message = diagnostic(failure)
        assertContains(message, "打开首页时")
        assertContains(message, "未收到网页响应")
        assertSafe(message)
        assertEquals(1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 malformed nonempty catalog response does not expose its body`() = runBlocking {
        val fixture = fixture(catalogBody = PRIVATE_BODY)

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        assertNotNull("A malformed catalog response must fail model-list loading", failure)
        val message = diagnostic(failure)
        assertContains(message, "读取模型名单时")
        assertSafe(message)
        assertEquals(2, fixture.requests.size)
        assertEquals(1, fixture.requests.count { it.url.encodedPath == "/app" })
        assertEquals(1, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1047 cancellation is propagated unchanged`() = runBlocking {
        val cancellation = CancellationException("fixture cancellation")
        val fixture = fixture(homeFailure = cancellation)

        val failure = runCatching { fixture.provider.listModels(setting()) }.exceptionOrNull()

        // Coroutine stack-trace recovery may copy the exception when crossing Dispatchers.IO.
        // An unrelated cancellation with the same text, or an ordinary list failure, is not sufficient.
        assertTrue("A user cancellation must remain a cancellation", failure is CancellationException)
        assertEquals(cancellation.message, failure?.message)
        assertTrue("The propagated signal must retain the original cancellation",
            generateSequence(failure) { it.cause }.any { it === cancellation })
        assertEquals(1, fixture.requests.size)
        assertEquals(0, fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    private data class Fixture(val provider: GeminiWebProvider, val requests: MutableList<Request>)

    private fun fixture(
        homeFinalUrl: String? = null,
        catalogFinalUrl: String? = null,
        catalogCode: Int = 200,
        catalogBody: String = "not-used-catalog-fixture",
        homeFailure: Exception? = null,
    ): Fixture {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            when (request.url.encodedPath) {
                "/app" -> {
                    homeFailure?.let { throw it }
                    response(
                        request.newBuilder().url(homeFinalUrl ?: request.url.toString()).build(),
                        200,
                        """<html><script>window.data={"SNlM0e":"$PRIVATE_AT","cfb2h":"$PRIVATE_BL","FdrFJe":"$PRIVATE_SID"}</script></html>""",
                    )
                }
                BATCH_PATH -> response(
                    request.newBuilder().url(catalogFinalUrl ?: request.url.toString()).build(),
                    catalogCode,
                    catalogBody,
                )
                else -> error("Unexpected local-test request")
            }
        }.build()
        return Fixture(GeminiWebProvider(client, Json.Default), requests)
    }

    private fun setting() = ProviderSetting.GeminiWeb(
        cookie = "__Secure-1PSID=$PRIVATE_COOKIE; __Secure-1PSIDTS=$PRIVATE_COOKIE_TS",
    )

    private fun response(request: Request, code: Int, body: String): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message(if (code == 200) "OK" else "Fixture error")
            .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType())).build()

    private fun diagnostic(failure: Throwable?): String = failure?.message.orEmpty()

    private fun assertContains(message: String, expected: String) {
        assertTrue("The user-facing diagnostic should identify the expected stage or page", expected in message)
    }

    private fun assertSafe(message: String) {
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_EMAIL in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_PAGE_PARAM in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_BODY in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_AT in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_BL in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_SID in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_COOKIE in message)
        assertFalse("A user-facing diagnostic must not disclose fixture secrets", PRIVATE_COOKIE_TS in message)
        assertFalse("A user-facing diagnostic must not disclose fixture URLs", "https://" in message)
        assertFalse("A user-facing diagnostic must not disclose fixture URLs", "http://" in message)
    }

    private companion object {
        const val BATCH_PATH = "/_/BardChatUi/data/batchexecute"
        const val PRIVATE_EMAIL = "fixture-private-user@example.invalid"
        const val PRIVATE_PAGE_PARAM = "fixture_page_secret=private-page-value"
        const val PRIVATE_BODY = "fixture-private-response-body"
        const val PRIVATE_AT = "fixture-private-at-value"
        const val PRIVATE_BL = "fixture-private-build-value"
        const val PRIVATE_SID = "fixture-private-sid-value"
        const val PRIVATE_COOKIE = "fixture-private-session-cookie"
        const val PRIVATE_COOKIE_TS = "fixture-private-session-timestamp"
    }
}
