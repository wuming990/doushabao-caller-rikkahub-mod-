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

/** All homepage responses are local interceptor fixtures; no Google session or network is used. */
class V1050WebLoginHomeTest {
    @Test
    fun `v1050 capture accepts only the exact Gemini app routes`() {
        listOf(
            "https://gemini.google.com/app",
            "https://gemini.google.com/app/",
            "https://gemini.google.com/u/1/app",
            "https://gemini.google.com/u/1/app/",
            "https://gemini.google.com/app?fixture_query=private-value#fixture-fragment",
            "https://gemini.google.com/u/1/app?hl=zh-CN#main",
        ).forEach { url ->
            assertTrue("Expected trusted Gemini app URL to be capturable: $url",
                GeminiWebLogin.isReadyToCapture(url, SYNTHETIC_COOKIE))
        }
    }

    @Test
    fun `v1050 capture rejects blank unrelated insecure userinfo and similar URLs`() {
        listOf(
            "about:blank",
            "https://www.google.com/app",
            "https://gemini.google.com/",
            "http://gemini.google.com/app",
            "https://fixture-user:fixture-password@gemini.google.com/app",
            "https://gemini.google.com.evil.invalid/app",
            "https://gemini.google.invalid/app",
            "https://gemini.google.com@fixture.invalid/app",
        ).forEach { url ->
            assertFalse("Expected untrusted URL to be rejected: $url",
                GeminiWebLogin.isReadyToCapture(url, SYNTHETIC_COOKIE))
        }
    }

    @Test
    fun `v1050 verification accepts a trusted homepage and reads only app with the draft cookie`() = runBlocking {
        val fixture = fixture(homeFinalUrl = "https://gemini.google.com/u/1/app?hl=zh-CN#main")
        val draft = setting()

        fixture.provider.verifyLoginHome(draft)

        assertOnlyHomepageRequest(fixture.requests)
        val sentCookie = fixture.requests.single().header("cookie").orEmpty()
        assertTrue(sentCookie.contains("__Secure-1PSID=$PRIVATE_DRAFT_COOKIE"))
        assertTrue(sentCookie.contains("__Secure-1PSIDTS=$PRIVATE_DRAFT_COOKIE_TS"))
    }

    @Test
    fun `v1050 verification blocks a 200 Google login page even with homepage markers`() = runBlocking {
        val fixture = fixture(
            homeFinalUrl = "https://accounts.google.com/ServiceLogin?$PRIVATE_PAGE_PARAM",
            homeBody = validHomepage(),
        )

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertNotNull("A login page must not count as a verified Gemini homepage", failure)
        assertSafeFailure(failure!!)
        assertOnlyHomepageRequest(fixture.requests)
    }

    @Test
    fun `v1050 verification blocks a 200 unknown host with fake homepage markers`() = runBlocking {
        val fixture = fixture(
            homeFinalUrl = "https://fixture-home.invalid/app?$PRIVATE_PAGE_PARAM",
            homeBody = validHomepage(),
        )

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertNotNull("Homepage markers on an unknown host must not be trusted", failure)
        assertSafeFailure(failure!!)
        assertOnlyHomepageRequest(fixture.requests)
    }

    @Test
    fun `v1050 verification blocks a trusted homepage missing required session data`() = runBlocking {
        val fixture = fixture(homeBody = """<html><script>window.data={"cfb2h":"$PRIVATE_BL"}</script></html>""")

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertNotNull("A real Gemini homepage without required session data must fail", failure)
        assertSafeFailure(failure!!)
        assertOnlyHomepageRequest(fixture.requests)
    }

    @Test
    fun `v1050 verification blocks unsuccessful homepage responses without exposing the body`() = runBlocking {
        val fixture = fixture(homeCode = 403, homeBody = PRIVATE_BODY)

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertNotNull("An unsuccessful homepage response must fail verification", failure)
        assertSafeFailure(failure!!)
        assertOnlyHomepageRequest(fixture.requests)
    }

    @Test
    fun `v1050 verification blocks homepage network failure without exposing its detail`() = runBlocking {
        val fixture = fixture(homeFailure = IOException(PRIVATE_NETWORK_DETAIL))

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertNotNull("A homepage network failure must fail verification", failure)
        assertSafeFailure(failure!!)
        assertOnlyHomepageRequest(fixture.requests)
    }

    @Test
    fun `v1050 verification propagates cancellation unchanged`() = runBlocking {
        val cancellation = CancellationException("fixture cancellation")
        val fixture = fixture(homeFailure = cancellation)

        val failure = runCatching { fixture.provider.verifyLoginHome(setting()) }.exceptionOrNull()

        assertTrue("Verification must preserve cancellation", failure is CancellationException)
        assertEquals(cancellation.message, failure?.message)
        assertTrue("The propagated signal must retain the original cancellation",
            generateSequence(failure) { it.cause }.any { it === cancellation })
        assertOnlyHomepageRequest(fixture.requests)
    }

    private data class Fixture(val provider: GeminiWebProvider, val requests: MutableList<Request>)

    private fun fixture(
        homeFinalUrl: String? = null,
        homeCode: Int = 200,
        homeBody: String = validHomepage(),
        homeFailure: Exception? = null,
    ): Fixture {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            if (request.url.encodedPath != "/app") {
                throw IOException("Unexpected local-test request")
            }
            homeFailure?.let { throw it }
            response(
                request.newBuilder().url(homeFinalUrl ?: request.url.toString()).build(),
                homeCode,
                homeBody,
            )
        }.build()
        return Fixture(GeminiWebProvider(client, Json.Default), requests)
    }

    private fun setting() = ProviderSetting.GeminiWeb(
        cookie = "__Secure-1PSID=$PRIVATE_DRAFT_COOKIE; __Secure-1PSIDTS=$PRIVATE_DRAFT_COOKIE_TS",
    )

    private fun validHomepage(): String =
        """<html><script>window.data={"SNlM0e":"$PRIVATE_AT","cfb2h":"$PRIVATE_BL","FdrFJe":"$PRIVATE_SID"}</script></html>"""

    private fun response(request: Request, code: Int, body: String): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message(if (code == 200) "OK" else "Fixture error")
            .body(body.toResponseBody("text/html; charset=utf-8".toMediaType())).build()

    private fun assertOnlyHomepageRequest(requests: List<Request>) {
        assertEquals("Verification must issue exactly one request", 1, requests.size)
        assertEquals("/app", requests.single().url.encodedPath)
        assertEquals("GET", requests.single().method)
    }

    private fun assertSafeFailure(failure: Throwable) {
        val message = failure.message.orEmpty()
        listOf(
            PRIVATE_AT,
            PRIVATE_BL,
            PRIVATE_SID,
            PRIVATE_DRAFT_COOKIE,
            PRIVATE_DRAFT_COOKIE_TS,
            PRIVATE_PAGE_PARAM,
            PRIVATE_BODY,
            PRIVATE_NETWORK_DETAIL,
        ).forEach { secret ->
            assertFalse("A verification failure must not disclose synthetic private content", secret in message)
        }
    }

    private companion object {
        const val SYNTHETIC_COOKIE = "__Secure-1PSID=fixture-private-session-cookie-value"
        const val PRIVATE_AT = "fixture-private-at-value"
        const val PRIVATE_BL = "fixture-private-build-value"
        const val PRIVATE_SID = "fixture-private-sid-value"
        const val PRIVATE_DRAFT_COOKIE = "fixture-private-draft-session-cookie"
        const val PRIVATE_DRAFT_COOKIE_TS = "fixture-private-draft-timestamp"
        const val PRIVATE_PAGE_PARAM = "fixture_page_secret=private-page-value"
        const val PRIVATE_BODY = "fixture-private-response-body"
        const val PRIVATE_NETWORK_DETAIL = "fixture-private-network-detail"
    }
}
