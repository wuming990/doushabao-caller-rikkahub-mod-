package me.rerere.rikkahub.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.mcp.connectionKey
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpDispatchPermit
import me.rerere.rikkahub.data.ai.mcp.McpDispatchDenied
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.agent.model.AgentThread
import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentThreadStatus

internal class FollowUpMcpPermission(
    private val thread: AgentThread,
    private val receipt: me.rerere.rikkahub.agent.model.AgentFollowUpTurn?,
    private val binding: me.rerere.rikkahub.agent.model.FollowUpWorkspaceBinding,
    private val repo: me.rerere.rikkahub.agent.repo.AgentThreadRepository,
) {
    private val eventId = "${followUpRunKey(thread.id, thread.observedTurn)}:mcp-paused"
    @Volatile private var paused = false

    suspend fun revoke() {
        paused = true
        withContext(NonCancellable) {
            repo.insertEvent(AgentEvent(id=eventId,threadId=thread.id,type="FOLLOW_UP_MCP_PAUSED",
                detail="工作区已变更，本轮追问不再使用工作区文件和第三方插件。原答复仍可继续追问。"))
        }
    }

    suspend fun allows(): Boolean = allowsWhen { binding.workspaceMatches(thread, thread.workspaceId, thread.fileOrigin) }

    /** The probe's Boolean describes the workspace only, never the state of a single plugin. */
    suspend fun allowsWhen(probeWorkspace: suspend () -> Boolean): Boolean {
        if (paused || thread.observedTurn <= 0 || receipt?.number != thread.observedTurn || !receipt.mcpWorkspaceMatched) return false
        return try {
            if (repo.followUpMcpPaused(thread.id,eventId) || repo.thread(thread.id)?.let {
                    it.observedTurn == thread.observedTurn && it.status == AgentThreadStatus.RUNNING
                } != true) return false
            val matches = probeWorkspace()
            if (!matches) {
                revoke()
            }
            matches && !paused
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
    }
}

internal suspend fun runWorkspaceCheckedPlugin(
    allow: (suspend () -> Boolean)?, call: suspend () -> List<UIMessagePart>,
): List<UIMessagePart> {
    if (allow == null) return call() // ordinary calls keep their existing path
    return runTargetCheckedPlugin({ allow() }, call)
}

private suspend fun runTargetCheckedPlugin(allow: suspend (McpServerConfig?) -> Boolean, call: suspend () -> List<UIMessagePart>): List<UIMessagePart> {
    val permit = McpDispatchPermit(allow)
    return try {
        permit.verify()
        withContext(permit) { call() }
    } catch (_: McpDispatchDenied) {
        listOf(UIMessagePart.Text("本轮追问的工作区或第三方插件授权已变化或无法确认，插件请求没有发送。请参考原答复继续回答。"))
    }
}


/** The conversation selection and workspace come from the same live metadata sample. The
 * callback is invoked anew by the SDK dispatch guard after authentication / reconnect. */
internal suspend fun runCheckedFollowUpMcp(
    owner: kotlin.uuid.Uuid, server: kotlin.uuid.Uuid, tool: String,
    withScope: suspend ((me.rerere.rikkahub.data.datastore.Settings, me.rerere.rikkahub.data.model.Conversation) -> Unit) -> Boolean,
    call: suspend () -> List<UIMessagePart>,
): List<UIMessagePart> = runTargetCheckedPlugin({ actual ->
    var pluginAllowed = false
    val scopeAllowed = withScope { snapshot, conversation ->
        val effective = agentMcpAssistantFor(snapshot, conversation)
        val currentTarget = snapshot.mcpServers.singleOrNull { it.id == server }
        val sameConnection = actual == null || (actual.id == server && currentTarget != null && currentTarget.connectionKey() == actual.connectionKey())
        pluginAllowed = sameConnection && effective != null && effective.id == owner &&
            me.rerere.rikkahub.data.ai.mcp.agentMcpStalenessNote(snapshot.mcpServers, server, tool, effective.mcpServers) == null
    }
    scopeAllowed && pluginAllowed
}, call)
