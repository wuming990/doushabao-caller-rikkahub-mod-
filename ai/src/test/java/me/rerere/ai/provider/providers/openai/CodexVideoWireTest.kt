package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.chatgpt.CODEX_CAPABILITIES
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class CodexVideoWireTest {
    private val api = ResponseAPI(OkHttpClient())
    private val wav = "data:audio/wav;base64,UklGRg=="
    private val clip = UIMessagePart.Audio(wav, buildJsonObject { put("codexVideoClip", true) })
    private val frame = UIMessagePart.Image("data:image/jpeg;base64,/9j/2Q==")
    private val title = UIMessagePart.Text("at 1.50s")
    private fun wire(parts: List<UIMessagePart>, tool: Boolean = false, codex: Boolean = true,
                     model: String = "gpt-6.3-astra", stream: Boolean = true): JsonArray {
        val message = if (tool) UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Tool("callA", "read_codex_video", "{}", parts)
        )) else UIMessage(role = MessageRole.USER, parts = parts)
        val req = api.buildRequestBody(if (codex) CODEX_CAPABILITIES else ResponseProviderCapabilities(),
            listOf(message), TextGenerationParams(Model(modelId = model), sessionId = "fixed"), stream)
        return req.getValue("input").jsonArray
    }

    @Test fun `first request keeps ordered picture timestamp and native WAV`() {
        val blocks = wire(listOf(title, frame, clip)).single().jsonObject.getValue("content").jsonArray
        assertEquals(listOf("input_text", "input_image", "input_audio"), blocks.map { it.jsonObject.getValue("type").jsonPrimitive.content })
        assertEquals(wav, blocks.last().jsonObject.getValue("audio_url").jsonPrimitive.content)
    }
    @Test fun `single text optimization cannot swallow the soundtrack`() {
        val v = wire(listOf(title, clip), stream = false).single().jsonObject.getValue("content")
        assertTrue(v is JsonArray && v.size == 2 && v[1].jsonObject["audio_url"] == JsonPrimitive(wav))
    }
    @Test fun `tool preserves sound even without pictures`() {
        val v = wire(listOf(title, clip), true).last().jsonObject
        assertEquals(JsonPrimitive("callA"), v["call_id"])
        assertTrue(v["output"].toString().contains(wav))
    }
    @Test fun `tool preserves sound when pictures coexist`() {
        val v = wire(listOf(title, frame, clip), true).last().jsonObject.getValue("output").jsonArray
        assertEquals(3, v.size)
        assertEquals(wav, v.last().jsonObject.getValue("audio_url").jsonPrimitive.content)
    }
    @Test fun `ordinary responses or old models cannot gain a video channel`() {
        for (tool in listOf(false, true)) {
            assertFalse(wire(listOf(title, clip), tool, false).toString().contains(wav))
            assertFalse(wire(listOf(title, clip), tool, model = "gpt-6.2-astra").toString().contains(wav))
            assertFalse(wire(listOf(title, UIMessagePart.Audio(wav)), tool).toString().contains(wav))
        }
    }
    @Test fun `never expand arbitrary file paths from audio metadata`() {
        for (url in listOf("file:///outside.wav", "https://example.invalid/a", "data:video/mp4;base64,AAAA")) {
            assertFalse(wire(listOf(title, clip.copy(url=url))).toString().contains(url))
        }
    }
    @Test fun `ordinary user text still uses original compact representation`() {
        assertEquals(JsonPrimitive(title.text), wire(listOf(title)).single().jsonObject["content"])
    }
    @Test fun `a Codex original is rejected before even opening it as a Google file`() {
        val url="file:///no-real-video.mp4"
        val video=UIMessagePart.Video(url,buildJsonObject {put("codexVideoOwner","selected")})
        assertEquals("Codex video is local-only",video.encodeBase64(false).exceptionOrNull()?.message)
        assertNotEquals("Codex video is local-only",UIMessagePart.Video(url).encodeBase64(false).exceptionOrNull()?.message)
    }
    @Test fun `a video-only history yields a nonempty local-only explanation on both Google protocols`() {
        val local=UIMessagePart.Video("file:///private/clip.mp4",buildJsonObject {put("codexVideoOwner","test")})
        val list=listOf(UIMessage(role=MessageRole.USER,parts=listOf(local)),UIMessage(role=MessageRole.USER,parts=listOf(title,local)))
        val provider=me.rerere.ai.provider.providers.google.GoogleProvider(OkHttpClient())
        val method=provider.javaClass.getDeclaredMethod("buildContents", List::class.java).apply { isAccessible=true }
        val a=method.invoke(provider,list) as JsonArray
        val b=me.rerere.ai.provider.providers.google.InteractionsAPI(OkHttpClient()).buildInput(list)
        for (input in listOf(a,b)) {
            assertEquals(2,input.size);assertTrue(input[0].toString().contains("Codex"));assertTrue(input[1].toString().contains(title.text))
            assertFalse(input.toString().contains("private"));assertFalse(input.toString().contains("base64"))
        }
    }
    @Test fun `a short-window tool-only request never logs its video data`() {
        for (parts in listOf(listOf(frame),listOf(clip),listOf(frame,clip))) {
            val tool=UIMessagePart.Tool("video", "read_codex_video", "{}",parts)
            assertFalse(canLogResponseInput(listOf(UIMessage(role=MessageRole.ASSISTANT,parts=listOf(tool))),emptyList()))
        }
        assertTrue(canLogResponseInput(listOf(UIMessage.user("plain")),emptyList()))
    }
}
