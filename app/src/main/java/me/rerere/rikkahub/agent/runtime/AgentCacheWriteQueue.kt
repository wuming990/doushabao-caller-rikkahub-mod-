package me.rerere.rikkahub.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.rerere.ai.provider.AgentCacheCoverage

/** One local writer per attempt, running only while there is a pending snapshot. A late SSE
 * callback can wake it after user cancellation; it cannot restart generation or bill a request. */
internal class AgentCacheWriteQueue(private val appScope: CoroutineScope, private val save: suspend (AgentCacheCoverage) -> Unit) {
    private var pending: AgentCacheCoverage? = null
    private var draining = false

    fun submit(snapshot: AgentCacheCoverage) {
        synchronized(this) {
            pending = snapshot
            if (draining) return
            draining = true
        }
        appScope.launch(Dispatchers.IO) {
            while (true) {
                val next = synchronized(this@AgentCacheWriteQueue) {
                    val item = pending
                    pending = null
                    if (item == null) draining = false
                    item
                } ?: return@launch
                try { save(next) } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { /* telemetry must not retry the user's request */ }
            }
        }
    }
}
