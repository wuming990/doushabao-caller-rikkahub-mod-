package me.rerere.rikkahub.data.gemini

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gemini login tests use synthetic cookies and locally intercepted homepage responses only. */
class V1051FullCookieLoginTest {
    @Test
    fun `normalization preserves complete cookies across supported input formats`() {
        val formats = listOf(
            COOKIE_HEADER,
            "Cookie: $COOKIE_HEADER",
            "GET /app HTTP/1.1\r\nHost: gemini.google.com\r\nCookie: $COOKIE_HEADER\r\nUser-Agent: fixture-agent",
            COOKIE_PAIRS.joinToString(prefix = "{", postfix = "}") { (name, value) ->
                "\"$name\":\"$value\""
            },
            COOKIE_PAIRS.joinToString("\n") { (name, value) -> "$name=$value" },
        )

        formats.forEach { input ->
            val normalized = normalizeGeminiWebCookie(input)

            assertNotNull("A cookie containing the required PSID should normalize", normalized)
            val actual = cookieMap(normalized!!)
            assertEquals(COOKIE_PAIRS.toMap(), actual)
            assertFalse("SAPISID must not be invented", actual.containsKey("SAPISID"))
            assertEquals("Normalization must be idempotent", normalized, normalizeGeminiWebCookie(normalized))
        }
    }

    @Test
    fun `normalization still requires the exact primary PSID cookie`() {
        assertNull(
            normalizeGeminiWebCookie(
                "OSID=$FAKE_OSID; __Secure-OSID=$FAKE_SECURE_OSID; SID=$FAKE_SID; HSID=$FAKE_HSID"
            )
        )
    }

    @Test
    fun `login verification sends the complete candidate cookie once and accepts the Gemini homepage`() = runBlocking {
        val fixture = verificationFixture()

        fixture.provider.verifyLoginHome(setting(COOKIE_HEADER))

        assertEquals(1, fixture.requests.size)
        val request = fixture.requests.single()
        assertEquals("GET", request.method)
        assertEquals("gemini.google.com", request.url.host)
        assertEquals("/app", request.url.encodedPath)
        assertEquals(COOKIE_PAIRS.toMap(), cookieMap(request.header("cookie").orEmpty()))
    }

    @Test
    fun `login verification rejects a Google login page even when it contains SNlM0e`() = runBlocking {
        val incompleteCookie = "__Secure-1PSID=$FAKE_PSID"
        val fixture = verificationFixture()

        val failure = runCatching { fixture.provider.verifyLoginHome(setting(incompleteCookie)) }.exceptionOrNull()

        assertNotNull("The local service returns a login page until every fixture cookie is present", failure)
        assertEquals(1, fixture.requests.size)
        assertEquals("GET", fixture.requests.single().method)
        assertEquals("/app", fixture.requests.single().url.encodedPath)
        val response = fixture.responses.single()
        assertEquals("accounts.google.com", response.host)
    }

    private data class VerificationFixture(
        val provider: GeminiWebProvider,
        val requests: MutableList<Request>,
        val responses: MutableList<okhttp3.HttpUrl>,
    )

    private fun verificationFixture(): VerificationFixture {
        val requests = mutableListOf<Request>()
        val responses = mutableListOf<okhttp3.HttpUrl>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            if (request.url.encodedPath != "/app") {
                throw IOException("Unexpected fixture request path")
            }
            val complete = COOKIE_PAIRS.all { (name, value) ->
                GeminiWebLogin.cookieValue(request.header("cookie"), name) == value
            }
            val destination = if (complete) {
                request.url
            } else {
                "https://accounts.google.com/ServiceLogin?fixture=synthetic-login-page".toHttpUrl()
            }
            responses += destination
            val page = """<html><script>window.data={"SNlM0e":"fixture-synthetic-at"}</script></html>"""
            Response.Builder()
                .request(request.newBuilder().url(destination).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("Fixture response")
                .body(page.toResponseBody("text/html; charset=utf-8".toMediaType()))
                .build()
        }.build()
        return VerificationFixture(GeminiWebProvider(client, Json.Default), requests, responses)
    }

    private fun setting(cookie: String) = ProviderSetting.GeminiWeb(cookie = cookie)

    private fun cookieMap(header: String): Map<String, String> =
        header.split(';').mapNotNull { part ->
            val separator = part.indexOf('=')
            if (separator <= 0) null
            else part.substring(0, separator).trim() to part.substring(separator + 1).trim()
        }.toMap()

    private companion object {
        const val FAKE_PSID = "fixture-fake-psid=value-tail"
        const val FAKE_PSIDTS = "fixture-fake-psidts"
        const val FAKE_OSID = "fixture-fake-osid"
        const val FAKE_SECURE_OSID = "fixture-fake-secure-osid"
        const val FAKE_SID = "fixture-fake-sid"
        const val FAKE_HSID = "fixture-fake-hsid"
        const val FAKE_1PSIDCC = "fixture-fake-1psidcc"

        val COOKIE_PAIRS = listOf(
            "__Secure-1PSID" to FAKE_PSID,
            "__Secure-1PSIDTS" to FAKE_PSIDTS,
            "OSID" to FAKE_OSID,
            "__Secure-OSID" to FAKE_SECURE_OSID,
            "SID" to FAKE_SID,
            "HSID" to FAKE_HSID,
            "1PSIDCC" to FAKE_1PSIDCC,
        )
        val COOKIE_HEADER = COOKIE_PAIRS.joinToString("; ") { (name, value) -> "$name=$value" }
    }
}
