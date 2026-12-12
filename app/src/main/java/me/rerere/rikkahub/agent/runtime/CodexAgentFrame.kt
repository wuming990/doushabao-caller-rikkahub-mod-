package me.rerere.rikkahub.agent.runtime

import me.rerere.ai.provider.AgentCacheCoverage
import me.rerere.ai.provider.CodexAgentAccountPin
import me.rerere.ai.provider.CodexAgentCache
import me.rerere.ai.provider.CodexAgentPrompt
import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentFollowUpTurn
import me.rerere.rikkahub.agent.model.AgentThread
import me.rerere.rikkahub.agent.repo.AgentThreadRepository

internal fun codexPromptForThread(thread: AgentThread, previous: List<AgentFollowUpTurn>, roleRules: String): CodexAgentPrompt =
    CodexAgentPrompt(thread.contextSummary?.takeIf(String::isNotBlank), roleRules,
        previous.minByOrNull { it.number }?.previousTask ?: thread.task)

internal fun codexCacheForThread(
    thread: AgentThread,
    frame: CodexAgentPrompt,
    repo: AgentThreadRepository,
    changed: (AgentCacheCoverage) -> Unit = {},
): CodexAgentCache = codexCacheForThread(thread, frame, repo, changed, refineFollowUpMessages = null)

internal fun codexCacheForThread(
    thread: AgentThread,
    frame: CodexAgentPrompt,
    repo: AgentThreadRepository,
    changed: (AgentCacheCoverage) -> Unit,
    refineFollowUpMessages: ((List<me.rerere.ai.ui.UIMessage>, String) -> List<me.rerere.ai.ui.UIMessage>)?,
): CodexAgentCache {
    val pin = CodexAgentAccountPin(load = { repo.codexBinding(thread.id) }, persist = { fingerprint ->
        repo.insertEvent(AgentEvent(id = "v1058:account:${thread.id}", threadId = thread.id,
            type = "CODEX_AGENT_BINDING", detail = fingerprint))
    })
    return CodexAgentCache(thread.conversationId.ifBlank { thread.id }, thread.id, pin, frame, changed).apply {
        this.refineFollowUpMessages = refineFollowUpMessages
    }
}
