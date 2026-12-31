package me.rerere.ai.provider.providers.chatgpt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class PlanRouteIsolationTest {
    private val messages = listOf(UIMessage.system("Be brief."), UIMessage.user("hello"))
    private val tool = Tool(
        name = "get_time",
        description = "Get the time",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        execute = { emptyList() },
    )
    private val params = TextGenerationParams(
        model = Model(
            modelId = "custom-model",
            abilities = listOf(ModelAbility.TOOL),
            tools = setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration),
        ),
        tools = listOf(tool),
        sessionId = "session-42",
        customHeaders = listOf(CustomHeader("Authorization", "stale")),
        temperature = 0.5f,
        topP = 0.75f,
        maxTokens = 256,
    )
    private val requests = mutableListOf<Request>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        requests += chain.request()
        val event = """data: {"type":"response.completed","response":{"id":"resp-1","status":"completed"}}"""
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body("$event\n\n".toResponseBody("text/event-stream".toMediaType()))
            .build()
    }.build()

    private fun Request.bodyText() = Buffer().also { body!!.writeTo(it) }.readUtf8()

    @Test
    fun `plan sends the real bearer and additional tools on the first generation request`() = runBlocking {
        val plan = PlanChatGPTProvider(client) { _, _ -> OAuthCredential(accessToken = "plan", accountId = "user-1") }
        val result = plan.generateText(ProviderSetting.ChatGPT(), messages, params)
        assertEquals("resp-1", result.id)
        val request = requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://api.openai.com/v1/responses", request.url.toString())
        assertEquals(listOf("Bearer plan"), request.headers("Authorization"))
        assertNull(request.header("ChatGPT-Account-ID"))
        assertNull(request.header("originator"))
        listOf("session-id", "thread-id", "x-client-request-id").forEach {
            assertEquals("session-42", request.header(it))
        }
        val body = json.parseToJsonElement(request.bodyText()).jsonObject
        assertFalse("temperature" in body || "top_p" in body || "max_output_tokens" in body)
        val input = body.getValue("input").jsonArray
        val additional = input.first().jsonObject
        assertEquals("additional_tools", additional.getValue("type").jsonPrimitive.content)
        assertEquals("developer", additional.getValue("role").jsonPrimitive.content)
        assertEquals("get_time", additional.getValue("tools").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals("Be brief.", input[1].jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals("web_search", body.getValue("tools").jsonArray.single().jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `codex keeps its original handshake and opt-in bearer with identical top level tools`() = runBlocking {
        val codex = ChatGPTProvider(client) { _, _ -> OAuthCredential(accessToken = "codex", accountId = "user-2") }
        codex.generateText(ProviderSetting.ChatGPT(), messages, params)
        codex.preserveConfiguredAuthorization = true
        codex.generateText(ProviderSetting.ChatGPT(), messages, params)
        assertEquals(listOf("Bearer", "Bearer codex"), requests.map { it.header("Authorization") })
        requests.forEach { request ->
            assertEquals("https://chatgpt.com/backend-api/codex/responses", request.url.toString())
            assertEquals("user-2", request.header("ChatGPT-Account-ID"))
            assertEquals("codex_cli_rs", request.header("originator"))
            assertEquals("session-42", request.header("session-id"))
            assertNull(request.header("thread-id"))
            assertNull(request.header("x-client-request-id"))
            assertLegacyTools(request)
        }
        assertEquals(requests.first().bodyText(), requests.last().bodyText())
    }

    @Test
    fun `api key retains authentication sampling and tool order`() = runBlocking {
        val setting = ProviderSetting.OpenAI(apiKey = "test-key", useResponseApi = true)
        ResponseAPI(client).streamText(setting, messages, params).toList()
        val request = requests.single()
        assertEquals(listOf("Bearer test-key"), request.headers("Authorization"))
        assertNull(request.header("thread-id"))
        assertNull(request.header("x-client-request-id"))
        val body = json.parseToJsonElement(request.bodyText()).jsonObject
        assertEquals("0.5", body.getValue("temperature").jsonPrimitive.content)
        assertEquals("0.75", body.getValue("top_p").jsonPrimitive.content)
        assertEquals("256", body.getValue("max_output_tokens").jsonPrimitive.content)
        assertLegacyTools(request)
    }

    private fun assertLegacyTools(request: Request) {
        val raw = request.bodyText()
        assertFalse("additional_tools" in raw)
        val schema = json.encodeToJsonElement(tool.parameters())
        val expected = """[{"type":"function","name":"get_time","description":"Get the time","parameters":$schema,"strict":false},{"type":"web_search"},{"type":"image_generation","model":"gpt-image-2.5-sunburst"}]"""
        assertEquals(expected, raw.substringAfter("\"tools\":").removeSuffix("}"))
    }

    @Test
    fun `only plan omits an empty top level tool array`() {
        val api = ResponseAPI(client)
        val unsupported = params.copy(
            tools = emptyList(),
            model = params.model.copy(tools = setOf(BuiltInTools.UrlContext)),
        )
        val plan = api.buildRequestBody(CHATGPT_CAPABILITIES, messages, unsupported, stream = true)
        val codex = api.buildRequestBody(CODEX_CAPABILITIES, messages, unsupported, stream = true)
        assertFalse("tools" in plan)
        assertEquals("[]", codex.getValue("tools").toString())
    }

    @Test
    fun `plan and exhausted api keys preserve status retry interval and limit source`() = runBlocking {
        val rejected = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val error = """{"error":{"message":"busy","metadata":{"limit_source":"provider"}}}"""
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .header("Retry-After", "17")
                .body(error.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val plan = PlanChatGPTProvider(rejected) { _, _ -> OAuthCredential(accessToken = "plan") }
        val api = ResponseAPI(rejected)
        val setting = ProviderSetting.OpenAI(apiKey = "first,second", useResponseApi = true)
        suspend fun assertLimited(block: suspend () -> Unit) {
            requests.clear()
            val failure = runCatching { block() }.exceptionOrNull() as HttpException
            assertEquals(429, failure.statusCode)
            assertEquals(17.seconds, failure.retryAfter)
            assertEquals("provider", failure.limitSource)
        }
        assertLimited { plan.generateText(ProviderSetting.ChatGPT(), messages, params) }
        assertEquals("Bearer plan", requests.single().header("Authorization"))
        val expected = listOf("Bearer first", "Bearer second")
        assertLimited { api.streamText(setting, messages, params).toList() }
        assertEquals(expected, requests.mapNotNull { it.header("Authorization") }.sorted())
        assertLimited { api.generateText(setting, messages, params) }
        assertEquals(expected, requests.mapNotNull { it.header("Authorization") }.sorted())
    }
}
