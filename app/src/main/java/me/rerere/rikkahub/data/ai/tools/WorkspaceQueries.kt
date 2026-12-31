package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipFile

/** v1082: offered only by the ordinary local chat. All shortcuts share the existing read permission. */
internal val workspaceQueryDescriptions = mapOf(
    "workspace_read_lines" to "Read directly without a shell. Request independent files together. Read a UTF-8 text range by 1-based start_line and line_count, or the last tail_lines. For paging pass next_cursor unchanged with the same options; partial_line means append directly. Use workspace_read_file for whole small files and images.",
    "workspace_list_files" to "List direct children, including hidden items, ordered by name.",
    "workspace_find_files" to "Find names recursively. Pattern matches a basename, * and ? are wildcards. Entries below symbolic links are not traversed.",
    "workspace_search_text" to "Search UTF-8 text in one file or recursively. Give query or queries (multiple literal keywords in one pass, OR, case-sensitive). Returns line numbers and excerpts. Skips are counted, never treat a partial search as an exhaustive miss.",
    "workspace_stat" to "Return file or directory type, byte size and modification time, without running a command.",
    "workspace_archive" to "Inspect APK or ZIP directory, entry count, size and native ABIs without extracting or executing it."
)

internal fun localQueryTools(id: String, repo: WorkspaceRepository, approval: Boolean): List<Tool> =
    workspaceQueryDescriptions.map { (name, help) ->
        val lines = name == "workspace_read_lines"
        val paged = name != "workspace_stat"
        Tool(
            name = name,
            description = help + if (paged && !lines) " Repeat with next_cursor as cursor for more. Use an absolute local path; restart after edits." else "",
            parameters = {
                InputSchema.Obj(buildJsonObject {
                    fun field(key: String, type: String, help: String) = put(key, buildJsonObject {
                        put("type", type); put("description", help)
                        if (type == "array") put("items", buildJsonObject { put("type", "string") })
                    })
                    field("path", "string", "Absolute path such as /workspace/src")
                    if (paged) field("cursor", "string", "Continuation from the previous page")
                    if (lines) {
                        field("start_line", "integer", "First line, starting at 1")
                        field("line_count", "integer", "Lines per page")
                        field("tail_lines", "integer", "Start this many lines from the end instead of start_line")
                    } else if (paged) field("limit", "integer", "Results per page")
                    if (name == "workspace_find_files") field("pattern", "string", "Basename pattern, e.g. *.kt")
                    if (name == "workspace_search_text") {
                        field("query", "string", "Literal text")
                        field("queries", "array", "List of literal texts to find in a single pass")
                    }
                }, if (name == "workspace_find_files") listOf("path", "pattern") else listOf("path"))
            },
            needsApproval = { approval },
            execute = { args ->
                val params = args.jsonObject
                val path = params.absolutePath("path").trimEnd('/').ifEmpty { "/" }
                val result = repo.localQuery(id, path) { file, mounts -> queryWorkspace(file, name, path, params, mounts) }
                listOf(UIMessagePart.Text(result))
            },
        )
    }

internal fun JsonObject.positive(key: String, fallback: Long): Long {
    if (key !in this) return fallback
    return getValue(key).jsonPrimitive.longOrNull?.takeIf { it > 0 } ?: error("$key must be positive")
}

internal fun checkReading() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Read cancelled")
}

// Keep each JSON page below the existing output envelope, including JSON escapes. No scan budget.
private class Page(params: JsonObject, seek: Boolean = false) {
    private val token = if (seek) null else params["cursor"]?.jsonPrimitive?.content?.split(':')
    var resume: String? = null
    private val skip = token?.let { require(it.size == 2); it.first().toLong().also { n -> require(n > 0) } } ?: 0L
    // Re-scan the live tree; an inserted or removed hit must not silently shift later pages.
    private var prefix = 1L
    private val count = params.positive("limit", 120)
    private var bytes = 0
    private val entries = mutableListOf<JsonObject>()
    private var seen = 0L
    private var more = false
    var skipped = 0L
    fun add(value: JsonObject): Boolean {
        val row = value.toString()
        if (seen < skip) {
            prefix = prefix * 31 + row.hashCode()
            if (++seen == skip) require(prefix.toString() == token?.last()) { "Results changed; restart the search" }
            return true
        }
        val size = row.length + 1
        if (entries.size >= count || bytes + size > 27000) {
            check(entries.isNotEmpty()) { "Entry exceeds display size; use the shell for this path" }
            more = true
            return false
        }
        prefix = prefix * 31 + row.hashCode()
        bytes += size
        entries.add(value)
        return true
    }
    fun result(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        require(seen >= skip) { "Results changed; restart the search" }
        put("items", JsonArray(entries)); put("skipped", skipped); put("has_more", more)
        if (more) { put("next_cursor", resume ?: "${skip + entries.size}:$prefix"); put("remaining", "unknown until continued") }
        extra()
    }
}

private fun archive(file: File, params: JsonObject): JsonObject {
    require(file.isFile) { "Expected a ZIP or APK file" }
    val page = Page(params,seek=true)
    val stamp = file.readStamp()
    val cursor = params["cursor"]?.jsonPrimitive?.content?.split(':')
    val skip = if (cursor == null) 0 else {
        require(cursor.size == 3 && cursor.first() == "zip" && cursor.last() == stamp) { "Archive changed; restart the listing" }
        cursor[1].toInt().also { require(it > 0) }
    }
    return ZipFile(file).use { zip ->
        val abi = sortedSetOf<String>()
        val entries = zip.entries()
        var index = 0
        while (entries.hasMoreElements()) {
            checkReading()
            val entry = entries.nextElement()
            if (index++ < skip) continue
            val name = entry.name
            if (skip == 0 && name.startsWith("lib/") && name.endsWith(".so")) {
                val arch = name.substringAfter('/').substringBefore('/')
                if (arch.matches(ABI_NAME) && name.count { it == '/' } == 2) abi += arch
            }
            if (page.resume == null && !page.add(buildJsonObject {
                put("path", name); put("size_bytes", entry.size); put("directory", entry.isDirectory)
            })) {
                page.resume = "zip:${index-1}:$stamp"
                if (skip != 0) break
            }
        }
        require(file.readStamp() == stamp) { "Archive changed; restart the listing" }
        page.result {
            put("entries",zip.size()); put("size_bytes",file.length())
            if (skip == 0) {
                put("abis", JsonArray(abi.take(60).map { JsonPrimitive(it) }))
                if (abi.size > 60) put("abis_remaining", abi.size - 60)
            }
        }
    }
}
private val ABI_NAME = Regex("[a-zA-Z0-9_.-]{1,48}")

// A literal basename wildcard; no model-supplied regular expression runs on the IO pool.
private fun matches(pattern: String, name: String): Boolean {
    var p = 0; var n = 0; var star = -1; var retry = 0
    while (n < name.length) {
        when {
            p < pattern.length && pattern[p] == '*' -> { star = p++; retry = n }
            p < pattern.length && (pattern[p] == '?' || pattern[p] == name[n]) -> { p++; n++ }
            star >= 0 -> { p = star + 1; n = ++retry }
            else -> return false
        }
    }
    while (p < pattern.length && pattern[p] == '*') p++
    return p == pattern.length
}

private fun info(path: String, attr: BasicFileAttributes) = buildJsonObject {
    put("path", path); put("type", when {
        attr.isDirectory -> "directory"; attr.isRegularFile -> "file"; attr.isSymbolicLink -> "link"; else -> "other"
    })
    if (attr.isRegularFile) put("size_bytes", attr.size())
    put("modified_ms", attr.lastModifiedTime().toMillis())
}

internal fun queryWorkspace(root: File, name: String, path: String, params: JsonObject, mounts: Map<String,File> = emptyMap()): String {
    checkReading()
    val attr = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    val result = when (name) {
        "workspace_stat" -> info(path, attr)
        "workspace_archive" -> root.withStablePath { archive(it, params) }
        "workspace_read_lines" -> root.withStablePath { lineWindow(it, params) }
        else -> {
            val list = name == "workspace_list_files"
            val search = name == "workspace_search_text"
            val pattern = if (search || list) "*" else params["pattern"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: error("Missing pattern")
            val words = if (!search) emptyList() else buildList {
                params["query"]?.jsonPrimitive?.contentOrNull?.let { add(it) }
                params["queries"]?.jsonArray?.forEach { add(it.jsonPrimitive.contentOrNull ?: error("Missing text")) }
            }.distinct().also { all -> require(all.isNotEmpty() && all.all { it.isNotEmpty() && '\n' !in it && '\r' !in it }) { "Expected one or more non-empty single-line terms" } }
            require(attr.isDirectory || search && attr.isRegularFile) { "Expected a directory or a searchable text file" }
            if (attr.isRegularFile) root.withStablePath { searchFilePage(it, path, params, words) } else {
                val page = Page(params)
                visitFiles(root, path, attr, page, list, pattern, words, mounts)
                page.result()
            }
        }
    }
    return result.toString().also { require(it.length <= 32000) { "Metadata exceeds page; use shell for this entry" } }
}

private fun searchFilePage(file: File, path: String, params: JsonObject, words: List<String>): JsonObject {
    val page = Page(params,seek=true)
    val stamp = "${file.readStamp()}-${words.hashCode()}"
    val cursor = params["cursor"]?.jsonPrimitive?.content?.split(':')
    if (cursor != null) require(cursor.size == 4 && cursor[0] == "file" && cursor[3] == stamp) {
        "File or search changed; restart the search"
    }
    val line = cursor?.get(1)?.toLong() ?: 1L
    val offset = cursor?.get(2)?.toLong() ?: 0L
    require(line > 0 && offset in 0..file.length()) { "Bad search position" }
    searchLines(file, words, offset, line) { row, position, text ->
        val ok = page.add(buildJsonObject {put("path",path);put("line",row);put("text",text)})
        if (!ok) page.resume = "file:$row:$position:$stamp"
        ok
    }
    require("${file.readStamp()}-${words.hashCode()}" == stamp) { "File changed; restart the search" }
    return page.result()
}

private fun visitFiles(root: File, path: String, attr: BasicFileAttributes, page: Page, list: Boolean,
                       pattern: String, words: List<String>, mounts: Map<String,File>) {
    // Keep directory names only. Long sibling lists should not allocate one full path per child.
    val stack = ArrayDeque<Iterator<Pair<File,String>>>()
    stack.add(listOf(root to path).iterator())
    while (stack.isNotEmpty()) {
        checkReading()
        val top = stack.last()
        if (!top.hasNext()) { stack.removeLast(); continue }
        val (file, shown) = top.next()
        try {
            if (shown in me.rerere.workspace.WorkspaceManager.KERNEL_FS_MOUNTS ||
                (path == "/" && (shown == "/tool_outputs" || shown == "/upload") && !list)) {
                // Never sweep shared result files or uploads in a root search. Explicit original
                // paths still work for the user and for history readback.
                page.skipped++; continue
            }
            if (file.parentFile?.canonicalFile != file.parentFile) { page.skipped++; continue }
            val a = if (file == root) attr else Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (file != root && words.isEmpty() && matches(pattern, shown.substringAfterLast('/')) && !page.add(info(shown,a))) return
            if (a.isSymbolicLink || (!a.isDirectory && !a.isRegularFile)) { page.skipped++; continue }
            if (a.isDirectory && (!list || file == root)) {
                val children = file.withStablePath { directory ->
                    directory.list() ?: throw IOException("Directory unreadable: $shown")
                }
                val names = if (shown == "/") (children.asList()+mounts.keys.map { it.substringAfter('/').substringBefore('/') })
                    .distinct().sorted().asSequence() else children.apply { sort() }.asSequence()
                stack.addLast(names.filter { child ->
                    checkReading()
                    if (child.startsWith(".l2s.")) { page.skipped++; false } else true
                }.map { child ->
                    val sub = "${shown.trimEnd('/')}/$child"
                    (mounts[sub] ?: File(file,child)) to sub
                }.iterator())
            } else if (words.isNotEmpty() && a.isRegularFile) {
                val done = file.withStablePath { source ->
                    searchLines(source, words) { line, _, text ->
                        page.add(buildJsonObject { put("path", shown);put("line", line);put("text", text) })
                    }
                }
                if (!done) return
            }
        } catch (e: IOException) {
            checkReading()
            if (file == root && attr.isDirectory) throw e
            page.skipped++
        } catch (e: SecurityException) {
            if (file == root) throw e
            page.skipped++
        }
    }
}
