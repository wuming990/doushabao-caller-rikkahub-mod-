package me.rerere.rikkahub.data.codex

import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.gemini.GEMINI_VIDEO_OWNER
import me.rerere.rikkahub.data.gemini.webVideoRoute

// v1067: carried in AttachmentPending.copyRequest. A retry uses the originally chosen route.
internal class CodexVideoPick(val owner: String, private val order: Long = sequence.incrementAndGet()) {
    private companion object {
        val sequence = java.util.concurrent.atomic.AtomicLong()
        val orderScope = kotlin.uuid.Uuid.random().toString() + ":"
    }
    fun retry() = CodexVideoPick(owner,order)
    fun insert(parts: List<UIMessagePart>, url: String): List<UIMessagePart> {
        // Drafts from an earlier process sort before new picks. The sequence never enters a model request.
        val index = parts.indexOfFirst { part ->
            val previous = part.metadata?.get("codexPickOrder") as? JsonPrimitive
            val stamp = previous?.content.orEmpty()
            part is UIMessagePart.Video && stamp.startsWith(orderScope) &&
                (stamp.removePrefix(orderScope).toLongOrNull() ?: Long.MIN_VALUE) > order
        }
        val video = UIMessagePart.Video(url, buildJsonObject { put("codexVideoOwner",owner);put("codexPickOrder",orderScope + order) })
        return parts.toMutableList().apply { add(if (index < 0) size else index, video) }
    }
}

internal fun codexVideoDestinationMatches(parts: List<UIMessagePart>, model: Model?, provider: ProviderSetting?): Boolean =
    parts.all { part ->
        if (part !is UIMessagePart.Video) true else {
            val owner = part.metadata?.get("codexVideoOwner")
            val web = part.metadata?.get(GEMINI_VIDEO_OWNER)
            when {
                web != null -> owner == null && provider is ProviderSetting.GeminiWeb && web == JsonPrimitive(webVideoRoute(provider))
                owner == null -> provider !is ProviderSetting.Codex && provider !is ProviderSetting.GeminiWeb
                else -> canUseCodexVideo(provider,model) && owner == JsonPrimitive(provider?.id.toString())
            }
        }
    }

internal fun List<UIMessagePart>.hasCodexVideo(): Boolean = any {
    it is UIMessagePart.Video && it.metadata?.containsKey("codexVideoOwner") == true
}

internal fun videoDestinationAllowed(parts: List<UIMessagePart>, model: Model?, provider: ProviderSetting?, discussion: Boolean) =
    if (discussion) !parts.hasCodexVideo() && parts.none {
        it is UIMessagePart.Video && it.metadata?.containsKey(GEMINI_VIDEO_OWNER) == true
    } else codexVideoDestinationMatches(parts, model, provider)

// No reliance on the file picker's reported size. False means removal, not a failed attachment.
internal fun copyPickedVideo(input: InputStream, output: OutputStream, limit: Long, active: () -> Boolean): Boolean {
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    while (active()) {
        val n = input.read(buffer)
        if (n < 0) {
            require(count > 0) { "视频为空，请重新选择" }
            return active()
        }
        check(n > 0) { "视频读取失败" }
        if (!active()) return false
        require(n.toLong() <= limit - count) { "视频超过 ${limit / 1024 / 1024} MB" }
        output.write(buffer,0,n)
        count += n
    }
    return false
}
