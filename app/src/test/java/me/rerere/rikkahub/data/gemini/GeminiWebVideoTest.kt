package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.async
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.codex.*
import me.rerere.rikkahub.data.files.packChatDraft
import me.rerere.rikkahub.data.files.unpackChatDraft
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.acp.acpMedia
import org.junit.Assert.*
import org.junit.Test

internal fun testContentId(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun testWebRoute(p: ProviderSetting.GeminiWeb): String {
    val session = p.cookie.substringAfter("__Secure-1PSID=").substringBefore(';')
    val value = "gemini-video:${p.id}:$session"
    return "web:" + java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

class GeminiWebVideoTest {
    private val web = ProviderSetting.GeminiWeb(cookie = "__Secure-1PSID=synthetic-test; foo=test")
    private val route = testWebRoute(web)
    private val part = UIMessagePart.Video("file:///local/clip.mp4", buildJsonObject { put("geminiWebVideoOwner", JsonPrimitive(route)); put("webVideoDigest", JsonPrimitive("a".repeat(64))) })
    private val pieces = listOf(part)

    @Test
    fun `picker keeps web route separate from local codex clips on retry`() {
        val pick = WebAttachmentPick(route, true, WebPickOrder(), 1L).retry()
        val received = pick.insert(emptyList(), pick.clip(part.url, "a".repeat(64))).single()
        assertEquals(JsonPrimitive(route), received.metadata?.get("geminiWebVideoOwner"))
        assertNull(received.metadata?.get("codexVideoOwner"))
    }

    @Test
    fun `draft round trip does not lose web ownership or persist credentials`() {
        val packed = packChatDraft(ChatDraft(text = "test", parts = pieces))
        assertFalse(packed.contains("synthetic-test")); assertTrue(packed.contains("geminiWebVideoOwner"))
        assertEquals(pieces, unpackChatDraft(packed) { null }.parts)
    }

    @Test
    fun `switching account in the same provider cannot redirect a queued file`() {
        assertTrue(codexVideoDestinationMatches(pieces, null, web))
        assertFalse(codexVideoDestinationMatches(pieces, null, web.copy(cookie = "__Secure-1PSID=second")))
    }

    @Test
    fun `switching actual route cannot forward web file to API or oauth`() {
        assertFalse(codexVideoDestinationMatches(pieces, null, ProviderSetting.Google()))
        assertFalse(codexVideoDestinationMatches(pieces, null, ProviderSetting.GeminiOAuth()))
        assertFalse(codexVideoDestinationMatches(pieces, null, null))
    }

    @Test
    fun `nonweb attachment cannot be adopted by a web model after a switch`() {
        assertFalse(codexVideoDestinationMatches(listOf(part.copy(metadata = null)), null, web))
    }

    @Test
    fun `discussion does not consume privately routed files`() {
        assertFalse(videoDestinationAllowed(pieces, null, web, true))
        assertTrue(videoDestinationAllowed(pieces, null, web, false))
    }

    @Test
    fun `ACP does not read or encode a historical web clip`() {
        val dir = mediaFiles.newFolder("acp-web")
        val file = dir.resolve("private.mp4").apply { writeText("not for this channel") }
        val ret = acpMedia(part.copy(url = file.toURI().toString()), listOf(dir))
        assertTrue(ret == null || (!ret.toString().contains("blob") && ret.toString().contains("视频")))
    }

    @Test
    fun `cookie order and timestamp rotation do not lose a valid route`() {
        assertEquals(route, webVideoRoute(web.copy(cookie = "other=new; __Secure-1PSID=synthetic-test; __Secure-1PSIDTS=new")))
        assertNotEquals(route, webVideoRoute(web.copy(id = kotlin.uuid.Uuid.random())))
        assertNull(webVideoRoute(ProviderSetting.Google()))
    }

    @Test
    fun `file selection sends extension fallback as media not binary prompt text`() {
        assertTrue(webVideoFile(null, "Demo.MP4")); assertTrue(webVideoFile("application/octet-stream", "a.WEBM"))
        assertTrue(webVideoFile("video/mp4", "unknown")); assertFalse(webVideoFile("image/png", "photo.mp4"))
        assertFalse(webVideoFile(null, "code.ts")); assertFalse(webVideoFile("text/plain", "lesson.mov")); assertFalse(webVideoFile(null, "video.mp4.md"))
    }

    @get:org.junit.Rule val mediaFiles = org.junit.rules.TemporaryFolder()
    private val root by lazy { mediaFiles.newFolder("upload") }
    private fun clip(name: String = "clip.bin", header: String = "....ftypisom"): UIMessagePart.Video {
        val file = root.resolve(name);file.writeBytes(header.toByteArray(Charsets.ISO_8859_1) + ByteArray(256))
        return WebAttachmentPick(route, true, WebPickOrder(), 1L).clip(file.toURI().toString(), testContentId(file.readBytes()))
    }

    @Test
    fun `upload once until expiry then renew without reading another account`() = kotlinx.coroutines.runBlocking {
        var ms = 0L; val uploads = GeminiVideoUploads { ms }; val video = clip(); var n = 0
        suspend fun next() = uploads.attach(video, route, listOf(root), 1, "fixture") { "/contrib_service/ttl_1d/${++n}" }.receipt.reference
        assertTrue(next().endsWith("/1")); ms = 60_000; assertTrue(next().endsWith("/1"))
        ms = 86_400_000; assertTrue(next().endsWith("/2")); assertEquals(2, n)
    }

    @Test
    fun `concurrent duplicate calls share one accepted upload`() = kotlinx.coroutines.runBlocking {
        val uploads = GeminiVideoUploads(); val video = clip(); var n = 0
        val tasks = List(6) { async {
            uploads.attach(video, route, listOf(root), 1, "fixture") { kotlinx.coroutines.delay(15); "/clip/${++n}" }
        } }
        for (task in tasks) assertEquals("/clip/1", task.await().receipt.reference)
        assertEquals(1, n)
    }

    @Test
    fun `stopping upload preserves cancellation and no partial receipt`() = kotlinx.coroutines.runBlocking {
        val uploads = GeminiVideoUploads(); val video = clip(); val stop = kotlinx.coroutines.CancellationException("stop")
        val err = runCatching { uploads.attach(video, route, listOf(root), 1, "fixture") { throw stop } }.exceptionOrNull()
        assertSame(stop, err)
        val next = uploads.attach(video, route, listOf(root), 1, "fixture") { "/clip/2" }
        assertEquals("/clip/2", next.receipt.reference)
    }

    @Test
    fun `late error for an old clip cannot invalidate a newer upload`() = kotlinx.coroutines.runBlocking {
        val uploads = GeminiVideoUploads(); val video = clip(); var n = 0
        suspend fun next() = uploads.attach(video, route, listOf(root), 1, "fixture") { "/clip/${++n}" }.receipt
        val old = next(); uploads.invalidate(listOf(old)); val fresh = next(); uploads.invalidate(listOf(old))
        assertSame(fresh, next()); assertEquals(2, n)
    }

    @Test
    fun `actual containers set multipart MIME without depending on names`() = kotlinx.coroutines.runBlocking {
        val uploads = GeminiVideoUploads()
        for ((prefix, expected) in listOf("....ftypqt  " to "video/quicktime", "....ftyp3gp6" to "video/3gpp",
            "\u001aE\u00df\u00a3webm" to "video/webm", "\u001aE\u00df\u00a3matroska" to "video/x-matroska", "RIFF....AVI " to "video/x-msvideo")) {
            val part = clip(expected.substringAfter('/'),prefix)
            val uploaded = uploads.attach(part, route, listOf(root), 1, "fixture") { req ->
                val body = (req.body as okhttp3.MultipartBody).parts.single().body
                assertEquals(expected, body.contentType().toString()); "/ok"
            }
            assertTrue(uploaded.name.startsWith("video-"))
        }
    }

    @Test
    fun `invalid upload receipt reports video and never echoes error page`() {
        val req = okhttp3.Request.Builder().url("https://example.invalid").build()
        val res = okhttp3.Response.Builder().request(req).code(200).message("ok").protocol(okhttp3.Protocol.HTTP_1_1)
            .body("<html>response-redacted</html>".toResponseBody()).build()
        val message = runCatching { res.use { parseGeminiVideoRef(it) } }.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("视频")); assertFalse(message.contains("response-redacted"))
    }

    @Test
    fun `large streams do not require materializing the entire video to prepare a request`() = kotlinx.coroutines.runBlocking {
        val video = clip(); val uploads = GeminiVideoUploads()
        val bytes = 520L * 1024 * 1024
        java.io.RandomAccessFile(java.io.File(java.net.URI(video.url)), "rw").use { it.setLength(bytes) }
        val full = WebAttachmentPick(route, true, WebPickOrder(), 1L).clip(video.url, "7be1e60d6dcad9ff2e78f71bd3ead0fbf5ca6791cd3397c9db2b4887d4ee9669")
        val item = uploads.attach(full,route,listOf(root),1,"fixture") { request ->
            assertEquals(bytes, (request.body as okhttp3.MultipartBody).parts.single().body.contentLength())
            "/file"
        }
        assertEquals("/file",item.receipt.reference)
    }

    @Test
    fun `ordinary web selection only never a group or another transport`() {
        assertEquals(route, webPickRoute(web, true)); assertNull(webPickRoute(web, false))
        assertNull(webPickRoute(ProviderSetting.GeminiOAuth(), true))
    }

    @Test
    fun `order survives reverse completion and retry among photos and video`() {
        val batch = WebPickOrder()
        val start = UIMessagePart.Text("start"); val image = UIMessagePart.Image("file:///p.jpg")
        val v1 = WebAttachmentPick(route, false, batch, batch.reserve(listOf(start)))
        val photo = WebAttachmentPick(route, false, batch, batch.reserve(listOf(start)))
        val v2 = WebAttachmentPick(route, false, batch, batch.reserve(listOf(start)))
        val second = part.copy(url = "file:///other.mp4")
        val late = v2.insert(listOf(start), second)
        val mixed = photo.insert(late, image)
        assertEquals(listOf(start, part, image, second), v1.retry().insert(mixed, part))
    }

    @Test
    fun `failed web pick cannot be mistaken for a ready video during an edit`() {
        val state = me.rerere.rikkahub.ui.hooks.ChatInputState()
        state.editingMessage = kotlin.uuid.Uuid.random()
        val pick = WebAttachmentPick(route, true, WebPickOrder(), 1L)
        state.updatePending("clip", me.rerere.rikkahub.ui.hooks.AttachmentPending("clip", me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus.FAILED, copyRequest = pick))
        assertTrue(state.hasPendingRoutedVideo()); state.exitEditing(); assertFalse(state.hasPendingRoutedVideo())
    }

    @Test
    fun `primary web attachment grants never enter auxiliary calls or other providers`() {
        val list = listOf(me.rerere.ai.ui.UIMessage.user("plain").copy(parts = pieces))
        assertSame(list, webChatInput(list, web, false)); assertSame(list, webChatInput(list, ProviderSetting.Google(), true))
        val primary = webChatInput(list, web, true); assertTrue(primary is WebChatInput); assertEquals(list, primary)
        assertFalse(primary.toList() is WebChatInput)
    }

    @Test
    fun `replaced bytes never reach the network even after upload body preparation`() = kotlinx.coroutines.runBlocking {
        val item = clip(); val file = java.io.File(java.net.URI(item.url))
        val uploads = GeminiVideoUploads(); val output = okio.Buffer()
        val failure = runCatching {
            uploads.attach(item, route, listOf(root), 1, "fixture") { request ->
                file.writeBytes(file.readBytes().apply { this[32] = 7 })
                (request.body as okhttp3.MultipartBody).parts.single().body.writeTo(output)
                "/unexpected"
            }
        }.exceptionOrNull()
        assertTrue(failure != null); assertEquals(0L, output.size)
    }

    @Test
    fun `numerous web selections and ordinary photos keep original order across batches`() {
        val state = me.rerere.rikkahub.ui.hooks.ChatInputState()
        val photo = UIMessagePart.Image("file:///a.png")
        val other = part.copy(url = "file:///later.mp4")
        val old = UIMessagePart.Text("old")
        state.messageContent = listOf(old)
        val order = state.webPickOrder
        val a = WebAttachmentPick(route, true, order, order.reserve(state.messageContent))
        val photoOrder = order.reserve(state.messageContent)
        val b = WebAttachmentPick(route, true, order, order.reserve(state.messageContent))
        state.messageContent = b.insert(state.messageContent, other)
        state.messageContent = order.insert(state.messageContent, photo, photoOrder)
        assertEquals(listOf(old,part,photo,other),a.retry().insert(state.messageContent,part))
    }

    @Test
    fun `file browser result must match its initial chat login and edit target`() {
        val initial = WebPickerTarget(route,"a", null)
        assertTrue(initial.matches(initial.copy()))
        assertFalse(initial.matches(initial.copy(chat="other")))
        assertFalse(initial.matches(initial.copy(owner=null)))
        assertFalse(initial.matches(initial.copy(owner="second")))
        assertFalse(initial.matches(initial.copy(edit="edited")))
        assertFalse(initial.copy(owner=null).matches(initial))
    }

    @Test
    fun `another explicit expiry after successful followup allows a new refresh`() = kotlinx.coroutines.runBlocking {
        val cache = GeminiVideoUploads(); var calls = 0;val video = clip()
        suspend fun next() = cache.attach(video,route,listOf(root),1,"fixture") { "/clip/${++calls}" }.receipt
        val first = next(); cache.invalidate(listOf(first)); val second = next()
        assertEquals(2, calls); cache.invalidate(listOf(second)); assertSame(second,next())
        cache.accepted(listOf(second)); cache.invalidate(listOf(second)); val third = next()
        assertEquals(3, calls); assertNotSame(second,third)
    }

    @Test
    fun `transient upload failure does not disable configured retries`() = kotlinx.coroutines.runBlocking {
        val turn = WebVideoTurn()
        assertTrue(runCatching { turn.upload { throw java.io.IOException("temporary") } }.isFailure)
        assertEquals("/clip/retry",turn.upload { "/clip/retry" })
    }

    @Test
    fun `assistant and model account headers follow final send priority at selection`() {
        val login = me.rerere.ai.provider.CustomHeader("X-Goog-AuthUser", "1")
        val original = me.rerere.ai.provider.CustomHeader("X-Goog-AuthUser", "0")
        val other = me.rerere.ai.provider.CustomHeader("cookie", "__Secure-1PSID=other")
        assertNotEquals(route, webPickRoute(web, true, listOf(original, login)))
        assertNotEquals(route, webPickRoute(web, true, listOf(other)))
        assertEquals(route, webPickRoute(web.copy(customHeaders=listOf(login)), true, listOf(original)))
        assertEquals(route, webPickRoute(web, true, listOf(login,original)))
    }

    @Test
    fun `a retried earlier gallery choice remains before the later video`() {
        val state = me.rerere.rikkahub.ui.hooks.ChatInputState()
        val queue = state.webPickOrder
        val old = WebPhotoOrder(queue.reserve(state.messageContent))
        state.updatePending("selected", me.rerere.rikkahub.ui.hooks.AttachmentPending("photo", me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus.FAILED, copyRequest = old))
        state.messageContent = queue.insert(state.messageContent, part, queue.reserve(state.messageContent))
        val retry = state.pendingAttachments.getValue("selected").copyRequest as WebPhotoOrder
        state.removePending("selected")
        val a = UIMessagePart.Image("file:///photo.png")
        assertEquals(listOf(a,part),queue.insert(state.messageContent,a,retry.order))
    }

    @Test
    fun `leaving edit keeps regular file picks pending like the original file picker`() {
        val state = me.rerere.rikkahub.ui.hooks.ChatInputState()
        state.editingMessage = kotlin.uuid.Uuid.random()
        val original = WebAttachmentPick(route, false, state.webPickOrder, 1L)
        val pending = me.rerere.rikkahub.ui.hooks.AttachmentPending("text.txt", me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus.PROCESSING, copyRequest = original)
        state.updatePending("text", pending); state.exitEditing()
        assertSame(pending, state.pendingAttachments["text"])
    }

    @Test
    fun `file browser still checking type when edit exits cannot attach a late movie`() {
        val edit = kotlin.uuid.Uuid.random(); val pick = WebAttachmentPick(route, false, WebPickOrder(), 1L)
        assertTrue(pick.targetsComposer(edit,null)); pick.resolveVideo("video/mp4", "movie")
        assertFalse(pick.targetsComposer(edit,null)); assertTrue(pick.targetsComposer(edit,edit))
        assertFalse(pick.targetsComposer(edit,kotlin.uuid.Uuid.random()))
    }

    @Test
    fun `ordinary file may finish after exiting an edit but not in another edit`() {
        val edit = kotlin.uuid.Uuid.random(); val pick = WebAttachmentPick(route, false, WebPickOrder(), 1L)
        pick.resolveVideo("text/plain", "notes.txt")
        assertTrue(pick.targetsComposer(edit,null)); assertFalse(pick.targetsComposer(edit,kotlin.uuid.Uuid.random()))
    }
}
