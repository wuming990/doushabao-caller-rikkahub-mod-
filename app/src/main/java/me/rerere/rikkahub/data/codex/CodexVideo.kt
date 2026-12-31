package me.rerere.rikkahub.data.codex

import java.io.File
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.supportsCodexVideoModel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext

// v1067: only attachments explicitly sent to this Codex provider are eligible for later replay.
private const val VIDEO_OWNER = "codexVideoOwner"
private const val READ = "read_codex_video"
private const val CLIP_MS = 24_000L
internal const val CODEX_VIDEO_BYTES = 512L * 1024 * 1024

internal fun canUseCodexVideo(provider: ProviderSetting?, model: Model?): Boolean =
    provider is ProviderSetting.Codex && model != null && supportsCodexVideoModel(model.modelId)

internal fun tagCodexVideos(parts: List<UIMessagePart>, model: Model?, provider: ProviderSetting?): List<UIMessagePart> {
    if (parts.none { it is UIMessagePart.Video }) return parts
    val owner = provider?.id?.toString()?.takeIf { canUseCodexVideo(provider, model) }
    return parts.map { part ->
        if (part !is UIMessagePart.Video) part
        else if (part.metadata?.containsKey(VIDEO_OWNER) == true ||
            part.metadata?.containsKey(me.rerere.rikkahub.data.gemini.GEMINI_VIDEO_OWNER) == true) part
        else if (owner != null) part.copy(metadata = JsonObject(part.metadata.orEmpty() + (VIDEO_OWNER to JsonPrimitive(owner))))
        else part
    }
}

// A text-only edit does not transfer an earlier provider's attachment to another one.
internal fun tagCodexEdit(original: UIMessage?, parts: List<UIMessagePart>, model: Model?, provider: ProviderSetting?): List<UIMessagePart> {
    if (original == null || original.role != MessageRole.USER || original.isContextCheckpoint ||
        original.fromGroupChat || original.fromRoundTable || original.isSynthetic) return parts
    val existing = original.parts.filterIsInstance<UIMessagePart.Video>().associateBy { it.url }
    val tagged = tagCodexVideos(parts, model, provider)
    return tagged.map { if (it is UIMessagePart.Video) existing[it.url] ?: it else it }
}

internal fun videoFile(upload: File, url: String): File {
    val file = File(URI(url))
    require(file.parentFile == upload && file.canonicalFile.parentFile == upload.canonicalFile)
    return file
}

internal data class VideoInfo(val duration: Long, val sound: Boolean) {
    init { require(duration in 1..(Long.MAX_VALUE / 1_000_000)) }
}
internal data class VideoSlice(
    val start: Long, val audioEnd: Long, val frames: List<Long>, val edge: Int,
    val view: VideoView = VideoView(),
)
internal interface VideoReader {
    fun describe(url: String): VideoInfo
    suspend fun read(url: String, slice: VideoSlice): List<UIMessagePart>
}
internal fun videoId(message: UIMessage, index: Int) = "v${message.id.toString().takeLast(12)}_$index"
internal fun videoAudio(bytes: ByteArray) = UIMessagePart.Audio(
    "data:audio/wav;base64," + Base64.getEncoder().encodeToString(bytes),
    buildJsonObject { put("codexVideoClip", true) },
)

private fun List<UIMessagePart>.hasSoundGap() = any { it is UIMessagePart.Text && it.text == "此段无音频样本" }

private fun frames(start: Long, end: Long, count: Int): List<Long> {
    val tail = end - minOf(60L, maxOf(1L, (end - start) / 10))
    return List(count) { i -> if (count == 1) start else start + (tail - start) * i / (count - 1) }.distinct()
}

// One instance per chat generation. The database receives only a receipt, never JPEGs or WAVs.
internal class CodexVideoSession private constructor(
    private val owner: String,
    private val reader: VideoReader,
    private val toolsEnabled: Boolean,
) : InputMessageTransformer {
    companion object {
        fun create(model: Model, provider: ProviderSetting?, messages: List<UIMessage>, reader: VideoReader): CodexVideoSession? {
            if (!canUseCodexVideo(provider, model)) return null
            val id = requireNotNull(provider).id.toString()
            if (messages.none { m -> m.isVideoUser() && m.parts.any { it.ownedBy(id) } }) return null
            return CodexVideoSession(id, reader, ModelAbility.TOOL in model.abilities)
        }
        private fun UIMessage.isVideoUser() = role == MessageRole.USER && !isSynthetic && !fromGroupChat &&
            !fromRoundTable && !isContextCheckpoint && !isNoticeOnly
        private fun UIMessagePart.ownedBy(id: String) = this is UIMessagePart.Video && metadata?.get(VIDEO_OWNER) == JsonPrimitive(id)
    }

    private data class Source(val url: String, val info: VideoInfo)
    // v1096: keep a session-local recipe, not a second copy of every clip. A replay must
    // match both the selected source in the current window and the original media bytes.
    private class Read(val id: String, val source: Source, val slice: VideoSlice, original: List<UIMessagePart>) {
        var media: List<UIMessagePart>? = original
        var delivered = false
        val encodedSize = original.sumOf {
            when (it) {
                is UIMessagePart.Audio -> it.url.length.toLong()
                is UIMessagePart.Image -> it.url.length.toLong()
                else -> 0L
            }
        }
        val digest = mediaDigest(original)
        private fun mediaDigest(items: List<UIMessagePart>): ByteArray {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            fun feed(value: String) {
                hash.update("${value.length}:".encodeToByteArray())
                var offset = 0
                while (offset < value.length) {
                    val end = minOf(value.length, offset + 32768)
                    hash.update(value.substring(offset, end).encodeToByteArray())
                    offset = end
                }
            }
            for (part in items) {
                when (part) {
                    is UIMessagePart.Text -> { feed("text"); feed(part.text) }
                    is UIMessagePart.Audio -> { feed("audio"); feed(part.url) }
                    is UIMessagePart.Image -> { feed("image"); feed(part.url) }
                    else -> error("Unsupported video part")
                }
                feed(part.metadata?.toString().orEmpty())
            }
            return hash.digest()
        }
        suspend fun restore(reader: VideoReader): List<UIMessagePart>? = try {
            if (reader.describe(source.url) != source.info) null else
                reader.read(source.url, slice).takeIf { digest.contentEquals(mediaDigest(it)) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
    }
    private var active = emptyMap<String,Source>()
    private val descriptions = mutableMapOf<String, VideoInfo>()
    private val previews = mutableMapOf<Pair<String,VideoSlice>, List<UIMessagePart>>()
    private val results = linkedMapOf<String, Read>()
    private var serial = 0L
    private val nonce = kotlin.uuid.Uuid.random().toString()

    // A sliding message count may evict the user message between a call and its reply. Only
    // unconsumed receipts from this generation are eligible, and never across a checkpoint.
    private var pendingWindow = emptySet<String>()
    fun beforeWindow(history: List<UIMessage>) {
        pendingWindow = emptySet()
        if (!awaitingDelivery()) return
        val after = history.drop(history.indexOfLast { it.isContextCheckpoint } + 1)
        pendingWindow = results.filterValues { read ->
            !read.delivered && after.any { m ->
                m.isVideoUser() && m.parts.filterIsInstance<UIMessagePart.Video>().filter { it.ownedBy(owner) }
                    .withIndex().any { (pos,v) -> videoId(m,pos) == read.id && read.source.url == v.url }
            }
        }.keys.toSet()
    }
    fun awaitingDelivery(): Boolean = results.values.any { !it.delivered }
    fun hasAvailableVideo(): Boolean = active.isNotEmpty()

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = prepare(messages)

    suspend fun prepare(messages: List<UIMessage>): List<UIMessage> = withContext(Dispatchers.IO) {
        val latest = messages.indexOfLast { it.isVideoUser() }
        // With tools disabled a label by itself cannot support follow-up questions.
        val preview = if (toolsEnabled) latest else messages.indexOfLast { m ->
            m.isVideoUser() && m.parts.any { it.ownedBy(owner) }
        }
        val count = messages.getOrNull(preview)?.parts?.count { it.ownedBy(owner) }?.coerceAtLeast(1) ?: 1
        val available = mutableMapOf<String,Source>()
        val visibleUrls = messages.getOrNull(preview)?.parts?.filterIsInstance<UIMessagePart.Video>()?.map { it.url }.orEmpty()
        previews.keys.removeAll { it.first !in visibleUrls }
        active = emptyMap()
        val prepared = messages.mapIndexed { index, m ->
            if (!m.isVideoUser() || m.parts.none { it.ownedBy(owner) }) return@mapIndexed m
            var ordinal = 0
            m.copy(parts = buildList {
                for (part in m.parts) {
                    if (part !is UIMessagePart.Video || !part.ownedBy(owner)) { add(part); continue }
                    currentCoroutineContext().ensureActive()
                    val id = videoId(m, ordinal++)
                    try {
                        val info = descriptions.getOrPut(part.url) { reader.describe(part.url) }
                        val source = Source(part.url, info)
                        val now = index == preview
                        val samples = minOf((info.duration / 1000 + 2).coerceAtMost(9).toInt(), maxOf(2, 12 / count))
                        val hasAudio = info.sound && now
                        val end = if (hasAudio) minOf(info.duration, CLIP_MS / count) else 0L
                        // v1069: overview only. Without the replay tool keep every available sample.
                        val slice = VideoSlice(0, end, frames(0, info.duration, samples),
                            when { count <= 2 -> 640; count <= 6 -> 384; else -> 256 },
                            VideoView(merge = toolsEnabled))
                        val media = if (now) previews.getOrPut(part.url to slice) { reader.read(part.url, slice) } else emptyList()
                        val received = media.count { it is UIMessagePart.Image }
                        val heard = media.any { it is UIMessagePart.Audio }
                        if (now) check(received > 0 && (!hasAudio || heard || media.hasSoundGap()))
                        available[id] = source
                        val sound = when {
                            !info.sound -> "无音轨"
                            !now -> "有音轨，本轮尚未读取"
                            !heard -> "起始片段无音频样本"
                            else -> "含声音，读取范围 0–${end}ms，以实际样本为准"
                        }
                        val view = if (now) "已取 $received 张画面${media.sampleNote(slice.frames.size)}，见下方时间点，未逐帧查看" else "历史视频，仅引用，未重发画面"
                        val more = if (toolsEnabled) "可用 $READ 按秒查看任意片段。" else "模型工具已关闭，不能另取片段。"
                        add(UIMessagePart.Text("[视频 $id，时长 ${info.duration}ms；$view；$sound。$more]",
                            buildJsonObject { put("codexVideoPreview", true) }))
                        addAll(media)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        if (index == latest) throw IllegalArgumentException("视频 ${ordinal} 的画面或声音读取失败，未发送。请检查原文件或换用常见 MP4（H.264/AAC）。")
                        add(UIMessagePart.Text("[视频 $id 本机文件不可用]"))
                    }
                }
            })
        }
        active = available.toMap()
        val attached = mutableSetOf<String>()
        // Reserve all resident and undelivered clips first. Only use spare heap for ephemeral
        // copies; leave headroom for the request JSON, encoding, frame decoder and other tasks.
        val vm = Runtime.getRuntime()
        val availableHeap = vm.maxMemory() - vm.totalMemory() + vm.freeMemory()
        var replaySpace = minOf(videoReadBudget() * 2, (availableHeap / 16 -
            results.values.sumOf { if (it.media != null) it.encodedSize else 0L }).coerceAtLeast(0L))
        val output = prepared.map { message ->
            if (message.role != MessageRole.ASSISTANT || message.parts.none { it is UIMessagePart.Tool && it.toolName == READ }) message
            else message.copy(parts = message.parts.map { part ->
                if (part !is UIMessagePart.Tool || part.toolName != READ) return@map part
                val text = part.output.singleOrNull() as? UIMessagePart.Text ?: return@map part
                val receipt = (text.metadata?.get("codexVideoRead") as? JsonPrimitive)?.content ?: return@map part
                val read = results[receipt]
                val id = ((part.inputAsJson() as? JsonObject)?.get("video_id") as? JsonPrimitive)?.content
                val justRequested = read != null && !read.delivered && receipt in pendingWindow && !active.containsKey(id)
                val media = if (read != null && read.id == id && (read.source == active[id] || justRequested) && attached.add(receipt)) {
                    read.delivered = true
                    read.media ?: if (read.encodedSize <= replaySpace) {
                        currentCoroutineContext().ensureActive()
                        read.restore(reader)?.also { replaySpace -= read.encodedSize }
                    } else null
                } else null
                if (media != null) part.copy(output = part.output + media)
                else part.copy(output = listOf(UIMessagePart.Text(text.text + "（仅历史记录，当前未附画面或声音；可按需重看）")))
            })
        }
        // A request window can shrink or move past a checkpoint. Stale results must not reappear.
        pendingWindow = emptySet()
        results.keys.retainAll(attached)
        output
    }

    val tool = Tool(
        name = READ,
        description = "Inspect a user-attached video by its video_id, in seconds. For longer videos the overview contains only opening sound and sampled images; read the relevant intervals before reporting details. Read up to 24 seconds per call, repeat for other times. Set frames=0 for sound alone, audio=false for images only. Use detail=high with crop for small text or numbers. For timing or brief changes leave merge_similar off; times are approximate. Merged samples do not establish what happened between them.",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("video_id", buildJsonObject { put("type", "string") })
            put("start_seconds", buildJsonObject { put("type", "number"); put("minimum", 0) })
            put("end_seconds", buildJsonObject { put("type", "number") })
            put("frames", buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 12) })
            put("audio", buildJsonObject { put("type", "boolean") })
            putJsonObject("detail") {
                put("type", "string")
                putJsonArray("enum") { VideoDetail.entries.forEach { add(it.code) } }
                put("description", "auto (default), low (overview), standard, high (fine detail, prefer fewer frames). No artificial upscaling.")
            }
            putJsonObject("crop") {
                put("type", "array"); put("minItems", 4); put("maxItems", 4)
                putJsonObject("items") { put("type", "number"); put("minimum", 0); put("maximum", 1) }
                put("description", "Optional [left,top,right,bottom] in 0..1 of the displayed full frame, origin top left. Example: [0.5,0,1,0.5] for top right. Omit for the full view.")
            }
            putJsonObject("merge_similar") {
                put("type", "boolean")
                put("description", "Merge near-identical consecutive samples and mark their times. Default false for replay. Useful for static scenes.")
            }
        }, required = listOf("video_id", "start_seconds", "end_seconds")) },
        execute = { request -> inspect(request) },
    )

    private suspend fun inspect(request: JsonElement): List<UIMessagePart> = withContext(Dispatchers.IO) {
        try {
            val fields = request.jsonObject
            val id = fields.getValue("video_id").jsonPrimitive.content
            val source = requireNotNull(active[id]); val info = source.info
            fun ms(name: String): Long {
                val seconds = fields.getValue(name).jsonPrimitive.double
                require(seconds.isFinite() && seconds >= 0)
                return kotlin.math.round(seconds * 1000.0).toLong()
            }
            val start = ms("start_seconds"); val end = minOf(info.duration,ms("end_seconds"),start.coerceAtMost(info.duration) + CLIP_MS)
            val n = fields["frames"]?.jsonPrimitive?.int ?: 6
            val sound = info.sound && (fields["audio"]?.jsonPrimitive?.boolean ?: true)
            require(start < end && n in 0..12 && (n > 0 || sound))
            val view = try {
                videoView(fields, n)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return@withContext listOf(UIMessagePart.Text(
                    "画面参数无效，未取图。crop 为 [左,上,右,下]，取值 0 到 1，左小于右、上小于下；detail 可选 auto/low/standard/high；merge_similar 为 true 或 false。"))
            }
            val slice = VideoSlice(start, if (sound) end else start, frames(start,end,n), view.edge(n), view)
            val media = try {
                reader.read(source.url, slice)
            } catch (_: VideoReadTooLarge) {
                return@withContext listOf(UIMessagePart.Text("${start}–${end}ms 高清片段过大，未发送。请减少画面数量、降低清晰度或分段读取。"))
            }
            val heard = media.any { it is UIMessagePart.Audio }
            check((!sound || heard || media.hasSoundGap()) && (n == 0 || media.any { it is UIMessagePart.Image }))
            if (n == 0 && !heard) return@withContext listOf(UIMessagePart.Text("视频 $id：${start}–${end}ms，此段无音频样本。"))
            val read = Read(id, source, slice, media)
            // v1067: never drop a pending tool response. Evict already shown clips by actual payload
            // size, not by count. For a big batch, tell the caller which range still needs reading.
            val budget = videoReadBudget()
            var needed = results.values.sumOf { if (it.media != null) it.encodedSize else 0L } + read.encodedSize
            val entries = results.values.iterator()
            while (needed > budget && entries.hasNext()) {
                val previous = entries.next()
                if (previous.delivered && previous.media != null) {
                    needed -= previous.encodedSize
                    previous.media = null
                }
            }
            if (needed > budget) return@withContext listOf(UIMessagePart.Text(
                "这批视频片段较大，${start}–${end}ms 还未发送。请下一轮单独读取，或减少这一段的画面数量或时长。"))
            val key = "$nonce:${++serial}"
            results[key] = read
            val received = media.count { it is UIMessagePart.Image }
            val scope = if (view.crop == null) "" else "局部"
            val detail = if (n > 0 && (scope.isNotEmpty() || view.detail != VideoDetail.AUTO)) "${scope}${view.detail.label}，" else ""
            val note = media.sampleNote(slice.frames.size)
            listOf(UIMessagePart.Text("视频 $id：${start}–${end}ms，$detail$received 张采样画面$note，${when { heard -> "含声音，以实际样本为准"; sound -> "此段无音频样本"; else -> "未取声音" }}。",
                buildJsonObject { put("codexVideoRead", key) }))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            listOf(UIMessagePart.Text("未取得视频片段。请确认视频编号在当前对话内，起止秒数有效，且所选视频有对应的画面或声音。"))
        }
    }
}
