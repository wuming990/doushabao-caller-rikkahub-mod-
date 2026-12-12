package me.rerere.rikkahub.data.ai.mcp

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class McpDispatchDenied : IllegalStateException("本轮追问已暂停第三方插件，工具请求没有发送。")
internal class McpDispatchPermit(private val allow: suspend (McpServerConfig?) -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpDispatchPermit>
    suspend fun verify(actual: McpServerConfig? = null) {
        currentCoroutineContext().ensureActive()
        if (!allow(actual)) throw McpDispatchDenied()
        currentCoroutineContext().ensureActive()
    }
}
// `prepare` can wait on credentials, an OAuth refresh or reconnect. No tool arguments are
// handed to the SDK until after that work and the invocation-specific check have completed.
internal suspend fun <C,T> dispatchPreparedMcp(prepare: suspend () -> C, actualTarget: ((C) -> McpServerConfig)? = null, send: suspend (C) -> T): T {
    val permit = currentCoroutineContext()[McpDispatchPermit]
    permit?.verify()
    val client = prepare()
    permit?.verify(actualTarget?.invoke(client))
    return send(client)
}
