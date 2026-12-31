package me.rerere.rikkahub.service

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ToolMonitor
import me.rerere.rikkahub.data.ai.stripResumeDuplication
import me.rerere.rikkahub.data.ai.prompts.ROUND_TABLE_CONTINUE_INSTRUCTION
import me.rerere.rikkahub.data.ai.removeNewUnexecutedToolsAfter
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.TransformerContext

internal fun UIMessagePart.hasTableOutput() = when (this) {
    is UIMessagePart.Text -> text.isNotBlank()
    is UIMessagePart.Tool -> true
    is UIMessagePart.ServerTool -> isFinished
    is UIMessagePart.Image -> url.isNotBlank()
    else -> false
}

// v1095: a private, in-memory working tail for exactly one seat. Prior attempts are sealed;
// the current one is absolute, not another copy per token. UI pages are never read back as input.
internal class RoundTableProgress private constructor(
    val webSession: Uuid,
    private val prior: List<UIMessage>,
    private val boundaries: Map<Uuid, List<Int>>,
) : InputMessageTransformer {
    constructor() : this(Uuid.random(), emptyList(), emptyMap())
    val hasPrior get() = prior.isNotEmpty()
    val continuationMessages = if (prior.isEmpty()) emptyList() else prior + UIMessage.user(ROUND_TABLE_CONTINUE_INSTRUCTION)
    val priorParts = prior.flatMap { it.parts }
    @Volatile var webLogin: ProviderSetting.GeminiWeb? = null
    // A search may finish before another tool stalls, including on seats without a workspace.
    var monitor = ToolMonitor(show = ::observeBatch)
        private set
    var localReads = false
        private set
    fun allowParallelReads(heavy: (String) -> Boolean) {
        localReads = true
        monitor = ToolMonitor(heavyRead = heavy, show = ::observeBatch)
    }
    private val sizes = mutableListOf<Int>()
    private var recorded = 0
    private var snapshot: UIMessage? = null
    private var hidden: UIMessage? = null
    var onHiddenActivity: ((Int) -> Unit)? = null

    // A stop command can win before catch/finally. Keep the in-flight answer at the producer,
    // without streaming it to the UI. A queued earlier tool frame must not replace this value.
    fun hiddenChunk(value: UIMessage) {
        synchronized(this) { hidden = value }
        onHiddenActivity?.invoke(value.parts.sumOf { (it as? UIMessagePart.Text)?.text?.length ?: 0 })
    }
    private var preview: UIMessage? = null
    private val oldTools = priorParts.any { it is UIMessagePart.Tool && it.isExecuted || it is UIMessagePart.ServerTool && it.isFinished }

    @Synchronized fun record(batch: List<UIMessagePart.Tool>, complete: UIMessage? = null) {
        val count = batch.count { it.isExecuted }
        if (count == 0) return
        // A gateway may already have executed an earlier call in the same parallel batch.
        recorded = complete?.getTools()?.count { it.isExecuted } ?: (recorded + count)
        sizes.add(recorded)
        if (complete != null) preview = complete
    }

    @Synchronized fun remember(message: UIMessage) {
        if (message.role != MessageRole.ASSISTANT) return
        snapshot = message
    }

    // The monitor can see a completed sibling before the IO producer emits the whole batch.
    @Synchronized fun observeBatch(message: UIMessage) { preview = message }

    private fun latest(): UIMessage? {
        val visible = snapshot
        val privateFrame = hidden
        val best = if (privateFrame != null && (visible == null ||
            (privateFrame.stepCount ?: 0) > (visible.stepCount ?: 0) ||
            ((privateFrame.stepCount ?: 0) == (visible.stepCount ?: 0) &&
                privateFrame.getTools().count { it.isExecuted } >= visible.getTools().count { it.isExecuted }))) privateFrame else visible
        val batch = preview ?: return best
        val value = best ?: return batch
        return if (batch.id == value.id && batch.getTools().count { it.isExecuted } > value.getTools().count { it.isExecuted }) batch else value
    }

    @Synchronized fun hasTools() = oldTools || sizes.isNotEmpty() || latest()?.parts?.any {
        it is UIMessagePart.Tool && it.isExecuted || it is UIMessagePart.ServerTool && it.isFinished
    } == true

    // The coordinator and the next actual request must use exactly the same sanitized prefix.
    @Synchronized fun body(): String = resume().priorParts.joinToString("\n") {
        (it as? UIMessagePart.Text)?.text.orEmpty()
    }.trim()

    @Synchronized fun resume(): RoundTableProgress {
        val raw = latest()?.removeNewUnexecutedToolsAfter(0)
        // Never send unfinished calls or an unpaired private thought as text. Preserve exact
        // tool input, output, metadata, and server-completed actions, including image results.
        val eligible = raw?.parts.orEmpty().filter {
            it is UIMessagePart.Tool && it.isExecuted || it is UIMessagePart.ServerTool && it.isFinished ||
                it is UIMessagePart.Text || it is UIMessagePart.Image && it.url.isNotBlank()
        }
        // Apply the ordinary chat's exact replay check to the wire checkpoint, not only the UI.
        val all = eligible.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val before = prior.joinToString("\n") { it.toText() }
        var skip = all.length - tableResumeText(before, all, ::stripResumeDuplication).length
        val keep = if (skip == 0) eligible else eligible.mapNotNull { part ->
            if (part !is UIMessagePart.Text || skip == 0) part else {
                val used = minOf(skip, part.text.length)
                skip -= used
                if (used == part.text.length) null else part.copy(text = part.text.drop(used))
            }
        }
        val item = raw?.takeIf { keep.any { part -> part.hasTableOutput() } }?.let {
            UIMessage(id=it.id, role=MessageRole.ASSISTANT, parts=keep, modelId=it.modelId, createdAt=it.createdAt)
        }
        val next = if (item == null) RoundTableProgress(webSession, prior, boundaries) else
            RoundTableProgress(webSession, prior + item, boundaries + (item.id to sizes.toList()))
        next.webLogin = webLogin
        return next
    }

    // Limit the original input once, not the extra records inserted by resuming. Even a one-row
    // window must not turn a stage plus its evidence into a lone 'continue' request.
    fun window(rows: List<UIMessage>, limit: Int): List<UIMessage> {
        if (limit <= 0) return rows.limitedWithSummary(limit)
        val start = if (hasPrior) rows.indexOfFirst { it.id == prior.first().id }
            else if (rows.lastOrNull()?.role == MessageRole.ASSISTANT) rows.lastIndex else -1
        return if (start < 0) rows.limitedWithSummary(limit)
        else rows.take(start).limitedWithSummary(limit) + rows.drop(start)
    }

    // Restore serial batch boundaries AFTER context selection, before Responses serializes the
    // tool/result pairs. Calls from one parallel model step remain together, in provider order.
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> {
        if (boundaries.isEmpty()) return messages
        return messages.flatMap { row ->
            val batches = boundaries[row.id]
            if (batches.isNullOrEmpty() || row.role != MessageRole.ASSISTANT) return@flatMap listOf(row)
            buildList {
                var start = 0
                var n = 0
                var batch = 0
                row.parts.forEachIndexed { index, part ->
                    if (part is UIMessagePart.Tool && part.isExecuted) {
                        if (n == batches.getOrNull(batch)) {
                            if (row.parts.getOrNull(index - 1) is UIMessagePart.Tool) {
                                add(row.copy(parts=row.parts.subList(start,index)))
                                start = index
                            }
                            batch++
                        }
                        n++
                    }
                }
                add(if (start == 0) row else row.copy(parts=row.parts.drop(start)))
            }
        }
    }
}

// Above ordinary chat's 4000 character window, find the longest verbatim overlap in linear time.
// Operate on a display/request copy, never shorten the active stream or merge tools.
internal fun tableResumeText(old: String, fresh: String, ordinary: (String, String) -> String): String {
    if (old.isBlank() || fresh.isEmpty()) return fresh
    val base = old.trim()
    if (old.length >= 60 && fresh.startsWith(old)) return fresh.drop(old.length)
    val length = minOf(base.length, fresh.length)
    if (length < 60) return fresh
    if (base.startsWith(fresh)) return ""
    if (fresh.startsWith(base)) return fresh.drop(base.length)
    // When the opening does not reach the ordinary match threshold, the bounded ordinary
    // helper already handles the full possible suffix. Otherwise compare both, not just the head.
    if (length <= 4000 && !base.regionMatches(0,fresh,0,60)) return ordinary(base, fresh)
    var common = 0
    while (common < length && base[common] == fresh[common]) common++
    val failure = IntArray(length)
    var matched = 0
    for (i in 1 until length) {
        while (matched > 0 && fresh[i] != fresh[matched]) matched = failure[matched - 1]
        if (fresh[i] == fresh[matched]) matched++
        failure[i] = matched
    }
    matched = 0
    for (i in base.length - length until base.length) {
        while (matched > 0 && base[i] != fresh[matched]) matched = failure[matched - 1]
        if (base[i] == fresh[matched]) matched++
    }
    val overlap = maxOf(common,matched)
    return if (overlap >= 60) fresh.drop(overlap) else fresh
}

// Same backpressure boundary as StreamingReply: the latest preview supersedes older previews,
// never a model event. The child drains before the terminal write. No detached or cross-seat job.
internal class TablePreviews {
    private val pending = Channel<suspend () -> Unit>(Channel.CONFLATED)
    fun offer(write: suspend () -> Unit) { pending.trySend(write) }
    fun close() { pending.close() }
    suspend fun drain() {
        for (write in pending) try { write() }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { Log.w("RoundTable", "Preview write failed", failure) }
    }
}

internal suspend fun <T> withTablePreviews(block: suspend (TablePreviews) -> T): T = coroutineScope {
    val previews = TablePreviews()
    val writer = launch(Dispatchers.IO) { previews.drain() }
    try { block(previews) } finally {
        previews.close()
        writer.join()
    }
}
