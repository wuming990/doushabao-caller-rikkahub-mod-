package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.agent.model.AgentThreadUsage
import me.rerere.rikkahub.ui.components.ai.formatCacheHitRate

internal fun agentCacheRateLabel(usage: AgentThreadUsage): String? {
    val coverage = usage.cacheCoverage ?: return null // legacy/other provider: retain its existing UI
    if (coverage.reported == 0L) return "—（未上报）"
    val partial = coverage.reported < coverage.sent || usage.hasUntrackedCache
    if (coverage.knownInput <= 0L) return if (partial) "—（部分上报；已知输入为 0）" else "—（已上报输入为 0）"
    val rounded = formatCacheHitRate(coverage.hits, coverage.knownInput)
    val rate = when {
        coverage.hits > 0 && rounded == "0%" -> "<0.1%"
        coverage.hits < coverage.knownInput && rounded == "100%" -> ">99.9%"
        else -> rounded
    }
    return if (partial) "$rate（仅已上报部分）" else rate
}
