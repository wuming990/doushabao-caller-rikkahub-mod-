package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import me.rerere.workspace.WorkspaceConfig
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceScanReport
import me.rerere.workspace.WorkspaceSearchMatch
import me.rerere.workspace.shouldSkipSearchDirectory
import java.io.ByteArrayOutputStream
import com.jcraft.jsch.SftpProgressMonitor
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.nio.file.FileSystems

/** Returns false on timeout. Matching results are line numbers, 1-based. */
typealias AgentRegexEvaluator = (String, Boolean, String, Int, Long, (Int) -> Unit) -> Boolean

// Only arm a timer for this particular synchronous search. Cancel it under the same lock that
// delivers the interrupt, so a late alarm cannot interrupt a later job using the same IO thread.
private val searchTimers by lazy {
    ScheduledThreadPoolExecutor(1) { task -> Thread(task, "agent-sftp-deadline").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true; setKeepAliveTime(15, TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
    }
}
internal fun withSftpSearchDeadline(millis: Long, report: WorkspaceScanReport, scan: () -> Unit) {
    if (millis <= 0) { report.stoppedEarly=true; report.stopReason="time-budget"; return }
    val owner = Thread.currentThread(); val lock = Any()
    var armed = true; var fired = false
    val alarm = searchTimers.schedule({ synchronized(lock) { if (armed) { fired=true; owner.interrupt() } }; Unit }, millis, TimeUnit.MILLISECONDS)
    try {
        scan()
    } catch (e: Exception) {
        if (e is java.util.concurrent.CancellationException || !synchronized(lock) { fired } || !e.isInterruption()) throw e
    } finally {
        synchronized(lock) {
            armed=false; alarm.cancel(false)
            if (fired) { Thread.interrupted(); report.stoppedEarly=true; report.stopReason="time-budget" }
        }
    }
}

/** v1055: agent searches use SFTP only. No command, temporary copy, or ensureDir. */
internal class SshAgentSearch(
    private val channel: ChannelSftp,
    private val root: String,
    private val config: WorkspaceConfig,
    private val regexEvaluator: AgentRegexEvaluator?,
    private val checkGrant: () -> Unit,
) {
    private val fs = FileSystems.getDefault()
    private val started = System.nanoTime()
    private fun expired() = (System.nanoTime() - started) / 1_000_000 >= config.walkTimeBudgetMillis
    private fun absolute(relative: String) = if (relative.isEmpty()) root else "${root.trimEnd('/')}/$relative"

    fun find(pattern: String, path: String, report: WorkspaceScanReport, results: MutableList<WorkspaceFileEntry>) {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val matcher = fs.getPathMatcher("glob:$pattern")
        scan(path, report) { relative, attrs ->
            if (matcher.matches(fs.getPath(relative))) results += WorkspaceFileEntry(relative, relative.substringAfterLast('/'),
                attrs.isDir, if (attrs.isReg) attrs.size else 0L, (attrs.mTime.toLong() and 0xffffffffL) * 1000)
            results.size < config.maxListEntries
        }
    }

    fun grep(query: String, path: String, regex: Boolean, ignoreCase: Boolean, include: String?, report: WorkspaceScanReport, results: MutableList<WorkspaceSearchMatch>) {
        require(query.isNotBlank()) { "Search query is required" }
        require(!regex || regexEvaluator != null) { "Remote regular expression evaluator was not supplied" }
        val files = include?.takeIf { it.isNotBlank() }?.let { fs.getPathMatcher("glob:$it") }
        var skippedOversize = false
        scan(path, report) { relative, attrs ->
            if (attrs.isReg && files?.matches(fs.getPath(relative)) != false) {
                if (attrs.size !in 0..config.maxReadBytes) { skippedOversize = true; return@scan true }
                // Resolve again before reading: aliases within the configured workspace are valid.
                val full = checkedRealPath(relative)
                validatePath(relative)
                checkGrant()
                var grewOversize = false
                val bytes = object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (grewOversize || count.toLong() + len > config.maxReadBytes) { grewOversize=true; return }
                        super.write(b, off, len)
                    }
                }
                channel.get(full.sftpQuote(), bytes, object : SftpProgressMonitor {
                    override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit
                    override fun count(bytesRead: Long) = !grewOversize
                    override fun end() = Unit
                })
                checkGrant()
                if (grewOversize) { skippedOversize=true; return@scan true }
                if (expired()) { report.stoppedEarly = true; report.stopReason = "time-budget"; return@scan false }
                val text = bytes.toString(Charsets.UTF_8.name())
                if (regex) {
                    val lines = text.lines()
                    val complete = regexEvaluator!!.invoke(query, ignoreCase, text, config.maxSearchResults - results.size,
                        config.walkTimeBudgetMillis - (System.nanoTime() - started) / 1_000_000) { line ->
                        results += WorkspaceSearchMatch(relative, line, lines[line - 1])
                    }
                    if (!complete) { report.stoppedEarly=true; report.stopReason="time-budget"; return@scan false }
                } else {
                    text.lineSequence().forEachIndexed { i, line ->
                        if (Thread.currentThread().isInterrupted) throw InterruptedException("Remote search cancelled")
                        if (expired()) { report.stoppedEarly=true; report.stopReason="time-budget"; return@scan false }
                        if (line.contains(query, ignoreCase=ignoreCase)) results += WorkspaceSearchMatch(relative, i + 1, line)
                        if (results.size >= config.maxSearchResults) return@scan false
                    }
                }
                if (results.size >= config.maxSearchResults) return@scan false
            }
            true
        }
        if (skippedOversize && !report.stoppedEarly) { report.stoppedEarly=true; report.stopReason="size-limit" }
    }

    // SFTP realpath may normalize dots without resolving symlinks. Resolve link targets explicitly.
    private fun resolveLinks(path: String): String {
        require(path.startsWith('/') && '\u0000' !in path) { "Invalid remote path" }
        var rest = ArrayDeque(path.split('/').filter { it.isNotEmpty() }.map { it to false })
        var current = "/"
        val links = hashSetOf<String>()
        while (rest.isNotEmpty()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Remote path resolution cancelled")
            val (segment, endLink) = rest.removeFirst()
            if (endLink) { links.remove(segment); continue }
            when (segment) {
                "." -> continue
                ".." -> { current = current.substringBeforeLast('/').ifEmpty { "/" }; continue }
            }
            val next = current.trimEnd('/') + "/" + segment
            checkGrant(); val attrs = channel.lstat(next.sftpQuote())
            if (attrs.isLink) {
                require(links.add(next)) { "Cyclic remote link: $path" }
                checkGrant(); val target = channel.readlink(next)
                require('\u0000' !in target) { "Invalid remote link" }
                // A marker ends this expansion before the original suffix resumes. A finite path
                // may legitimately traverse the same link again after a parent component.
                rest = ArrayDeque(target.split('/').filter { it.isNotEmpty() }.map { it to false } + listOf(next to true) + rest.toList())
                if (target.startsWith('/')) current = "/"
            } else current = next
        }
        return current
    }
    private val canonicalRoot by lazy { resolveLinks(root) }
    private fun checkedRealPath(relative: String): String {
        checkGrant(); val resolved = resolveLinks(canonicalRoot.trimEnd('/') + "/" + relative)
        require(canonicalRoot == "/" || resolved == canonicalRoot || resolved.startsWith("$canonicalRoot/")) {
            "Path escapes workspace root: $relative"
        }
        return resolved
    }
    private fun validatePath(relative: String): SftpATTRS {
        val verified = checkedRealPath(relative); checkGrant()
        return channel.stat(verified.sftpQuote())
    }

    private fun scan(path: String, report: WorkspaceScanReport, visit: (String, SftpATTRS) -> Boolean) {
        val normalized = path.trim().replace('\\','/').trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
        require(normalized.none { it == ".." || '\u0000' in it }) { "Invalid search path: $path" }
        val start = normalized.joinToString("/")
        report.visitedEntries=0; report.skippedDirectories=0; report.stoppedEarly=false; report.stopReason=null
        fun stop(reason: String) { if (!report.stoppedEarly) { report.stoppedEarly=true; report.stopReason=reason } }
        fun permitted(): Boolean {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Remote search cancelled")
            if (expired()) stop("time-budget")
            return !report.stoppedEarly
        }
        val attrs = validatePath(start)
        val directories = ArrayDeque<String>()
        val visitedDirectories = hashSetOf<String>()
        if (attrs.isDir) directories.addLast(start) else if (attrs.isReg && permitted()) {
            report.visitedEntries++; if (!visit(start, attrs)) stop("result-limit")
        }
        while (directories.isNotEmpty() && permitted()) {
            val dir = directories.removeLast()
            if (!visitedDirectories.add(checkedRealPath(dir))) continue
            validatePath(dir)
            checkGrant()
            // Consume listing metadata before reading any file: nested requests in a JSch ls callback would corrupt its channel.
            val entries = ArrayList<Pair<String,SftpATTRS>>()
            var moreEntries = false
            channel.ls(checkedRealPath(dir).sftpQuote()) { entry ->
                val name = entry.filename
                when {
                    !permitted() -> ChannelSftp.LsEntrySelector.BREAK
                    name == "." || name == ".." -> ChannelSftp.LsEntrySelector.CONTINUE
                    entries.size >= config.maxWalkEntries - report.visitedEntries -> {
                        moreEntries = true; ChannelSftp.LsEntrySelector.BREAK
                    }
                    else -> {
                        require(name.isNotEmpty() && '/' !in name && '\u0000' !in name) { "Invalid SFTP directory entry" }
                        entries += name to entry.attrs; ChannelSftp.LsEntrySelector.CONTINUE
                    }
                }
            }
            for ((name, info) in entries) {
                if (!permitted()) break
                report.visitedEntries++
                if (name.startsWith(".l2s.")) continue
                val rel = if (dir.isEmpty()) name else "$dir/$name"
                val actual = if (info.isLink) {
                    try { validatePath(rel) } catch (_: IllegalArgumentException) { continue }
                } else info
                if (actual.isDir && shouldSkipSearchDirectory(name)) { report.skippedDirectories++; continue }
                if (!visit(rel, actual)) { stop("result-limit"); break }
                if (actual.isDir) directories.addLast(rel)
            }
            if (!report.stoppedEarly && moreEntries) stop("entry-budget")
        }
        checkGrant()
        if (expired()) stop("time-budget")
    }
}
