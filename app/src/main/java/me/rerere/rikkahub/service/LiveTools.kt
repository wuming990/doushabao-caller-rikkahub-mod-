package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** v1082: transient view, not another conversation store. Never modifies the validation/approval snapshot. */
internal object LiveTools {
    internal class Frame(val owner: StreamingReply, val message: UIMessage)
    private val active = MutableStateFlow<Map<Pair<Uuid,Uuid>, Frame>>(emptyMap())
    val view = active.asStateFlow()

    fun show(chat: Uuid, node: Uuid, owner: StreamingReply, message: UIMessage) {
        active.update { it + ((chat to node) to Frame(owner,message)) }
    }

    fun clear(chat: Uuid, node: Uuid, owner: StreamingReply) {
        val key = chat to node
        active.update { if (it[key]?.owner === owner) it - key else it }
    }

    // Include conversation and answer identity: forks can have identical node and message ids.
    fun parts(chat: Uuid, node: Uuid, message: UIMessage, settling: StreamingReply? = null): List<UIMessagePart> {
        val frame = active.value[chat to node] ?: return message.parts
        if (frame.message.id != message.id || settling != null && frame.owner !== settling) return message.parts
        val tools = frame.message.getTools()
        val source = message.getTools()
        if (tools.size != source.size || source.indices.any { i ->
                val a = source[i]; val b = tools[i]
                a.toolCallId != b.toolCallId || a.toolName != b.toolName || a.input != b.input || a.approvalState != b.approvalState
            }) return message.parts
        var i = 0
        var changed = false
        val displayed = message.parts.map { part ->
            if (part !is UIMessagePart.Tool) part else {
                val result = tools[i++]
                if (part.isExecuted || part.isPending || settling != null && !result.isExecuted) part else {
                    changed = true
                    result
                }
            }
        }
        return if (changed) displayed else message.parts
    }
}
