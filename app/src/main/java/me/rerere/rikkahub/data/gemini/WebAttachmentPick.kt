package me.rerere.rikkahub.data.gemini

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.hooks.AttachmentPending
import me.rerere.rikkahub.ui.hooks.AttachmentPendingStatus
import me.rerere.rikkahub.ui.hooks.ChatInputState

// v1088: select once. Preserve selection order across a slow movie, a fast image and retries.
private const val CONFLICT = "web:conflicting-login"

internal fun webPickRoute(
    provider: ProviderSetting?, ordinaryChat: Boolean, custom: List<CustomHeader> = emptyList(),
): String? {
    if (!ordinaryChat || provider !is ProviderSetting.GeminiWeb) return null
    // Same precedence as generation. A conflicting custom identity must never acquire a default grant.
    val cookie = normalizeGeminiWebCookie(provider.cookie) ?: provider.cookie.trim()
    val merged = try { provider.mergeCustomHeaders(custom) } catch (_: IllegalArgumentException) { return CONFLICT }
    return if (sameWebLogin(merged, cookie)) webVideoRoute(provider) else CONFLICT
}

internal fun sameWebLogin(merged: okhttp3.Headers, cookie: String): Boolean =
    (merged["Cookie"] ?: cookie) == cookie && merged["Authorization"] == null &&
        (merged["X-Goog-AuthUser"] ?: "0") == "0"

internal class WebPhotoOrder(val order: Long)

internal data class WebPickerTarget(val owner: String?, val chat: String, val edit: String?) {
    fun matches(other: WebPickerTarget): Boolean = (owner == null && other.owner == null) || this == other
}

// Local to one composer. Keep lightweight identities, not file contents or persistent ordering metadata.
internal class WebPickOrder {
    private var counter = 0L
    private val positions = java.util.IdentityHashMap<UIMessagePart, Long>()
    fun reserve(parts: List<UIMessagePart>): Long {
        positions.keys.removeAll { old -> parts.none { it === old } }
        for (part in parts) if (!positions.containsKey(part)) positions[part] = ++counter
        return ++counter
    }
    fun insert(parts: List<UIMessagePart>, item: UIMessagePart, order: Long): List<UIMessagePart> {
        val at = parts.indexOfFirst { old -> (positions[old] ?: Long.MAX_VALUE) > order }
        positions[item] = order
        return parts.toMutableList().apply { add(if (at < 0) size else at, item) }
    }
}

internal class WebAttachmentPick(
    val owner: String,
    val videoOnly: Boolean,
    private val queue: WebPickOrder,
    private val order: Long,
) {
    fun retry() = WebAttachmentPick(owner, videoOnly, queue, order)
    var video = videoOnly
        private set

    // v1088: on exit the user keeps new ordinary files. Never transfer a video to a new edit.
    fun targetsComposer(originalEdit: kotlin.uuid.Uuid?, currentEdit: kotlin.uuid.Uuid?): Boolean =
        originalEdit == currentEdit || (!video && originalEdit != null && currentEdit == null)

    fun resolveVideo(mime: String?, name: String) { video = videoOnly || webVideoFile(mime, name) }

    fun clip(url: String, digest: String) = UIMessagePart.Video(url, buildJsonObject {
        put(GEMINI_VIDEO_OWNER, owner)
        put(WEB_VIDEO_DIGEST, digest)
    })

    fun insert(parts: List<UIMessagePart>, item: UIMessagePart): List<UIMessagePart> = queue.insert(parts, item, order)

    fun start(uri: Uri, scope: CoroutineScope, files: FilesManager, state: ChatInputState, previous: Job?): Job {
        val key = uri.toString()
        val target = state.editingMessage
        var label = uri.lastPathSegment?.substringAfterLast('/') ?: "附件"
        fun pending(error: String? = null) = state.updatePending(key, AttachmentPending(
            label, if (error == null) AttachmentPendingStatus.PROCESSING else AttachmentPendingStatus.FAILED,
            error = error, copyRequest = this,
        ))
        fun wanted() = state.pendingAttachments[key]?.copyRequest === this && targetsComposer(target, state.editingMessage)
        fun commit(part: UIMessagePart) {
            if (!wanted()) return
            state.messageContent = insert(state.messageContent, part)
            state.removePending(key)
        }
        pending()
        return scope.launch {
            try {
                previous?.join()
                if (!wanted()) return@launch
                // Even opening a descriptor to query length can block when the picker is cloud-backed.
                val (name, mime, size) = withContext(Dispatchers.IO) {
                    Triple(files.getFileNameFromUri(uri) ?: label, files.getFileMimeType(uri), files.getUriSizeBytes(uri))
                }
                if (!wanted()) return@launch
                label = name
                resolveVideo(mime, name)
                if (!wanted()) {
                    if (state.pendingAttachments[key]?.copyRequest === this) state.removePending(key)
                    return@launch
                }
                val kind = if (video) FilesManager.AttachmentKind.VIDEO else files.classifyAttachment(mime)
                val limit = when (kind) {
                    FilesManager.AttachmentKind.VIDEO -> GEMINI_VIDEO_BYTES
                    FilesManager.AttachmentKind.IMAGE -> FilesManager.MAX_ATTACH_IMAGE_BYTES
                    else -> FilesManager.MAX_ATTACH_DOC_BYTES
                }
                if (size != null && size > limit) {
                    pending("附件超过 ${limit / 1024 / 1024} MB，请重新选择")
                    return@launch
                }
                pending()
                if (video) {
                    if (owner == CONFLICT) {
                        pending("自定义请求头与网页登录账号冲突，请检查后重新选视频")
                        return@launch
                    }
                    files.importPickedVideo(uri, name, limit, ::wanted, web = true) { saved, digest ->
                        commit(clip(saved.toString(), checkNotNull(digest)))
                    }
                } else {
                    val url = files.copyChatFile(uri).toString()
                    commit(when (kind) {
                        FilesManager.AttachmentKind.IMAGE -> UIMessagePart.Image(url)
                        FilesManager.AttachmentKind.AUDIO -> UIMessagePart.Audio(url)
                        FilesManager.AttachmentKind.DOCUMENT -> UIMessagePart.Document(url, name, mime ?: "text/*")
                        FilesManager.AttachmentKind.VIDEO -> error("视频类型已变更")
                    })
                }
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                if (wanted()) pending(if (video) "视频导入失败，请检查格式、大小和空间后重试" else "附件导入失败，点击重试")
            }
        }
    }
}
