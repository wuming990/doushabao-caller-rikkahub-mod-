package me.rerere.rikkahub.data.codex

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.AccountCredentialProvider
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1044BasisPointsChannelTest {
    @Test
    fun `bps request keeps model and cache key and maps max to xhigh`() {
        val body = buildJsonObject {
            put("model", "gpt-6-astra")
            put("stream", true)
            put("store", false)
            put("temperature", 0.2)
            put("prompt_cache_key", "conversation-1")
            put("include", buildJsonArray { add("reasoning.encrypted_content") })
            put("reasoning", buildJsonObject { put("effort", "max"); put("summary", "auto") })
            put("input", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "第一句") })
                add(buildJsonObject { put("role", "assistant"); put("content", "回答") })
                add(buildJsonObject { put("role", "user"); put("content", "继续") })
            })
        }
        val bps = BasisPointsRequestTransformer.transform(body)
        assertEquals("gpt-6-astra", bps["model"]!!.jsonPrimitive.content)
        assertEquals("xhigh", bps["reasoning_effort"]!!.jsonPrimitive.content)
        assertEquals("explicit", bps["model_selection"]!!.jsonPrimitive.content)
        assertFalse(bps.containsKey("temperature"))
        assertFalse(bps.containsKey("include"))
        assertEquals(body["input"], bps["input"])
        // 参考实现保留 prompt_cache_key；删掉它会让上游认不出同一会话。
        assertEquals("conversation-1", bps["prompt_cache_key"]!!.jsonPrimitive.content)
    }

    @Test
    fun `same conversation keeps task id while a new turn only changes turn id`() {
        val turn1 = buildJsonObject {
            put("model", "gpt-6-astra"); put("prompt_cache_key", "conversation-1")
            put("input", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "第一句") }) })
        }
        val turn2 = buildJsonObject {
            put("model", "gpt-6-astra"); put("prompt_cache_key", "conversation-1")
            put("input", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "第一句") })
                add(buildJsonObject { put("role", "assistant"); put("content", "回答") })
                add(buildJsonObject { put("role", "user"); put("content", "第二句") })
            })
        }
        val one = BasisPointsRequestTransformer.transform(turn1)["metadata"]!!.jsonObject
        val two = BasisPointsRequestTransformer.transform(turn2)["metadata"]!!.jsonObject
        assertEquals(one["task_id"], two["task_id"])
        assertNotEquals(one["turn_id"], two["turn_id"])
        assertEquals(one, BasisPointsRequestTransformer.transform(turn1)["metadata"]!!.jsonObject)
    }

    @Test
    fun `missing stable conversation id is refused instead of guessing from content`() {
        val body = buildJsonObject {
            put("model", "gpt-6-astra")
            put("input", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "同样的开场白") }) })
        }
        val err = runCatching { BasisPointsRequestTransformer.transform(body) }.exceptionOrNull()
        assertTrue("must refuse, not derive identity from message content", err is IllegalStateException)
        assertTrue(err!!.message!!.contains("会话标识"))
    }

    @Test
    fun `identical leading system prompt does not merge two conversations`() {
        // Codex 把系统提示作为 input 开头。若按首条内容取会话种子，两个对话会共用 task_id。
        val system = buildJsonObject { put("role", "developer"); put("content", "同一段系统提示") }
        fun body(key: String, text: String) = buildJsonObject {
            put("model", "gpt-6-astra"); put("prompt_cache_key", key)
            put("input", buildJsonArray { add(system); add(buildJsonObject { put("role", "user"); put("content", text) }) })
        }
        val a = BasisPointsRequestTransformer.transform(body("conversation-a", "甲"))["metadata"]!!.jsonObject
        val b = BasisPointsRequestTransformer.transform(body("conversation-b", "乙"))["metadata"]!!.jsonObject
        assertNotEquals(a["task_id"], b["task_id"])
    }

    @Test
    fun `request with tool declarations is refused instead of silently dropping them`() {
        val body = buildJsonObject {
            put("model", "gpt-6-astra"); put("prompt_cache_key", "conversation-1")
            put("input", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "查一下") }) })
            put("tools", buildJsonArray { add(buildJsonObject { put("type", "function"); put("name", "search") }) })
        }
        val err = runCatching { BasisPointsRequestTransformer.transform(body) }.exceptionOrNull()
        assertTrue("tools must not be dropped silently", err is IllegalStateException)
        assertTrue(err!!.message!!.contains("工具"))
    }

    @Test
    fun `tool result turn increments iteration without repeating request`() {
        val body = buildJsonObject {
            put("model", "gpt-6-astra"); put("prompt_cache_key", "conversation-1")
            put("input", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "查") })
                add(buildJsonObject { put("type", "function_call_output"); put("output", "结果") })
            })
        }
        val first = BasisPointsRequestTransformer.transform(body)["metadata"]!!.jsonObject
        assertEquals("2", first["agent_iteration"]!!.jsonPrimitive.content)
        assertEquals(first, BasisPointsRequestTransformer.transform(body)["metadata"]!!.jsonObject)
    }

    @Test
    fun `default route keeps chatgpt endpoint while bps route changes only generation`() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            // 生成请求必须按 SSE 返回 text/event-stream，否则会被流式解析器直接拒收。
            if (request.url.encodedPath == "/models") {
                return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_2)
                    .code(200).message("OK")
                    .body("""{"models":[{"slug":"gpt-6-astra","visibility":"list"}]}"""
                        .toResponseBody("application/json".toMediaType())).build()
            }
            val frame = """{"type":"response.completed","response":{"id":"r1","model":"gpt-6-astra","output":[],"status":"completed"}}"""
            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(200).message("OK")
                .body("data: $frame\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val credential = OAuthCredential(accessToken = "local-test-only", refreshToken = "unused", accountId = "account-1")
        val credentials = AccountCredentialProvider { _, _ -> credential }
        val provider = ChatGPTProviderProbe(client, credentials)
        provider.default()
        val official = requests.single { it.url.host == "chatgpt.com" && it.method == "POST" }
        requests.clear()
        provider.bps()
        val bps = requests.single { it.url.host == "bps.openai.com" }
        assertEquals("/backend-api/codex/responses", official.url.encodedPath)
        assertEquals("conversation-1", official.header("session-id"))
        assertEquals("/basispoints/api/responses", bps.url.encodedPath)
        assertNull(bps.header("session-id"))
        assertEquals("account-1", bps.header("ChatGPT-Account-ID"))
        assertEquals("account-1", bps.header("x-openai-account-id"))
        assertEquals("chatgpt", bps.header("x-basispoints-auth-mode"))
        val sent = Buffer().also { bps.body!!.writeTo(it) }.readUtf8()
        assertTrue(sent.contains("model_selection"))
        // 参考实现保留 prompt_cache_key，路由测试必须核对它真的还在。
        assertTrue(sent.contains("\"prompt_cache_key\":\"conversation-1\""))
        assertFalse(sent.contains("\"include\""))
    }

    @Test
    fun `bps first request retains the account authorization`() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val frame = """{"type":"response.completed","response":{"id":"r1","model":"gpt-6-astra","output":[],"status":"completed"}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(200).message("OK")
                .body("data: $frame\n\n".toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val credentials = AccountCredentialProvider { _, _ ->
            OAuthCredential(accessToken = "local-bps-auth-test", refreshToken = "unused", accountId = "account-1")
        }

        ChatGPTProviderProbe(client, credentials).bps()

        val firstRequest = requests.single()
        assertEquals("bps.openai.com", firstRequest.url.host)
        assertEquals("Bearer local-bps-auth-test", firstRequest.header("Authorization"))
    }

    private class ChatGPTProviderProbe(
        private val client: OkHttpClient,
        private val credentials: AccountCredentialProvider,
    ) {
        private val params = TextGenerationParams(
            model = Model(modelId = "gpt-6-astra", abilities = listOf(ModelAbility.REASONING)),
            reasoningLevel = ReasoningLevel.MAX,
            sessionId = "conversation-1",
        )

        suspend fun default() {
            me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider(client, credentials)
                .streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("hello")), params).toList()
        }

        suspend fun bps() {
            // v1044：注入点用属性赋值，与 CodexProvider 的真实接法保持一致；
            // ChatGPTProvider 的构造函数必须保持 (client, credentials) 两参，否则旧尾随 lambda 写法编译不过。
            val provider = me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider(client, credentials).apply {
                requestBodyRewriter = BasisPointsRequestTransformer::transform
                requestUrlRewriter = { "https://bps.openai.com/basispoints/api/responses" }
                requestHeadersRewriter = { credential ->
                    credential.accountId?.let { header("ChatGPT-Account-ID", it); header("x-openai-account-id", it) }
                    header("x-basispoints-auth-mode", "chatgpt")
                }
                sessionHeaderEnabled = false
                preserveConfiguredAuthorization = true
            }
            provider.streamText(ProviderSetting.ChatGPT(), listOf(UIMessage.user("hello")), params).toList()
        }
    }
}
