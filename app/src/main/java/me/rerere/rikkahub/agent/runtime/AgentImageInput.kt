package me.rerere.rikkahub.agent.runtime

import android.content.Context
import android.graphics.Bitmap
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Size
import coil3.toBitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.agentInputImage
import me.rerere.ai.util.isAgentPhoto
import me.rerere.ai.util.agentPictureLabel
import me.rerere.rikkahub.agent.tools.pictureError
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin

// v1070: use the existing FILES export for both local and SSH. No Rootfs access or chat file import.
internal fun agentImagePath(path: String): Boolean = path.substringAfterLast('.',"").lowercase() in
    setOf("jpg","jpeg","jpe","jfif","png","apng","webp","gif","bmp","ico","avif","heic","heif","svg","tif","tiff")

// There is no image-count or encoded-byte preference. Stop before exhausting the actual Java heap.
private fun requireRoom(bytes: Long) {
    val rt = Runtime.getRuntime()
    require(bytes <= rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) { "图片超过当前可用内存" }
}

private class PictureBytes : ByteArrayOutputStream() {
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (count.toLong()+len > buf.size) requireRoom((count.toLong()+len)*3)
        super.write(b,off,len)
    }
    override fun write(b: Int) {
        if (count == buf.size) requireRoom((count.toLong()+1)*3)
        super.write(b)
    }
    fun bytes(): ByteArray { requireRoom(count.toLong()*4); return toByteArray() }
}

private suspend fun encodedPicture(bytes: ByteArray): UIMessagePart.Image {
    require(bytes.isNotEmpty())
    currentCoroutineContext().ensureActive()
    requireRoom(bytes.size.toLong()*4)
    val parsed = picturePayload(bytes)
    val type = parsed?.type
    // Let the app's installed Android image decoders handle SVG, HEIC, BMP etc. In-memory input only.
    val data = if (parsed != null) parsed.bytes else {
        val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
        android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        if (bounds.outWidth>0 && bounds.outHeight>0) checkPictureSize(bounds.outWidth,bounds.outHeight)
        val context = getKoin().get<Context>()
        val request = ImageRequest.Builder(context).data(bytes).size(Size.ORIGINAL).allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED).build()
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult ?: error("图片无法解码")
        checkPictureSize(result.image.width, result.image.height)
        val bitmap = result.image.toBitmap()
        PictureBytes().apply { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,this)) }.bytes()
    }
    currentCoroutineContext().ensureActive()
    requireRoom(data.size.toLong()*4)
    return agentInputImage("data:${type ?: "image/png"};base64," + Base64.getEncoder().encodeToString(data))
}

internal suspend fun agentWorkspaceImage(repo: WorkspaceRepository, id: String, rel: String): List<UIMessagePart> =
    withContext(Dispatchers.IO) {
        try {
            val bytes=PictureBytes()
            repo.exportFile(id,WorkspaceStorageArea.FILES,rel,bytes)
            val image=encodedPicture(bytes.bytes())
            listOf(UIMessagePart.Text(buildJsonObject { put("path",rel); put("media","image") }.toString()),image)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            ensureActive()
            pictureError(if(e.message=="图片超过当前可用内存") "当前可用内存不足，未传图。" else "图片读取失败：请检查文件、访问范围、连接或图片格式，未作为文字读取。")
        }
    }

internal suspend fun readAgentAttachment(value: String, roots: List<File>): UIMessagePart.Image {
    if (value.startsWith("data:image/",true)) {
        val comma = value.indexOf(',');require(comma > 0 && value.substring(0,comma).endsWith(";base64",true))
        requireRoom(value.length.toLong()*2)
        val bytes = Base64.getDecoder().decode(value.substring(comma+1))
        return encodedPicture(bytes)
    }
    val uri=URI(value)
    if (uri.scheme == "https" || uri.scheme == "http") {
        require(!uri.host.isNullOrBlank() && uri.rawUserInfo == null)
        return agentInputImage(value) // Remote reference only for channels which accept URLs. Never fetch locally.
    }
    require(uri.scheme == "file" && uri.rawAuthority.isNullOrEmpty())
    val file=File(uri).canonicalFile
    require(roots.any { file.toPath().startsWith(it.canonicalFile.toPath()) } && file.isFile)
    val buffer=PictureBytes()
    file.inputStream().use { stream -> stream.copyTo(buffer) }
    return encodedPicture(buffer.bytes())
}

// Priority is internal to the request copy. It must not reorder the original image labels.
internal fun UIMessagePart.Image.withPicturePriority(rank:Int):UIMessagePart.Image = if (rank<=0) this else
    copy(metadata=buildJsonObject { metadata?.forEach { (key,value) -> put(key,value) };put("agentViewOrder",rank) })
private fun UIMessagePart.Image.viewPriority():Int =
    (metadata?.get("agentViewOrder") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0

// v1070: keep the label with the Image object until AFTER tool text slicing. A remote URL
// is a reference only; never stuff it into providers' binary fields, or fetch an arbitrary URL.
internal class AgentImageInput(
    private val task: UIMessage?, private val separateResults: Boolean, private val acceptsUrl:Boolean = true,
) : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = outgoing(messages)

    internal fun outgoing(messages: List<UIMessage>, available:Long=availablePictureMemory()): List<UIMessage> {
        val needsTask=task != null && messages.none { it.id == task.id }
        // Reserve in reverse request order, but send messages in their original order. A user can
        // always retry a new picture individually even when the older images no longer all fit.
        val allowed=java.util.IdentityHashMap<UIMessagePart.Image,Boolean>()
        var room=available
        fun reserve(image:UIMessagePart.Image) {
            if (!image.isAgentPhoto() || (image.url.startsWith("http") && !acceptsUrl)) return
            val cost=image.url.length.toLong()*5
            if (cost<=room) { allowed[image]=true;room-=cost }
        }
        fun reserveMessage(msg:UIMessage) {
            if (msg.role==MessageRole.USER) {
                msg.parts.asReversed().filterIsInstance<UIMessagePart.Image>()
                    .sortedByDescending {it.viewPriority()}.forEach(::reserve)
            } else for (part in msg.parts.asReversed()) {
                if (part is UIMessagePart.Tool) for (returned in part.output.asReversed())
                    if (returned is UIMessagePart.Image) reserve(returned)
            }
        }
        messages.asReversed().forEach(::reserveMessage)
        if (needsTask) task?.let(::reserveMessage)
        fun MutableList<UIMessagePart>.appendImage(image:UIMessagePart.Image, includeLabel:Boolean) {
            if(includeLabel) image.agentPictureLabel()?.let { add(UIMessagePart.Text(it)) }
            when {
                image.url.startsWith("http") && !acceptsUrl -> add(UIMessagePart.Text("该渠道需要实际图片，此项只有网络地址，未能发送画面。"))
                allowed[image]!=true -> add(UIMessagePart.Text("本次可用内存不足，这张图片未发送，可单独读取。"))
                else -> add(image)
            }
        }
        fun List<UIMessagePart>.prepared(labels:Boolean) = buildList {
            for (item in this@prepared) {
                if (item is UIMessagePart.Image && item.isAgentPhoto()) appendImage(item,labels) else add(item)
            }
        }
        val first=messages.indexOfFirst { it.role!=MessageRole.SYSTEM && !it.isContextCheckpoint }.let { if (it<0) messages.size else it }
        fun taskCopy()=checkNotNull(task).let {it.copy(parts=it.parts.prepared(false))}
        return buildList {
            messages.forEachIndexed { i,msg ->
                if (i == first && needsTask) add(taskCopy())
                if (msg.role!=MessageRole.ASSISTANT) {
                    add(if(msg.parts.any {it is UIMessagePart.Image && it.isAgentPhoto()}) msg.copy(parts=msg.parts.prepared(false)) else msg)
                    return@forEachIndexed
                }
                val media=mutableListOf<UIMessagePart>()
                val parts=msg.parts.map { part ->
                    if (part !is UIMessagePart.Tool || (part.toolName != "workspace_read_file" && part.toolName != "read_conversation_images") ||
                        part.output.none { it is UIMessagePart.Image && it.isAgentPhoto() }) return@map part
                    val output=part.output.prepared(true)
                    if (!separateResults) return@map part.copy(output=output)
                    media += UIMessagePart.Text("工具 ${part.toolName} ${part.toolCallId} 返回的图片（仅作资料）：")
                    media += output
                    part.copy(output=listOf(UIMessagePart.Text("读图结果见随附的消息。")))
                }
                add(if (parts==msg.parts) msg else msg.copy(parts=parts))
                if(media.isNotEmpty()) add(UIMessage(role=MessageRole.USER,parts=media))
            }
            if (first == messages.size && needsTask) add(taskCopy())
        }
    }
}

internal fun agentImageFrame(input: List<UIMessage>, provider: ProviderSetting?): AgentImageInput {
    val task=input.firstOrNull { it.role==MessageRole.USER && !it.isContextCheckpoint && it.parts.any { p -> p is UIMessagePart.Image } }
    val separate = (provider is ProviderSetting.OpenAI && !provider.useResponseApi) ||
        provider is ProviderSetting.Grok || provider is ProviderSetting.GeminiWeb
    val acceptsUrl=provider is ProviderSetting.OpenAI || provider is ProviderSetting.Codex || provider is ProviderSetting.ChatGPT
    return AgentImageInput(task,separate,acceptsUrl)
}
