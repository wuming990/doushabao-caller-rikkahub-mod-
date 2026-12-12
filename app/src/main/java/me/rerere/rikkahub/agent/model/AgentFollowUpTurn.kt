package me.rerere.rikkahub.agent.model

import kotlinx.serialization.Serializable

/** v1055：同一线程开始新一轮任务前保存的上一轮报告及本轮指令。 */
@Serializable
public data class AgentFollowUpTurn(
    val number: Int,
    val previousTask: String,
    val previousReport: String,
    val instruction: String,
    val previousResumeCount: Int = 0,
    val previousFinishReason: String? = null,
    val previousModel: String? = null,
    val previousStarted: Long? = null,
    val previousFinished: Long? = null,
    val previousCompletionUnknown: Boolean = false,
    // Original authority is local history, not part of the report sent to the model.
    val previousWorkspaceId: String? = null,
    val previousWritablePaths: List<String> = emptyList(),
    val mcpWorkspaceMatched: Boolean = false, // local receipt for the NEW question; never provider data
)

interface FollowUpWorkspaceBinding {
    suspend fun fileTarget(id: String): String?
    suspend fun workspaceMatches(thread: AgentThread, workspace: String?, target: String?): Boolean
}

internal const val AGENT_EVENT_TYPE_FOLLOW_UP_TURN = "FOLLOW_UP_TURN"

internal fun followUpTurnEventId(threadId: String, number: Int): String =
    "follow-up-turn:$threadId:$number"

internal val AgentThread.savedCompletionUnknown: Boolean
    get() = status == AgentThreadStatus.CLOSED && collectedFrom == null

/** Explicitly asking a NEW question is not evidence that the saved answer was complete. */
public val AgentThread.canFollowUp: Boolean
    get() {
        if (status != AgentThreadStatus.SUCCEEDED && status != AgentThreadStatus.CLOSED) return false
        if (status == AgentThreadStatus.CLOSED && collectedFrom != null && collectedFrom != AgentThreadStatus.SUCCEEDED) return false
        if (truncated || AgentFinishReason.isTruncated(finishReason) || AgentFinishReason.isUnfinished(finishReason) || !error.isNullOrBlank() || AgentFinishReason.isBlockedByPolicy(finishReason)) return false
        when (finishReason?.trim()?.lowercase()?.substringBefore(':')?.trim()) {
            "error", "fail", "failed", "failure", "server_error", "internal_error",
            "canceled", "cancelled", "interrupted", "timeout",
                -> return false
        }
        return !AgentReport.decode(reportJson)?.conclusion.isNullOrBlank()
    }
