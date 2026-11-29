package me.rerere.rikkahub.data.gemini

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.ProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** All HTTP requests are intercepted; no real Google session or generation is used. */
class V1046GeminiWebCatalogTest {
    @Test
    fun `v1046 catalog uses current status payload`() = runBlocking {
        val fixture = fixture()

        val result = runCatching { fixture.provider.listModels(setting()) }

        assertNull("The current browser catalog request should not return HTTP 400", result.exceptionOrNull())
        assertEquals(listOf("fixture-opaque-model"), result.getOrThrow().map { it.modelId })
        assertEquals("[1]", catalogPayload(fixture.requests.single { it.url.encodedPath == BATCH_PATH }))
    }

    @Test
    fun `v1046 login redirect never queries model catalog`() = runBlocking {
        val fixture = fixture(loginRedirect = true)

        val result = runCatching { fixture.provider.listModels(setting()) }

        assertNotNull(result.exceptionOrNull())
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Google 登录页"))
        assertEquals("A sign-in page must not be used to request the model catalog", 0,
            fixture.requests.count { it.url.encodedPath == BATCH_PATH })
    }

    @Test
    fun `v1046 valid app query is not a login redirect`() = runBlocking {
        val fixture = fixture(finalAppUrl = "https://gemini.google.com/app?continue=https%3A%2F%2Faccounts.google.com%2Fsignin")

        val result = runCatching { fixture.provider.listModels(setting()) }

        assertNull("An authenticated Gemini page is not a sign-in page because of a query value", result.exceptionOrNull())
        assertEquals(listOf("fixture-opaque-model"), result.getOrThrow().map { it.modelId })
    }

    private data class Fixture(val provider: GeminiWebProvider, val requests: List<Request>)

    private fun fixture(loginRedirect: Boolean = false, finalAppUrl: String? = null): Fixture {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            when (request.url.encodedPath) {
                "/app" -> response(
                    when {
                        loginRedirect -> request.newBuilder().url("https://accounts.google.com/ServiceLogin").build()
                        finalAppUrl != null -> request.newBuilder().url(finalAppUrl).build()
                        else -> request
                    },
                    200,
                    """<html><script>window.data={"SNlM0e":"fake-at","cfb2h":"fake-bl","FdrFJe":"fake-sid"}</script></html>""",
                )
                BATCH_PATH -> if (!loginRedirect && catalogPayload(request) == "[1]") {
                    response(request, 200, catalogFrame())
                } else {
                    response(request, 400, """[["er",null,null,null,null,400,null,null,null,3]]""")
                }
                else -> error("Unexpected local-test request")
            }
        }.build()
        return Fixture(GeminiWebProvider(client, Json.Default), requests)
    }

    private fun setting() = ProviderSetting.GeminiWeb(
        cookie = "__Secure-1PSID=local-test-session-value; __Secure-1PSIDTS=local-test-timestamp",
    )

    private fun response(request: Request, code: Int, body: String): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
            .message(if (code == 200) "OK" else "Fixture error")
            .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType())).build()

    private fun catalogPayload(request: Request): String {
        val buffer = okio.Buffer()
        request.body!!.writeTo(buffer)
        val fields = buffer.readUtf8().split('&').associate { field ->
            val value = field.split('=', limit = 2)
            URLDecoder.decode(value[0], "UTF-8") to URLDecoder.decode(value.getOrElse(1) { "" }, "UTF-8")
        }
        return Json.parseToJsonElement(fields.getValue("f.req")).jsonArray[0].jsonArray[0].jsonArray[1].jsonPrimitive.content
    }

    private fun catalogFrame(): String {
        val model = MutableList<JsonElement>(18) { JsonNull }.apply {
            this[0] = JsonPrimitive("fixture-opaque-model")
            this[1] = JsonPrimitive("MODEL")
            this[11] = JsonPrimitive("Fixture Gemini")
        }
        val body = MutableList<JsonElement>(18) { JsonNull }.apply {
            this[14] = JsonPrimitive(1000)
            this[15] = JsonArray(listOf(JsonArray(model)))
        }
        val row = JsonArray(listOf(JsonPrimitive("wrb.fr"), JsonPrimitive("otAQ7b"), JsonPrimitive(JsonArray(body).toString())))
        val envelope = JsonArray(listOf(row)).toString()
        return ")]}'\n${envelope.length}\n$envelope\n"
    }

    private companion object {
        const val BATCH_PATH = "/_/BardChatUi/data/batchexecute"
    }
}
