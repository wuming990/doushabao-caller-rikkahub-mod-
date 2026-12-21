package me.rerere.rikkahub.agent.tools

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.agentInputImage
import me.rerere.rikkahub.agent.runtime.agentImagePath
import me.rerere.rikkahub.agent.runtime.readAgentAttachment
import me.rerere.rikkahub.agent.runtime.withPicturePriority

// v1070: image IDs are references, never paths or arbitrary text passed by the caller.
internal class AgentPicture(
    val message: Int, val within: Int, val origin: String, val url: String, messageId: String,
) {
    val id: String = if (url.isEmpty()) messageId else "img_" + pictureDigest(url,"$messageId:$within:$origin:").take(32)
    val key: String get() = "$id:$message:$within:$origin"
}

internal fun pictureDigest(value:String, prefix:String=""):String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(prefix.toByteArray())
    var offset = 0
    while (offset < value.length) {
        val end = offset + minOf(8192,value.length - offset)
        digest.update(value.substring(offset,end).toByteArray()); offset = end
    }
    return digest.digest().toHexString()
}

internal fun UIMessage.agentPictures(position: Int): List<AgentPicture> {
    if (isSynthetic || (role != MessageRole.USER && role != MessageRole.ASSISTANT && role != MessageRole.TOOL)) return emptyList()
    val entries = mutableListOf<AgentPicture>()
    fun addPicture(part: UIMessagePart, origin: String) {
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> if (part.mime.startsWith("image/", true) || agentImagePath(part.fileName)) part.url else return
            else -> return
        }
        if (url.isNotBlank()) entries += AgentPicture(position, entries.size + 1, origin, url, id.toString())
    }
    for (part in parts) {
        if (part is UIMessagePart.Tool) part.output.forEach { addPicture(it, "tool") }
        else addPicture(part, role.name.lowercase())
    }
    return entries
}

internal fun JsonObjectBuilder.agentImageSelection() {
    putJsonObject("image_ids") {
        put("type", "array"); putJsonObject("items") { put("type", "string") }
        put("description", "Optional: send actual pictures from this conversation now, independently of text context. Use [\"last_user\"] for the most recent user pictures, [\"latest\"] for the newest single image, [\"all\"] for all, or image IDs from list_agent_images (or 1-based numbers as strings). On follow-up omit to retain the previous selection or [] to clear. Otherwise the agent can read any current-chat image on demand. Never provide URLs or paths here.")
    }
}

private fun JsonObjectBuilder.inventoryParams() {
    putJsonObject("offset") { put("type","integer"); put("description","Number of pictures to skip, default 0.") }
    putJsonObject("limit") { put("type","integer"); put("description","Number of index entries to list, default 6. This never limits image selection.") }
}

internal fun pictureError(reason: String) = listOf(UIMessagePart.Text(buildJsonObject { put("error",reason) }.toString()))

/** v1070: a lazy, conversation-bound image reader. Never accepts a conversation ID or a URL from the tool. */
class AgentPictures internal constructor(
    private val roots: List<File>, internal val scope: List<String>? = null,
    private val current: suspend () -> List<UIMessage>?,
) {
    private suspend fun entries(): List<AgentPicture> {
        val messages = current() ?: error("当前对话已不可用，未取图。")
        val context = currentCoroutineContext()
        val live = buildList {
            messages.forEachIndexed { index, message ->
                context.ensureActive()
                addAll(message.agentPictures(index + 1))
            }
        }
        val handles=scope ?: return live
        val found=live.associateBy { it.id }
        // Preserve even a missing position: removing #1 cannot turn #2 into #1 on a retry.
        return handles.map { key ->
            val fields=key.split(':')
            AgentPicture(fields[1].toInt(),fields[2].toInt(),fields[3],"",fields[0]).let { saved ->
                found[saved.id] ?: saved
            }
        }
    }

    internal fun pinned(handles:List<String>?)=AgentPictures(roots,handles,current)
    internal suspend fun snapshot(): AgentPictures = if (scope!=null) this else pinned(entries().map { it.key })
    // Main-side numerical selection refers to the catalogue last shown by this tool set.
    // If the chart changed, ask for a fresh listing instead of silently moving a position.
    @Volatile private var listed:List<String>?=null
    internal suspend fun snapshotForDispatch(): AgentPictures {
        val fresh=snapshot()
        val previous=listed
        check(previous==null || fresh.scope==previous) { "对话图片已变化，请重新列图后选择。" }
        return fresh
    }

    private fun choose(items: List<AgentPicture>, ids: List<String>): List<AgentPicture> {
        val lastUser = items.lastOrNull { it.origin == "user" }?.message
        val byId = items.associateBy { it.id }
        val chosen = linkedMapOf<String,AgentPicture>()
        for (key in ids.distinct()) {
            val matches = when (key) {
                "all" -> items
                "last_user" -> items.filter { it.origin == "user" && it.message == lastUser }
                "latest" -> listOfNotNull(items.lastOrNull())
                else -> listOfNotNull(byId[key] ?: key.toIntOrNull()?.takeIf { it > 0 }?.let { items.getOrNull(it-1) })
            }
            require(matches.isNotEmpty()) { "未找到选中的对话图片，请重新列出图片编号。" }
            for (item in matches) chosen[item.id] = item
        }
        return chosen.values.toList()
    }

    private fun keys(args: JsonObject): List<String>? {
        val value=args["image_ids"] ?: return null
        require(value is JsonArray)
        return value.map { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotBlank) ?: error("图片编号为空") }
    }

    // null: no override; []: explicitly return to on-demand. Snapshot selected IDs before launching.
    internal suspend fun select(args: JsonObject): List<String>? {
        val ids = keys(args) ?: return null
        if (ids.isEmpty()) return emptyList()
        val selected=choose(entries(),ids)
        require(selected.all { it.url.isNotEmpty() })
        return selected.map { it.id }
    }

    private suspend fun inventory(args: JsonObject): List<UIMessagePart> {
        val rows = entries()
        listed=rows.map {it.key}
        val offset = (args["offset"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0
        val limit = (args["limit"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(1) ?: 6
        val start = offset.coerceAtMost(rows.size)
        val end = start + minOf(rows.size-start,limit)
        val index = buildJsonObject {
            put("total",rows.size)
            if (end < rows.size) put("next_offset",end)
            putJsonArray("images") {
                for (i in start until end) addJsonObject {
                    val row=rows[i]
                    put("number",i+1);put("id",row.id);put("message",row.message);put("within",row.within);put("origin",row.origin)
                }
            }
        }
        return listOf(UIMessagePart.Text(index.toString()))
    }

    private suspend fun parts(images: List<AgentPicture>, expected:Map<String,String> = emptyMap(),
                              compact:Boolean=false, priority:Map<String,Int> = emptyMap()): List<UIMessagePart> = withContext(Dispatchers.IO) {
        var remaining = me.rerere.rikkahub.agent.runtime.availablePictureMemory()
        buildList {
            // Do not over-commit: load new reads before old images, restore presentation order below.
            val batches=mutableMapOf<String,List<UIMessagePart>>()
            for (item in images.asReversed().sortedByDescending { priority[it.id] ?: 0 }) {
                ensureActive()
                val label = "〔第${item.message}条/${item.origin} · 图${item.within} ${item.id}〕"
                try {
                    val image = readAgentAttachment(item.url,roots)
                    expected[item.id]?.let { require(pictureDigest(image.url)==it) }
                    val cost=image.url.length.toLong()*6
                    if (cost>remaining) {
                        batches[item.id]=listOf(UIMessagePart.Text("$label 本次可用内存不足，未发送，可单独查看。"));continue
                    }
                    remaining-=cost
                    val marked=agentInputImage(image.url,label,item.id).withPicturePriority(priority[item.id] ?: 0)
                    batches[item.id]=if (compact) listOf(marked) else listOf(UIMessagePart.Text(label),marked)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    ensureActive()
                    batches[item.id]=listOf(UIMessagePart.Text(if (e.message=="图片超过当前可用内存") "$label 可用内存不足，未发送。"
                        else "$label 未能读取，原图缺失、已改变或格式不可用。"))
                }
            }
            images.forEach { addAll(batches.getValue(it.id)) }
        }
    }

    internal suspend fun attach(input: List<UIMessage>, selected: List<String>, expected:Map<String,String> = emptyMap(), priority:Map<String,Int> = emptyMap()): List<UIMessage> {
        if (selected.isEmpty()) return input
        val index=input.indexOfFirst { it.role == MessageRole.USER && !it.isContextCheckpoint }
        check(index >= 0) { "无法定位子代理任务，未发送图片。" }
        val actual = try {
            val available = entries().associateBy { it.id }
            val found = selected.mapNotNull(available::get)
            parts(found,expected,priority=priority) + if (found.size != selected.size)
                listOf(UIMessagePart.Text("部分指定的图片未找到或已改变，未用其他图片代替。可重新列出对话图片。")) else emptyList()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { listOf(UIMessagePart.Text("当前对话暂不可用，未能附上指定的图片。")) }
        return input.mapIndexed { i, msg -> if (i == index) msg.copy(parts=msg.parts+actual) else msg }
    }

    internal fun indexTool() = Tool(
        name="list_agent_images",
        description="List current conversation image IDs for subagent tasks, in order (including user, assistant and tool pictures). No image data. Follow next_offset or use last_user, latest, all in image_ids directly.",
        parameters={ InputSchema.Obj(properties=buildJsonObject { inventoryParams() }, required=emptyList()) },
        execute={ input ->
            try { inventory(input.jsonObject) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { pictureError("当前对话图片目录暂不可用。") }
        },
    )

    internal fun readTool():Tool {
        var active:AgentPictures?=if (scope==null) null else this
        val lock=kotlinx.coroutines.sync.Mutex()
        return Tool(
        name="read_conversation_images",
        description="View actual images from the parent conversation even without its text or a workspace. Omit image_ids to list IDs only (use next_offset for more). Pass image_ids such as [\"last_user\"], [\"latest\"], [\"1\",\"2\"], [\"all\"] or listed img_ IDs to see pictures. Includes assistant and tool images. An index is not a visual result.",
        parameters={ InputSchema.Obj(properties=buildJsonObject { agentImageSelection();inventoryParams() }, required=emptyList()) },
        execute={ input ->
            try {
                val args=input.jsonObject
                val ids=keys(args)
                val gallery = lock.withLock { active ?: snapshot().also { active=it } }
                if (ids.isNullOrEmpty()) gallery.inventory(args)
                else gallery.parts(choose(gallery.entries(),ids),compact=true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { pictureError("当前对话中没有对应的可用图片，请核对编号或重新列出。") }
        },
    )
    }
}

internal suspend fun AgentPictures?.requestedImageIds(params: JsonObject): Result<List<String>?> {
    if ("image_ids" !in params) return Result.success(null)
    return try {
        if (this == null) {
            require((params["image_ids"] as? JsonArray)?.isEmpty() == true)
            Result.success(emptyList())
        } else Result.success(select(params))
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { Result.failure(IllegalArgumentException("图片编号不存在或对话不可用，未派发。请先用 list_agent_images 核对。")) }
}
