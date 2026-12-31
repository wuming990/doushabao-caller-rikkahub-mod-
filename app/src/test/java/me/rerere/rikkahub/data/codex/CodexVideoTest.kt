package me.rerere.rikkahub.data.codex

import java.io.File
import me.rerere.rikkahub.data.files.packChatDraft
import me.rerere.rikkahub.data.files.unpackChatDraft
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.AppScope
import me.rerere.ai.provider.*
import android.content.ContextWrapper
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.*
import okio.Buffer
import sun.misc.Unsafe
import kotlinx.coroutines.flow.toList
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class CodexVideoTest {
    private val provider = ProviderSetting.Codex()
    private val model = Model(modelId = "gpt-6.3-astra", abilities = listOf(ModelAbility.TOOL))
    private val raw = UIMessagePart.Video("file:///upload/clip.mp4")
    private fun user(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.USER,
        parts = tagCodexVideos(parts.toList(), model, provider))
    private val first = user(raw)
    private class Reader : VideoReader {
        var duration = 95500L
        var hasSound = true
        var fail = false
        var failRead = false
        var cancel = false
        var gap = false
        var huge = 0
        val reads = mutableListOf<Pair<String, VideoSlice>>()
        override fun describe(url: String): VideoInfo {
            if (cancel) throw CancellationException("stopped")
            if (fail) error("private/path/must-not-appear")
            return VideoInfo(duration, hasSound)
        }
        override suspend fun read(url: String, slice: VideoSlice): List<UIMessagePart> {
            reads.add(url to slice)
            if (failRead) error("private/path/must-not-appear")
            return buildList {
                for (t in slice.frames) {
                    add(UIMessagePart.Text("${t}ms")); add(UIMessagePart.Image("data:image/jpeg;base64,/9j/2Q=="))
                }
                if (slice.audioEnd > slice.start) {
                    if (gap) add(UIMessagePart.Text("此段无音频样本"))
                    else add(videoAudio(ByteArray(maxOf(4,huge))))
                }
            }
        }
    }
    private val reader = Reader()
    private fun session(vararg msgs:UIMessage) = CodexVideoSession.create(model, provider, msgs.toList(), reader)!!
    private fun args(id:String, start:Double = 88.5, end:Double = 99.0, frames:Int = 4, audio:Boolean = true) = buildJsonObject {
        put("video_id",id);put("start_seconds",start);put("end_seconds",end);put("frames",frames);put("audio",audio)
    }
    private suspend fun result(s:CodexVideoSession, fields:JsonObject): UIMessagePart.Tool =
        UIMessagePart.Tool("c1",s.tool.name,fields.toString(),s.tool.execute(fields))

    @Test fun `actual codex route and exact model only`() {
        assertTrue(canUseCodexVideo(provider, model))
        assertTrue(canUseCodexVideo(provider, model.copy(modelId="gpt-6.3-astra-2026-12-11")))
        assertFalse(canUseCodexVideo(provider, model.copy(modelId="gpt-6.3-astra-other")))
        assertFalse(canUseCodexVideo(provider, model.copy(modelId="gpt-6.2-astra", displayName="gpt-6.3-astra")))
        assertFalse(canUseCodexVideo(ProviderSetting.ChatGPT(),model))
        assertFalse(canUseCodexVideo(null, model)); assertFalse(canUseCodexVideo(provider,null))
    }
    @Test fun `do not offer clips or expand videos on other routes`() {
        assertSame(raw, tagCodexVideos(listOf(raw), model, ProviderSetting.Google()).single())
        assertNull(CodexVideoSession.create(model,ProviderSetting.Codex(),listOf(first),reader))
        assertNull(CodexVideoSession.create(model,provider,listOf(UIMessage.user("ordinary")),reader))
        assertNull(CodexVideoSession.create(model,provider,listOf(first.copy(parts=listOf(raw))),reader))
        assertNull(CodexVideoSession.create(model,provider,listOf(first.copy(role=MessageRole.ASSISTANT)),reader))
    }
    @Test fun `pure video gets timed overview and soundtrack without changing original`() = runBlocking {
        val s = session(first); val parts = s.prepare(listOf(first)).single().parts
        assertTrue(parts.any { it is UIMessagePart.Image }); assertEquals(1,parts.filterIsInstance<UIMessagePart.Audio>().size)
        assertFalse(parts.toString().contains("file:"));assertTrue(parts.filterIsInstance<UIMessagePart.Text>().first().text.contains("95500"))
        assertTrue(first.parts.single() is UIMessagePart.Video)
        val preview=reader.reads.single().second; assertEquals(0L,preview.frames.first());assertTrue(preview.frames.last()>=95000L)
        assertTrue(preview.audioEnd in 1000..24000L)
    }
    @Test fun `ordered several attachments and original text are not swapped`() = runBlocking {
        val m=user(raw,UIMessagePart.Text("compare"),raw.copy(url="file:///upload/b.mp4"))
        val parts=session(m).prepare(listOf(m)).single().parts
        assertEquals(listOf(raw.url,"file:///upload/b.mp4"),reader.reads.map {it.first})
        val pos=parts.indexOf(UIMessagePart.Text("compare"));assertTrue(pos>0 && pos<parts.lastIndex)
        assertEquals(2,parts.filterIsInstance<UIMessagePart.Audio>().size)
    }
    @Test fun `later followup carries reference not old frames and can reread the tail`() = runBlocking {
        val next=UIMessage.user("last event?"); val s=session(first,next);val input=listOf(first,next)
        val ref=s.prepare(input);assertTrue(reader.reads.isEmpty());assertTrue(ref.first().parts.single() is UIMessagePart.Text)
        val call=result(s,args(videoId(first,0)));val slice=reader.reads.single().second
        assertEquals(88500L,slice.start);assertEquals(95500L,slice.audioEnd);assertEquals(4,slice.frames.size)
        assertTrue(slice.frames.all { it in 88500 until 95500L })
        assertTrue(call.isExecuted);assertFalse(call.toString().contains("base64"))
        val reply=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(call))
        val expanded=s.prepare(input+reply).last().getTools().single().output
        assertTrue(expanded.any { it is UIMessagePart.Audio });assertEquals(4,expanded.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(1,reader.reads.size);assertFalse(reply.toString().contains("base64"))
    }
    @Test fun `removed and out of context attachments cannot be requested`() = runBlocking {
        val s=session(first);s.prepare(listOf(UIMessage.user("new checkpoint")))
        val output=result(s,args(videoId(first,0)));assertTrue(reader.reads.isEmpty());assertTrue(output.output.single() is UIMessagePart.Text)
    }
    @Test fun `closed history does not silently replay receipts across requests`() = runBlocking {
        val s=session(first);s.prepare(listOf(first));val call=result(s,args(videoId(first,0)))
        val reply=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(call));val later=UIMessage.user("other")
        val parts=session(first,reply,later).prepare(listOf(first,reply,later)).flatMap { it.parts }
        assertFalse(parts.toString().contains("base64"))
    }
    @Test fun `no arbitrary path or bad time or negative frame count`() = runBlocking {
        val next=UIMessage.user("again");val s=session(first,next);s.prepare(listOf(first,next));val id=videoId(first,0)
        for (bad in listOf(args("file:///other"),args(id,-1.0),args(id,98.0),args(id,4.0,3.0),args(id,frames=-2),args(id,frames=0,audio=false),buildJsonObject {})) {
            assertTrue(result(s,bad).output.single() is UIMessagePart.Text)
        }
        assertTrue(reader.reads.isEmpty())
    }
    @Test fun `no soundtrack video produces only images and a truthful label`() = runBlocking {
        reader.hasSound=false;val p=session(first).prepare(listOf(first)).single();assertTrue(p.toText().contains("无音轨"))
        assertFalse(p.parts.any {it is UIMessagePart.Audio});assertTrue(p.parts.any {it is UIMessagePart.Image})
    }
    @Test fun `audio only and frame only requests are independent`() = runBlocking {
        val s=session(first);s.prepare(listOf(first)); val id=videoId(first,0)
        result(s,args(id,frames=0));assertTrue(reader.reads.last().second.frames.isEmpty());assertEquals(95500L,reader.reads.last().second.audioEnd)
        result(s,args(id,audio=false));val last=reader.reads.last().second;assertTrue(last.frames.isNotEmpty());assertEquals(last.start,last.audioEnd)
    }
    @Test fun `invalid current video fails before contacting model without leaking paths`() = runBlocking {
        reader.fail=true;val err=runCatching {session(first).prepare(listOf(first))}.exceptionOrNull()
        assertNotNull(err);assertFalse(err!!.message.orEmpty().contains("private"))
    }
    @Test fun `cancel never converted to bad video`() = runBlocking {
        reader.cancel=true;assertTrue(runCatching {session(first).prepare(listOf(first))}.exceptionOrNull() is CancellationException)
    }
    @Test fun `one millisecond clip never requests past the end`() = runBlocking {
        reader.duration=1;session(first).prepare(listOf(first));assertEquals(listOf(0L),reader.reads.single().second.frames)
    }
    @Test fun `follow up with deleted attachment still allows normal conversation`() = runBlocking {
        reader.fail=true;val next=UIMessage.user("hi");val out=session(first,next).prepare(listOf(first,next));assertEquals(next,out.last());assertTrue(reader.reads.isEmpty())
    }
    @Test fun `cannot traverse out of chat attachment directory`() {
        val dir=File("/upload");assertEquals(File("/upload/a.mp4"),videoFile(dir,"file:///upload/a.mp4"))
        for (url in listOf("file:///upload/../b.mp4","file:///upload/%2e%2e/x","file:///outside/b.mp4","https://example.org/a","file://host/upload/a.mp4")) {
            assertTrue(runCatching{ videoFile(dir,url) }.isFailure)
        }
    }
    @Test fun `raw stereo becomes correct mono wave at 24k`() {
        val pcm=ByteBuffer.allocate(480*4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480){pcm.putShort(2000);pcm.putShort(1000)};pcm.flip()
        val sink=VideoSound(0,10);sink.append(pcm,0,48000,2,false);val a=sink.wave()
        assertEquals(524,a.size);val b=ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF",String(a,0,4,Charsets.US_ASCII));assertEquals(516,b.getInt(4));assertEquals(24000,b.getInt(24));assertEquals(480,b.getInt(40));assertEquals(1500,b.getShort(44).toInt())
    }
    @Test fun `sound trims both sides of a seek and excludes preroll`() {
        val sink=VideoSound(100,102);val pcm=ByteBuffer.allocate(96*2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(96){pcm.putShort(it.toShort())};pcm.flip();sink.append(pcm,99000,24000,1,false)
        val b=ByteBuffer.wrap(sink.wave()).order(ByteOrder.LITTLE_ENDIAN);assertEquals(96,b.getInt(40));assertEquals(24,b.getShort(44).toInt());assertEquals(71,b.getShort(138).toInt())
    }
    @Test fun `do not invent audio when the decoder returned no samples`() {
        assertTrue(runCatching {VideoSound(0,1000).wave()}.isFailure)
    }
    @Test fun `local copy size and screen rotation never stretch a portrait frame`() {
        assertEquals(360 to 640,videoSize(1920,1080,90,640));assertEquals(320 to 240,videoSize(320,240,0,640));assertEquals(640 to 360,videoSize(1920,1080,180,640))
    }
    @Test fun `overlapping same batch reads all reach the next request`() = runBlocking {
        val s=session(first);s.prepare(listOf(first));val id=videoId(first,0)
        val calls=(0..4).map { n -> result(s,args(id,n*8.0,n*8.0 + 5.0)).copy(toolCallId="c$n") }
        val reply=UIMessage(role=MessageRole.ASSISTANT,parts=calls)
        val outputs=s.prepare(listOf(first,reply)).last().getTools()
        assertEquals(5,outputs.count { t -> t.output.any { it is UIMessagePart.Audio } })
    }
    @Test fun `without tools subsequent queries still receive the most recent video`() = runBlocking {
        val after=UIMessage.user("再看看")
        val session=CodexVideoSession.create(model.copy(abilities=emptyList()),provider,listOf(first,after),reader)!!
        assertTrue(session.prepare(listOf(first,after)).first().parts.any { it is UIMessagePart.Image })
    }
    @Test fun `memoized overview is reused across tool steps without an extra decode`() = runBlocking {
        val s=session(first);val p=s.prepare(listOf(first));val again=s.prepare(listOf(first));assertEquals(p,again)
        assertEquals(1,reader.reads.size)
    }
    @Test fun `real provider sends timestamped overview and requested clip but not file paths`() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val client=okhttp3.OkHttpClient.Builder().dns { error("offline test must not connect") }.addInterceptor { chain ->
            val req=chain.request();val b=okio.Buffer();requireNotNull(req.body).writeTo(b)
            requests += Json.parseToJsonElement(b.readUtf8()).jsonObject
            val events = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"m\",\"delta\":\"OK\"}\n\ndata: {\"type\":\"response.completed\",\"response\":{}}\n\n"
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(events.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val provider=me.rerere.ai.provider.providers.chatgpt.ChatGPTProvider(client) { _,_->
                me.rerere.ai.provider.OAuthCredential(accessToken="test-only",refreshToken="unused")
            }
            val s=session(first);val callArgs=args(videoId(first,0));val chat=ProviderSetting.ChatGPT()
            val p=me.rerere.ai.provider.TextGenerationParams(model=model,tools=listOf(s.tool),sessionId="video-session")
            kotlinx.coroutines.withTimeout(12000) {
                provider.streamText(chat,s.prepare(listOf(first)),p).toList()
                val call=result(s,callArgs)
                val reply=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(call))
                provider.generateText(chat,s.prepare(listOf(first,reply)),p)
            }
            assertEquals(2,requests.size)
            for (req in requests) {
                val content=req.getValue("input").jsonArray.first().jsonObject.getValue("content").jsonArray
                assertTrue(content.any { it.jsonObject["type"] == JsonPrimitive("input_audio") })
                assertTrue(content.any { it.jsonObject["type"] == JsonPrimitive("input_image") })
                assertTrue(req.getValue("tools").jsonArray.any { it.jsonObject["name"] == JsonPrimitive("read_codex_video") })
                assertFalse(req.toString().contains("file:"));assertFalse(req.toString().contains("codexVideoOwner"))
            }
            val last=requests.last().getValue("input").jsonArray.last().jsonObject
            assertEquals(JsonPrimitive("c1"),last["call_id"]);val media=last.getValue("output").jsonArray
            assertEquals(4,media.count { it.jsonObject["type"] == JsonPrimitive("input_image") })
            assertTrue(media.any { it.jsonObject["type"] == JsonPrimitive("input_audio") })
        } finally { client.dispatcher.executorService.shutdown() }
    }
    @Test fun `turning tools off never resurrects a video outside this request`() = runBlocking {
        val second=user(raw.copy(url="file:///upload/second.mp4"));val next=UIMessage.user("follow up")
        val noTools=CodexVideoSession.create(model.copy(abilities=emptyList()),provider,listOf(first,second,next),reader)!!
        val out=noTools.prepare(listOf(first,second,next));assertEquals(listOf("file:///upload/second.mp4"),reader.reads.map {it.first})
        assertFalse(out.first().parts.any {it is UIMessagePart.Image});assertEquals(next,out.last())
        val cut=noTools.prepare(listOf(next));assertEquals(listOf(next),cut);assertEquals(1,reader.reads.size)
    }
    @Test fun `editing a reply does not reassign old Google videos or assistant files to Codex`() {
        val old=first.copy(parts=listOf(raw));val added=raw.copy(url="file:///upload/new.mp4")
        val edited=tagCodexEdit(old, listOf(raw,added),model,provider)
        assertSame(raw,edited.first());assertEquals(user(added).parts.single(),edited.last())
        val other=old.copy(role=MessageRole.ASSISTANT)
        assertSame(added,tagCodexEdit(other,listOf(added),model,provider).single())
        assertSame(added,tagCodexEdit(old.copy(isContextCheckpoint=true),listOf(added),model,provider).single())
    }
    @Test fun `a new read is bound to its own receipt even after another batch`() = runBlocking {
        val s=session(first);s.prepare(listOf(first));val id=videoId(first,0)
        val a=result(s,args(id,1.0,4.0));val one=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(a))
        s.prepare(listOf(first,one));val b=result(s,args(id,70.0,71.0)).copy(toolCallId="c2")
        val next=s.prepare(listOf(first,one.copy(parts=listOf(a,b)))).last().getTools()
        assertTrue(next.last().output.toString().contains("70000ms"));assertFalse(next.first().output.toString().contains("70000ms"))
    }
    @Test fun `short video audio is included until its end`() = runBlocking {
        reader.duration=7400;session(first).prepare(listOf(first));assertEquals(7400L,reader.reads.single().second.audioEnd)
    }
    @Test fun `new video drafts retain their provider but never include other metadata`() {
        val clip=first.parts.single() as UIMessagePart.Video
        val part=clip.copy(metadata=JsonObject(clip.metadata.orEmpty()+("unknown" to JsonPrimitive("NOT_FOR_DRAFT"))))
        val packed=packChatDraft(ChatDraft(parts=listOf(part)));assertFalse(packed.contains("NOT_FOR_DRAFT"))
        assertEquals(listOf(clip),unpackChatDraft(packed){ null }.parts)
        assertEquals(listOf(raw),unpackChatDraft(packChatDraft(ChatDraft(parts=listOf(raw)))){null}.parts)
    }
    @Test fun `a queue switch never strips a video owner or changes the chosen destination`() {
        for (route in listOf(ProviderSetting.Google(),ProviderSetting.GeminiOAuth(),ProviderSetting.Codex())) {
            val tagged=tagCodexVideos(first.parts,model,route);assertEquals(first.parts,tagged)
            assertNull(CodexVideoSession.create(model,route,listOf(first.copy(parts=tagged)),reader))
        }
    }
    @Test fun `a silent interval does not discard frames or invent audio`() = runBlocking {
        reader.gap=true; val s=session(first);val out=s.prepare(listOf(first)).single()
        assertTrue(out.parts.any {it is UIMessagePart.Image});assertFalse(out.parts.any {it is UIMessagePart.Audio})
        assertTrue(out.toText().contains("无音频样本"));assertFalse(out.toText().contains("声音 0–"))
        val call=result(s,args(videoId(first,0)));val r=s.prepare(listOf(first,UIMessage(role=MessageRole.ASSISTANT,parts=listOf(call))))
        assertTrue(r.last().getTools().single().output.any {it is UIMessagePart.Image})
        assertFalse(call.output.toString().contains("含声音"))
    }
    @Test fun `twenty videos do not present one opening image as a whole video`() = runBlocking {
        val parts=(1..20).map {raw.copy(url="file:///upload/$it.mp4")};val msg=user(*parts.toTypedArray())
        val out=session(msg).prepare(listOf(msg)).single();assertEquals(20,reader.reads.size)
        assertEquals(parts.map {it.url},reader.reads.map {it.first});assertFalse(out.toText().contains("全片抽样画面"))
        assertEquals(20,out.parts.filterIsInstance<UIMessagePart.Audio>().size)
    }
    @Test fun `large pending ranges never evict another undelivered call`() = runBlocking {
        val s=session(first);s.prepare(listOf(first));reader.huge=900000;val id=videoId(first,0)
        val calls=(0..4).map { n -> result(s,args(id,n*8.0,n*8.0 + 5.0)).copy(toolCallId="big$n") }
        val reply=UIMessage(role=MessageRole.ASSISTANT,parts=calls)
        val media=s.prepare(listOf(first,reply)).last().getTools()
        assertEquals(5,media.count { t-> t.output.any {it is UIMessagePart.Audio} })
    }
    private data class EvictedClip(
        val video: CodexVideoSession,
        val history: List<UIMessage>,
        val request: Pair<String, VideoSlice>,
        val original: List<UIMessagePart>,
    )

    private suspend fun evictedClip(): EvictedClip {
        val next = UIMessage.user("compare two ranges")
        val history = listOf(first,next)
        val video = session(first,next)
        video.prepare(history) // Reference only, so the reader sees no overview.
        // Each encoded WAV alone is just over half the budget. B must release delivered A.
        reader.huge = (videoReadBudget() / 8 * 3).toInt() + 1
        val id = videoId(first,0)
        val a = result(video,buildJsonObject {
            args(id,1.25,4.75,frames=2).forEach { (k,v) -> put(k,v) }
            put("detail","high"); put("merge_similar",true)
            putJsonArray("crop") { add(0.5); add(0); add(1); add(0.5) }
        })
        val request = reader.reads.single()
        val reply = UIMessage(role=MessageRole.ASSISTANT,parts=listOf(a))
        val original = video.prepare(history+reply).last().getTools().single().output
        assertEquals(a.output.single(),original.first())
        assertEquals(2,original.count { it is UIMessagePart.Image })
        assertTrue(original.filterIsInstance<UIMessagePart.Audio>().single().url.length > videoReadBudget()/2)
        assertFalse(video.awaitingDelivery())
        val b = result(video,args(id,70.0,71.0,frames=1)).copy(toolCallId="c2")
        assertTrue(video.awaitingDelivery())
        assertEquals(2,reader.reads.size)
        reader.reads.clear()
        return EvictedClip(video,history+reply.copy(parts=listOf(a,b)),request,original)
    }

    private suspend fun EvictedClip.deliverB(window: List<UIMessage> = history): List<UIMessagePart> {
        video.beforeWindow(history)
        val tools = video.prepare(window).last().getTools()
        assertEquals(2,tools.size)
        val b = tools.last().output
        assertEquals(history.last().getTools().last().output.single(),b.first())
        assertTrue(b.contains(UIMessagePart.Text("70000ms")))
        assertEquals(1,b.count { it is UIMessagePart.Image })
        assertTrue(b.filterIsInstance<UIMessagePart.Audio>().single().url.length > videoReadBudget()/2)
        assertFalse(video.awaitingDelivery())
        assertTrue(history.last().getTools().all { it.output.single() is UIMessagePart.Text })
        assertFalse(history.toString().contains("base64,"))
        return tools.first().output
    }

    private fun assertHistoryOnly(output: List<UIMessagePart>) {
        val text = output.single() as UIMessagePart.Text
        assertFalse(text.text.contains("private/path"))
        assertFalse(text.text.contains("base64,"))
    }

    @Test fun `evicted delivered clip replays the exact slice receipt and media alongside the pending clip`() = runBlocking {
        val clip = evictedClip()
        val replay = clip.deliverB()
        assertEquals(listOf(clip.request),reader.reads)
        assertTrue("receipt, timestamps, frames and audio must match the first delivery",clip.original == replay)
        val again = clip.video.prepare(clip.history).last().getTools()
        assertTrue(clip.original == again.first().output)
        assertTrue(again.last().output.any { it is UIMessagePart.Audio })
        assertFalse(clip.history.toString().contains("base64,"))
    }
    @Test fun `failed reread of an evicted clip does not lose pending media or leak the error`() = runBlocking {
        val clip = evictedClip()
        reader.failRead = true
        assertHistoryOnly(clip.deliverB())
        assertEquals(listOf(clip.request),reader.reads)
    }
    @Test fun `evicted clip rejects different audio even with the same encoded length and summary`() = runBlocking {
        val clip = evictedClip()
        reader.huge++ // 3n+1 and 3n+2 bytes have equal Base64 lengths but different padding.
        assertHistoryOnly(clip.deliverB())
        assertEquals(listOf(clip.request),reader.reads)
    }
    @Test fun `over budget batch refuses another range instead of discarding the pending clip`() = runBlocking {
        val clip = evictedClip()
        val extra = result(clip.video,args(videoId(first,0),80.0,81.0))
        val notice = extra.output.single() as UIMessagePart.Text
        assertNull(notice.metadata?.get("codexVideoRead"))
        assertTrue(clip.video.awaitingDelivery())
        assertTrue(clip.original == clip.deliverB())
    }
    @Test fun `sliding window delivers only pending media and never rereads the evicted clip`() = runBlocking {
        val clip = evictedClip()
        assertHistoryOnly(clip.deliverB(clip.history.drop(1)))
        assertTrue(reader.reads.isEmpty())
    }
    @Test fun `removing the source message invalidates both evicted and pending receipts`() = runBlocking {
        val clip = evictedClip()
        val removed = clip.history.drop(1)
        clip.video.beforeWindow(removed)
        val tools = clip.video.prepare(removed).last().getTools()
        assertEquals(2,tools.size)
        tools.forEach { assertHistoryOnly(it.output) }
        assertFalse(clip.video.awaitingDelivery())
        assertTrue(reader.reads.isEmpty())
    }
    @Test fun `new generation cannot restore evicted or delivered clips from persisted receipts`() = runBlocking {
        val clip = evictedClip()
        clip.deliverB()
        reader.reads.clear()
        val history = clip.history + UIMessage.user("another question")
        val fresh = session(*history.toTypedArray())
        fresh.beforeWindow(history)
        val tools = fresh.prepare(history).flatMap { it.getTools() }
        assertEquals(2,tools.size)
        tools.forEach { assertHistoryOnly(it.output) }
        assertTrue(reader.reads.isEmpty())
    }
    private class Wire(val events: List<String>) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JsonObject>()
        val headers = CopyOnWriteArrayList<String?>()
        private val http = OkHttpClient.Builder().dns { error("offline only") }.addInterceptor { chain ->
            val request = chain.request()
            check(request.url.encodedPath.endsWith("/responses"))
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            headers += request.header("session-id")
            requests += Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val body = events[requests.lastIndex] +
                """data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":4096,"output_tokens":10,"input_tokens_details":{"cached_tokens":1024}}}}""" + "\n\n"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .header("Content-Type", "text/event-stream").body(body.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        private val store = object : CodexAccountPersistence {
            private var state = CodexAccountState(accounts = listOf(CodexAccount(
                id = "demo", name = "demo", chatgptAccountId = "demo", accessToken = "example",
                refreshToken = "example", expiresAt = Long.MAX_VALUE, tokenStatus = CodexTokenStatus.AVAILABLE,
            )))
            override fun read() = state
            override fun write(state: CodexAccountState) { this.state = state }
        }
        private val scope = AppScope().apply {
            val delegate = AppScope::class.java.declaredFields.single { CoroutineScope::class.java.isAssignableFrom(it.type) }
            delegate.isAccessible = true
            (delegate.get(this) as CoroutineScope).cancel()
            delegate.set(this, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        }
        private val manager = run {
            // Like CodexAgentGenerationTest, avoid initializing unrelated Android providers.
            val u = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val repo = CodexAccountRepository(store, http, Json).apply { cacheRoute.setEnabled(true) }
            (u.allocateInstance(ProviderManager::class.java) as ProviderManager).apply {
                ProviderManager::class.java.getDeclaredField("providers").apply { isAccessible = true }
                    .set(this, mutableMapOf<String, Provider<*>>())
                registerProvider("codex", CodexProvider(http, repo, Json, scope))
            }
        }
        val loop = GenerationLoop(ContextWrapper(null), manager, Json)
        val keys get() = requests.map { it.getValue("prompt_cache_key").jsonPrimitive.content }
        fun input(i: Int) = requests[i].getValue("input").jsonArray
        override fun close() { scope.cancel(); http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown() }
    }

    @Test fun `generation only advertises the reader while a video is in the request window`() = runBlocking {
        val last=UIMessage.user("new topic");val done="""data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"demo"}"""+"\n\n"
        for (mode in listOf(0,1)) {
            val history=if(mode==0) listOf(first,UIMessage.user("summary").copy(isContextCheckpoint=true),last) else listOf(first,last)
            val video=session(*history.toTypedArray())
            Wire(listOf(done)).use { wire ->
                wire.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                    model=model,assistant=Assistant(contextMessageLimit=mode),messages=history,
                    inputTransformers=listOf(video),tools=listOf(video.tool)).toList()
                assertEquals(1,wire.requests.size);assertFalse(wire.requests.single().toString().contains("read_codex_video"))
            }
        }
    }
    @Test fun `full generation sends requested clip before any automatic compression checkpoint`() = runBlocking {
        val history=listOf(first);val video=session(first)
        val arg=JsonPrimitive(args(videoId(first,0)).toString())
        val tool=listOf("added", "done").joinToString("") { phase ->
            """data: {"type":"response.output_item.$phase","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read_codex_video","arguments":$arg}}""" + "\n\n"
        }
        val done="""data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"answer"}"""+"\n\n"
        Wire(listOf(tool,done)).use { wire ->
            var checks=0
            val output=wire.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                model=model,assistant=Assistant(),messages=history,inputTransformers=listOf(video),tools=listOf(video.tool),
                pauseAfterTools={ checks++; !video.awaitingDelivery() }).toList().filterIsInstance<GenerationChunk.Messages>()
            assertEquals(1,checks);assertEquals(2,wire.requests.size);assertFalse(video.awaitingDelivery())
            val segment=wire.input(1).last().jsonObject.getValue("output").jsonArray
            assertTrue(segment.any { it.jsonObject["type"]==JsonPrimitive("input_audio") });assertTrue(segment.any {it.jsonObject["type"]==JsonPrimitive("input_image")})
            assertFalse(output.any { it.messages.toString().contains("base64,") })
        }
    }
    @Test fun `bounded import stops on cancellation and unknown oversized sources`() {
        val a=java.io.ByteArrayOutputStream()
        val overflow=runCatching { copyPickedVideo(ByteArray(21).inputStream(),a,20L){true} }
        assertTrue(overflow.isFailure);assertTrue(a.size()<=20)
        val b=java.io.ByteArrayOutputStream();val stopped=copyPickedVideo(ByteArray(95000).inputStream(),b,96000L){false}
        assertFalse(stopped);assertEquals(0,b.size());val bytes=byteArrayOf(1,2,3)
        assertTrue(copyPickedVideo(bytes.inputStream(),b,3L){true});assertArrayEquals(bytes,b.toByteArray())
    }
    @Test fun `audio coverage reflects short samples and gaps instead of the requested end`() {
        val s=VideoSound(1000,3000);assertNull(s.coverage())
        s.append(ByteBuffer.allocate(48000),1_250_000,24000,1,false)
        assertEquals(1250L to 2250L,s.coverage())
    }
    @Test fun `API26 frame only fallback avoids an unsafe full size allocation`() {
        assertFalse(canDecodeVideoFrame(26,16000,12000,128L shl 20));assertTrue(canDecodeVideoFrame(27,16000,12000,128L shl 20))
        assertTrue(canDecodeVideoFrame(26,1920,1080,128L shl 20))
    }
    @Test fun `short message windows deliver one authorized range without restoring earlier history`() = runBlocking {
        for (limit in listOf(1,3)) {
            val history=if (limit==1) listOf(first) else listOf(first,
                UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Text("OLD_PRIVATE_CONTENT"))),UIMessage.user("look again"))
            val video=session(*history.toTypedArray());val arg=JsonPrimitive(args(videoId(first,0)).toString())
            val tool=listOf("added", "done").joinToString("") { phase ->
                """data: {"type":"response.output_item.$phase","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read_codex_video","arguments":$arg}}""" + "\n\n"
            }
            val done="""data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"answer"}"""+"\n\n"
            Wire(listOf(tool,done)).use { wire ->
                wire.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                    model=model,assistant=Assistant(contextMessageLimit=limit),messages=history,inputTransformers=listOf(video),tools=listOf(video.tool)).toList()
                assertEquals(2,wire.requests.size)
                val reply=wire.input(1);val media=reply.last().jsonObject.getValue("output")
                assertTrue("limit=$limit missing audio",media.toString().contains("input_audio"));assertTrue(media.toString().contains("input_image"))
                assertFalse(reply.toString().contains("file:///"));assertFalse(reply.toString().contains("95500ms；"))
                assertFalse(wire.requests[1].containsKey("tools"));assertFalse(video.awaitingDelivery())
            }
        }
    }
    @Test fun `untagged Google video cannot be claimed by the Codex queue`() {
        assertFalse(codexVideoDestinationMatches(listOf(raw),model,provider))
        assertTrue(codexVideoDestinationMatches(listOf(raw),model,ProviderSetting.Google()))
        assertFalse(codexVideoDestinationMatches(first.parts,model,ProviderSetting.Google()))
        assertFalse(codexVideoDestinationMatches(first.parts,model,ProviderSetting.Codex()))
        assertTrue(codexVideoDestinationMatches(first.parts,model,provider))
    }
    @Test fun `retry keeps selection order across batches while old drafts stay first`() {
        val early=CodexVideoPick(provider.id.toString());val late=CodexVideoPick(provider.id.toString());val old=UIMessagePart.Text("compare")
        val list=late.insert(listOf(old),"b");val fixed=early.retry().insert(list,"a")
        assertEquals(old,fixed.first());assertEquals(listOf("a","b"),fixed.filterIsInstance<UIMessagePart.Video>().map {it.url})
    }
    @Test fun `missing audio samples between real blocks are not described as speech or silence`() {
        val s=VideoSound(0,3000);s.append(ByteBuffer.allocate(48000),0,24000,1,false);s.append(ByteBuffer.allocate(48000),2000000,24000,1,false)
        assertEquals(0L to 3000L,s.coverage());assertEquals(listOf(1000L to 2000L),s.gaps())
    }
    @Test fun `restored editing attachments and restored draft precede a new clip`() {
        val restored=raw.copy(url="original",metadata=buildJsonObject {put("codexVideoOwner",provider.id.toString());put("codexPickOrder",999999L)})
        val added=raw.copy(url="draft",metadata=buildJsonObject {put("codexVideoOwner",provider.id.toString())})
        val current=CodexVideoPick(provider.id.toString()).insert(listOf(restored,added),"new")
        assertEquals(listOf("original","draft","new"),current.filterIsInstance<UIMessagePart.Video>().map {it.url})
    }
    @Test fun `suggestions outside editing do not cancel a pending or failed video`() {
        for (status in me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus.entries) {
            val input=me.rerere.rikkahub.ui.hooks.ChatInputState()
            input.updatePending("file",me.rerere.rikkahub.ui.hooks.AttachmentPending("clip",status,copyRequest=CodexVideoPick(provider.id.toString())))
            input.exitEditing();assertTrue(input.hasPendingCodexVideo());input.editingMessage=first.id
            input.exitEditing();assertFalse(input.hasPendingCodexVideo())
        }
    }
    @Test fun `ordinary discussion attachments are not gated by the normal Codex chat route`() {
        assertTrue(videoDestinationAllowed(listOf(raw),model,provider,true))
        assertFalse(videoDestinationAllowed(first.parts,model,provider,true))
        assertFalse(videoDestinationAllowed(listOf(raw),model,provider,false))
        assertTrue(videoDestinationAllowed(first.parts,model,provider,false))
    }
    @Test fun `detailed video tool reaches the requested crop and the actual provider output without exposing the source`() = runBlocking {
        val video = session(first)
        val detail = buildJsonObject {
            args(videoId(first,0),start=0.5,end=1.75,frames=2).forEach { (k,v) -> put(k,v) }
            put("detail","high")
            putJsonArray("crop") { add(0.5); add(0); add(1); add(0.5) }
            put("merge_similar",false)
        }
        val encoded = JsonPrimitive(detail.toString())
        val call = listOf("added","done").joinToString("") { phase ->
            """data: {"type":"response.output_item.$phase","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"c_detail","name":"read_codex_video","arguments":$encoded}}""" + "\n\n"
        }
        val done = """data: {"type":"response.output_text.delta","item_id":"m","output_index":0,"delta":"ok"}""" + "\n\n"
        Wire(listOf(call,done)).use { wire ->
            val changes = wire.loop.generateText(settings=Settings(providers=listOf(provider.copy(models=listOf(model),enabled=true))),
                model=model,assistant=Assistant(),messages=listOf(first),inputTransformers=listOf(video),tools=listOf(video.tool))
                .toList().filterIsInstance<GenerationChunk.Messages>()
            assertEquals(2,wire.requests.size)
            val tool=wire.requests.first().getValue("tools").jsonArray.single { it.jsonObject["name"]==JsonPrimitive("read_codex_video") }.jsonObject
            val schema=tool.getValue("parameters").jsonObject
            assertEquals(JsonPrimitive(false),tool["strict"])
            assertTrue(schema.getValue("properties").jsonObject.keys.containsAll(listOf("crop","merge_similar","detail")))
            assertFalse(schema.getValue("required").jsonArray.contains(JsonPrimitive("crop")))
            val selected=reader.reads.last().second
            assertEquals(1920,selected.edge);assertEquals(VideoRegion(.5,0.0,1.0,.5),selected.view.crop)
            assertEquals(500L,selected.start);assertEquals(1750L,selected.audioEnd)
            val output=wire.input(1).last().jsonObject
            assertEquals(JsonPrimitive("c_detail"),output["call_id"])
            val media=output.getValue("output").jsonArray
            assertEquals(2,media.count { it.jsonObject["type"]==JsonPrimitive("input_image") })
            assertEquals(1,media.count { it.jsonObject["type"]==JsonPrimitive("input_audio") })
            assertFalse(wire.requests.toString().contains("file:///"));assertFalse(changes.any { it.messages.toString().contains("base64,") })
        }
    }
}
