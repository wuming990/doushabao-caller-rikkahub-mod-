package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.serverUrl
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.isImagePath
import me.rerere.rikkahub.data.ai.tools.workspaceQueryDescriptions
import me.rerere.workspace.CommandTiming
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.nanoseconds

/** v1082. Out-of-band, scoped to one generation. Neither the model nor compression sees a partial batch. */
internal class ToolMonitor(
    val route: String = "",
    private val pluginTargets: Map<String, String> = emptyMap(),
    val heavyRead: (String) -> Boolean = { false },
    val workers: (Int) -> Int = { count ->
        val rt = Runtime.getRuntime()
        readWorkers(count,rt.availableProcessors(),rt.maxMemory()-rt.totalMemory()+rt.freeMemory())
    },
    val review: (suspend (List<UIMessage>, List<me.rerere.ai.core.Tool>, List<UIMessagePart.Tool>) -> Map<String,me.rerere.ai.agent.ApprovalReview>)? = null,
    val autoApprovalEnabled: () -> Boolean = { false },
    val show: (UIMessage) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolMonitor>
    fun target(name: String): String = if (name.startsWith("mcp__")) pluginTargets[name] ?: "missing" else route
}

internal fun me.rerere.rikkahub.data.ai.mcp.McpOAuthState.asNewInteractiveSession() =
    copy(toolSession = kotlin.uuid.Uuid.random().toString())

internal fun McpServerConfig.primaryTarget(): String {
    val kind = if (this is McpServerConfig.SseTransportServer) "sse" else "http"
    // Persist only an opaque target identity, not an address, headers or a login token.
    val destination = listOf(id.toString(),kind,serverUrl,commonOptions.name,
        commonOptions.oauth?.enabled.toString(),commonOptions.oauth?.clientId.orEmpty(),commonOptions.oauth?.toolSession) +
        commonOptions.headers.filter { it.first.isNotBlank() }.flatMap { listOf(it.first,it.second) }
    return targetFingerprint(destination)
}

internal fun validPrimaryDispatch(
    expected: String, current: McpServerConfig?, connected: McpServerConfig?,
    tool: me.rerere.rikkahub.data.ai.mcp.McpTool, selected: Boolean,
): Boolean = selected && current != null && current.commonOptions.enable &&
    current.commonOptions.tools.any { it == tool && it.enable } && current.primaryTarget() == expected &&
    (connected == null || connected.primaryTarget() == expected)

internal fun primaryPluginTargets(servers: List<McpServerConfig>, selected: Set<kotlin.uuid.Uuid>) = buildMap {
    for (server in servers) if (server.id in selected && server.commonOptions.enable) {
        for (tool in server.commonOptions.tools) if (tool.enable) {
            val key = "mcp__${server.commonOptions.name}__${tool.name}"
            // Same first match as the actual generation loop. Names are not server identities.
            if (key !in this) put(key, server.primaryTarget())
        }
    }
}

private typealias Call = UIMessagePart.Tool
private const val WAIT_ORIGIN = "local_wait_origin"
private const val UNAVAILABLE = "local_missing_definition"
private const val LEGACY_MUTATION = "local_verify_original"

private fun targetFingerprint(values: List<String?>): String {
    val binding = values.joinToString("") { s -> if (s == null) "-1:" else "${s.length}:$s" }
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(binding.toByteArray())
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

// Keep Auto auto. The user's decision for a *different* tool does not count as consent.
internal fun Call.waitingForBatch(route: String, known: Boolean, legacyTap: Boolean = false): Call {
    val origin = buildJsonObject {
        if (metadata?.containsKey(WAIT_ORIGIN) != true &&
            (toolName.startsWith("workspace_") || toolName.startsWith("mcp__") || toolName == "spawn_agent" || toolName == "run_agent_pipeline")) {
            put(WAIT_ORIGIN, route)
        }
        if (legacyTap && approvalState == ToolApprovalState.Auto && unboundMutation()) put(LEGACY_MUTATION,true)
        if (!known) put(UNAVAILABLE, true)
    }
    return if (origin.isEmpty()) this else copy(metadata = JsonObject(metadata.orEmpty() + origin))
}

// A v1081 sibling in Auto was never executable during approval recovery. Confirm only such
// unbound side effects, not old read calls nor a command the user has just explicitly accepted.
internal fun Call.unboundMutation() = metadata?.get(LEGACY_MUTATION) == JsonPrimitive(true) ||
    metadata?.containsKey(WAIT_ORIGIN) != true &&
    (toolName.startsWith("mcp__") || toolName in setOf("workspace_shell", "workspace_write_file",
        "workspace_edit_file", "workspace_publish_file", "spawn_agent", "run_agent_pipeline"))

internal fun Call.changedTarget(route: String): Boolean {
    if (metadata?.get(UNAVAILABLE) == JsonPrimitive(true)) return true
    val was = metadata?.get(WAIT_ORIGIN) ?: return false
    return was != JsonPrimitive(route)
}

internal fun workspaceOrigin(row: me.rerere.rikkahub.data.db.entity.WorkspaceEntity?, cwd: String?): String {
    if (row == null) return "none"
    val primary = listOf(row.id,row.type,row.root,row.sshConfig,row.storageMounts,cwd)
    return targetFingerprint(if (row.isSandbox()) primary + listOf(row.sandboxConfig,row.sandboxId) else primary)
}

// Preserve the original key on devices that only have one workspace.
internal fun workspaceBatchOrigin(primary: me.rerere.rikkahub.data.db.entity.WorkspaceEntity?, cwd: String?,
    targets: List<me.rerere.rikkahub.data.ai.tools.BoundWorkspace>): String {
    val key = workspaceOrigin(primary, cwd)
    if (targets.all { it.id == primary?.id }) return key
    return targetFingerprint(listOf(key) + targets.map { workspaceOrigin(it.entity, it.cwd) })
}

internal const val TIMING_KEY = "local_tool_time"
internal fun UIMessagePart.Tool.localTiming() = metadata?.get(TIMING_KEY) as? JsonObject

// Only the local primary workspace registers these definitions. Images create attachments and stay serial.
internal fun canOverlap(call: Call): Boolean {
    if (call.approvalState !is ToolApprovalState.Auto && call.approvalState !is ToolApprovalState.Approved) return false
    if (call.toolName in workspaceQueryDescriptions) return true
    if (call.toolName != "workspace_read_file") return false
    val path = ((call.inputAsJson() as? JsonObject)?.get("path") as? JsonPrimitive)?.contentOrNull ?: return false
    return !path.trim().isImagePath()
}

internal fun readWorkers(n: Int, cores: Int, headroom: Long): Int =
    minOf(n, cores, (headroom / (24L * 1024 * 1024)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).coerceAtLeast(1)

/** A tool may return metadata and provider signatures. Preserve these fields; timing is never part of output. */
private fun Call.mark(details: JsonObject): Call = copy(metadata = JsonObject(metadata.orEmpty() + (TIMING_KEY to details)))

internal class ToolMeter {
    val command = CommandTiming()
    var returned: Long = 0
    fun resultArrived() { returned = System.nanoTime() }
    fun details(queued: Long, start: Long, finish: Long) = buildJsonObject {
        fun mark(key: String, elapsed: Long) { put(key, elapsed.coerceAtLeast(0) / 1_000_000) }
        mark("queued", start - queued)
        val ready = command.launched
        val done = command.exited
        if (ready >= start && done in ready..finish && ready != 0L && done != 0L) {
            mark("prepare", ready - start)
            mark("process", done - ready)
            mark("collect", finish - done)
        } else if (returned != 0L) {
            mark("execute", returned - start)
            mark("collect", finish - returned)
        }
    }
}

/** Replace by original slot, not a provider-generated id which can repeat across steps. */
internal fun UIMessage.replaceBatch(original: List<Call>, updates: List<Call>): UIMessage {
    var pos = 0
    val next = parts.map { part ->
        if (pos < original.size && part === original[pos]) updates[pos++] else part
    }
    check(pos == original.size) { "Tool batch no longer belongs to this reply" }
    return copy(parts = next)
}

internal suspend fun runToolBatch(
    source: UIMessage,
    calls: List<Call>,
    monitor: ToolMonitor?,
    local: Boolean,
    validate: (() -> Unit)?,
    abandon: ((List<Call>) -> Unit)?,
    execute: suspend (Call, ToolMeter?) -> Call,
): List<Call> {
    val queued = System.nanoTime()
    val values = calls.map { if (monitor == null) it else it.mark(JsonObject(emptyMap())) }.toMutableList()
    val lock = Any()
    val owner = currentCoroutineContext()
    fun record(i: Int, value: Call) = synchronized(lock) {
        values[i] = value
        if (monitor != null && owner.isActive) monitor.show(source.replaceBatch(calls, values))
    }
    suspend fun run(i: Int) {
        currentCoroutineContext().ensureActive()
        validate?.invoke()
        val call = calls[i]
        val approved = call.approvalState as? ToolApprovalState.AutoApproved
        if (approved != null && monitor != null && !monitor.autoApprovalEnabled()) {
            record(i,call.copy(approvalState=ToolApprovalState.Pending(approved.reason)))
            return
        }
        if (monitor == null || call.approvalState is ToolApprovalState.Denied || call.approvalState is ToolApprovalState.Answered) {
            record(i, execute(call, null))
            return
        }
        val meter = ToolMeter()
        val time = Clock.System.now()
        val start = System.nanoTime()
        record(i, call.copy(startedAt = time, finishedAt = null).mark(buildJsonObject { put("queued", (start-queued)/1_000_000) }))
        currentCoroutineContext().ensureActive()
        validate?.invoke()
        if (approved != null && !monitor.autoApprovalEnabled()) {
            record(i,call.copy(approvalState=ToolApprovalState.Pending(approved.reason)))
            return
        }
        val result = if (call.toolName == "workspace_shell" || call.toolName == "workspace_write_file" || call.toolName == "workspace_edit_file") {
            withContext(CommandTiming.current.asContextElement(meter.command)) { execute(call, meter) }
        } else execute(call, meter)
        val finish = System.nanoTime()
        record(i, result.copy(startedAt = time, finishedAt = time + (finish-start).coerceAtLeast(0).nanoseconds)
            .mark(meter.details(queued, start, finish)))
    }
    try {
        var i = 0
        while (i < calls.size) {
            var end = i
            if (monitor != null && local) while (end < calls.size && canOverlap(calls[end])) end++
            if (end - i < 2) {
                run(i++)
                continue
            }
            val localMonitor = checkNotNull(monitor)
            val lanes = localMonitor.workers(end-i).coerceIn(1,end-i)
            // Keep one lane for memory-heavy entire-file reads. A large read waits before the
            // running timestamp and holds its lane through JSON encoding, truncation and spool.
            if (lanes == 1) {
                for (slot in i until end) run(slot)
            } else coroutineScope {
                val next = AtomicInteger(i)
                val until = end
                val large = java.util.concurrent.ConcurrentLinkedQueue<Int>()
                val heavy = java.util.concurrent.atomic.AtomicBoolean()
                List(lanes) { async(Dispatchers.IO) {
                    while (true) {
                        ensureActive()
                        val slot = next.getAndIncrement()
                        if (slot >= until) break
                        val call = calls[slot]
                        val whole = call.toolName == "workspace_read_file" && localMonitor.heavyRead(
                            call.inputAsJson().jsonObject.getValue("path").jsonPrimitive.content)
                        if (!whole) run(slot)
                        else if (heavy.compareAndSet(false,true)) {
                            try { run(slot) } finally { heavy.set(false) }
                        } else large.add(slot)
                    }
                } }.awaitAll()
                while (true) run(large.poll() ?: break)
            }
            i = end
        }
        owner.ensureActive()
        validate?.invoke()
    } catch (failure: Exception) {
        // After all workers have stopped. Keep placeholders for holes: slot 2 can finish before slot 1.
        if (validate != null && failure !is CancellationException) abandon?.invoke(values.toList())
        throw failure
    }
    return values
}
