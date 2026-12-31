package me.rerere.rikkahub.data.acp

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.StreamChunk

internal class AcpPaused : CancellationException("ACP: 已按对话压缩设置暂停")
internal class AcpLoggedOut : CancellationException("反重力账号已更换，原会话已停止")

// The capability object is allocated only in a real chat turn. A mere tools list from a summary,
// title, or background request cannot execute anything. copy() across the same attempt retains it.
internal class AcpTextOnly(val identity:Long=AcpGrant.generation.get()): List<Tool> by emptyList()

// One identity per agent thread + follow-up. Automatic recovery can reconstruct a backend
// invocation, so retain the epoch and hashes (never the user's files or the MCP response bodies).
internal class AcpChildTurn(val epoch:Long = AcpGrant.generation.get()) {
    val committed = ConcurrentHashMap.newKeySet<String>()
    fun verify() { if (epoch != AcpGrant.generation.get()) throw AcpLoggedOut() }
}
internal object AcpChildTurns {
    private val active = ConcurrentHashMap<String,Pair<Int,AcpChildTurn>>()
    @Synchronized fun forTurn(thread:String,number:Int):AcpChildTurn {
        val last=active[thread]
        if(last!=null && last.first==number) return last.second
        check(last==null || number>last.first) { "该子代理任务轮次已经结束" }
        return AcpChildTurn().also { active[thread]=number to it }
    }
    @Synchronized fun done(thread:String,number:Int) {
        if(active[thread]?.first==number)active.remove(thread)
    }
}

internal class AcpChildTools(
    original: List<Tool>, val epoch: Long,
    val beginOperation: suspend (String, String) -> Unit,
    val endOperation: (String) -> Unit,
    val turn:AcpChildTurn?=null,
) : List<Tool> by original

internal class AcpGrant(
    list:List<Tool>,
    private val normalize:(UIMessagePart.Tool)->List<UIMessagePart>,
    private val after:suspend (UIMessagePart.Tool,UIMessage)->Boolean,
    val child:Boolean=false,
    val defaultCwd:String?=null,
    val workspaceId:String?=null,
) : List<Tool> by (if(!child)list else list.filterNot { it.name in setOf(
    "workspace_shell","workspace_shell_output","workspace_shell_kill","workspace_publish_file",
    "workspace_delete_file","workspace_rename_file","spawn_agent","run_agent_pipeline","follow_up_agent","resume_agent") }) {
    companion object {val generation=AtomicLong()}
    private val childTools = list as? AcpChildTools
    val identity=childTools?.epoch ?: generation.get()
    @Volatile var regenerateThisAttempt=false
    suspend fun <T> executing(id: String, name: String = "tool", block: suspend () -> T):T {
        verify()
        childTools?.beginOperation?.invoke(id,name)
        try { return block() } finally { childTools?.endOperation?.invoke(id) }
    }
    private val results=ConcurrentHashMap<String,Pair<UIMessagePart.Tool,CompletableDeferred<Unit>>>()
    private val work=AcpWork(childTools?.turn)
    private var first:String?=null
    private var started=false
    @Volatile var paused=false
        private set
    fun verify() { if(identity!=generation.get()) throw AcpLoggedOut() }
    // v1090: never move a partially executed ACP operation to another account.
    private var bound:me.rerere.rikkahub.data.ai.account.GoogleStamp?=null
    @Synchronized fun profile(current:me.rerere.rikkahub.data.ai.account.GoogleStamp?) =
        bound ?: current?.also { bound=it }
    @Synchronized fun releaseEmptyAttempt() {
        if(!work.hasAction && results.isEmpty()) { bound=null;first=null;started=false;work.session=null }
    }
    @Synchronized fun begin(key:String):AcpWork {
        verify()
        if(started && first!=key) throw AcpLoggedOut()
        first=key
        if(started)work.nextAttempt()
        started=true
        return work
    }
    suspend fun result(part:UIMessagePart.Tool,publish:suspend (StreamChunk)->Unit):List<UIMessagePart> {
        verify()
        val final=part.copy(output=normalize(part).ifEmpty { listOf(UIMessagePart.Text("工具已完成")) })
        val ticket=CompletableDeferred<Unit>()
        check(results.putIfAbsent(final.toolCallId,final to ticket)==null)
        // The publisher may be cancelled when the server exits, before the consumer has
        // drained its queue. Only that consumer can retire the completed tool record.
        publish(StreamChunk.ToolCallOutput(final.toolCallId,""));ticket.await()
        return final.output
    }
    fun pendingOutputs(): List<StreamChunk.ToolCallOutput> =
        results.keys.map { StreamChunk.ToolCallOutput(it, "") }
    fun resultOf(chunk:StreamChunk):UIMessagePart.Tool? = if (chunk is StreamChunk.ToolCallOutput)
        results[chunk.id]?.first else null
    suspend fun acknowledge(part:UIMessagePart.Tool, message:UIMessage) {
        verify()
        val ticket=results.remove(part.toolCallId)?.second ?: return
        if(!paused && after(part,message)) paused=true
        if (paused) {
            ticket.cancel()
            if(results.isEmpty()) throw AcpPaused()
        } else ticket.complete(Unit)
    }
}
