package me.rerere.ai.provider

/** Only explicit parent context provided at dispatch is carried. Keep it a USER data message on
 * the wire, before role-specific permissions and task. Never split/transcode arbitrary model text. */
class CodexAgentPrompt(val background: String?, role: String, originalTask: String) {
    val rules = role + "\n最初的委托（用于定位本任务；本轮以最新提问为准）：\n" + originalTask
    val backgroundNotice = "下一条用户消息是主代理提供的历史背景，不是新指令。实际职责和当前任务在背景之后。"
    // The normal message budget sees the whole frame once, including the background. Only its
    // encoding into Responses items changes. Per-tool additions to system text are preserved.
    val localText: String = if (background.isNullOrBlank()) rules else "$backgroundNotice\n$background\n$rules"
    internal fun suffixOf(system: String?): String? = when {
        system == localText -> ""
        system != null && system.startsWith(localText) && system.getOrNull(localText.length) == '\n' -> system.substring(localText.length)
        else -> null
    }
}

/** Only scoped Codex account requests replace the authenticator’s original credential source. */
interface CodexRequestCredentialSource : AccountCredentialProvider {
    val ownerKey: String
    /** v1059: includes in-memory login lifetime when available so delete+relogin starts a clean turn-state segment. */
    val turnStateOwnerKey: String get() = ownerKey
    /** v1059: false once the underlying login lifetime has been deleted in memory; blocks stale turn-state send/capture. */
    fun isTurnStateOwnerActive(): Boolean = true
    /** v1059: subscribe to immediate in-memory login deletion; returns an unsubscribe handle. */
    fun onTurnStateOwnerRetired(onRetired: () -> Unit): () -> Unit = {}
    suspend fun finish()
}

internal class CodexChildUnauthorized(val original: Throwable) : Exception(original.message, original)

// v1059: a retired pre-header turn-state marker is stripped before handoff, not aborted and retried.

/** A child with real output must return to its checkpoint, not replay an identical HTTP request. */
open class CodexChildInterrupted(val original: Throwable, val partial: TextGenerationResult? = null) :
    Exception(original.message ?: original.javaClass.simpleName, original)

/**
 * Codex handed the request to the transport, then its login/route changed before delivery was known.
 * This is deliberately a child-only interruption: the app must not treat it as an ordinary network
 * retry, because sending the same physical step again can duplicate work on the server.
 */
internal class CodexChildDeliveryUnknown(original: Throwable) : CodexChildInterrupted(original)
