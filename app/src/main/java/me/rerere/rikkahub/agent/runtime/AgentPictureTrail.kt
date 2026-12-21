package me.rerere.rikkahub.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.agentPictureId
import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentThread
import me.rerere.rikkahub.agent.repo.AgentThreadRepository
import me.rerere.rikkahub.agent.tools.AgentPictures
import me.rerere.rikkahub.agent.tools.pictureDigest

/** v1070: remember what this turn actually opened, not a copy of any picture or a transcript.
 * Only two read-only sources can be reopened. No provider/tool text is ever parsed as a grant. */
internal class AgentPictureTrail(
    private val thread: AgentThread,
    turn: Int,
    private val pictures: AgentPictures,
    private val repo: AgentThreadRepository,
    private val originalWorkspace: suspend () -> Boolean,
) {
    private val eventId = followUpRunKey(thread.id,turn) + ":v1070:visual-reads"
    private val mutex = Mutex()
    private val reads = linkedMapOf<Pair<String,String>,String>()
    private var loaded = false
    private suspend fun load() {
        if (loaded) return
        val stored = repo.pictureReads(thread.id,eventId)
        if (!stored.isNullOrBlank()) {
            for (row in Json.parseToJsonElement(stored).jsonArray) {
                val fields = row.jsonArray.map { it.jsonPrimitive.content }
                if (fields.size==3 && fields[0] in listOf("chat","file","initial")) reads[fields[0] to fields[1]]=fields[2]
            }
        }
        loaded=true
    }

    private suspend fun save() {
        currentCoroutineContext().ensureActive()
        repo.insertEvent(AgentEvent(id=eventId,threadId=thread.id,type="AGENT_PICTURE_READS",
            detail=buildJsonArray { for ((key,digest) in reads) addJsonArray {add(key.first);add(key.second);add(digest)} }.toString()))
    }

    fun tracked(tools: List<Tool>): List<Tool> = tools.map { tool ->
        if (tool.name !in listOf("workspace_read_file","read_conversation_images")) tool else tool.copy(execute={ args ->
            val output=tool.execute(args)
            val seen=output.filterIsInstance<UIMessagePart.Image>()
            if (seen.isEmpty()) return@copy output
            mutex.withLock {
                load()
                val invalid=java.util.IdentityHashMap<UIMessagePart.Image, String>()
                var changed=false
                for (image in seen) {
                    val key = if (tool.name == "workspace_read_file") {
                        val path=args.jsonObject["path"]?.jsonPrimitive?.content?.trim() ?: continue
                        "file" to path
                    } else "chat" to (image.agentPictureId() ?: continue)
                    val actual=pictureDigest(image.url)
                    val prior=if(key.first=="chat") reads["initial" to key.second] ?: reads[key] else null
                    if (prior!=null && actual!=prior) {
                        invalid[image]=key.second
                        continue
                    }
                    reads.remove(key)
                    reads[key] = actual
                    changed=true
                }
                if(changed) save()
                if (invalid.isEmpty()) output else output.map { part ->
                    if (part !is UIMessagePart.Image || part !in invalid) part else
                        UIMessagePart.Text("图片 ${invalid[part]} 已改变，未用新图替换最初的画面。")
                }
            }
        })
    }

    suspend fun prepare(input:List<UIMessage>,fileTools:List<Tool>):List<UIMessage> {
        val saved=mutex.withLock { load(); reads.toMap() }
        val chat=saved.filterKeys { it.first=="chat" }.mapKeys { it.key.second }
        // Explicit A,B always stay A,B. Recency affects only admission, never presentation.
        val selected=(thread.imageIds+chat.keys).distinct()
        val expected=chat+saved.filterKeys { it.first=="initial" }.mapKeys { it.key.second }
        val recency=saved.keys.filter { it.first!="initial" }.withIndex().associate { it.value to (it.index+1) }
        val priority=recency.filterKeys {it.first=="chat"}.mapKeys {it.key.second}
        val task=pictures.attach(input,selected,expected,priority)
        if (thread.imageIds.isNotEmpty()) mutex.withLock {
            var changed=false
            for (msg in task) for (part in msg.parts) {
                val image=part as? UIMessagePart.Image ?: continue
                val id=image.agentPictureId() ?: continue
                if (id in thread.imageIds && ("initial" to id) !in reads) {
                    reads["initial" to id]=pictureDigest(image.url);changed=true
                }
            }
            if (changed) save()
        }
        val files=saved.filterKeys { it.first=="file" }
        if (files.isEmpty()) return task
        val reader=fileTools.singleOrNull { it.name=="workspace_read_file" }
        val index=task.indexOfFirst { it.role==MessageRole.USER && !it.isContextCheckpoint }
        check(index>=0)
        val reopened=mutableMapOf<String,List<UIMessagePart>>()
        run {
            for ((key,digest) in files) {
                currentCoroutineContext().ensureActive()
                val path=key.second
                val image=try {
                    if (reader==null || !originalWorkspace()) null else {
                        val got=reader.execute(buildJsonObject {put("path",path);put("as_image",true)})
                            .filterIsInstance<UIMessagePart.Image>().singleOrNull()
                        got?.takeIf { pictureDigest(it.url)==digest && originalWorkspace() }
                    }
                } catch (e:CancellationException) {throw e} catch (_:Exception) {null}
                reopened[path]=if (image==null) listOf(UIMessagePart.Text("上次查看的工作区图片已变更或暂不可用，未替换：$path"))
                else listOf(UIMessagePart.Text("上次查看的工作区图片：$path"),image.withPicturePriority(recency[key] ?: 0))
            }
        }
        // Interleave restored files and chat pictures by the order in which they were opened.
        val chatPairs=task[index].parts.windowed(2).mapNotNull { pair ->
            (pair[1] as? UIMessagePart.Image)?.agentPictureId()?.takeIf {it in chat && it !in thread.imageIds}?.let { it to pair }
        }.toMap()
        val keep=task[index].parts.filterNot { part -> chatPairs.values.any { pair -> pair.any { it===part } } }
        val ordered=buildList {
            for (item in saved.keys) when (item.first) {
                "chat" -> chatPairs[item.second]?.let {addAll(it)}
                "file" -> reopened[item.second]?.let { addAll(it) }
                else -> Unit
            }
        }
        return task.mapIndexed { i,msg->if (i==index) msg.copy(parts=keep+ordered) else msg }
    }
}
