package me.rerere.rikkahub.data.gemini

import java.net.URLDecoder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.supportsReasoning
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1020：对 Gemini 网页版供应商执行真实 public API 的协议回归。
 *
 * 所有网络都由 OkHttp interceptor 固定应答；任何未列出的 URL/host 会立即失败，
 * 因而这些测试不会连接 Google，也不使用真实 Cookie、at 或账号数据。
 */
class V1020GeminiWebProviderTest {
    @Test
    fun `目录从账号状态RPC获取Argon并保留账号opaque模型ID`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 77)))

        val models = fixture.provider.listModels(setting())

        assertEquals(listOf(ARGON_ID), models.map { it.modelId })
        assertEquals("Gemini 4 Argon", models.single().displayName)
    }

    @Test
    fun `同名不同opaqueID的账号模型都保留`() = runBlocking {
        val fixture = fixture(
            models = listOf(
                modelItem("argon-account-id-a", "MODEL", "Gemini 4 Argon", number17 = 77),
                modelItem("argon-account-id-b", "MODEL", "Gemini 4 Argon", number17 = 78),
            ),
        )

        val models = fixture.provider.listModels(setting())

        assertEquals(listOf("argon-account-id-a", "argon-account-id-b"), models.map { it.modelId })
        assertEquals(2, models.count { it.displayName == "Gemini 4 Argon" })
    }

    @Test
    fun `同一provider换cookie后重新读取对应账号目录`() = runBlocking {
        val fixture = fixture(modelsForCookie = { cookie ->
            if (cookie.contains("account-one")) {
                listOf(modelItem("account-one-model", "MODEL", "Account One", number17 = 11))
            } else {
                listOf(modelItem("account-two-model", "MODEL", "Account Two", number17 = 22))
            }
        })

        val first = fixture.provider.listModels(setting(cookie = fakeCookie("account-one")))
        val second = fixture.provider.listModels(setting(cookie = fakeCookie("account-two")))

        assertEquals(listOf("account-one-model"), first.map { it.modelId })
        assertEquals(listOf("account-two-model"), second.map { it.modelId })
    }

    @Test
    fun `读取otAQ7b状态RPC而不是静态模型名单`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 77)))

        fixture.provider.listModels(setting())

        val request = fixture.requests.single { it.url.encodedPath == BATCH_PATH }
        assertEquals("POST", request.method)
        val rpc = Json.Default.parseToJsonElement(formValues(request).getValue("f.req"))
            .jsonArray[0].jsonArray[0].jsonArray
        assertEquals("otAQ7b", rpc[0].jsonPrimitive.content)
        assertEquals("[1]", rpc[1].jsonPrimitive.content)
        assertEquals(JsonNull, rpc[2])
        assertEquals("generic", rpc[3].jsonPrimitive.content)
    }

    @Test
    fun `账号状态不是已登录时不返回静态模型`() = runBlocking {
        val fixture = fixture(accountStatus = 1016)

        val failure = captureFailure { fixture.provider.listModels(setting()) }

        assertNotNull(failure)
    }

    @Test
    fun `状态RPC HTTP失败时不返回静态模型`() = runBlocking {
        val fixture = fixture(statusHttpCode = 503)

        val failure = captureFailure { fixture.provider.listModels(setting()) }

        assertNotNull(failure)
    }

    @Test
    fun `账号目录为空时不回退到静态模型`() = runBlocking {
        val fixture = fixture(models = emptyList())
        var returned: List<Model>? = null
        val failure = captureFailure { returned = fixture.provider.listModels(setting()) }

        assertTrue(failure != null || returned.isNullOrEmpty())
        assertFalse(returned.orEmpty().any { it.modelId in LEGACY_STATIC_IDS })
    }

    @Test
    fun `请求模型头第四槽使用账号返回的opaqueID`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 77)))

        collect(fixture, model(ARGON_ID, "Gemini 4 Argon"))

        val header = requestModelHeader(fixture.requests.single { it.url.encodedPath == STREAM_PATH })
        assertEquals(ARGON_ID, header[4].jsonPrimitive.content)
    }

    @Test
    fun `header尾部modelnumber和inner79都来自模型项17`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem("flash-account-id", "MODEL", "Flash", number17 = 73)))

        collect(fixture, model("flash-account-id", "Flash"))

        val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
        val header = requestModelHeader(request)
        val inner = requestInner(request)
        assertEquals("73", header[header.size - 3].jsonPrimitive.content)
        assertEquals("73", inner[79].jsonPrimitive.content)
        assertEquals(header[header.size - 3], inner[79])
        assertEquals("1", header[header.size - 2].jsonPrimitive.content)
    }

    @Test
    fun `模型项17缺失时modelnumber回退到模型项9`() = runBlocking {
        val fixture = fixture(
            models = listOf(modelItem("fallback-number-id", "MODEL", "Fallback", number17 = null, number9 = 31)),
        )

        collect(fixture, model("fallback-number-id", "Fallback"))

        val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
        val header = requestModelHeader(request)
        assertEquals("31", header[header.size - 3].jsonPrimitive.content)
        assertEquals("31", requestInner(request)[79].jsonPrimitive.content)
    }

    @Test
    fun `tier字段8容量2写入header11`() = runBlocking {
        val fixture = fixture(
            models = listOf(modelItem(ARGON_ID, "MODEL", "Argon", number17 = 77)),
            tierFlags = JsonArray(listOf(number(8))),
        )

        collect(fixture, model(ARGON_ID, "Argon"))

        assertEquals("2", requestModelHeader(fixture.requests.single { it.url.encodedPath == STREAM_PATH })[11].jsonPrimitive.content)
    }

    @Test
    fun `capability字段115容量4写入header11`() = runBlocking {
        val fixture = fixture(
            models = listOf(modelItem(ARGON_ID, "MODEL", "Argon", number17 = 77)),
            capabilityFlags = JsonArray(listOf(number(115))),
        )

        collect(fixture, model(ARGON_ID, "Argon"))

        assertEquals("4", requestModelHeader(fixture.requests.single { it.url.encodedPath == STREAM_PATH })[11].jsonPrimitive.content)
    }

    @Test
    fun `tier字段21时容量使用模型项13而不是header11`() = runBlocking {
        val fixture = fixture(
            models = listOf(modelItem(ARGON_ID, "MODEL", "Argon", number17 = 77, capacity13 = 1)),
            tierFlags = JsonArray(listOf(number(21))),
        )

        collect(fixture, model(ARGON_ID, "Argon"))

        val header = requestModelHeader(fixture.requests.single { it.url.encodedPath == STREAM_PATH })
        assertEquals(JsonNull, header[11])
        assertEquals("1", header[12].jsonPrimitive.content)
    }

    @Test
    fun `未知opaqueID不能静默调用默认模型`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem("known-account-id", "MODEL", "Known", number17 = 12)))

        val failure = captureFailure {
            fixture.provider.streamText(setting(), listOf(userMessage("test")), params(model("unknown-account-id"))).toList()
        }

        assertNotNull(failure)
        assertTrue(fixture.requests.none { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `旧3点8别名在账号仅有3点5时不能偷换`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem("flash-35-account-id", "MODEL", "Gemini 3.5 Flash", number17 = 35)))

        val failure = captureFailure {
            fixture.provider.streamText(
                setting(),
                listOf(userMessage("test")),
                params(model("gemini-3.8-flash", "Gemini 3.8 Flash")),
            ).toList()
        }

        assertNotNull(failure)
        assertTrue(fixture.requests.none { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `目录精确含3点8全名时可规范化解析并使用真实ID`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem("flash-38-account-id", "MODEL", "Gemini 3.8 Flash", number17 = 38)))

        collect(fixture, model("  gemini 3.8 flash  ", " GEMINI 3.8 FLASH "))

        assertEquals(
            "flash-38-account-id",
            requestModelHeader(fixture.requests.single { it.url.encodedPath == STREAM_PATH })[4].jsonPrimitive.content,
        )
    }

    @Test
    fun `累计快照A到AB到ABC最终只显示ABC`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "A", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "AB", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "ABC", 2)), saveSignal = "saved")),
            ),
        )

        val result = collect(fixture)

        assertEquals("ABC", result.text)
    }

    @Test
    fun `相同累计帧重复到达不会重复正文`() = runBlocking {
        val repeated = streamPayload(listOf(candidate("rcid-main", "相同帧", 1)))
        val fixture = fixture(
            streamRows = listOf(
                streamRow(repeated),
                streamRow(repeated),
                streamRow(streamPayload(listOf(candidate("rcid-main", "相同帧", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("相同帧", collect(fixture).text)
    }

    @Test
    fun `中间文字修订后最终以最新全文为准`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "The cat", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "The cot", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "The coat", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("The coat", collect(fixture).text)
    }

    @Test
    fun `累计正文缩短后不保留旧尾巴`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "这是一段较长的草稿", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "短稿", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "短稿", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("短稿", collect(fixture).text)
    }

    @Test
    fun `模型真实生成的连续重复字不被去重`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "哈哈哈哈", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("哈哈哈哈", collect(fixture).text)
    }

    @Test
    fun `中文和emoji快照按Unicode完整保留`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "你好，世界🙂🌍", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-main", "你好，世界🙂🌍再见", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("你好，世界🙂🌍再见", collect(fixture).text)
    }

    @Test
    fun `同一帧多个候选只输出所选候选`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-first", "第一候选", 1), candidate("rcid-second", "第二候选", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-first", "第一候选完成", 2), candidate("rcid-second", "第二候选完成", 2)), saveSignal = "saved")),
            ),
        )

        val text = collect(fixture).text

        assertEquals("第一候选完成", text)
        assertFalse(text.contains("第二候选"))
    }

    @Test
    fun `候选顺序改变时继续跟踪原rcid`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-first", "甲", 1), candidate("rcid-second", "乙", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-second", "乙完成", 2), candidate("rcid-first", "甲完成", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("甲完成", collect(fixture).text)
    }

    @Test
    fun `原rcid消失后新候选替换旧草稿`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-old", "旧草稿", 1)))),
                streamRow(streamPayload(listOf(candidate("rcid-new", "新候选正文", 2)), saveSignal = "saved")),
            ),
        )

        assertEquals("新候选正文", collect(fixture).text)
    }

    @Test
    fun `v1060 Google 1211 is a generation failure and the web provider does not replay the post`() = runBlocking {
        val f = fixture(streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = 1211)))
        val failure = collectFailure(f)
        assertTrue(failure is IOException)
        assertEquals(1, f.requests.count { it.url.encodedPath == STREAM_PATH })
        val text = failure?.message.orEmpty()
        assertTrue(text, text.contains("1211") && text.contains("未能生成"))
        assertFalse(text, listOf("断开", "登录失效", "额度", "fake-at", "fake-account").any { it in text })
    }

    @Test
    fun `v1060 non streaming Google 1211 keeps the same error and fails only one request`() = runBlocking {
        val f = fixture(streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = 1211)))
        val failure = captureFailure {
            f.provider.generateText(setting(), listOf(userMessage("hello")), params(model()))
        }
        assertEquals(1, f.requests.count { it.url.encodedPath == STREAM_PATH })
        val text = failure?.message.orEmpty()
        assertTrue(text, failure is IOException && text.contains("1211") && text.contains("未能生成"))
    }

    @Test
    fun `v1060 connection refusal stays a connection error and does not reach generation`() = runBlocking {
        val f = fixture(appFailure = java.net.ConnectException("refused"))
        val failure = collectFailure(f)
        assertTrue(failure is java.net.ConnectException)
        assertEquals(listOf(APP_PATH), f.requests.map { it.url.encodedPath })
    }

    @Test
    fun `v1060 after partial text 1211 preserves the received answer before the failure`() = runBlocking {
        val f = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("fixture", "already received", 1)))),
            streamRow(streamPayload(emptyList()), errorCode = 1211),
        ))
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(f, chunks = chunks, slowCollectorMillis = 15)
        assertEquals("already received", renderedText(chunks))
        assertFalse(chunks.any { it is StreamChunk.Finish })
        assertTrue(failure is IOException && failure.message.orEmpty().contains("1211"))
        assertEquals(1, f.requests.count { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `v1060 retry labels include actual Google codes but not transport exceptions`() = runBlocking {
        for (code in listOf(1211, 1037, 1050, 1052, 1060, 1789)) {
            val f = fixture(streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = code)))
            val failure = collectFailure(f) as IOException
            val detail = geminiWebRetryMessage(failure).orEmpty()
            assertTrue(detail, detail.contains(code.toString()))
            assertFalse(detail, detail.contains("网络连接已断开"))
        }
        assertNull(geminiWebRetryMessage(java.net.ConnectException("refused")))
        assertNull(geminiWebRetryMessage(java.net.SocketTimeoutException("timeout")))
        assertNull(geminiWebRetryMessage(IOException("Gemini 网页版错误码 1211：fixture-private-data")))
    }

    @Test
    fun `v1060 retry labels separate missing models missing text and catalog failures without echoing IDs`() = runBlocking {
        val missing = collectFailure(fixture(), model("fixture-private-id")) as IOException
        val message = geminiWebRetryMessage(missing).orEmpty()
        assertTrue(message, message.contains("找不到"))
        assertFalse(message, message.contains("fixture-private-id"))
        val empty = collectFailure(fixture(streamRows = emptyList())) as IOException
        assertTrue(geminiWebRetryMessage(empty).orEmpty().contains("正文"))
        val rejected = collectFailure(fixture(accountStatus = 1016)) as IOException
        assertTrue(geminiWebRetryMessage(rejected).orEmpty().contains("1016"))
    }

    @Test
    fun `正文后错误码1037真实上抛且不以stop结束`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "已有正文", 1)))),
                streamRow(streamPayload(emptyList()), errorCode = 1037),
            ),
        )
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)

        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("1037"))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
        assertEquals("已有正文", renderedText(chunks))
    }

    @Test
    fun `正文后错误码1052真实上抛且不以stop结束`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "已有正文", 1)))),
                streamRow(streamPayload(emptyList()), errorCode = 1052),
            ),
        )
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)

        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("1052"))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
        assertEquals("已有正文", renderedText(chunks))
    }

    @Test
    fun `候选状态2代表正常stop结束`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "完成正文", 2)))),
            ),
        )

        val result = collect(fixture)

        assertEquals("完成正文", result.text)
        assertEquals("stop", result.chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason)
    }

    @Test
    fun `只有进行中候选1到EOF不能伪装正常stop`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "未完成正文", 1)))),
            ),
        )
        val result = collect(fixture)
        val finish = result.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("未完成正文", result.text)
        assertNull(finish.finishReason)
        assertTrue(finish.terminatedWithoutSentinel)
    }

    @Test
    fun `payload25保存信号不等于候选状态1已完成`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "已保存正文", 1)), saveSignal = "saved")),
            ),
        )

        val result = collect(fixture)

        assertEquals("已保存正文", result.text)
        val finish = result.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertNull(finish.finishReason)
        assertTrue(finish.terminatedWithoutSentinel)
    }

    @Test
    fun `generateText与streamText正文一致并返回finishReason`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "最终正文🙂", 2)), saveSignal = "saved")),
            ),
        )
        val selectedModel = model(ARGON_ID, "Gemini 4 Argon")
        val streamed = collect(fixture, selectedModel)
        val generated = fixture.provider.generateText(
            setting(),
            listOf(userMessage("test")),
            params(selectedModel),
        )

        assertEquals(streamed.text, messageText(generated.message))
        assertEquals("stop", generated.finishReason)
    }

    @Test
    fun `空正文不能伪装成成功回复`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(
                streamRow(streamPayload(listOf(candidate("rcid-main", "", 2)), saveSignal = "saved")),
            ),
        )

        val failure = collectFailure(fixture)

        assertNotNull(failure)
    }

    @Test
    fun `缺Cookie时失败且不发出任何网络请求`() = runBlocking {
        val fixture = fixture()

        val failure = captureFailure {
            fixture.provider.streamText(
                setting(cookie = ""),
                listOf(userMessage("test")),
                params(model()),
            ).toList()
        }

        assertNotNull(failure)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `app页面CancellationException原样上抛`() = runBlocking {
        val fixture = fixture(appFailure = CancellationException("fake cancellation"))

        val failure = captureFailure {
            fixture.provider.streamText(setting(), listOf(userMessage("test")), params(model())).toList()
        }

        assertTrue(failure is CancellationException)
        assertTrue(fixture.requests.single().url.encodedPath == APP_PATH)
    }

    @Test
    fun `existing text delta events still append literally`() {
        assertEquals("AAB", renderedText(listOf(
            StreamChunk.TextDelta("ordinary", "A"),
            StreamChunk.TextDelta("ordinary", "AB"),
        )))
    }

    @Test
    fun `ambiguous display name never guesses between distinct model IDs`() = runBlocking {
        val fixture = fixture(models = listOf(
            modelItem("first-id", "Pro", "Gemini 4 Argon", number17 = 7),
            modelItem("second-id", "Pro", "Gemini 4 Argon", number17 = 8),
        ))
        val failure = captureFailure {
            fixture.provider.streamText(setting(), listOf(userMessage("test")), params(model("Gemini 4 Argon"))).toList()
        }
        assertNotNull(failure)
        assertTrue(fixture.requests.none { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `new stream snapshots do not replace earlier tool step prose`() = runBlocking {
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("main", "A", 1)))),
            streamRow(streamPayload(listOf(candidate("main", "AB", 2)))),
        ))
        val chunks = fixture.provider.streamText(setting(), listOf(userMessage("test")), params(model())).toList()
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Earlier step. "))))
        for (chunk in chunks) messages = handler.handle(messages, chunk)
        assertEquals("Earlier step. AB", messageText(messages.last()))
    }

    @Test
    fun `partial JSON frame after prose remains an error not a clean stop`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(streamRow(streamPayload(listOf(candidate("main", "已有正文", 1))))),
            streamSuffix = "\n25\n[[\"wrb.fr\",null,",
        )
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)
        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("数据帧"))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
        assertEquals("已有正文", renderedText(chunks))
    }

    @Test
    fun `later malformed frame must not discard earlier decoded prose in same socket read`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(streamRow(streamPayload(listOf(candidate("main", "已有正文", 1))))),
            streamSuffix = "\nnot-json",
        )
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)
        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("数据帧"))
        assertEquals("已有正文", renderedText(chunks))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
    }

    @Test
    fun `web model picker title shows the account name rather than opaque ID`() {
        assertEquals("Gemini 4 Argon", geminiWebPickerLabel(model(ARGON_ID, "Gemini 4 Argon"), true))
        assertEquals(ARGON_ID, geminiWebPickerLabel(model(ARGON_ID, "   "), true))
    }

    @Test
    fun `other provider picker titles remain the original model ID`() {
        assertEquals("plain-model-id", geminiWebPickerLabel(model("plain-model-id", "Custom display name"), false))
    }

    @Test
    fun `length marker without payload after completed prose cannot be a clean stop`() = runBlocking {
        val fixture = fixture(
            streamRows = listOf(streamRow(streamPayload(listOf(candidate("main", "已完整解出的正文", 2))))),
            streamSuffix = "\n25\n",
        )
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)
        assertTrue(failure is IOException)
        assertEquals("已完整解出的正文", renderedText(chunks))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
    }

    @Test
    fun `frame sizes use UTF16 and accept the newline counting variants`() = runBlocking {
        val payload = "[[\"中文🙂\"]]"
        for (extraUnits in 0..2) {
            val frames = mutableListOf<JsonArray>()
            val wire = "${payload.length + extraUnits}\n$payload\n"
            readGeminiWebFrames(Buffer().writeUtf8(wire), Json.Default) { frames.add(it) }
            assertEquals(1, frames.size)
            assertEquals("中文🙂", frames.single()[0].jsonArray[0].jsonPrimitive.content)
        }
    }

    @Test
    fun `inconsistent advertised frame length is an error after earlier frame delivery`() = runBlocking {
        val frames = mutableListOf<JsonArray>()
        val failure = captureFailure {
            readGeminiWebFrames(Buffer().writeUtf8("5\n[[1]]\n99\n[[2]]\n"), Json.Default) { frames.add(it) }
        }
        assertTrue(failure is IOException)
        assertEquals(1, frames.size)
        assertEquals("1", frames.single()[0].jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `web provider emits only one snapshot text ID even when candidates change`() = runBlocking {
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("old", "第一稿", 1), candidate("other", "其他草稿", 1)))),
            streamRow(streamPayload(listOf(candidate("replacement", "最终稿", 2)))),
        ))
        val result = collect(fixture)
        assertTrue(result.chunks.none { it is StreamChunk.TextDelta })
        val snapshots = result.chunks.filterIsInstance<StreamChunk.TextSnapshot>()
        assertEquals(setOf("gemini-web"), snapshots.map { it.id }.toSet())
        assertEquals("最终稿", result.text)
    }

    @Test
    fun `replacement candidate without text cannot finish using the old draft`() = runBlocking {
        val noText = jsonArray(9, 0 to text("new"), 8 to JsonArray(listOf(number(2))))
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("old", "旧草稿", 1)))),
            streamRow(streamPayload(listOf(noText))),
        ))
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks)
        assertTrue(failure is IOException)
        assertEquals("", renderedText(chunks))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
    }

    @Test
    fun `replacement metadata clears old draft before its own text arrives`() = runBlocking {
        val noText = jsonArray(9, 0 to text("new"), 8 to JsonArray(listOf(number(1))))
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("old", "旧草稿", 1)))),
            streamRow(streamPayload(listOf(noText))),
            streamRow(streamPayload(listOf(candidate("new", "新正文", 2)))),
        ))
        val result = collect(fixture)
        assertEquals(listOf("旧草稿", "", "新正文"), result.chunks.filterIsInstance<StreamChunk.TextSnapshot>().map { it.text })
        assertEquals("新正文", result.text)
    }

    @Test
    fun `candidate without an identity is not mixed into the real candidate`() = runBlocking {
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("real", "真实草稿", 1)))),
            streamRow(streamPayload(listOf(candidate("", "无身份的内容", 2)))),
            streamRow(streamPayload(listOf(candidate("real", "真实完成", 2)))),
        ))
        val result = collect(fixture)
        assertTrue(result.chunks.filterIsInstance<StreamChunk.TextSnapshot>().none { it.text.contains("无身份") })
        assertEquals("真实完成", result.text)
    }

    @Test
    fun `model list UI state carries the actual HTTP failure instead of a blank success`() = runBlocking {
        val fixture = fixture(statusHttpCode = 503)
        val result = loadGeminiWebModelsForUi { fixture.provider.listModels(setting()) }
        assertTrue(result.models.isEmpty())
        assertTrue(result.error.orEmpty().contains("503"))
    }

    @Test
    fun `model list UI state exposes successful current account names`() = runBlocking {
        val fixture = fixture()
        val result = loadGeminiWebModelsForUi { fixture.provider.listModels(setting()) }
        assertNull(result.error)
        assertEquals(listOf(ARGON_ID), result.models.map { it.modelId })
    }

    @Test
    fun `model list UI loading must propagate cancellation rather than show failure`() = runBlocking {
        val fixture = fixture(appFailure = CancellationException("fake user cancellation"))
        val failure = captureFailure { loadGeminiWebModelsForUi { fixture.provider.listModels(setting()) } }
        assertTrue(failure is CancellationException)
    }

    @Test
    fun `fast protocol failure cannot cancel prose queued to a slow UI collector`() = runBlocking {
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("real", "先交付的正文", 1)))),
            streamRow(streamPayload(emptyList()), errorCode = 1037),
        ))
        val chunks = mutableListOf<StreamChunk>()
        val failure = collectFailure(fixture, chunks = chunks, slowCollectorMillis = 20)
        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("1037"))
        assertEquals("先交付的正文", renderedText(chunks))
        assertTrue(chunks.none { it is StreamChunk.Finish && it.finishReason == "stop" })
    }

    @Test
    fun `confirmed completion survives same-body metadata without a repeated state`() = runBlocking {
        val metadata = jsonArray(9, 0 to text("real"), 1 to JsonArray(listOf(text("完整正文"))))
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("real", "完整正文", 2)))),
            streamRow(streamPayload(listOf(metadata))),
        ))
        val result = collect(fixture)
        val finish = result.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("完整正文", result.text)
        assertEquals("stop", finish.finishReason)
        assertFalse(finish.terminatedWithoutSentinel)
    }

    @Test
    fun `explicit ongoing state revokes earlier completion even with the same body`() = runBlocking {
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("real", "正文", 2)))),
            streamRow(streamPayload(listOf(candidate("real", "正文", 1)))),
        ))
        val finish = collect(fixture).chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertNull(finish.finishReason)
        assertTrue(finish.terminatedWithoutSentinel)
    }

    @Test
    fun `new body without completion does not inherit earlier completion`() = runBlocking {
        val changed = jsonArray(9, 0 to text("real"), 1 to JsonArray(listOf(text("正文加上新草稿"))))
        val fixture = fixture(streamRows = listOf(
            streamRow(streamPayload(listOf(candidate("real", "正文", 2)))),
            streamRow(streamPayload(listOf(changed))),
        ))
        val result = collect(fixture)
        val finish = result.chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("正文加上新草稿", result.text)
        assertNull(finish.finishReason)
        assertTrue(finish.terminatedWithoutSentinel)
    }

    @Test
    fun `AUTO Argon at transport stays low so background calls do not inherit high`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 8)))
        collect(fixture, model(ARGON_ID, "Gemini 4 Argon"), reasoningLevel = ReasoningLevel.AUTO)
        val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
        val header = requestModelHeader(request)
        assertEquals("1", header[header.size - 2].jsonPrimitive.content)
        assertEquals("1", requestInner(request)[80].jsonPrimitive.content)
    }

    @Test
    fun `explicit HIGH XHIGH MAX ask for high thinking wire`() = runBlocking {
        for (level in listOf(ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX)) {
            val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 8)))
            collect(fixture, model(ARGON_ID, "Gemini 4 Argon"), reasoningLevel = level)
            val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
            val header = requestModelHeader(request)
            assertEquals("level=$level header", "2", header[header.size - 2].jsonPrimitive.content)
            assertEquals("level=$level body", "2", requestInner(request)[80].jsonPrimitive.content)
        }
    }

    @Test
    fun `explicit MEDIUM asks for server-side medium wire`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 8)))
        collect(fixture, model(ARGON_ID, "Gemini 4 Argon"), reasoningLevel = ReasoningLevel.MEDIUM)
        val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
        val header = requestModelHeader(request)
        assertEquals("4", header[header.size - 2].jsonPrimitive.content)
        assertEquals("4", requestInner(request)[80].jsonPrimitive.content)
    }

    @Test
    fun `explicit LOW and OFF ask for standard low wire`() = runBlocking {
        for (level in listOf(ReasoningLevel.LOW, ReasoningLevel.OFF)) {
            val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 8)))
            collect(fixture, model(ARGON_ID, "Gemini 4 Argon"), reasoningLevel = level)
            val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
            val header = requestModelHeader(request)
            assertEquals("level=$level header", "1", header[header.size - 2].jsonPrimitive.content)
            assertEquals("level=$level body", "1", requestInner(request)[80].jsonPrimitive.content)
        }
    }

    @Test
    fun `AUTO non-Argon web model keeps the existing low wire`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem("flash-id", "MODEL", "Gemini 3.8 Flash", number17 = 38)))
        collect(fixture, model("flash-id", "Gemini 3.8 Flash"), reasoningLevel = ReasoningLevel.AUTO)
        val request = fixture.requests.single { it.url.encodedPath == STREAM_PATH }
        val header = requestModelHeader(request)
        assertEquals("1", header[header.size - 2].jsonPrimitive.content)
        assertEquals("1", requestInner(request)[80].jsonPrimitive.content)
    }

    @Test
    fun `web model list has no cross-provider ability flag but the provider type enables the picker`() = runBlocking {
        val fixture = fixture(models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 8)))
        val models = fixture.provider.listModels(setting())
        assertTrue(models.single().abilities.isEmpty())
        assertTrue(models.single().supportsReasoning(listOf(setting().copy(models = models))))
    }

    // v1043: in-memory PNG; every request is intercepted, never sent to Google.
    private val pngPart = UIMessagePart.Image("data:image/png;base64," +
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGMQVDIGAACuAGcVHqFfAAAAAElFTkSuQmCC")

    @Test
    fun `v1043 image and text send image bytes and attach returned reference`() = runBlocking {
        val f = fixture(uploadHttpCode = 200)
        val message = userMessage("看图").copy(parts = listOf(UIMessagePart.Text("看图"), pngPart))
        f.provider.streamText(setting(), listOf(message), params(model())).toList()
        val uploads = f.requests.filter { it.url.host != HOST }
        assertEquals("must upload the selected image, not just send text", 1, uploads.size)
        val raw = Buffer().also { uploads.single().body!!.writeTo(it) }.readByteString()
        val bytes = java.util.Base64.getDecoder().decode(pngPart.url.substringAfter(','))
        assertTrue("image bytes missing from upload", raw.indexOf(okio.ByteString.of(*bytes)) >= 0)
        val inner = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })[0].jsonArray
        assertEquals("看图", inner[0].jsonPrimitive.content)
        val file = inner[3].jsonArray.single().jsonArray
        assertEquals("/contrib_service/ttl_1d/fixture-1", file[0].jsonArray.single().jsonPrimitive.content)
        assertTrue(file[1].jsonPrimitive.content.isNotBlank())
        assertNull(uploads.single().header("Cookie")); assertNull(uploads.single().header("Authorization"))
        assertFalse(inner.toString().contains("data:image"))
    }

    @Test
    fun `v1043 image alone can reach generation`() = runBlocking {
        val f = fixture(uploadHttpCode = 200)
        val message = userMessage("").copy(parts = listOf(pngPart))
        val err = captureFailure { f.provider.streamText(setting(), listOf(message), params(model())).toList() }
        assertNull("image-only input must not be rejected as empty: $err", err)
        assertTrue(requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })[0].jsonArray[3] is JsonArray)
    }

    @Test
    fun `v1043 rejected image never silently sends a text-only request`() = runBlocking {
        val f = fixture(uploadHttpCode = 503)
        val message = userMessage("看图").copy(parts = listOf(UIMessagePart.Text("看图"), pngPart))
        val err = captureFailure { f.provider.streamText(setting(), listOf(message), params(model())).toList() }
        assertNotNull("upload failure must surface", err)
        assertTrue("must not post the prompt after failed upload", f.requests.none { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `v1043 text-only conversation keeps original wire shape`() = runBlocking {
        val f = fixture()
        collect(f)
        assertTrue(f.requests.all { it.url.host == HOST })
        val inner = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })[0].jsonArray
        assertEquals("test", inner[0].jsonPrimitive.content)
        assertEquals(JsonNull, inner[3])
    }

    @Test
    fun `v1043 historical local image is attached and retains its place in conversation`() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("web-image-fixture").toFile()
        val file = root.resolve("selected image.png")
        file.writeBytes(java.util.Base64.getDecoder().decode(pngPart.url.substringAfter(',')))
        val f = fixture(uploadHttpCode = 200, trustedImageRoots = listOf(root))
        val old = userMessage("较早截图").copy(parts = userMessage("较早截图").parts + UIMessagePart.Image(file.toURI().toString()))
        val fresh = userMessage("新截图").copy(parts = userMessage("新截图").parts + pngPart)
        f.provider.streamText(setting(), listOf(old, UIMessage.assistant("之前的回答"), fresh), params(model())).toList()
        val request = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })[0].jsonArray
        assertEquals(listOf("image-1.png", "image-2.png"), request[3].jsonArray.map { it.jsonArray[1].jsonPrimitive.content })
        val prompt = request[0].jsonPrimitive.content
        assertTrue(prompt.indexOf("image-1.png") in 1 until prompt.indexOf("之前的回答"))
        assertTrue(prompt.indexOf("image-2.png") > prompt.indexOf("之前的回答"))
        assertFalse(prompt.contains(file.absolutePath))
    }

    @Test
    fun `v1043 missing historical photos do not break followup or fetch external links`() = runBlocking {
        val f = fixture(uploadHttpCode = 200)
        val old = userMessage("旧图").copy(parts = listOf(UIMessagePart.Image("file:///lost.png"), UIMessagePart.Image("https://example.invalid/old.png")))
        f.provider.streamText(setting(), listOf(old, userMessage("继续聊")), params(model())).toList()
        assertTrue(f.requests.all { it.url.host == HOST })
        val request = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })[0].jsonArray
        assertEquals(JsonNull, request[3]); assertTrue(request[0].jsonPrimitive.content.contains("旧图片不可用"))
        assertFalse(request[0].jsonPrimitive.content.contains("example.invalid"))
    }

    @Test
    fun `v1043 missing newly selected photo fails before generation`() = runBlocking {
        val f = fixture(uploadHttpCode = 200)
        val selected = userMessage("新图").copy(parts = listOf(UIMessagePart.Image("file:///lost.png")))
        val err = captureFailure { f.provider.streamText(setting(), listOf(selected), params(model())).toList() }
        assertTrue(err?.message.orEmpty().contains("重新选择")); assertTrue(f.requests.none { it.url.encodedPath == STREAM_PATH })
    }

    @Test
    fun `v1043 upload client removes both kinds of logging without changing source client`() {
        val requestLogger = me.rerere.rikkahub.data.ai.RequestLoggingInterceptor()
        val headerLogger = okhttp3.logging.HttpLoggingInterceptor()
        val source = OkHttpClient.Builder().addNetworkInterceptor(requestLogger).addInterceptor(headerLogger).build()
        val upload = geminiImageUploadClient(source)
        assertTrue(source.networkInterceptors.contains(requestLogger))
        assertTrue(source.interceptors.contains(headerLogger))
        assertFalse(upload.networkInterceptors.contains(requestLogger))
        assertFalse(upload.interceptors.contains(headerLogger))
        assertFalse(upload.followRedirects)
        assertFalse(upload.retryOnConnectionFailure)
    }

    @Test
    fun `v1043 oversized upload receipt is refused instead of buffered`() = runBlocking {
        val huge = "/contrib_service/ttl_1d/" + "x".repeat(70 * 1024)
        val request = okhttp3.Request.Builder().url("https://content-push.googleapis.com/upload").build()
        val response = okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_2)
            .code(200).message("OK").body(huge.toResponseBody("text/plain".toMediaType())).build()
        val err = captureFailure { parseGeminiImageRef(response) }
        assertTrue("oversized receipt must be refused", err is IllegalArgumentException)
    }

    @Test
    fun `v1043 interrupted receipt read is not masked as an invalid receipt`() = runBlocking {
        val request = okhttp3.Request.Builder().url("https://content-push.googleapis.com/upload").build()
        val broken = object : okhttp3.ResponseBody() {
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength() = -1L
            override fun source(): okio.BufferedSource = (object : okio.Source {
                override fun read(sink: okio.Buffer, byteCount: Long): Long = throw java.io.IOException("read interrupted")
                override fun close() {}
                override fun timeout(): okio.Timeout = okio.Timeout.NONE
            }).buffer()
        }
        val response = okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_2)
            .code(200).message("OK").body(broken).build()
        val err = captureFailure { parseGeminiImageRef(response) }
        assertTrue("a broken read must stay a read error, not a fake image problem: $err", err is java.io.IOException)
    }

    // v1044：审查位抓到的真问题——备份导入（ChatboxImporter.kt:447-454、DeepSeekImporter.kt:126）
    // 会把备份里的 url 原样变成用户图片，data: 的 HEIC/AVIF 确实进得来。
    // FileEncoder 的 data: 分支只透传不转码（FileEncoder.kt:70-73），所以必须先落盘再复用
    // file:// 那条已验证的转码管线；没有临时目录时明确拒绝，绝不把 HEIC 原样发给网页通道。
    @Test
    fun `v1044 in-memory heic and avif go through the file converter and leave no temp file`() {
        fun marker(brand: String) = byteArrayOf(0, 0, 0, 24) +
            "ftyp".toByteArray(Charsets.US_ASCII) + brand.toByteArray(Charsets.US_ASCII) + ByteArray(4)

        val tempDir = java.nio.file.Files.createTempDirectory("gemini-temp").toFile()
        assertTrue("测试用临时目录必须能创建并列出", tempDir.isDirectory && tempDir.list() != null)
        for ((mime, brand) in listOf(
            "image/heic" to "heic",
            "image/heif" to "heif",
            "image/avif" to "avif",
        )) {
            val dataUrl = "data:$mime;base64," +
                java.util.Base64.getEncoder().encodeToString(marker(brand))
            // 没给临时目录：必须在落盘之前就拒绝。用「不是转码失败」证明它压根没进过转码分支。
            val noDir = runCatching {
                buildGeminiImageUpload(UIMessagePart.Image(dataUrl), 1, emptyList(), "push-1")
            }.exceptionOrNull()
            assertTrue(
                "$mime must be refused before touching disk, got: $noDir",
                noDir is GeminiImageUnavailable && noDir !is GeminiImageConvertFailed,
            )
            // 给了临时目录：必须真的进入转码管线。JVM 没有 Android 解码器，转码必然失败，
            // 所以断言失败发生在「转码阶段」——GeminiImageConvertFailed 只在落盘并调用
            // convertWithFileEncoder 之后才可能出现，这条断言不是永远为真。
            val withDir = runCatching {
                buildGeminiImageUpload(UIMessagePart.Image(dataUrl), 1, emptyList(), "push-1", tempDir)
            }.exceptionOrNull()
            assertTrue("$mime must reach the converter, got: $withDir", withDir is GeminiImageConvertFailed)
        }
        val leaked = tempDir.list()
        assertTrue("temp files must not leak: ${leaked?.toList()}", leaked != null && leaked.isEmpty())

        // 声明与实际字节不符（伪装成 png 的 HEIC）必须在落盘之前就被拒，不产生临时文件、也不进转码。
        val mismatched = "data:image/png;base64," +
            java.util.Base64.getEncoder().encodeToString(marker("heic"))
        val mismatchErr = runCatching {
            buildGeminiImageUpload(UIMessagePart.Image(mismatched), 1, emptyList(), "push-1", tempDir)
        }.exceptionOrNull()
        assertTrue(
            "a mismatched declaration must be refused before the converter, got: $mismatchErr",
            mismatchErr is GeminiImageUnavailable && mismatchErr !is GeminiImageConvertFailed,
        )
        val afterMismatch = tempDir.list()
        assertTrue(
            "a mismatched declaration must not touch the disk: ${afterMismatch?.toList()}",
            afterMismatch != null && afterMismatch.isEmpty(),
        )
        tempDir.deleteRecursively()
    }

    // v1060：按旧备份/新版设置解码，测试真实生成请求，不依赖用户账号或 Google 网络。
    private val trialJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun trialSetting(enabled: Boolean? = true): ProviderSetting.GeminiWeb {
        val flag = enabled?.let { ",\"useNewWebRequest\":$it" }.orEmpty()
        return trialJson.decodeFromString(
            ProviderSetting.GeminiWeb.serializer(),
            """{"cookie":"__Secure-1PSID=fake-web-trial"$flag}""",
        )
    }

    @Test
    fun `v1060 old and off stay original and turning trial off restores the original request`() = runBlocking {
        val f = fixture(models = listOf(modelItem("account-id", "MODEL", "4n", 3)))
        for (enabled in listOf(null, false, true, false)) {
            collect(f, model("account-id"), trialSetting(enabled))
        }
        val posts = f.requests.filter { it.url.encodedPath == STREAM_PATH }
        assertEquals(4, posts.size)
        val bodies = posts.map { requestInner(it) }
        assertEquals(listOf(JsonNull, JsonNull, number(40), JsonNull), bodies.map { it[49] })
        for (body in bodies) {
            assertEquals(81, body.size)
            // 4、59 是每次请求的随机编号，除此之外仅允许 49 不同。
            for (i in body.indices) if (i != 4 && i != 49 && i != 59) assertEquals("slot $i", bodies.first()[i], body[i])
        }
        val lists = f.requests.filter { it.url.encodedPath == BATCH_PATH }
        assertEquals(4, lists.size)
        assertEquals(1, lists.map { formValues(it).getValue("f.req") }.distinct().size)
    }

    @Test
    fun `v1060 use the final catalog number not display name and preserve actual thinking tiers`() = runBlocking {
        for ((n, tier, wire) in listOf(
            Triple(3, ReasoningLevel.AUTO, 1), Triple(3, ReasoningLevel.HIGH, 2),
            Triple(8, ReasoningLevel.MEDIUM, 4), Triple(8, ReasoningLevel.MAX, 2),
        )) {
            val f = fixture(models = listOf(modelItem("actual-$n", "MODEL", "custom name", n, number9 = 1)))
            collect(f, model("actual-$n", "local name"), trialSetting(), tier)
            val post = f.requests.single { it.url.encodedPath == STREAM_PATH }
            val body = requestInner(post)
            val header = requestModelHeader(post)
            assertEquals(number(40), body[49])
            assertFalse(body[49].jsonPrimitive.isString)
            assertEquals(text("actual-$n"), header[4])
            assertEquals(number(n), body[79]); assertEquals(body[79], header[header.size - 3])
            assertEquals(number(wire), body[80]); assertEquals(body[80], header[header.size - 2])
        }
    }

    @Test
    fun `v1060 unrelated models keep original format even if named Neon and fallback slot matches`() = runBlocking {
        for (n in listOf(1, 6, 77)) {
            val f = fixture(models = listOf(modelItem("not-target", "MODEL", "4 Neon", n, number9 = 3)))
            collect(f, model("not-target", "4n"), trialSetting(), ReasoningLevel.HIGH)
            val body = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })
            assertEquals(JsonNull, body[49]); assertEquals(number(n), body[79]); assertEquals(number(2), body[80])
        }
    }

    @Test
    fun `v1060 catalog fallback number and nonstream followup use one trial post without changing history`() = runBlocking {
        val f = fixture(models = listOf(modelItem("account-id", "MODEL", "4n", null, number9 = 3)))
        val messages = listOf(userMessage("first"), UIMessage(role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("prior reply"))), userMessage("second"))
        f.provider.generateText(trialSetting(), messages, params(model("account-id")))
        val body = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })
        assertEquals(number(40), body[49]); assertEquals(number(3), body[79])
        val prompt = body[0].jsonArray[0].jsonPrimitive.content
        assertTrue(listOf("first", "prior reply", "second").all { it in prompt })
    }

    @Test
    fun `v1060 trial keeps original uploaded image reference without a second upload`() = runBlocking {
        val f = fixture(models = listOf(modelItem("account-id", "MODEL", "4n", 3)), uploadHttpCode = 200)
        val message = userMessage("image").copy(parts = listOf(UIMessagePart.Text("image"), pngPart))
        f.provider.streamText(trialSetting(), listOf(message), params(model("account-id"))).toList()
        val upload = f.requests.single { it.url.host != HOST }
        assertNull(upload.header("Cookie")); assertNull(upload.header("Authorization"))
        val body = requestInner(f.requests.single { it.url.encodedPath == STREAM_PATH })
        assertEquals(number(40), body[49])
        assertEquals("/contrib_service/ttl_1d/fixture-1", body[0].jsonArray[3].jsonArray.single().jsonArray[0].jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun `v1060 trial still delivers 1211 and does not silently submit again or switch model`() = runBlocking {
        val f = fixture(models = listOf(modelItem("account-id", "MODEL", "4n", 3)),
            streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = 1211)))
        val failure = captureFailure { collect(f, model("account-id"), trialSetting()) }
        assertTrue(failure is IOException && geminiWebRetryMessage(failure).orEmpty().contains("1211"))
        val post = f.requests.single { it.url.encodedPath == STREAM_PATH }
        assertEquals(text("account-id"), requestModelHeader(post)[4]); assertEquals(number(40), requestInner(post)[49])
    }

    private fun renderedText(chunks: List<StreamChunk>): String {
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        for (chunk in chunks) messages = handler.handle(messages, chunk)
        return messageText(messages.last())
    }

    // v1088: real request bodies intercepted locally; dummy media headers, no account or network.
    @get:org.junit.Rule val mediaFiles = org.junit.rules.TemporaryFolder()
    private val videoRoot by lazy { mediaFiles.newFolder("app", "upload") }
    private val web by lazy { setting() }
    private val videoBytes = "\u0000\u0000\u0000\u0018ftypisom\u0000\u0000\u0000\u0000isommp42\u0000\u0000\u0000\u0010mdatAUDIOVID".toByteArray()
    private fun localVideo(file: String = "private-name.mp4", bytes: ByteArray = videoBytes): UIMessagePart.Video {
        val f = videoRoot.resolve(file).apply { writeBytes(bytes) }
        return UIMessagePart.Video(f.toURI().toString(), kotlinx.serialization.json.buildJsonObject {
            put("geminiWebVideoOwner", JsonPrimitive(testWebRoute(web)))
            put("webVideoDigest", JsonPrimitive(testContentId(bytes)))
        })
    }
    private fun videoMessage(vararg parts: UIMessagePart, prompt: String = "总结视频") =
        userMessage(prompt).copy(parts = userMessage(prompt).parts + parts)
    private fun videoFixture(code: Int = 200, streamCode: Int = 200) = fixture(
        uploadHttpCode = code, streamHttpCode = streamCode, trustedImageRoots = listOf(videoRoot),
        models = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 3)),
    )
    private val Fixture.uploads get() = requests.filter { it.url.host != HOST }
    private val Fixture.sends get() = requests.filter { it.url.encodedPath == STREAM_PATH }
    private fun Fixture.content() = requestInner(sends.last())[0].jsonArray
    private suspend fun Fixture.sendVideo(vararg msg: UIMessage, account: ProviderSetting.GeminiWeb = web) {
        provider.streamText(account, webChatInput(msg.toList(), account, true), params(model())).toList()
    }

    @Test
    fun `v1088 send original bytes and reference not video path or base64`() = runBlocking {
        val f = videoFixture()
        f.sendVideo(videoMessage(localVideo()))
        assertEquals(1, f.uploads.size)
        val upload = f.uploads.single()
        val part = (upload.body as okhttp3.MultipartBody).parts.single().body
        assertEquals("video/mp4", part.contentType().toString())
        assertEquals(videoBytes.size.toLong(), part.contentLength())
        org.junit.Assert.assertArrayEquals(videoBytes, f.videoBodies.single())
        assertNull(upload.header("Cookie")); assertNull(upload.header("Authorization"))
        assertEquals("总结视频", f.content()[0].jsonPrimitive.content)
        val attachment = f.content()[3].jsonArray.single().jsonArray
        assertEquals("video-1.mp4", attachment[1].jsonPrimitive.content)
        assertEquals("/contrib_service/ttl_1d/fixture-1", attachment[0].jsonArray.single().jsonPrimitive.content)
        assertFalse(f.content().toString().contains("private-name"))
        assertFalse(f.content().toString().contains(java.util.Base64.getEncoder().encodeToString(videoBytes)))
    }

    @Test
    fun `v1088 a video alone asks for a summary not a picture`() = runBlocking {
        val f = videoFixture()
        val err = runCatching { f.sendVideo(videoMessage(localVideo(), prompt = "")) }.exceptionOrNull()
        assertNull("video without text must be usable: $err", err)
        assertTrue(f.content()[0].jsonPrimitive.content.contains("视频"))
        assertEquals(1, f.content()[3].jsonArray.size)
    }

    @Test
    fun `v1088 video alone after a prior message keeps latest task`() = runBlocking {
        val f = videoFixture()
        f.sendVideo(userMessage("前文"), UIMessage.assistant("好的"), videoMessage(localVideo(), prompt = ""))
        assertTrue(f.content()[0].jsonPrimitive.content.contains("总结"))
        assertTrue(f.content()[0].jsonPrimitive.content.contains("前文"))
    }

    @Test
    fun `v1088 trial switch still sends original and nonstreaming works`() = runBlocking {
        val f = videoFixture()
        f.provider.generateText(web.copy(useNewWebRequest = true), webChatInput(listOf(videoMessage(localVideo())), web, true), params(model()))
        assertEquals(1, f.uploads.size); assertEquals(1, f.sends.size)
        assertEquals(JsonPrimitive(40), requestInner(f.sends.single())[49])
        assertEquals(1, f.content()[3].jsonArray.size)
    }

    @Test
    fun `v1088 followup keeps the reference without a second upload`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        f.sendVideo(first)
        f.sendVideo(first, UIMessage.assistant("之前的回答"), userMessage("第二分钟呢？"))
        assertEquals(1, f.uploads.size); assertEquals(2, f.sends.size)
        val row = f.content(); assertEquals(1, row[3].jsonArray.size)
        val text = row[0].jsonPrimitive.content
        assertTrue(text.indexOf("video-1.mp4") in 1 until text.indexOf("之前的回答"))
        assertTrue(text.indexOf("第二分钟") > text.indexOf("之前的回答"))
    }

    @Test
    fun `v1088 subsequent unrelated window never attaches a cached clip`() = runBlocking {
        val f = videoFixture(); f.sendVideo(videoMessage(localVideo())); f.sendVideo(userMessage("其他问题"))
        assertEquals(1, f.uploads.size); assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 images and clips preserve attachment order and deduplicate a reused clip`() = runBlocking {
        val f = videoFixture(); val clip = localVideo()
        f.sendVideo(videoMessage(clip, pngPart, clip, localVideo("another.mp4", videoBytes + 1)))
        assertEquals(3, f.uploads.size)
        assertEquals(listOf("video-1.mp4", "image-2.png", "video-3.mp4"), f.content()[3].jsonArray.map { it.jsonArray[1].jsonPrimitive.content })
    }

    @Test
    fun `v1088 rejection does not send an ungrounded prompt`() = runBlocking {
        val f = videoFixture(413)
        val failure = runCatching { f.sendVideo(videoMessage(localVideo())) }.exceptionOrNull()
        assertTrue(failure?.message?.contains("413") == true && failure.message?.contains("视频") == true)
        assertEquals(0, f.sends.size)
    }

    @Test
    fun `v1088 missing selected clip cannot become text only`() = runBlocking {
        val f = videoFixture(); val lost = localVideo().copy(url = videoRoot.resolve("lost.mp4").toURI().toString())
        val error = runCatching { f.sendVideo(videoMessage(lost)) }.exceptionOrNull()
        assertTrue(error?.message?.contains("视频") == true); assertEquals(0, f.sends.size)
    }

    @Test
    fun `v1088 blocked local path and external URL never generate or upload`() = runBlocking {
        val outside = videoRoot.parentFile.resolve("private.mp4").apply { writeBytes(videoBytes) }
        for (url in listOf(outside.toURI().toString(), "https://example.invalid/video.mp4", "data:video/mp4;base64,AA==")) {
            val f = videoFixture()
            assertTrue(runCatching { f.sendVideo(videoMessage(localVideo().copy(url = url))) }.isFailure)
            assertEquals(0, f.uploads.size); assertEquals(0, f.sends.size)
        }
    }

    @Test
    fun `v1088 replaced file cannot reuse its earlier receipt`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        f.sendVideo(first); localVideo(bytes = videoBytes + 42)
        f.sendVideo(first, userMessage("什么变化")); assertEquals(1, f.uploads.size)
        assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 invalid video content with correct filename is rejected`() = runBlocking {
        val f = videoFixture()
        val err = runCatching { f.sendVideo(videoMessage(localVideo(bytes = "not video".toByteArray()))) }.exceptionOrNull()
        assertTrue(err?.message?.contains("视频") == true)
        assertTrue(f.uploads.isEmpty() && f.sends.isEmpty())
    }

    @Test
    fun `v1088 old missing media does not block text and is not claimed as seen`() = runBlocking {
        val f = videoFixture(); val lost = localVideo().copy(url = videoRoot.resolve("not-there.mp4").toURI().toString())
        f.sendVideo(videoMessage(lost), userMessage("继续"))
        assertTrue(f.uploads.isEmpty()); assertEquals(JsonNull, f.content()[3]); assertTrue(f.content()[0].jsonPrimitive.content.contains("视频不可用"))
    }

    @Test
    fun `v1088 no other account gets a cached receipt or local file`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo()); f.sendVideo(first)
        for (changed in listOf(web.copy(cookie = fakeCookie("other")), setting())) {
            f.sendVideo(first, userMessage("另一个账号"), account = changed)
            assertEquals(JsonNull, f.content()[3]); assertFalse(f.content().toString().contains("fixture-1"))
        }
        assertEquals(1, f.uploads.size)
    }

    @Test
    fun `v1088 original from Codex or older channels never transfers by switching model`() = runBlocking {
        val f = videoFixture(); val raw = localVideo()
        val codex = kotlinx.serialization.json.buildJsonObject { put("codexVideoOwner", JsonPrimitive("old")) }
        f.sendVideo(videoMessage(raw.copy(metadata = null), raw.copy(metadata = codex)), userMessage("继续"))
        assertTrue(f.uploads.isEmpty()); assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 synthetic and nonuser media never authorize upload`() = runBlocking {
        val f = videoFixture(); val msg = videoMessage(localVideo())
        f.sendVideo(msg.copy(role = MessageRole.ASSISTANT), msg.copy(isSynthetic = true), userMessage("继续"))
        assertTrue(f.uploads.isEmpty()); assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 a generic bad request is not treated as an expired upload`() = runBlocking {
        val f = videoFixture(streamCode = 400); val first = videoMessage(localVideo())
        repeat(2) { assertTrue(runCatching { f.sendVideo(first) }.isFailure) }
        assertEquals(2, f.sends.size); assertEquals(1, f.uploads.size)
    }

    @Test
    fun `v1088 quota failure on generation leaves a valid uploaded file for retry`() = runBlocking {
        val f = videoFixture(streamCode = 429); val first = videoMessage(localVideo())
        repeat(2) { assertTrue(runCatching { f.sendVideo(first) }.isFailure) }
        assertEquals(2, f.sends.size); assertEquals(1, f.uploads.size)
    }

    @Test
    fun `v1088 a rejected attachment in a successful HTTP stream invalidates only that receipt`() = runBlocking {
        val f = fixture(uploadHttpCode = 200, trustedImageRoots = listOf(videoRoot),
            streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = 1003)))
        val first = videoMessage(localVideo())
        repeat(5) { assertTrue(runCatching { f.sendVideo(first) }.exceptionOrNull()?.message?.contains("1003") == true) }
        assertEquals(5, f.sends.size); assertEquals(2, f.uploads.size)
    }

    @Test
    fun `v1088 file picked through Android app alias still works but a symbolic clip cannot escape`() = runBlocking {
        val dir = videoRoot.parentFile
        val alias = java.nio.file.Files.createSymbolicLink(mediaFiles.root.resolve("alias").toPath(), dir.toPath())
        val root = alias.resolve("upload").toFile()
        val f = fixture(uploadHttpCode = 200, trustedImageRoots = listOf(root))
        val original = localVideo()
        val err = runCatching { f.sendVideo(videoMessage(original.copy(url = root.resolve("private-name.mp4").toURI().toString()))) }.exceptionOrNull()
        assertNull(err); assertEquals(1, f.uploads.size)
        java.nio.file.Files.createSymbolicLink(root.resolve("alias.mp4").toPath(), root.resolve("private-name.mp4").toPath())
        assertTrue(runCatching { f.sendVideo(videoMessage(original.copy(url = root.resolve("alias.mp4").toURI().toString()))) }.isFailure)
        assertEquals(1, f.uploads.size)
    }

    @Test
    fun `v1088 picker plus draft to real web sender omits private routing information`() = runBlocking {
        val f = videoFixture()
        val pick = WebAttachmentPick(requireNotNull(webPickRoute(web, true)), true, WebPickOrder(), 1L)
        val picked = pick.insert(emptyList(), pick.clip(localVideo().url, testContentId(videoBytes)))
        val disk = me.rerere.rikkahub.data.files.packChatDraft(me.rerere.rikkahub.data.model.ChatDraft(parts = picked))
        val draft = me.rerere.rikkahub.data.files.unpackChatDraft(disk) { null }
        f.sendVideo(userMessage("看视频").copy(parts = draft.parts))
        assertEquals(1, f.uploads.size); assertEquals(1, f.sends.size)
        assertFalse(f.content().toString().contains(testWebRoute(web)))
        assertFalse(f.content().toString().contains("fake-account"))
        assertFalse(disk.contains("ttl_1d")); assertFalse(disk.contains("fake-account"))
    }

    @Test
    fun `v1088 no video request for a group transcript or a summary`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        f.sendVideo(first.copy(fromGroupChat = true), first.copy(fromRoundTable = true), first.copy(isContextCheckpoint = true), userMessage("合并"))
        assertTrue(f.uploads.isEmpty()); assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 mixed no text prompts for images as well as video audio`() = runBlocking {
        val f = videoFixture(); f.sendVideo(videoMessage(pngPart, localVideo(), prompt = ""))
        val task = f.content()[0].jsonPrimitive.content
        assertTrue(task.contains("图片") && task.contains("视频") && task.contains("声音"))
        assertEquals(2, f.content()[3].jsonArray.size)
    }

    @Test
    fun `v1088 never reuse cached clip after its file is removed`() = runBlocking {
        val f = videoFixture(); val clip = localVideo(); val first = videoMessage(clip)
        f.sendVideo(first)
        java.io.File(java.net.URI(clip.url)).renameTo(videoRoot.resolve("moved.mp4"))
        f.sendVideo(first, userMessage("之前讨论了什么"))
        assertEquals(1, f.uploads.size); assertEquals(JsonNull, f.content()[3])
        assertTrue(f.content()[0].jsonPrimitive.content.contains("视频不可用"))
    }

    @Test
    fun `v1088 other requests cannot upload a normal user video from their history`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        f.provider.generateText(web, listOf(first, userMessage("压缩摘要")), params(model()))
        f.provider.streamText(web, webChatInput(listOf(first, userMessage("讨论")), web, false), params(model())).toList()
        assertTrue(f.uploads.isEmpty()); assertEquals(2, f.sends.size)
        assertTrue(f.sends.all { requestInner(it)[0].jsonArray[3] == JsonNull })
    }

    @Test
    fun `v1088 different final login header cannot silently redirect original`() = runBlocking {
        val changed = web.copy(customHeaders = listOf(me.rerere.ai.provider.CustomHeader("cookie", fakeCookie("different"))))
        val f = videoFixture()
        assertTrue(runCatching { f.sendVideo(videoMessage(localVideo()), account = changed) }.isFailure)
        assertTrue(f.uploads.isEmpty() && f.sends.isEmpty())
    }

    @Test
    fun `v1088 error words in an HTTP success are not video attachments`() {
        val req = Request.Builder().url("https://example.invalid").build()
        for (s in listOf("ERROR", "null", "undefined", "123", "false")) {
            assertTrue(runCatching { response(req, 200, s).use { parseGeminiVideoRef(it) } }.isFailure)
        }
    }

    @Test
    fun `v1088 original file replaced before first upload is rejected`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        localVideo(bytes = videoBytes.copyOf().apply { this[lastIndex] = 7 })
        assertTrue(runCatching { f.sendVideo(first) }.isFailure)
        assertTrue(f.uploads.isEmpty() && f.sends.isEmpty())
    }

    @Test
    fun `v1088 failed generation with multiple clips never triggers bulk replay`() = runBlocking {
        val f = videoFixture(streamCode = 404)
        val first = videoMessage(localVideo(),localVideo("b.mp4",videoBytes + 33))
        repeat(4) { assertTrue(runCatching { f.sendVideo(first) }.isFailure) }
        assertEquals(2, f.uploads.size); assertEquals(4, f.sends.size)
    }

    @Test
    fun `v1088 a switched login with a custom header can still ask a text question`() = runBlocking {
        val f = videoFixture(); val first = videoMessage(localVideo())
        f.sendVideo(first)
        val changed = setting().copy(customHeaders = listOf(me.rerere.ai.provider.CustomHeader("X-Goog-AuthUser", "1")))
        val err = runCatching { f.sendVideo(first, userMessage("继续"), account = changed) }.exceptionOrNull()
        assertNull(err); assertEquals(1, f.uploads.size); assertEquals(JsonNull, f.content()[3])
    }

    @Test
    fun `v1088 deterministic upload rejection once per logical send but user may retry`() = runBlocking {
        val f = videoFixture(code = 413); val first = videoMessage(localVideo())
        val input = webChatInput(listOf(first), web, true)
        repeat(4) { assertTrue(runCatching { f.provider.generateText(web, input, params(model())) }.exceptionOrNull()?.message?.contains("413") == true) }
        assertEquals(1, f.uploads.size); assertTrue(f.sends.isEmpty())
        assertTrue(runCatching { f.sendVideo(first) }.isFailure)
        assertEquals(2, f.uploads.size)
    }

    @Test
    fun `v1088 ambiguous rejection does not invalidate every clip`() = runBlocking {
        val f = fixture(uploadHttpCode = 200, trustedImageRoots = listOf(videoRoot),
            streamRows = listOf(streamRow(streamPayload(emptyList()), errorCode = 1003)))
        val first = videoMessage(localVideo(),localVideo("b.mp4", videoBytes + 15))
        repeat(4) { assertTrue(runCatching { f.sendVideo(first) }.isFailure) }
        assertEquals(4, f.sends.size); assertEquals(2, f.uploads.size)
    }

    @Test
    fun `v1088 conflict at selection must not authorize default account after switching`() = runBlocking {
        val changed = web.copy(customHeaders = listOf(me.rerere.ai.provider.CustomHeader("X-Goog-AuthUser", "1")))
        val picked = webPickRoute(changed, true)
        val f = videoFixture()
        if (picked != null) {
            val part = WebAttachmentPick(picked, true, WebPickOrder(), 1L).clip(localVideo().url, testContentId(videoBytes))
            val packed = me.rerere.rikkahub.data.files.packChatDraft(me.rerere.rikkahub.data.model.ChatDraft(parts = listOf(part)))
            val restored = me.rerere.rikkahub.data.files.unpackChatDraft(packed) { null }
            val err = runCatching { f.sendVideo(videoMessage(restored.parts.single())) }.exceptionOrNull()
            assertNotNull(err)
        }
        assertTrue(f.uploads.isEmpty() && f.sends.isEmpty())
    }

    @Test
    fun `v1088 rejection is consulted before all media and homepage requests`() = runBlocking {
        val f = videoFixture(code = 413); val input = webChatInput(listOf(videoMessage(localVideo())), web, true)
        repeat(3) { assertTrue(runCatching { f.provider.generateText(web, input, params(model())) }.exceptionOrNull()?.message?.contains("413") == true) }
        assertEquals(1, f.requests.count { it.url.encodedPath == APP_PATH })
        assertEquals(1, f.uploads.size)
    }

    private data class Fixture(
        val provider: GeminiWebProvider,
        val requests: CopyOnWriteArrayList<Request>,
        val videoBodies: List<ByteArray>,
    )

    private data class StreamResult(
        val chunks: List<StreamChunk>,
        val message: UIMessage,
    ) {
        val text: String get() = message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    }

    private fun fixture(
        models: List<JsonArray> = listOf(modelItem(ARGON_ID, "MODEL", "Gemini 4 Argon", number17 = 77)),
        streamRows: List<JsonArray> = listOf(
            streamRow(streamPayload(listOf(candidate("rcid-main", "fixture response", 2)), saveSignal = "saved")),
        ),
        accountStatus: Int = 1000,
        statusHttpCode: Int = 200,
        appHttpCode: Int = 200,
        streamHttpCode: Int = 200,
        tierFlags: JsonArray = JsonArray(emptyList()),
        capabilityFlags: JsonArray = JsonArray(emptyList()),
        modelsForCookie: ((String) -> List<JsonArray>)? = null,
        appFailure: Throwable? = null,
        streamSuffix: String = "",
        uploadHttpCode: Int? = null,
        trustedImageRoots: List<java.io.File> = emptyList(),
    ): Fixture {
        val requests = CopyOnWriteArrayList<Request>()
        val videoBodies = CopyOnWriteArrayList<ByteArray>()
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            requests += request
            if (uploadHttpCode != null && request.url.host == "content-push.googleapis.com" && request.url.encodedPath == "/upload") {
                // Read while the real sending job is running. Do not resurrect a completed/cancelled job.
                val part = (request.body as okhttp3.MultipartBody).parts.single().body
                if (part.contentType()?.type == "video") {
                    check(part.contentLength() in 1..65536)
                    videoBodies += Buffer().also { part.writeTo(it) }.readByteArray()
                }
                return@Interceptor response(request, uploadHttpCode, if (uploadHttpCode == 200) "/contrib_service/ttl_1d/fixture-1" else "fixture failure")
            }
            check(request.url.host == HOST) { "Unexpected network host: ${request.url.host}" }
            when (request.url.encodedPath) {
                APP_PATH -> {
                    appFailure?.let { throw it }
                    response(request, appHttpCode, appHtml())
                }
                BATCH_PATH -> {
                    val cookie = request.header("cookie").orEmpty()
                    val accountModels = modelsForCookie?.invoke(cookie) ?: models
                    response(
                        request,
                        statusHttpCode,
                        statusFrame(statusBody(accountModels, accountStatus, tierFlags, capabilityFlags)),
                    )
                }
                STREAM_PATH -> response(request, streamHttpCode, streamResponse(streamRows) + streamSuffix)
                else -> error("Unexpected network URL: ${request.url}")
            }
        }).build()
        return Fixture(GeminiWebProvider(client, Json.Default, trustedImageRoots), requests, videoBodies)
    }

    private suspend fun collect(
        fixture: Fixture,
        selectedModel: Model = model(),
        selectedSetting: ProviderSetting.GeminiWeb = setting(),
        reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    ): StreamResult {
        val chunks = fixture.provider.streamText(
            selectedSetting,
            listOf(userMessage("test")),
            params(selectedModel, reasoningLevel),
        ).toList()
        val handler = StreamChunkHandler(selectedModel)
        var messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        chunks.forEach { chunk -> messages = handler.handle(messages, chunk) }
        return StreamResult(chunks, messages.last())
    }

    private suspend fun collectFailure(
        fixture: Fixture,
        selectedModel: Model = model(),
        chunks: MutableList<StreamChunk> = mutableListOf(),
        slowCollectorMillis: Long = 0,
    ): Throwable? {
        val handler = StreamChunkHandler(selectedModel)
        var messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        return captureFailure {
            fixture.provider.streamText(
                setting(),
                listOf(userMessage("test")),
                params(selectedModel),
            ).collect { chunk ->
                if (slowCollectorMillis > 0) delay(slowCollectorMillis)
                chunks += chunk
                messages = handler.handle(messages, chunk)
            }
        }
    }

    private suspend fun captureFailure(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (failure: Throwable) {
            failure
        }

    private fun setting(
        cookie: String = fakeCookie("fake-account"),
    ) = ProviderSetting.GeminiWeb(cookie = cookie)

    private fun fakeCookie(account: String): String =
        "__Secure-1PSID=fake-$account; __Secure-1PSIDTS=fake-ts-$account"

    private fun model(
        id: String = ARGON_ID,
        displayName: String = "Gemini 4 Argon",
    ) = Model(modelId = id, displayName = displayName)

    private fun params(model: Model, reasoningLevel: ReasoningLevel = ReasoningLevel.OFF) =
        TextGenerationParams(model = model, reasoningLevel = reasoningLevel)

    private fun userMessage(text: String) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun messageText(message: UIMessage): String =
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private fun response(request: Request, code: Int, content: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Fixture failure")
            .body(content.toResponseBody("text/plain; charset=utf-8".toMediaType()))
            .build()

    private fun appHtml(): String =
        """<html><script>window.data={"SNlM0e":"fake-at","cfb2h":"fake-bl","FdrFJe":"fake-sid"}</script></html>"""

    private fun statusBody(
        models: List<JsonArray>,
        accountStatus: Int,
        tierFlags: JsonArray,
        capabilityFlags: JsonArray,
    ): JsonArray = jsonArray(
        18,
        14 to number(accountStatus),
        15 to JsonArray(models),
        16 to tierFlags,
        17 to capabilityFlags,
    )

    private fun statusFrame(body: JsonArray): String {
        val row = JsonArray(
            listOf(
                text("wrb.fr"),
                text("otAQ7b"),
                text(body.toString()),
            ),
        )
        return ")]}'\n" + framed(JsonArray(listOf(row)))
    }

    private fun modelItem(
        id: String,
        category: String,
        displayName: String,
        number17: Int?,
        number9: Int = 9,
        capacity13: Int? = null,
    ): JsonArray {
        val fields = mutableListOf<Pair<Int, JsonElement>>(
            0 to text(id),
            1 to text(category),
            9 to number(number9),
            11 to text(displayName),
        )
        number17?.let { fields += 17 to number(it) }
        capacity13?.let { fields += 13 to number(it) }
        return jsonArray(18, *fields.toTypedArray())
    }

    private fun streamPayload(
        candidates: List<JsonArray>,
        saveSignal: String? = null,
    ): JsonArray {
        val fields = mutableListOf<Pair<Int, JsonElement>>(4 to JsonArray(candidates))
        saveSignal?.let { fields += 25 to text(it) }
        return jsonArray(26, *fields.toTypedArray())
    }

    private fun candidate(rcid: String, completeText: String, status: Int): JsonArray = jsonArray(
        9,
        0 to text(rcid),
        1 to JsonArray(listOf(text(completeText))),
        8 to JsonArray(listOf(number(status))),
    )

    private fun streamRow(payload: JsonArray, errorCode: Int? = null): JsonArray {
        val fields = mutableListOf<Pair<Int, JsonElement>>(
            0 to text("wrb.fr"),
            1 to text("StreamGenerate"),
            2 to text(payload.toString()),
        )
        errorCode?.let { fields += 5 to errorField(it) }
        return jsonArray(6, *fields.toTypedArray())
    }

    /** row[5][2][0][1][0] is Google's outer stream error code. */
    private fun errorField(code: Int): JsonArray = jsonArray(
        3,
        2 to jsonArray(
            1,
            0 to jsonArray(
                2,
                1 to jsonArray(1, 0 to number(code)),
            ),
        ),
    )

    private fun streamResponse(rows: List<JsonArray>): String = ")]}'\n" + rows.joinToString(separator = "") { framed(JsonArray(listOf(it))) }

    /** Google protocol frames use a UTF-16 length line followed by one JSON line. */
    private fun framed(json: JsonElement): String {
        val encoded = json.toString()
        return "${encoded.length}\n$encoded\n"
    }

    private fun jsonArray(size: Int, vararg fields: Pair<Int, JsonElement>): JsonArray =
        JsonArray(MutableList<JsonElement>(size) { JsonNull }.apply {
            fields.forEach { (index, value) -> this[index] = value }
        })

    private fun flagArray(size: Int, vararg fields: Pair<Int, JsonElement>): JsonArray =
        jsonArray(size, *fields)

    private fun text(value: String) = JsonPrimitive(value)
    private fun number(value: Int) = JsonPrimitive(value)

    private fun formValues(request: Request): Map<String, String> {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8().split('&').associate { pair ->
            val separator = pair.indexOf('=')
            val key = if (separator < 0) pair else pair.substring(0, separator)
            val value = if (separator < 0) "" else pair.substring(separator + 1)
            URLDecoder.decode(key, Charsets.UTF_8.name()) to URLDecoder.decode(value, Charsets.UTF_8.name())
        }
    }

    private fun requestInner(request: Request): JsonArray {
        val requestEnvelope = Json.Default.parseToJsonElement(formValues(request).getValue("f.req")).jsonArray
        return Json.Default.parseToJsonElement(requestEnvelope[1].jsonPrimitive.content).jsonArray
    }

    private fun requestModelHeader(request: Request): JsonArray =
        Json.Default.parseToJsonElement(request.header(MODEL_HEADER)!!).jsonArray

    private companion object {
        const val HOST = "gemini.google.com"
        const val APP_PATH = "/app"
        const val BATCH_PATH = "/_/BardChatUi/data/batchexecute"
        const val STREAM_PATH = "/_/BardChatUi/data/assistant.lamda.BardFrontendService/StreamGenerate"
        const val MODEL_HEADER = "x-goog-ext-525001261-jspb"
        const val ARGON_ID = "argon-account-id"
        val LEGACY_STATIC_IDS = setOf("gemini-3.1-pro", "gemini-3.8-flash", "gemini-3.5-flash-lite")
    }
}
